package ru.ytunblock.app.web

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import ru.ytunblock.app.net.Doh
import ru.ytunblock.app.net.Socks5
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Кандидат стратегии ciadpi для web-оболочки.
 *
 * Локальный список: VPN-настройки ([ru.ytunblock.app.vpn.Strategies]) не
 * используются, чтобы подбор в web-flavor не зависел от того, что выбрано
 * для VPN.
 */
data class WebStrategy(
    val id: String,
    val title: String,
    val args: List<String>,
)

/** Порядок — от самого вероятного к самому простому. */
object WebStrategies {

    val all: List<WebStrategy> = listOf(
        WebStrategy(
            id = "fake-ttl",
            title = "fake TTL",
            args = listOf("-f", "-1", "-t", "8", "-n", "www.google.com"),
        ),
        WebStrategy(
            id = "fake-split",
            title = "fake + split",
            args = listOf("-f", "-1", "-t", "8", "-n", "www.google.com", "-s", "1+sm"),
        ),
        WebStrategy(
            id = "fake-disorder",
            title = "fake + disorder",
            args = listOf(
                "-f", "-1", "-t", "8", "-n", "www.google.com",
                "-d", "1", "-A", "torst", "-r", "1+s",
            ),
        ),
        WebStrategy(
            id = "split",
            title = "split",
            args = listOf("-s", "1+sm"),
        ),
        WebStrategy(
            id = "oob",
            title = "oob",
            args = listOf("-o", "1+sm", "-e", "a"),
        ),
        WebStrategy(
            id = "disorder",
            title = "disorder",
            args = listOf("-d", "1", "-A", "torst", "-r", "1+s"),
        ),
    )

    /** Аварийный вариант, если подбор не нашёл ничего. */
    val fallback: WebStrategy = all.first { it.id == "disorder" }

    fun byId(id: String?): WebStrategy? = all.firstOrNull { it.id == id }
}

/**
 * Подбор рабочей стратегии ciadpi для web-оболочки.
 *
 * Для каждого кандидата:
 * 1. запускаем `libciadpi.so` на свободном loopback-порту (та же схема
 *    аргументов, что и у [WebTunnelService]);
 * 2. ждём открытия порта не дольше 3 с — если процесс упал (ciadpi не принял
 *    аргументы), просто идём к следующему;
 * 3. резолвим `m.youtube.com` через [Doh] и подключаемся через [Socks5]
 *    к IP:443 — как это сделает [ru.ytunblock.app.net.LocalHttpProxy];
 * 4. поверх сокета делаем TLS-рукопожатие с SNI `m.youtube.com`. Успешный
 *    handshake = стратегия пробивает канал (сервер прислал сертификат).
 *
 * Блокирующий код, вызывать только из фонового потока. Общий дедлайн —
 * [DEADLINE_MS], чтобы первый запуск не висел бесконечно.
 */
class WebStrategyProbe(private val context: Context) {

    companion object {
        private const val TAG = "YtuWebProbe"

        /** Общий лимит подбора: 6 кандидатов по несколько секунд. */
        const val DEADLINE_MS = 40_000L

        private const val PORT_WAIT_MS = 3_000L
        private const val SOCKS_TIMEOUT_MS = 5_000
        private const val TLS_TIMEOUT_MS = 4_000
        private const val HOST = "m.youtube.com"
        private const val HTTPS_PORT = 443
        private const val PID_FILE_PREFIX = "web-probe-ciadpi"
    }

    /**
     * Перебирает кандидатов и возвращает первый рабочий.
     *
     * Найденный id сохраняется в [WebPrefs]. `null` — ни один не прошёл;
     * вызывающий в этом случае берёт [WebStrategies.fallback].
     *
     * @param onProgress (номер с 1, всего, название) — для статуса в UI.
     */
    suspend fun probe(
        onProgress: (index: Int, total: Int, title: String) -> Unit,
    ): WebStrategy? {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + DEADLINE_MS

        val bin = File(context.applicationInfo.nativeLibraryDir, "libciadpi.so")
        if (!bin.canExecute()) {
            TunnelLog.add("probe", "нет исполняемого ${bin.absolutePath} — подбор невозможен")
            return null
        }

        val candidates = WebStrategies.all
        clearStalePidFiles()
        TunnelLog.add(
            "probe",
            "подбор стратегии: ${candidates.size} кандидатов, дедлайн ${DEADLINE_MS / 1000} с",
        )

        // Адреса не зависят от стратегии — резолвим один раз (DoH кэширует).
        ctx.ensureActive()
        val lookup = Doh.resolve(HOST, fresh = true)
        ctx.ensureActive()
        val addresses: List<InetAddress> = lookup.addresses
        if (addresses.isEmpty()) {
            TunnelLog.add(
                "probe",
                "DoH не дал адресов для $HOST (${lookup.error ?: "нет ответа"}) — подбор пропущен",
            )
            return null
        }

        for ((index, strategy) in candidates.withIndex()) {
            ctx.ensureActive()

            val number = index + 1
            val total = candidates.size
            if (SystemClock.elapsedRealtime() >= deadline) {
                TunnelLog.add("probe", "дедлайн ${DEADLINE_MS / 1000} с — подбор остановлен на $number/$total")
                break
            }

            onProgress(number, total, strategy.title)
            TunnelLog.add("probe", "проба $number/$total: ${strategy.title}")

            val port = freePort()
            ctx.ensureActive()
            if (port == null) {
                TunnelLog.add("probe", "проба $number/$total: не удалось занять локальный порт")
                continue
            }

            val pidFile = File(context.filesDir, "$PID_FILE_PREFIX-$port.pid").apply { delete() }
            val command = listOf(
                bin.absolutePath,
                "-i", "127.0.0.1",
                "-p", port.toString(),
                "-x", "2",
                "-w", pidFile.absolutePath,
            ) + strategy.args

            var process: Process? = null
            var socket: Socket? = null
            try {
                process = ProcessBuilder(command).redirectErrorStream(true).start()
                ctx.ensureActive()
                drain(process)

                val openMs = waitForPort(process, port, PORT_WAIT_MS)
                ctx.ensureActive()
                if (openMs < 0) {
                    TunnelLog.add(
                        "probe",
                        "проба $number/$total: ${strategy.title} → порт не открыт за $PORT_WAIT_MS мс",
                    )
                    continue
                }

                socket = try {
                    Socks5.connect(port, HOST, addresses, HTTPS_PORT, SOCKS_TIMEOUT_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    TunnelLog.add(
                        "probe",
                        "проба $number/$total: ${strategy.title} → порт за $openMs мс, " +
                            "SOCKS ошибка (${t.javaClass.simpleName})",
                    )
                    continue
                }
                ctx.ensureActive()

                val tlsMs = try {
                    tlsHandshake(socket, HOST, TLS_TIMEOUT_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    TunnelLog.add(
                        "probe",
                        "проба $number/$total: ${strategy.title} → порт за $openMs мс, " +
                            "TLS ошибка (${t.javaClass.simpleName}): ${short(t)}",
                    )
                    continue
                }
                // TLS блокирующий: отмена могла прийти, пока шёл handshake.
                // Отменённый подбор не имеет права менять стратегию и писать итог.
                ctx.ensureActive()

                TunnelLog.add(
                    "probe",
                    "проба $number/$total: ${strategy.title} → порт за $openMs мс, TLS OK за $tlsMs мс",
                )
                WebPrefs.setStrategyId(context, strategy.id)
                TunnelLog.add(
                    "probe",
                    "итог: ${strategy.id} (${strategy.title}) за " +
                        "${SystemClock.elapsedRealtime() - startedAt} мс, сохранена в настройках",
                )
                return strategy
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                TunnelLog.add(
                    "probe",
                    "проба $number/$total: ${strategy.title} → сбой (${t.javaClass.simpleName}): ${short(t)}",
                )
            } finally {
                runCatching { socket?.close() }
                process?.let(::kill)
                pidFile.delete()
            }
        }

        ctx.ensureActive()
        TunnelLog.add(
            "probe",
            "подбор завершён без результата за ${SystemClock.elapsedRealtime() - startedAt} мс",
        )
        return null
    }

    // ---------------------------------------------------------------- шаги ---

    private fun freePort(): Int? = runCatching {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", 0))
            socket.localPort
        }
    }.getOrNull()

    /** @return время до открытия порта в мс или -1, если порт не открылся. */
    private suspend fun waitForPort(process: Process, port: Int, timeoutMs: Long): Long {
        val ctx = currentCoroutineContext()
        val started = SystemClock.elapsedRealtime()
        val deadline = started + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            ctx.ensureActive()
            if (!process.isAlive) {
                val exit = runCatching { process.exitValue() }.getOrNull()
                Log.d(TAG, "probe ciadpi завершился до открытия порта (exit=$exit)")
                return -1
            }
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
                return SystemClock.elapsedRealtime() - started
            } catch (_: Exception) {
                delay(150)
            }
        }
        return -1
    }

    /** TLS с SNI, без проверки hostname: нужен сам факт состоявшегося handshake. */
    private fun tlsHandshake(raw: Socket, host: String, timeoutMs: Int): Long {
        raw.soTimeout = timeoutMs
        val context = SSLContext.getInstance("TLS")
        context.init(null, null, null)
        val ssl = context.socketFactory.createSocket(raw, host, HTTPS_PORT, true) as SSLSocket
        try {
            ssl.soTimeout = timeoutMs
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = null
            params.serverNames = listOf(SNIHostName(host))
            ssl.sslParameters = params
            val started = SystemClock.elapsedRealtime()
            ssl.startHandshake()
            return SystemClock.elapsedRealtime() - started
        } finally {
            runCatching { ssl.close() }
        }
    }

    // -------------------------------------------------------------- служебное

    /** Читаем stdout/stderr, иначе ciadpi упрётся в заполненный pipe. */
    private fun drain(process: Process) {
        Thread({
            runCatching {
                process.inputStream.bufferedReader().use { reader ->
                    var count = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (count < 30) Log.d(TAG, "ciadpi: ${line.take(200)}")
                        count++
                    }
                }
            }
        }, "ytu-probe-log").apply { isDaemon = true }.start()
    }

    private fun kill(process: Process) {
        runCatching { process.destroy() }
        val exited = runCatching { process.waitFor(1_500, TimeUnit.MILLISECONDS) }.getOrDefault(true)
        if (!exited) runCatching { process.destroyForcibly() }
        runCatching { process.inputStream.close() }
    }

    /** pid-файлы прошлых проб: уникальны по порту, иначе копятся в filesDir. */
    private fun clearStalePidFiles() {
        runCatching {
            context.filesDir.listFiles { file -> file.name.startsWith(PID_FILE_PREFIX) }
                ?.forEach { it.delete() }
        }
    }

    private fun short(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() }?.take(120) ?: t.javaClass.simpleName
}
