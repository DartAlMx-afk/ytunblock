package ru.ytunblock.app.net

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import ru.ytunblock.app.web.TunnelLog
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Ответ DoH на один запрос: адреса, провайдер и время. */
data class DohLookup(
    val host: String,
    val addresses: List<InetAddress>,
    val provider: String,
    val elapsedMs: Long,
    val cached: Boolean = false,
    val error: String? = null,
) {
    val ok: Boolean get() = addresses.isNotEmpty()

    fun addressText(): String = addresses.joinToString(", ") { it.hostAddress ?: "?" }
}

/**
 * Сводка «DNS перехвачен»: системный резолв против DoH.
 *
 * [intercepted] = true, если системный DNS вернул заведомо подменённый адрес
 * (198.51.100.0/24, 0.0.0.0/8 и т.п.) или не ответил вовсе. Разные адреса
 * CDN сами по себе подменой не считаются.
 */
data class DohStatus(
    val ok: Boolean,
    val provider: String,
    val elapsedMs: Long,
    val host: String,
    val dohAddress: String,
    val systemAddress: String,
    val intercepted: Boolean?,
    val checkedAt: Long,
    val cached: Boolean = false,
    val error: String? = null,
)

/**
 * DNS-over-HTTPS: собственный резолвер приложения.
 *
 * Зачем: провайдер отдаёт подменённый адрес (например, 198.51.100.254), и
 * любой запрос уходит в «чёрную дыру». DoH получает адреса у Cloudflare,
 * Google или Quad9 по HTTPS, минуя системный резолвер.
 *
 * Особенности:
 * - соединение идёт на IP провайдера (1.1.1.1 / 8.8.8.8 / 9.9.9.9), DNS для
 *   самого DoH-сервера не нужен; TLS проверяет сертификат по SNI-имени;
 * - A и AAAA, кэш до 5 минут с учётом TTL из ответа, отрицательный кэш 60 с;
 * - адреса из 198.51.100.0/24 и 0.0.0.0/8 отбрасываются;
 * - таймаут 3 секунды на провайдера; при отказе — следующий провайдер;
 * - если все прямые запросы не прошли, а обход включён, повторяем через
 *   локальный SOCKS5 (соединение всё равно идёт на IP, без DNS).
 */
object Doh {

    const val DEFAULT_HOST = "www.youtube.com"

    private const val TAG = "Doh"
    private const val PER_PROVIDER_TIMEOUT_MS = 3_000L
    /** Общий дедлайн резолва A+AAAA: провайдеры и туннель не могут растянуть его на десятки секунд. */
    private const val RESOLVE_DEADLINE_MS = 7_000L
    private const val MAX_CACHE_ENTRIES = 256
    private const val LOCK_STRIPES = 64
    private const val MAX_CACHE_MS = 5 * 60 * 1000L
    private const val NEGATIVE_CACHE_MS = 60 * 1000L
    private const val MIN_CACHE_MS = 30 * 1000L
    private const val UA = "YtUnblock/1.0 (Android; DoH)"

    private const val TYPE_A = 1
    private const val TYPE_AAAA = 28

    private class Provider(val name: String, val url: String, val ip: String) {
        val host: String = runCatching { URI(url).host }.getOrNull().orEmpty()
    }

    /** Порядок провайдеров задан явно: Cloudflare обычно быстрее всех. */
    private val PROVIDERS = listOf(
        Provider("Cloudflare", "https://cloudflare-dns.com/dns-query", "1.1.1.1"),
        Provider("Google", "https://dns.google/resolve", "8.8.8.8"),
        Provider("Quad9", "https://dns.quad9.net:5053/dns-query", "9.9.9.9"),
        // Тот же Quad9 на 443: порт 5053 бывает закрыт у оператора или в эмуляторе.
        Provider("Quad9", "https://dns.quad9.net/dns-query", "9.9.9.9"),
    )

    private data class Entry(
        val addresses: List<InetAddress>,
        val provider: String,
        val elapsedMs: Long,
        val expiresAt: Long,
        val error: String? = null,
        val cached: Boolean = false,
    ) {
        val ok: Boolean get() = addresses.isNotEmpty()
    }

    private val cache = ConcurrentHashMap<String, Entry>()
    // Фиксированный набор striped-локов: не растёт от числа имён.
    private val lockStripes = Array(LOCK_STRIPES) { Any() }
    private val cacheLock = Any()
    private val timeoutClients = ConcurrentHashMap<Boolean, OkHttpClient>()

    private fun lockFor(key: String): Any =
        lockStripes[(key.hashCode() and Int.MAX_VALUE) % LOCK_STRIPES]

    private val _status = MutableStateFlow<DohStatus?>(null)

    /** Последняя проверка для интерфейса (экран «Обход», диагностика). */
    val status: StateFlow<DohStatus?> = _status.asStateFlow()

    // --------------------------------------------------------------- публичное

    /** Блокирующий резолв через DoH. Бросает только при совсем пустом имени. */
    fun resolve(host: String, fresh: Boolean = false): DohLookup {
        val name = host.trim().trimEnd('.').lowercase()
        if (name.isEmpty()) return DohLookup(host, emptyList(), "—", 0, error = "пустое имя")

        // Литеральный IP резолвить не нужно — и нельзя отдавать его провайдеру.
        numericAddress(name)?.let { address ->
            return DohLookup(name, listOf(address), "IP", 0)
        }

        val started = System.nanoTime()
        val deadlineNanos = started + TimeUnit.MILLISECONDS.toNanos(RESOLVE_DEADLINE_MS)
        if (fresh) {
            cache.remove("$TYPE_A|$name")
            cache.remove("$TYPE_AAAA|$name")
        }
        val v4 = lookup(name, TYPE_A, deadlineNanos)
        // Если A не ответил вообще, AAAA с большой вероятностью тоже: не ждём.
        val v6 = if (v4.ok || v4.error == null) lookup(name, TYPE_AAAA, deadlineNanos) else negative()
        val addresses = limitForConnect(
            (v4.addresses + v6.addresses)
                .distinctBy { it.hostAddress }
                .sortedBy { if (it is Inet6Address) 1 else 0 },
        )
        val provider = v4.provider.ifBlank { v6.provider }
        val error = when {
            addresses.isNotEmpty() -> null
            else -> v4.error ?: v6.error ?: "нет адресов"
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (addresses.isEmpty()) {
            Log.w(TAG, "$name: DoH не дал адресов ($error) за $elapsed мс")
            TunnelLog.add("doh", "$name: 0 адресов ($error), $elapsed мс")
        } else {
            val cachedNote = if (!fresh && v4.cached && v6.cached) " · кэш" else ""
            TunnelLog.add(
                "doh",
                "$name: ${addresses.size} адр. от ${provider.ifBlank { "—" }} " +
                    "за $elapsed мс$cachedNote",
            )
        }
        return DohLookup(
            host = name,
            addresses = addresses,
            provider = provider.ifBlank { "—" },
            elapsedMs = elapsed,
            cached = !fresh && v4.cached && v6.cached,
            error = error,
        )
    }

    /**
     * OkHttp соединяется с адресами по очереди, а не «Happy Eyeballs», поэтому
     * длинный список при блокировке означает десятки секунд таймаутов. Берём
     * два IPv4 и один IPv6; IPv6 — только если IPv4 нет.
     */
    private fun limitForConnect(addresses: List<InetAddress>): List<InetAddress> {
        val v4 = addresses.filterIsInstance<Inet4Address>().take(2)
        val v6 = addresses.filterIsInstance<Inet6Address>().take(if (v4.isEmpty()) 2 else 1)
        return v4 + v6
    }

    /**
     * Проверка для диагностики и экрана «Обход»: резолвит имя через DoH,
     * сравнивает с системным DNS и запоминает результат в [status].
     */
    fun probe(host: String = DEFAULT_HOST): DohStatus {
        val doh = resolve(host)
        val systemStarted = System.nanoTime()
        val systemAll = runCatching { InetAddress.getAllByName(host).toList() }
            .getOrDefault(emptyList())
        val systemMs = (System.nanoTime() - systemStarted) / 1_000_000

        val bogus = systemAll.filter(::isBogus)
        val systemAddress = if (systemAll.isEmpty()) {
            "нет ответа"
        } else {
            systemAll.joinToString(", ") { it.hostAddress ?: "?" }
        }
        val intercepted = when {
            !doh.ok -> null
            systemAll.isEmpty() -> true
            bogus.isNotEmpty() -> true
            else -> false
        }
        val status = DohStatus(
            ok = doh.ok,
            provider = doh.provider,
            elapsedMs = doh.elapsedMs,
            host = host,
            dohAddress = doh.addressText(),
            systemAddress = systemAddress,
            intercepted = intercepted,
            checkedAt = System.currentTimeMillis(),
            cached = doh.cached,
            error = doh.error,
        )
        _status.value = status
        Log.i(
            TAG,
            "проверка: DoH ${if (doh.ok) "OK" else "нет"} ${doh.provider} ${doh.elapsedMs} мс · " +
                "система $systemMs мс: $systemAddress · перехвачен=${intercepted ?: "неизвестно"}",
        )
        return status
    }

    /** Сброс кэша, например после смены сети. */
    fun clearCache() {
        cache.clear()
    }

    // --------------------------------------------------------------- запросы

    private fun lookup(host: String, type: Int, deadlineNanos: Long): Entry {
        val key = "$type|$host"
        cache[key]?.let { entry ->
            if (entry.expiresAt > System.currentTimeMillis()) {
                TunnelLog.add("doh", "кэш $host ${typeLabel(type)}")
                return entry.copy(cached = true)
            }
            cache.remove(key)
        }
        // Один запрос на имя, даже если несколько сокетов просят его сразу.
        val lock = lockFor(key)
        return synchronized(lock) {
            cache[key]?.let { entry ->
                if (entry.expiresAt > System.currentTimeMillis()) {
                    TunnelLog.add("doh", "кэш $host ${typeLabel(type)}")
                    return@synchronized entry.copy(cached = true)
                }
            }
            val entry = query(host, type, deadlineNanos)
            putCache(key, entry)
            entry
        }
    }

    /** Кладёт запись в кэш и не даёт ему расти бесконечно. */
    private fun putCache(key: String, entry: Entry) {
        cache[key] = entry
        if (cache.size <= MAX_CACHE_ENTRIES) return
        synchronized(cacheLock) {
            if (cache.size <= MAX_CACHE_ENTRIES) return
            val now = now()
            val iterator = cache.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.expiresAt <= now) iterator.remove()
            }
            while (cache.size > MAX_CACHE_ENTRIES) {
                val oldest = cache.entries.minByOrNull { it.value.expiresAt } ?: break
                cache.remove(oldest.key)
            }
        }
    }

    private fun typeLabel(type: Int): String = if (type == TYPE_AAAA) "AAAA" else "A"

    private fun query(host: String, type: Int, deadlineNanos: Long): Entry {
        val started = System.nanoTime()
        var lastError: String? = null
        loop@ for (provider in PROVIDERS) {
            for (tunnel in tunnelModes()) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (remainingMs < 50L) {
                    lastError = lastError ?: "таймаут резолва"
                    break@loop
                }
                val attemptTimeout = minOf(PER_PROVIDER_TIMEOUT_MS, remainingMs)
                val attempt = runCatching { fetch(provider, host, type, tunnel, attemptTimeout) }
                val response = attempt.getOrNull()
                if (response != null) {
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    if (response.nxdomain) {
                        return Entry(emptyList(), provider.name, elapsed, now() + NEGATIVE_CACHE_MS, "не найдено")
                    }
                    if (response.addresses.isNotEmpty()) {
                        val ttl = response.ttlMs.coerceIn(MIN_CACHE_MS, MAX_CACHE_MS)
                        return Entry(response.addresses, provider.name, elapsed, now() + ttl)
                    }
                    // Провайдер ответил «нет записей» — это валидный ответ.
                    return Entry(emptyList(), provider.name, elapsed, now() + NEGATIVE_CACHE_MS, "записей нет")
                }
                lastError = describe(attempt.exceptionOrNull())
            }
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000
        Log.w(TAG, "$host тип $type: все провайдеры недоступны ($lastError)")
        TunnelLog.add("doh", "$host ${typeLabel(type)}: провайдеры недоступны ($lastError)")
        return Entry(
            addresses = emptyList(),
            provider = "",
            elapsedMs = elapsed,
            expiresAt = now() + NEGATIVE_CACHE_MS,
            error = lastError ?: "нет ответа",
        )
    }

    /** Сначала напрямую, затем (если обход включён) через локальный SOCKS5. */
    private fun tunnelModes(): List<Boolean> = if (ru.ytunblock.app.util.VpnProxy.port() > 0) {
        listOf(false, true)
    } else {
        listOf(false)
    }

    private class Response(
        val addresses: List<InetAddress>,
        val ttlMs: Long,
        val nxdomain: Boolean,
    )

    private fun fetch(
        provider: Provider,
        host: String,
        type: Int,
        tunnel: Boolean,
        timeoutMs: Long,
    ): Response {
        val typeName = if (type == TYPE_AAAA) "AAAA" else "A"
        val url = "${provider.url}?name=${URLEncoder.encode(host, "UTF-8")}&type=$typeName"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .header("User-Agent", UA)
            .build()
        val call = client(tunnel).newCall(request)
        // Ограничиваем попытку остатком общего дедлайна резолва.
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) throw IOException("пустой ответ")
            val json = JSONObject(body)
            val status = json.optInt("Status", 0)
            if (status == 3) return Response(emptyList(), 0, nxdomain = true)
            if (status != 0) throw IOException("статус DNS $status")

            val answers = json.optJSONArray("Answer") ?: return Response(emptyList(), 0, false)
            val addresses = mutableListOf<InetAddress>()
            var ttl = Long.MAX_VALUE
            for (i in 0 until answers.length()) {
                val answer = answers.optJSONObject(i) ?: continue
                if (answer.optInt("type") != type) continue
                val address = numericAddress(answer.optString("data")) ?: continue
                if (isBogus(address)) continue
                addresses += address
                ttl = minOf(ttl, answer.optLong("TTL", 300L) * 1000)
            }
            return Response(
                addresses = addresses.distinctBy { it.hostAddress },
                ttlMs = if (ttl == Long.MAX_VALUE) MAX_CACHE_MS else ttl,
                nxdomain = false,
            )
        }
    }

    private fun client(tunnel: Boolean): OkHttpClient = timeoutClients.getOrPut(tunnel) {
        OkHttpClient.Builder()
            .dns(BOOTSTRAP_DNS)
            .proxy(java.net.Proxy.NO_PROXY)
            .apply { if (tunnel) socketFactory(DohSocketFactory()) }
            .connectTimeout(PER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(PER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(PER_PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(2, 1, TimeUnit.MINUTES))
            .build()
    }

    /**
     * Резолвер для самих DoH-серверов: имя провайдера → его фиксированный IP.
     * Системный DNS здесь не участвует, поэтому подмена не влияет на DoH.
     */
    private val BOOTSTRAP_DNS = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val provider = PROVIDERS.firstOrNull { it.host == hostname }
                ?: throw UnknownHostException("DoH: неизвестный провайдер $hostname")
            return listOf(requireNotNull(numericAddress(provider.ip)) { "плохой IP провайдера" })
        }
    }

    // ---------------------------------------------------------------- адреса

    /** Разбор литерального IPv4/IPv6 без обращения к резолверу. */
    fun numericAddress(text: String?): InetAddress? {
        val value = text?.trim()?.trim('[', ']') ?: return null
        if (value.isEmpty()) return null
        if (value.contains(':')) {
            return runCatching { InetAddress.getByName(value) }
                .getOrNull()
                ?.takeIf { it is Inet6Address }
        }
        val parts = value.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
            val number = part.toIntOrNull() ?: return null
            if (number !in 0..255) return null
            bytes[index] = number.toByte()
        }
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    /** Адреса-заглушки: подмена провайдера или «чёрная дыра». */
    fun isBogus(address: InetAddress): Boolean {
        val bytes = address.address
        if (address is Inet4Address) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            val c = bytes[2].toInt() and 0xFF
            if (a == 0) return true // 0.0.0.0/8
            if (a == 198 && b == 51 && c == 100) return true // 198.51.100.0/24 (TEST-NET-2)
            if (a == 127) return true // loopback
            if (a == 169 && b == 254) return true // link-local
            if (a == 255 && b == 255 && c == 255) return true // broadcast
            return false
        }
        // IPv6: ::, ::1, link-local, уникальные локальные, документация.
        if (bytes.all { it == 0.toByte() }) return true
        if (bytes.dropLast(1).all { it == 0.toByte() } && bytes.last() == 1.toByte()) return true
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        if (first == 0xFE && (second and 0xC0) == 0x80) return true // fe80::/10
        if ((first and 0xFE) == 0xFC) return true // fc00::/7
        if (first == 0x20 && second == 0x01 && (bytes[2].toInt() and 0xFF) == 0x0D &&
            (bytes[3].toInt() and 0xFF) == 0xB8
        ) {
            return true // 2001:db8::/32
        }
        return false
    }

    private fun negative() = Entry(emptyList(), "", 0, now() + NEGATIVE_CACHE_MS, "нет ответа")

    private fun now() = System.currentTimeMillis()

    private fun describe(t: Throwable?): String = when (t) {
        null -> "нет ответа"
        is java.net.SocketTimeoutException -> "таймаут"
        is UnknownHostException -> "DNS провайдера"
        is IOException -> t.message?.takeIf { it.isNotBlank() } ?: "сеть"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }
}

/**
 * OkHttp-резолвер: все имена идут через [Doh]. Системный DNS не используется —
 * если DoH недоступен, лучше честная ошибка, чем подменённый адрес.
 */
object DohDns : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        // Локальные и служебные имена в DoH не имеют смысла.
        if (isLocal(hostname) || Doh.numericAddress(hostname) != null) {
            return Dns.SYSTEM.lookup(hostname)
        }
        val lookup = Doh.resolve(hostname)
        if (lookup.addresses.isNotEmpty()) return lookup.addresses
        throw UnknownHostException(
            "$hostname: DoH не отвечает (${lookup.error ?: "нет адресов"})",
        )
    }

    private fun isLocal(host: String): Boolean =
        host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || !host.contains('.')
}
