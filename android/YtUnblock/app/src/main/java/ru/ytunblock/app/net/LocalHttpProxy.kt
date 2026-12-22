package ru.ytunblock.app.net

import android.util.Log
import ru.ytunblock.app.web.TunnelLog
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Локальный HTTP-прокси для WebView.
 *
 * Слушает только 127.0.0.1 на случайном порту. WebView отправляет сюда:
 * - `CONNECT host:port` — для HTTPS: отвечаем 200 и дальше гоняем байты как есть;
 * - обычный `GET http://host/path` — переписываем request-line в origin-form
 *   и тоже переходим в режим relay.
 *
 * Наружу соединение всегда открывается через локальный SOCKS5 ciadpi.
 * Имя резолвится через [Doh] (провайдер может подменять системный DNS), в
 * SOCKS уходит готовый IP; если DoH не дал адресов — уходит домен (ATYP=3).
 *
 * Соединения не переиспользуются: к цели добавляется `Connection: close`,
 * поэтому один клиентский запрос = одно TCP-соединение к серверу.
 */
class LocalHttpProxy(private val socksPortProvider: () -> Int) {

    companion object {
        private const val TAG = "YtuProxy"
        private const val LOOPBACK = "127.0.0.1"
        /**
         * Таймаут только на рукопожатие (заголовок запроса / ответ CONNECT / SOCKS5).
         * После перехода в relay у сокетов soTimeout = 0: иначе живой поток
         * (видео, WebSocket) обрывался бы через 15 с простоя чтения.
         */
        private const val HANDSHAKE_TIMEOUT_MS = 15_000
        /** Разумный предел одновременных туннелей: каждый держит поток relay. */
        private const val MAX_CONNECTIONS = 96
        /** Сколько туннель может простаивать без единого байта, прежде чем его закроет reaper. */
        private const val RELAY_IDLE_TIMEOUT_MS = 180_000L
        private const val REAPER_PERIOD_MS = 30_000L
        private const val MAX_HEAD = 32 * 1024
        private const val BUFFER_SIZE = 16 * 1024
    }

    private data class HttpRequest(val host: String, val port: Int, val path: String)

    /** Заголовок запроса и байты, прочитанные из потока после него. */
    private class Head(val text: String, val extra: ByteArray)

    /** Активность relay-пары: reaper закрывает только реально простаивающие туннели. */
    private class RelayActivity(
        val label: String,
        val client: Socket,
        val target: Socket,
    ) {
        val lastAt = AtomicLong(System.nanoTime())

        fun touch() {
            lastAt.set(System.nanoTime())
        }
    }

    private val running = AtomicBoolean(false)
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val active = ConcurrentHashMap.newKeySet<Socket>()
    private val relays = ConcurrentHashMap<Socket, RelayActivity>()
    private val lastSlotsLog = AtomicLong(0L)

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var pool: ExecutorService? = null

    @Volatile
    private var reaper: ScheduledExecutorService? = null

    /** Запускает прокси и возвращает фактический порт. Повторный вызов безопасен. */
    @Synchronized
    fun start(): Int {
        server?.let { if (running.get()) return it.localPort }

        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0), 50)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        server = socket
        // Ограниченный пул: не больше MAX_CONNECTIONS обработчиков (столько же
        // даёт семафор слотов), плюс по одному потоку relay на соединение.
        val executor = ThreadPoolExecutor(
            MAX_CONNECTIONS,
            MAX_CONNECTIONS,
            60L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            ThreadFactory { runnable ->
                Thread(runnable, "ytu-proxy-conn").apply { isDaemon = true }
            },
        )
        executor.allowCoreThreadTimeOut(true)
        pool = executor
        reaper = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ytu-proxy-reaper").apply { isDaemon = true }
        }.also { scheduled ->
            scheduled.scheduleWithFixedDelay(
                { runCatching { reapIdle() } },
                REAPER_PERIOD_MS,
                REAPER_PERIOD_MS,
                TimeUnit.MILLISECONDS,
            )
        }
        running.set(true)
        acceptThread = Thread({ acceptLoop(socket) }, "ytu-proxy-accept").apply {
            isDaemon = true
            start()
        }
        Log.d(TAG, "HTTP-прокси слушает $LOOPBACK:${socket.localPort}")
        TunnelLog.add("proxy", "HTTP-прокси слушает $LOOPBACK:${socket.localPort}")
        return socket.localPort
    }

    /** Останавливает приём и закрывает все активные соединения. */
    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { server?.close() }
        server = null
        acceptThread?.interrupt()
        acceptThread = null
        reaper?.shutdownNow()
        reaper = null
        relays.clear()
        // Закрываем и клиентские, и целевые сокеты: это разблокирует relay.
        active.forEach { socket -> runCatching { socket.close() } }
        active.clear()
        pool?.shutdownNow()
        pool = null
        Log.d(TAG, "HTTP-прокси остановлен")
        TunnelLog.add("proxy", "HTTP-прокси остановлен")
    }

    // ---------------------------------------------------------------- accept ---

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running.get()) {
                    Log.w(TAG, "accept: ${e.message}")
                    TunnelLog.add("proxy", "accept: ${e.message}")
                }
                break
            }
            if (!running.get()) {
                runCatching { client.close() }
                break
            }
            if (!slots.tryAcquire()) {
                val used = MAX_CONNECTIONS - slots.availablePermits()
                TunnelLog.add(
                    "proxy",
                    "лимит соединений: слотов $used/$MAX_CONNECTIONS, сокетов ${active.size}, " +
                        "туннелей ${relays.size} — 503",
                )
                rejectBusy(client)
                continue
            }
            val used = MAX_CONNECTIONS - slots.availablePermits()
            if (used >= (MAX_CONNECTIONS * 3) / 4) {
                val now = System.currentTimeMillis()
                val prev = lastSlotsLog.get()
                if (now - prev > 10_000L && lastSlotsLog.compareAndSet(prev, now)) {
                    TunnelLog.add(
                        "proxy",
                        "занято слотов $used/$MAX_CONNECTIONS (сокетов ${active.size + 1})",
                    )
                }
            }
            active += client
            val executor = pool
            if (executor == null) {
                slots.release()
                active.remove(client)
                runCatching { client.close() }
                continue
            }
            try {
                executor.execute { handle(client) }
            } catch (_: RejectedExecutionException) {
                slots.release()
                active.remove(client)
                runCatching { client.close() }
            }
        }
    }

    // ------------------------------------------------------------ соединение ---

    private fun handle(client: Socket) {
        var target: Socket? = null
        var handshakeDone = false
        var label = "запрос"
        val startedAt = System.nanoTime()
        try {
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            client.tcpNoDelay = true
            runCatching { client.keepAlive = true }
            val input = client.getInputStream()
            val output = client.getOutputStream()

            val head = readHead(input)
            if (head == null) {
                respond(output, "400 Bad Request")
                TunnelLog.add("proxy", "пустой заголовок — 400")
                return
            }
            val lines = head.text.split("\r\n")
            val parts = lines.firstOrNull().orEmpty().split(' ').filter { it.isNotEmpty() }
            if (parts.size < 3) {
                respond(output, "400 Bad Request")
                TunnelLog.add("proxy", "битая строка запроса — 400")
                return
            }
            val method = parts[0]
            val targetText = parts[1]
            val version = parts[2]
            val headers = lines.drop(1).filter { it.contains(':') }

            if (method.equals("CONNECT", ignoreCase = true)) {
                val hostPort = parseHostPort(targetText)
                if (hostPort == null) {
                    respond(output, "400 Bad Request")
                    TunnelLog.add("proxy", "CONNECT без host:port ($targetText) — 400")
                    return
                }
                label = "CONNECT ${hostPort.first}:${hostPort.second}"
                TunnelLog.add("proxy", label)
                val tunnel = openTarget(hostPort.first, hostPort.second)
                target = tunnel
                // Socks5 оставляет сокет без read-таймаута; не ставим его
                // обратно даже до ответа 200, иначе медленный TLS/поток ловит обрыв.
                runCatching { tunnel.soTimeout = 0 }
                runCatching { tunnel.tcpNoDelay = true }
                runCatching { tunnel.keepAlive = true }
                active += tunnel
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
                handshakeDone = true
                // Relay — это уже не handshake: таймаут чтения рвал бы idle/WebSocket.
                // Простаивающие туннели (без единого байта) закрывает reaper.
                runCatching { client.soTimeout = 0 }
                val bytes = relay(client, tunnel, head.extra, label)
                TunnelLog.add(
                    "proxy",
                    "$label закрыт: ↑${bytes.up} ↓${bytes.down} Б за ${msSince(startedAt)} мс",
                )
                return
            }

            val request = parseHttpRequest(targetText, headers)
            if (request == null) {
                respond(output, "400 Bad Request")
                TunnelLog.add("proxy", "$method без цели ($targetText) — 400")
                return
            }
            label = "$method ${request.host}:${request.port}"
            TunnelLog.add("proxy", label)
            val upstream = openTarget(request.host, request.port)
            target = upstream
            runCatching { upstream.soTimeout = 0 }
            runCatching { upstream.tcpNoDelay = true }
            runCatching { upstream.keepAlive = true }
            active += upstream
            writeHead(upstream.getOutputStream(), method, request.path, version, headers)
            handshakeDone = true
            runCatching { client.soTimeout = 0 }
            val bytes = relay(client, upstream, head.extra, label)
            TunnelLog.add(
                "proxy",
                "$label закрыт: ↑${bytes.up} ↓${bytes.down} Б за ${msSince(startedAt)} мс",
            )
        } catch (_: SocketTimeoutException) {
            TunnelLog.add("proxy", "$label: таймаут рукопожатия ${HANDSHAKE_TIMEOUT_MS / 1000} с")
            if (!handshakeDone) runCatching { respond(client.getOutputStream(), "504 Gateway Timeout") }
        } catch (t: Throwable) {
            Log.w(TAG, "соединение: ${t.message}")
            TunnelLog.add("proxy", "$label: ${describe(t)}")
            if (!handshakeDone) runCatching { respond(client.getOutputStream(), "502 Bad Gateway") }
        } finally {
            relays.remove(client)
            runCatching { client.close() }
            target?.let { socket ->
                runCatching { socket.close() }
                active.remove(socket)
            }
            active.remove(client)
            slots.release()
        }
    }

    /**
     * Соединение к цели через SOCKS5. Сначала адреса из DoH (готовый IP),
     * затем — домен: резолв сделает сам ciadpi.
     */
    private fun openTarget(host: String, port: Int): Socket {
        val socksPort = socksPortProvider()
        if (socksPort <= 0) {
            TunnelLog.add("proxy", "$host:$port — обход не запущен (SOCKS-порт 0)")
            throw IOException("обход не запущен")
        }
        val lookup = runCatching { Doh.resolve(host) }
        val addresses = lookup.getOrNull()?.addresses.orEmpty()
        val dohMs = lookup.getOrNull()?.elapsedMs ?: 0
        if (addresses.isEmpty()) {
            val error = lookup.exceptionOrNull()?.message
                ?: lookup.getOrNull()?.error
                ?: "нет адресов"
            TunnelLog.add("proxy", "DoH $host: 0 адресов ($error), $dohMs мс")
        } else {
            val cached = if (lookup.getOrNull()?.cached == true) ", кэш" else ""
            TunnelLog.add("proxy", "DoH $host: ${addresses.size} адр., $dohMs мс$cached")
        }

        val started = System.nanoTime()
        return try {
            Socks5.connect(socksPort, host, addresses, port, HANDSHAKE_TIMEOUT_MS).also {
                TunnelLog.add(
                    "proxy",
                    "SOCKS $host:$port открыт за ${msSince(started)} мс",
                )
            }
        } catch (t: Throwable) {
            TunnelLog.add("proxy", "SOCKS $host:$port не открыт: ${describe(t)}")
            throw t
        }
    }

    private fun msSince(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000

    private fun describe(t: Throwable?): String = when (t) {
        null -> "нет данных"
        is SocketTimeoutException -> "таймаут"
        is java.io.EOFException -> "EOF (цель закрыла соединение)"
        is java.net.ConnectException -> "отказано (refused)"
        is java.net.SocketException ->
            t.message?.takeIf { it.isNotBlank() } ?: "сокет закрыт"

        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    // ---------------------------------------------------------------- разбор ---

    /**
     * Читает заголовок до пустой строки. Чтение буферное (кусками), а байты,
     * попавшие в тот же кусок после заголовка (тело запроса / TLS-приветствие),
     * возвращаются в [Head.extra] и уходят в relay первыми.
     */
    private fun readHead(input: InputStream): Head? {
        val buffer = ByteArray(MAX_HEAD)
        val chunk = ByteArray(4096)
        var length = 0
        while (length < MAX_HEAD) {
            val read = input.read(chunk)
            if (read < 0) return null
            if (read == 0) continue
            var i = 0
            while (i < read) {
                if (length >= MAX_HEAD) return null
                buffer[length++] = chunk[i++]
                if (length >= 4 &&
                    buffer[length - 4] == 13.toByte() &&
                    buffer[length - 3] == 10.toByte() &&
                    buffer[length - 2] == 13.toByte() &&
                    buffer[length - 1] == 10.toByte()
                ) {
                    val headerEnd = length - 4
                    val extra = if (i < read) chunk.copyOfRange(i, read) else ByteArray(0)
                    return Head(
                        String(buffer, 0, headerEnd, Charsets.ISO_8859_1),
                        extra,
                    )
                }
            }
        }
        return null
    }

    private fun parseHttpRequest(target: String, headers: List<String>): HttpRequest? {
        val uri = runCatching { URI(target) }.getOrNull()
        if (uri != null && !uri.scheme.isNullOrEmpty()) {
            if (!uri.scheme.equals("http", ignoreCase = true)) return null
            val host = uri.host ?: return null
            val port = if (uri.port in 1..65535) uri.port else 80
            val path = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.let { append('?').append(it) }
            }
            return HttpRequest(host, port, path)
        }
        // origin-form: адрес назначения берём из Host.
        val hostHeader = headers
            .firstOrNull { it.substringBefore(':').trim().equals("Host", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?: return null
        val hostPort = parseHostPort(hostHeader) ?: return null
        val path = if (target.startsWith('/')) target else "/$target"
        return HttpRequest(hostPort.first, hostPort.second, path)
    }

    /** `host:port`, `[::1]:443` или просто `host` (тогда порт по умолчанию). */
    private fun parseHostPort(value: String): Pair<String, Int>? {
        val text = value.trim()
        if (text.isEmpty()) return null
        if (text.startsWith('[')) {
            val end = text.indexOf(']')
            if (end < 0) return null
            val host = text.substring(1, end)
            val rest = text.substring(end + 1)
            if (rest.isEmpty()) return host to 80
            if (!rest.startsWith(':')) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return host to port
        }
        val colon = text.lastIndexOf(':')
        if (colon < 0) return text to 80
        // Несколько двоеточий без скобок — это IPv6 без порта.
        if (text.indexOf(':') != colon) return text to 80
        val host = text.substring(0, colon)
        val port = text.substring(colon + 1).toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }

    /** Переписывает request-line в origin-form и убирает hop-by-hop заголовки. */
    private fun writeHead(
        output: OutputStream,
        method: String,
        path: String,
        version: String,
        headers: List<String>,
    ) {
        // WebSocket и подобные Upgrade нельзя ломать заголовком close.
        val upgrade = headers.any { it.substringBefore(':').trim().equals("Upgrade", ignoreCase = true) }
        val head = buildString {
            append(method).append(' ').append(path).append(' ').append(version).append("\r\n")
            for (line in headers) {
                val name = line.substringBefore(':').trim()
                if (name.equals("Proxy-Connection", ignoreCase = true) ||
                    name.equals("Proxy-Authorization", ignoreCase = true) ||
                    (!upgrade && name.equals("Connection", ignoreCase = true)) ||
                    (!upgrade && name.equals("Keep-Alive", ignoreCase = true))
                ) {
                    continue
                }
                append(line).append("\r\n")
            }
            // Одно соединение к цели на один запрос: так не нужно разбирать
            // конец ответа (chunked/Content-Length) ради keep-alive.
            if (!upgrade) append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    // ----------------------------------------------------------------- relay ---

    private data class RelayBytes(val up: Long, val down: Long)

    private fun relay(
        client: Socket,
        target: Socket,
        clientPrefix: ByteArray,
        label: String,
    ): RelayBytes {
        val activity = RelayActivity(label, client, target)
        relays[client] = activity
        activity.touch()
        val upBytes = AtomicLong(0)
        val up = Thread({
            val total = runCatching {
                pipe(
                    input = client.getInputStream(),
                    output = target.getOutputStream(),
                    prefix = clientPrefix,
                    fromSocket = client,
                    toSocket = target,
                    onActivity = activity::touch,
                )
            }.onFailure {
                runCatching { client.close() }
                runCatching { target.close() }
            }.getOrDefault(0L)
            upBytes.set(total)
        }, "ytu-proxy-up").apply { isDaemon = true }
        up.start()
        val downBytes = pipe(
            input = target.getInputStream(),
            output = client.getOutputStream(),
            prefix = null,
            fromSocket = target,
            toSocket = client,
            onActivity = activity::touch,
        )
        // Вторая сторона обычно уже получила EOF; не ждём её бесконечно.
        runCatching { up.join(2_000) }
        return RelayBytes(upBytes.get(), downBytes)
    }

    /**
     * Закрывает relay-пары, в которых за RELAY_IDLE_TIMEOUT_MS не прошло ни
     * одного байта. Активный видеопоток постоянно обновляет lastAt и не
     * затрагивается; полуоткрытые/брошенные WebView туннели освобождают слот.
     */
    private fun reapIdle() {
        if (!running.get()) return
        val cutoff = System.nanoTime() - RELAY_IDLE_TIMEOUT_MS * 1_000_000L
        for ((client, relay) in relays) {
            if (relay.lastAt.get() >= cutoff) continue
            relays.remove(client, relay)
            runCatching { client.close() }
            runCatching { relay.target.close() }
            TunnelLog.add(
                "proxy",
                "idle ${relay.label}: закрыт после ${RELAY_IDLE_TIMEOUT_MS / 1000} с без данных",
            )
        }
    }

    private fun pipe(
        input: InputStream,
        output: OutputStream,
        prefix: ByteArray?,
        fromSocket: Socket,
        toSocket: Socket,
        onActivity: (() -> Unit)? = null,
    ): Long {
        var total = 0L
        try {
            if (prefix != null && prefix.isNotEmpty()) {
                output.write(prefix)
                output.flush()
                total += prefix.size
                onActivity?.invoke()
            }
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    output.write(buffer, 0, read)
                    output.flush()
                    total += read
                    onActivity?.invoke()
                }
            }
            runCatching { toSocket.shutdownOutput() }
        } catch (_: IOException) {
            // Ошибка в одном направлении: закрываем оба сокета, чтобы второе
            // направление не осталось висеть на чтении.
            runCatching { fromSocket.close() }
            runCatching { toSocket.close() }
        }
        return total
    }

    // ---------------------------------------------------------------- ответы ---

    private fun respond(output: OutputStream, status: String) {
        try {
            val body = "$status\n".toByteArray(Charsets.UTF_8)
            val head = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Connection: close\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ").append(body.size).append("\r\n\r\n")
            }
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.write(body)
            output.flush()
        } catch (_: IOException) {
        }
    }

    private fun rejectBusy(client: Socket) {
        runCatching {
            client.soTimeout = 2_000
            val output = client.getOutputStream()
            output.write(
                "HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                    .toByteArray(Charsets.ISO_8859_1),
            )
            output.flush()
        }
        runCatching { client.close() }
    }
}
