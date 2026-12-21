package ru.ytunblock.app.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.net.AppHttp
import ru.ytunblock.app.net.CookiesCheck
import ru.ytunblock.app.net.Doh
import ru.ytunblock.app.net.InnerTubeClient
import ru.ytunblock.app.net.YouTubeParser
import ru.ytunblock.app.player.PlaybackService
import ru.ytunblock.app.util.VpnProxy
import ru.ytunblock.app.vpn.Strategies
import ru.ytunblock.app.vpn.VpnState
import java.io.File
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Статус одного пункта проверки. */
enum class CheckStatus { PENDING, RUNNING, OK, ERROR, SKIP }

/** Один пункт экрана «Проверка». */
data class DiagnosticCheck(
    val id: String,
    val title: String,
    val status: CheckStatus = CheckStatus.PENDING,
    val detail: String = "",
    val durationMs: Long = 0,
)

/** Состояние экрана «Проверка»: живёт в процессе, переживает уход с экрана. */
data class DiagnosticsState(
    val checks: List<DiagnosticCheck> = emptyList(),
    val running: Boolean = false,
    val finished: Boolean = false,
    val report: String = "",
    val savedPath: String? = null,
    val finishedAt: Long = 0,
) {
    val okCount: Int get() = checks.count { it.status == CheckStatus.OK }
    val errorCount: Int get() = checks.count { it.status == CheckStatus.ERROR }
    val skipCount: Int get() = checks.count { it.status == CheckStatus.SKIP }
}

/**
 * Последовательная диагностика: сеть → обход → YouTube напрямую → YouTube через
 * обход → InnerTube → резолв потока → cookies → фон. Каждый шаг не бросает
 * исключения наружу, поэтому отчёт всегда доходит до конца, даже если сеть
 * заблокирована.
 *
 * Отчёт пишется в files/diagnostics.txt и дублируется в logcat (тег Diagnostics)
 * без cookies — только имена и факт их наличия.
 */
class DiagnosticsController(private val app: YtApp) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ytdlpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _state = MutableStateFlow(DiagnosticsState(checks = definitions().map { it.toCheck() }))
    val state: StateFlow<DiagnosticsState> = _state.asStateFlow()

    fun start() {
        if (job?.isActive == true) return
        val initial = definitions()
        _state.value = DiagnosticsState(
            checks = initial.map { it.toCheck() },
            running = true,
            finished = false,
            report = "",
            savedPath = null,
        )
        job = scope.launch {
            initial.forEachIndexed { index, definition ->
                update(index) { it.copy(status = CheckStatus.RUNNING) }
                val startedAt = System.nanoTime()
                val outcome = runCatching { definition.run(app) }
                    .getOrElse {
                        Outcome(
                            CheckStatus.ERROR,
                            "исключение: ${it.message ?: it.javaClass.simpleName}",
                        )
                    }
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                update(index) {
                    it.copy(status = outcome.status, detail = outcome.detail, durationMs = elapsed)
                }
            }
            val checks = _state.value.checks
            val report = buildReport(app, checks)
            val saved = runCatching {
                File(app.filesDir, REPORT_FILE).apply { writeText(report, Charsets.UTF_8) }
                    .absolutePath
            }.getOrNull()
            Log.i(TAG, "отчёт диагностики: $saved")
            report.lines().forEach { line -> Log.i(TAG, line) }
            _state.value = _state.value.copy(
                running = false,
                finished = true,
                report = report,
                savedPath = saved,
                finishedAt = System.currentTimeMillis(),
            )
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = _state.value.copy(running = false, finished = true)
    }

    private fun update(index: Int, block: (DiagnosticCheck) -> DiagnosticCheck) {
        val current = _state.value
        val checks = current.checks.toMutableList()
        val item = checks.getOrNull(index) ?: return
        checks[index] = block(item)
        _state.value = current.copy(checks = checks)
    }

    // ------------------------------------------------------------- проверки

    private data class Outcome(val status: CheckStatus, val detail: String)

    private class Definition(
        val id: String,
        val title: String,
        val run: suspend (YtApp) -> Outcome,
    ) {
        fun toCheck() = DiagnosticCheck(id = id, title = title)
    }

    private fun definitions(): List<Definition> = listOf(
        Definition("network", "Сеть") { checkNetwork() },
        Definition("doh", "DoH") { checkDoh() },
        Definition("dns_hijack", "DNS перехвачен") { checkDnsHijack() },
        Definition("bypass", "Обход") { checkBypass(it) },
        Definition("youtube_direct", "YouTube напрямую") { checkYouTubeDirect() },
        Definition("youtube_proxy", "YouTube через обход") { checkYouTubeProxy() },
        Definition("innertube", "InnerTube") { checkInnerTube() },
        Definition("stream", "Резолв потока") { checkStream(it) },
        Definition("cookies", "Cookies") { checkCookies(it) },
        Definition("background", "Фон и плеер") { checkBackground(it) },
    )

    /** 1. Системный DNS для www.youtube.com и TCP-коннект на 443. */
    private suspend fun checkNetwork(): Outcome = withContext(Dispatchers.IO) {
        val dnsStarted = System.nanoTime()
        val lookup = runCatching { InetAddress.getAllByName(HOST) }
        val dnsMs = msSince(dnsStarted)

        val addresses = lookup.getOrNull()?.toList().orEmpty()
        if (addresses.isEmpty()) {
            return@withContext Outcome(
                CheckStatus.ERROR,
                "DNS: ${describe(lookup.exceptionOrNull())} · $dnsMs мс",
            )
        }
        val ordered = addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        val tcpStarted = System.nanoTime()
        var connected: InetAddress? = null
        var lastError: Throwable? = null
        for (address in ordered) {
            val attempt = runCatching {
                Socket().use { it.connect(InetSocketAddress(address, 443), 4_000) }
            }
            if (attempt.isSuccess) {
                connected = address
                break
            }
            lastError = attempt.exceptionOrNull()
        }
        val tcpMs = msSince(tcpStarted)

        val dnsText = "DNS: ${ordered.first().hostAddress} · $dnsMs мс"
        val hijackNote = if (ordered.any(Doh::isBogus)) " · адрес подменён" else ""
        if (connected == null) {
            return@withContext Outcome(
                CheckStatus.ERROR,
                "$dnsText$hijackNote · TCP 443: ${describe(lastError)} · $tcpMs мс",
            )
        }
        Outcome(
            CheckStatus.OK,
            "$dnsText$hijackNote · TCP 443: OK · $tcpMs мс · адресов: ${addresses.size}",
        )
    }

    /** 2. DoH: провайдер и время ответа для www.youtube.com. */
    private suspend fun checkDoh(): Outcome = withContext(Dispatchers.IO) {
        // Свежий запрос, чтобы в отчёте было реальное время провайдера, а не кэш.
        val lookup = Doh.resolve(HOST, fresh = true)
        if (!lookup.ok) {
            Outcome(
                CheckStatus.ERROR,
                "провайдеры не ответили · ${lookup.error ?: "нет адресов"} · ${lookup.elapsedMs} мс",
            )
        } else {
            Outcome(
                CheckStatus.OK,
                "провайдер: ${lookup.provider} · ${lookup.elapsedMs} мс" +
                    (if (lookup.cached) " · кэш" else "") +
                    " · ${lookup.addressText()}",
            )
        }
    }

    /** 3. DNS перехвачен: сравнение системного резолва и DoH. */
    private suspend fun checkDnsHijack(): Outcome = withContext(Dispatchers.IO) {
        val status = Doh.probe(HOST)
        val system = status.systemAddress.ifBlank { "нет ответа" }
        when (status.intercepted) {
            null -> Outcome(
                CheckStatus.ERROR,
                "не определено · DoH недоступен · система: $system",
            )

            true -> Outcome(
                CheckStatus.OK,
                "да · система: $system · DoH: ${status.dohAddress} · " +
                    "приложение идёт через DoH, системный DNS не используется",
            )

            false -> Outcome(
                CheckStatus.OK,
                "нет · система: $system · DoH: ${status.dohAddress}",
            )
        }
    }

    /** 2. tun0, живой процесс libciadpi.so и SOCKS5 на 127.0.0.1. */
    private suspend fun checkBypass(app: YtApp): Outcome = withContext(Dispatchers.IO) {
        val running = VpnState.running.value
        val port = VpnState.socksPort.value
        val tun = tunInterface()
        val pid = ciadpiPid(app)
        val socksMs = probeSocks(if (port > 0) port else DEFAULT_SOCKS_PORT)

        val parts = listOf(
            "tun: ${tun ?: "нет"}",
            "ciadpi: ${pid?.let { "pid $it" } ?: "не найден"}",
            if (port > 0) "SOCKS5 127.0.0.1:$port: ${socksMs?.let { "OK · $it мс" } ?: "нет ответа"}"
            else "SOCKS5: порт не открыт",
            "статус: ${if (running) "включён" else "выключен"}",
        )
        val ok = running && tun != null && pid != null && socksMs != null
        Outcome(
            if (ok) CheckStatus.OK else CheckStatus.ERROR,
            parts.joinToString(" · "),
        )
    }

    /** 5. HTTPS GET youtube.com напрямую (без SOCKS-обхода), имена — через DoH. */
    private suspend fun checkYouTubeDirect(): Outcome = withContext(Dispatchers.IO) {
        val result = httpGet(YOUTUBE_URL, direct = true, 4_000, 6_000)
        if (result.code == null) {
            Outcome(
                CheckStatus.ERROR,
                "нет ответа: ${result.error} · ${result.ms} мс" +
                    if (VpnProxy.port() > 0) " · при включённом обходе это нормально" else "",
            )
        } else if (result.code in 200..399) {
            Outcome(CheckStatus.OK, "HTTP ${result.code} · ${result.ms} мс")
        } else {
            Outcome(CheckStatus.ERROR, "HTTP ${result.code} · ${result.ms} мс")
        }
    }

    /**
     * 6. Тот же запрос через обход: имя резолвит DoH, а в SOCKS уходит готовый
     * IP. Раньше здесь был socks5h с именем, и ciadpi резолвил его системным
     * DNS — то есть попадал на подменённый адрес.
     */
    private suspend fun checkYouTubeProxy(): Outcome = withContext(Dispatchers.IO) {
        val port = VpnProxy.port()
        if (port <= 0) {
            return@withContext Outcome(CheckStatus.SKIP, "обход выключен — проверка не нужна")
        }
        val result = httpGet(YOUTUBE_URL, direct = false, 5_000, 8_000)
        if (result.code == null) {
            Outcome(CheckStatus.ERROR, "через 127.0.0.1:$port: ${result.error} · ${result.ms} мс")
        } else if (result.code in 200..399) {
            Outcome(CheckStatus.OK, "через 127.0.0.1:$port: HTTP ${result.code} · ${result.ms} мс · DoH + IP")
        } else {
            Outcome(CheckStatus.ERROR, "через 127.0.0.1:$port: HTTP ${result.code} · ${result.ms} мс")
        }
    }

    /** 5. POST youtubei/v1/browse от WEB-клиента. */
    private suspend fun checkInnerTube(): Outcome = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("context", webContext())
            put("browseId", "FEwhat_to_watch")
        }
        val result = httpPost("$YOUTUBE_URL/youtubei/v1/browse?prettyPrint=false", body.toString())
        if (result.code == null) {
            return@withContext Outcome(CheckStatus.ERROR, "нет ответа: ${result.error} · ${result.ms} мс")
        }
        val hint = if (result.code in 200..299) {
            val parsed = runCatching { JSONObject(result.body) }.getOrNull()
            when {
                parsed == null -> "ответ не JSON"
                parsed.has("contents") -> "есть contents"
                parsed.has("error") ->
                    "ошибка: ${parsed.optJSONObject("error")?.optString("status").orEmpty()}"

                else -> "ответ без контента"
            }
        } else {
            "код ${result.code}"
        }
        Outcome(
            if (result.code in 200..299) CheckStatus.OK else CheckStatus.ERROR,
            "HTTP ${result.code} · ${result.ms} мс · $hint" +
                if (VpnProxy.port() > 0) " · через обход" else " · напрямую",
        )
    }

    /** 6. InnerTube player по всем клиентам потока и резервный yt-dlp -g (30 с). */
    private suspend fun checkStream(app: YtApp): Outcome {
        val lines = mutableListOf<String>()
        var direct = 0
        for (client in InnerTubeClient.STREAM_CLIENTS) {
            val started = System.nanoTime()
            val result = runCatching {
                app.client.player(TEST_VIDEO_ID, client, timeoutMs = STREAM_CHECK_TIMEOUT_MS)
            }
            val elapsed = msSince(started)
            val response = result.getOrNull()
            if (response == null) {
                lines += "${client.label}: нет ответа — " +
                    "${result.exceptionOrNull()?.message ?: "неизвестно"} · $elapsed мс"
                continue
            }
            val info = YouTubeParser.parsePlayer(response.json)
            if (info.urlFormats > 0) direct++
            lines += "${client.label}: HTTP ${response.httpCode} · " +
                "status=${info.playabilityStatus ?: "-"} · " +
                "adaptive=${info.adaptiveFormats} · formats=${info.progressiveFormats} · " +
                "url=${info.urlFormats} · cipher=${info.cipherFormats} · $elapsed мс" +
                (response.error?.let { " · ошибка: $it" } ?: "")
        }
        // yt-dlp запускаем в любом случае: видно, работает ли резерв и сколько ждать.
        lines += runYtdlp(app, TEST_VIDEO_ID).text
        return Outcome(if (direct > 0) CheckStatus.OK else CheckStatus.ERROR, lines.joinToString("\n"))
    }

    /** 7. Cookies: наличие, SID/SAPISID, тестовый авторизованный запрос. */
    private suspend fun checkCookies(app: YtApp): Outcome = withContext(Dispatchers.IO) {
        val raw = app.settings.settings.value.cookiesRaw
        if (!Cookies.isPresent(raw)) {
            return@withContext Outcome(
                CheckStatus.SKIP,
                "cookies не заданы — запросы идут как гость",
            )
        }
        val header = Cookies.toHeader(raw).orEmpty()
        val names = header.split(';')
            .mapNotNull { chunk ->
                val name = chunk.substringBefore('=', "").trim()
                name.takeIf { it.isNotEmpty() }
            }
            .toSet()
        val keys = listOf("SID", "HSID", "SSID", "SAPISID", "__Secure-3PAPISID")
            .filter { names.contains(it) }
        val pairs = header.split(';').count { it.contains('=') }
        val hasSid = names.contains("SID")
        val hasSapisid = names.contains("SAPISID") || names.contains("__Secure-3PAPISID")

        val apiError = runCatching { app.client.browse("FEwhat_to_watch") }
            .exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
        val result = CookiesCheck.run(raw, apiError)

        val stateText = when (result.loggedIn) {
            true -> "LOGGED_IN: true"
            false -> "LOGGED_IN: false"
            null -> "LOGGED_IN: не определён"
        }
        val detail = buildString {
            append("заданы · пар: $pairs")
            append(" · SID: ${if (hasSid) "есть" else "нет"}")
            append(" · SAPISID: ${if (hasSapisid) "есть" else "нет"}")
            if (keys.isNotEmpty()) append(" · ключи: ${keys.joinToString()}")
            append('\n')
            append("$stateText · ${result.message}")
            result.detail?.let { append(" · $it") }
        }
        val ok = result.ok == true && hasSid && hasSapisid
        Outcome(if (ok) CheckStatus.OK else CheckStatus.ERROR, detail)
    }

    /** 8. MediaSession и сервис фонового плеера. */
    private suspend fun checkBackground(app: YtApp): Outcome = withContext(Dispatchers.IO) {
        val controller = app.playback.connected.value
        val now = app.playback.now.value
        val service = playbackServiceRunning(app)
        val parts = mutableListOf<String>()
        parts += "сервис: ${if (service) "запущен" else "не запущен"}"
        parts += "MediaSession: ${if (controller != null) "подключена" else "нет"}"
        parts += "сейчас: ${now?.title?.take(60) ?: "ничего не играет"}"
        val ok = service && controller != null
        Outcome(if (ok) CheckStatus.OK else CheckStatus.ERROR, parts.joinToString(" · "))
    }

    // --------------------------------------------------------------- yt-dlp

    private suspend fun runYtdlp(app: YtApp, videoId: String): YtdlpOutcome {
        val version = runCatching { YoutubeDL.getInstance().version(app) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: app.state.engine.value.ytdlpVersion
            ?: "неизвестна"
        if (!app.state.engine.value.ready) {
            return YtdlpOutcome("yt-dlp: движок не готов — ${app.state.engine.value.error ?: "запускается"}")
        }

        val cookies = runCatching {
            Cookies.writeNetscapeFile(app, app.settings.settings.value.cookiesRaw)
        }.getOrNull()
        val request = YoutubeDLRequest("https://www.youtube.com/watch?v=$videoId").apply {
            addOption("-g")
            addOption("-f", "bv*[height<=720][vcodec^=avc1]+ba[acodec^=mp4a]/bv*[height<=720]+ba/b[height<=720]")
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--no-check-certificates")
            addOption("--socket-timeout", "10")
            addOption("--retries", "1")
            cookies?.let { addOption("--cookies", it.absolutePath) }
            VpnProxy.ytdlpProxy()?.let { addOption("--proxy", it) }
        }
        val processId = "diag-${UUID.randomUUID()}"
        val started = System.nanoTime()
        val result = runCatching {
            val running = ytdlpScope.async {
                YoutubeDL.getInstance().execute(request, processId) { _, _, _ -> }
            }
            val response = withTimeoutOrNull(YTDLP_TIMEOUT_MS) { running.await() }
            if (response == null) {
                runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                running.cancel()
                null
            } else {
                response
            }
        }
        val elapsed = msSince(started)

        val response = result.getOrNull()
        if (result.isFailure) {
            return YtdlpOutcome("yt-dlp $version: ${describe(result.exceptionOrNull())} · $elapsed мс")
        }
        if (response == null) {
            return YtdlpOutcome("yt-dlp $version: не уложился в ${YTDLP_TIMEOUT_MS / 1000} с")
        }
        if (response.exitCode != 0) {
            return YtdlpOutcome(
                "yt-dlp $version: код ${response.exitCode} · ${tail(response.err)} · $elapsed мс",
            )
        }
        val urls = response.out.lineSequence()
            .map { it.trim() }
            .count { it.startsWith("http", ignoreCase = true) }
        val pythonMs = app.state.engine.value.pythonStartMs
        val processMs = response.elapsedTime.coerceAtLeast(0)
        val extractMs = if (pythonMs > 0 && processMs > pythonMs) processMs - pythonMs else 0
        return YtdlpOutcome(
            "yt-dlp $version: -g OK · ссылок: $urls · python-старт $pythonMs мс · " +
                "извлечение $extractMs мс · процесс $processMs мс · всего $elapsed мс",
        )
    }

    private data class YtdlpOutcome(val text: String)

    // ----------------------------------------------------------- сеть/сокеты

    private class HttpResult(
        val code: Int?,
        val error: String?,
        val ms: Long,
        val body: String = "",
    )

    private fun httpGet(
        url: String,
        direct: Boolean,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpResult {
        val started = System.nanoTime()
        return try {
            val base = if (direct) AppHttp.direct() else AppHttp.client
            val client = base.newBuilder()
                .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout(
                    (connectTimeoutMs + readTimeoutMs).toLong(),
                    TimeUnit.MILLISECONDS,
                )
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", InnerTubeClient.USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                HttpResult(response.code, null, msSince(started))
            }
        } catch (t: Throwable) {
            HttpResult(null, describe(t), msSince(started))
        }
    }

    private fun httpPost(url: String, payload: String): HttpResult {
        val started = System.nanoTime()
        return try {
            val request = Request.Builder()
                .url(url)
                .post(payload.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
                .header("X-YouTube-Client-Name", "1")
                .header("X-YouTube-Client-Version", InnerTubeClient.CLIENT_VERSION)
                .header("Accept", "application/json")
                .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
                .header("User-Agent", InnerTubeClient.USER_AGENT)
                .build()
            AppHttp.withTimeout(10_000).newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                HttpResult(response.code, null, msSince(started), text)
            }
        } catch (t: Throwable) {
            HttpResult(null, describe(t), msSince(started))
        }
    }

    private fun webContext(): JSONObject = JSONObject().apply {
        put(
            "client",
            JSONObject().apply {
                put("clientName", "WEB")
                put("clientVersion", InnerTubeClient.CLIENT_VERSION)
                put("userAgent", InnerTubeClient.USER_AGENT)
                put("platform", "DESKTOP")
                put("hl", "ru")
                put("gl", "RU")
                put("originalUrl", "https://www.youtube.com/")
            },
        )
    }

    /** Имя tun-интерфейса, если он есть: /sys/class/net и NetworkInterface. */
    private fun tunInterface(): String? {
        val names = runCatching {
            NetworkInterface.getNetworkInterfaces()
                ?.toList()
                ?.map { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())
        return names.firstOrNull { it == "tun0" }
            ?: names.firstOrNull { it.startsWith("tun") }
            ?: listOf("tun0", "tun1").firstOrNull { File("/sys/class/net/$it").exists() }
    }

    /** PID процесса ciadpi: по pid-файлу, затем обходом /proc своего uid. */
    private fun ciadpiPid(app: YtApp): Int? {
        val fromFile = runCatching {
            File(app.filesDir, "ciadpi.pid").readText().trim().toIntOrNull()
        }.getOrNull()
        if (fromFile != null && File("/proc/$fromFile").exists()) return fromFile

        val dirs = runCatching { File("/proc").listFiles() }.getOrNull().orEmpty()
        for (dir in dirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            val cmdline = runCatching { File(dir, "cmdline").readText() }.getOrNull() ?: continue
            if (cmdline.contains("libciadpi")) return pid
        }
        return null
    }

    /** SOCKS5 greeting: 05 01 00 → 05 00. Возвращает время ответа в мс. */
    private fun probeSocks(port: Int): Long? {
        val started = System.nanoTime()
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 1_500)
                socket.soTimeout = 1_500
                socket.getOutputStream().apply {
                    write(byteArrayOf(0x05, 0x01, 0x00))
                    flush()
                }
                val reply = ByteArray(2)
                var read = 0
                while (read < 2) {
                    val n = socket.getInputStream().read(reply, read, 2 - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == 2 && reply[0] == 0x05.toByte() && reply[1] == 0x00.toByte()) {
                    msSince(started)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun playbackServiceRunning(app: YtApp): Boolean {
        val manager = app.getSystemService(ActivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return manager.getRunningServices(200)
            .any { it.service.className == PlaybackService::class.java.name }
    }

    private fun describe(t: Throwable?): String = when (t) {
        null -> "нет данных"
        is UnknownHostException -> "DNS не отвечает"
        is SocketTimeoutException -> "таймаут"
        is InterruptedIOException -> "таймаут"
        is SSLException -> "TLS: ${t.javaClass.simpleName}"
        is ConnectException -> "соединение отклонено"
        is SocketException -> "соединение разорвано (${t.message ?: t.javaClass.simpleName})"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    private fun tail(text: String?): String {
        if (text.isNullOrBlank()) return "без подробностей"
        val trimmed = text.trim()
        return if (trimmed.length <= 200) trimmed else "…" + trimmed.takeLast(200)
    }

    private fun msSince(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000

    companion object {
        private const val TAG = "Diagnostics"
        private const val REPORT_FILE = "diagnostics.txt"
        private const val HOST = "www.youtube.com"
        private const val YOUTUBE_URL = "https://www.youtube.com/"
        private const val TEST_VIDEO_ID = "aqz-KE-bpKQ"
        private const val DEFAULT_SOCKS_PORT = 1080
        private const val YTDLP_TIMEOUT_MS = 30_000L

        /** Один клиент InnerTube: тот же лимит, что и в резолвере плеера. */
        private const val STREAM_CHECK_TIMEOUT_MS = 4_000

        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()

        // ------------------------------------------------------------- отчёт

        /**
         * Текст отчёта. Cookies попадают только как факт наличия и имена
         * ключей — значения не выводятся ни в файл, ни в буфер обмена, ни в logcat.
         */
        fun buildReport(app: YtApp, checks: List<DiagnosticCheck>): String {
            val settings = app.settings.settings.value
            val engine = app.state.engine.value
            val os = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
            val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            val vpn = if (VpnState.running.value) {
                "включён · ${Strategies.byId(VpnState.strategy.value).title} · порт ${VpnState.socksPort.value}"
            } else {
                "выключен"
            }
            val cookies = when {
                !Cookies.isPresent(settings.cookiesRaw) -> "не заданы (гость)"
                Cookies.isSignedIn(settings.cookiesRaw) -> "заданы, вход выглядит активным"
                else -> "заданы, данных входа не видно"
            }
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

            val header = buildString {
                appendLine("YtUnblock — отчёт проверки")
                appendLine("Дата: $time")
                appendLine(
                    "Приложение: ${BuildConfig.VERSION_NAME} (код ${BuildConfig.VERSION_CODE}), " +
                        "вариант ${BuildConfig.FLAVOR.ifBlank { "—" }}, ${BuildConfig.BUILD_TYPE}",
                )
                appendLine("ОС: $os · устройство: $device")
                appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine(
                    "Движок: yt-dlp ${engine.ytdlpVersion ?: "—"} · " +
                        if (engine.ready) "готов" else "ошибка: ${engine.error ?: "запускается"}",
                )
                appendLine("Обход: $vpn")
                appendLine("DoH: ${dohSummary()}")
                appendLine("Cookies: $cookies (значения не включаются)")
                appendLine(
                    "Итог: ${checks.count { it.status == CheckStatus.OK }} OK · " +
                        "${checks.count { it.status == CheckStatus.ERROR }} " +
                        plural(checks.count { it.status == CheckStatus.ERROR }, "ошибка", "ошибки", "ошибок") +
                        " · ${checks.count { it.status == CheckStatus.SKIP }} " +
                        plural(checks.count { it.status == CheckStatus.SKIP }, "пропущено", "пропущено", "пропущено"),
                )
                appendLine()
            }

            val body = checks.joinToString("\n\n") { check ->
                buildString {
                    append("[${statusLabel(check.status)}] ${check.title}")
                    if (check.durationMs > 0) append(" · ${check.durationMs} мс")
                    val detail = check.detail.ifBlank { "—" }
                    detail.lines().forEach { line -> append("\n    $line") }
                }
            }
            return header + body + "\n"
        }

        private fun statusLabel(status: CheckStatus): String = when (status) {
            CheckStatus.OK -> "OK"
            CheckStatus.ERROR -> "ОШИБКА"
            CheckStatus.SKIP -> "ПРОПУЩЕНО"
            CheckStatus.RUNNING -> "ВЫПОЛНЯЕТСЯ"
            CheckStatus.PENDING -> "ОЖИДАНИЕ"
        }

        /** Строка DoH для шапки отчёта: провайдер, время, адрес и факт подмены. */
        private fun dohSummary(): String {
            val status = Doh.status.value ?: return "не проверялся"
            if (!status.ok) return "недоступен (${status.error ?: "нет ответа"})"
            val hijack = when (status.intercepted) {
                true -> "DNS перехвачен: да · система ${status.systemAddress}"
                false -> "DNS перехвачен: нет"
                null -> "DNS перехвачен: не определено"
            }
            return "${status.provider} · ${status.elapsedMs} мс · ${status.dohAddress} · $hijack"
        }

        /** Русская форма множественного числа: 1 ошибка, 2 ошибки, 5 ошибок. */
        private fun plural(count: Int, one: String, few: String, many: String): String {
            val mod100 = count % 100
            val mod10 = count % 10
            return when {
                mod100 in 11..14 -> many
                mod10 == 1 -> one
                mod10 in 2..4 -> few
                else -> many
            }
        }
    }
}
