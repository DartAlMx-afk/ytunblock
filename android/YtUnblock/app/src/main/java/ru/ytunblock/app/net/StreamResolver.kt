package ru.ytunblock.app.net

import android.net.Uri
import android.util.Log
import android.util.LruCache
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.util.VpnProxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Готовая ссылка на поток: одна (прогрессивная) или видео + звук отдельно. */
data class ResolvedStream(
    val videoUrl: String,
    val audioUrl: String? = null,
    val videoMime: String? = null,
    val audioMime: String? = null,
    val quality: Int = 0,
    val source: String,
    val title: String? = null,
    val author: String? = null,
    /** User-Agent InnerTube-клиента, подписавшего ссылку; null — дефолтный. */
    val userAgent: String? = null,
)

/** Что показать на экране загрузки: строка состояния и честная подсказка. */
data class ResolveStage(
    val text: String,
    val hint: String? = null,
)

class StreamResolveException(message: String) : Exception(message)

/**
 * Получение прямой ссылки на поток YouTube.
 *
 * Основной путь — InnerTube `player`: без Python, обычно 300–900 мс. YouTube
 * всё чаще отдаёт `signatureCipher` (ссылку надо расшифровать JS-кодом),
 * поэтому клиенты перебираются по очереди — сначала TVHTML5, VISIONOS и
 * IOS_PRODUCER (им googlevideo не требует PO-токен), затем IOS и ANDROID_VR:
 * они обычно возвращают готовый `url`. Если ни один не дал ссылку за
 * [INNERTUBE_TIMEOUT_MS], включается yt-dlp (`-g`): он запускает Python и
 * разбирает страницу, поэтому это 10–25 секунд, и первым его звать нельзя.
 *
 * Результат кэшируется на 30 минут: ссылки googlevideo живут дольше,
 * а повторный резолв того же видео при переключении качества не нужен.
 * Предзагрузка следующего видео и открытие текущего склеиваются в один
 * сетевой вызов, если совпали по времени.
 */
class StreamResolver(
    private val app: YtApp,
    private val client: InnerTubeClient,
) {

    private val cache = LruCache<String, CacheEntry>(MAX_ENTRIES)

    /**
     * Резолв живёт в собственном scope: если пользователь закрыл плеер,
     * уже начатый запрос всё равно доходит до конца и кладёт ссылку в кэш.
     */
    private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** yt-dlp блокируется на нативном процессе — таймаут гасит процесс вручную. */
    private val ytdlpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class CacheEntry(val stream: ResolvedStream, val at: Long)

    /** Один общий резолв: стадии — через StateFlow, результат — через Deferred. */
    private class Flight {
        val stages = MutableStateFlow<ResolveStage?>(null)
        val result = CompletableDeferred<ResolvedStream>()
    }

    private val flights = ConcurrentHashMap<String, Flight>()

    suspend fun resolve(
        videoId: String,
        quality: Int,
        onStage: (ResolveStage) -> Unit = {},
    ): ResolvedStream {
        if (videoId.isBlank()) throw StreamResolveException("Не указан идентификатор видео")
        val startedAt = System.currentTimeMillis()
        val key = cacheKey(videoId, quality)
        cached(key)?.let { entry ->
            Log.i(
                TAG,
                "resolve $videoId ${quality}p: кэш (${ageSeconds(key) ?: 0} с), " +
                    "${System.currentTimeMillis() - startedAt} мс",
            )
            return entry
        }

        // Уже идёт резолв этого видео (предзагрузка с карточки) — ждём его.
        flights[key]?.let {
            Log.i(TAG, "resolve $videoId ${quality}p: присоединяемся к начатому резолву")
            return join(it, onStage)
        }

        val flight = Flight()
        val existing = flights.putIfAbsent(key, flight)
        if (existing != null) return join(existing, onStage)

        workScope.launch {
            try {
                val stream = resolveUncached(videoId, quality) { flight.stages.value = it }
                cache.put(key, CacheEntry(stream, System.currentTimeMillis()))
                Log.i(
                    TAG,
                    "resolve $videoId ${quality}p: ${stream.source}, " +
                        "${System.currentTimeMillis() - startedAt} мс",
                )
                flight.result.complete(stream)
            } catch (t: Throwable) {
                Log.i(
                    TAG,
                    "resolve $videoId ${quality}p: ошибка за " +
                        "${System.currentTimeMillis() - startedAt} мс — ${t.message}",
                )
                flight.result.completeExceptionally(t)
            } finally {
                flights.remove(key, flight)
            }
        }
        return join(flight, onStage)
    }

    /** Подписывается на стадии общего резолва и ждёт его результат. */
    private suspend fun join(flight: Flight, onStage: (ResolveStage) -> Unit): ResolvedStream =
        coroutineScope {
            val relay = launch(start = CoroutineStart.UNDISPATCHED) {
                flight.stages.filterNotNull().collect { onStage(it) }
            }
            try {
                flight.result.await()
            } finally {
                relay.cancel()
            }
        }

    /**
     * Быстрый путь, затем резерв. Стадии пишутся в общий поток — их видят
     * и плеер, и предзагрузка.
     */
    private suspend fun resolveUncached(
        videoId: String,
        quality: Int,
        onStage: (ResolveStage) -> Unit,
    ): ResolvedStream {
        val errors = mutableListOf<String>()

        // 1. InnerTube: без Python, обычно сотни миллисекунд.
        onStage(
            ResolveStage(
                text = "Подключаем поток ${quality}p · InnerTube",
                hint = "Обычно 1–2 секунды.",
            ),
        )
        val innerStarted = System.currentTimeMillis()
        val viaInnerTube = runCatching {
            withTimeoutOrNull(INNERTUBE_TIMEOUT_MS) {
                resolveWithInnerTube(videoId, quality)
            } ?: throw StreamResolveException(
                "InnerTube не ответил за ${INNERTUBE_TIMEOUT_MS / 1000} с",
            )
        }
        Log.i(
            TAG,
            "InnerTube: всего ${System.currentTimeMillis() - innerStarted} мс, " +
                "ok=${viaInnerTube.isSuccess}",
        )
        viaInnerTube.getOrNull()?.let { return it }
        viaInnerTube.exceptionOrNull()?.let { errors += "InnerTube: ${friendly(it)}" }

        // 2. Резерв: yt-dlp. Честно предупреждаем, что первый раз — долго.
        onStage(
            ResolveStage(
                text = "yt-dlp ищет поток ${quality}p",
                hint = "Первое подключение может занять до 20 секунд, " +
                    "дальше — мгновенно из кэша.",
            ),
        )
        val ytdlpStarted = System.currentTimeMillis()
        val viaYtdlp = runCatching { resolveWithYtdlp(videoId, quality) }
        Log.i(
            TAG,
            "yt-dlp: ${System.currentTimeMillis() - ytdlpStarted} мс, " +
                "ok=${viaYtdlp.isSuccess}",
        )
        viaYtdlp.getOrNull()?.let { return it }
        viaYtdlp.exceptionOrNull()?.let { errors += "yt-dlp: ${friendly(it)}" }

        throw StreamResolveException(
            errors.joinToString("\n").ifBlank { "Не удалось получить ссылку на поток" },
        )
    }

    /**
     * Тихо резолвит ссылку, чтобы видео стартовало мгновенно. Ошибки не
     * пробрасываются: предзагрузка не должна мешать текущему воспроизведению.
     *
     * [allowFallback] = false — только быстрый путь InnerTube. Так делает
     * нажатие на карточку: запускать 20-секундный yt-dlp из-за простого
     * просмотра описания нельзя.
     */
    suspend fun prefetch(videoId: String, quality: Int, allowFallback: Boolean = true) {
        if (videoId.isBlank()) return
        val key = cacheKey(videoId, quality)
        if (cached(key) != null) {
            Log.i(TAG, "prefetch $videoId ${quality}p: уже в кэше")
            return
        }
        val startedAt = System.currentTimeMillis()
        val path = if (allowFallback) "InnerTube→yt-dlp" else "InnerTube"
        runCatching {
            if (allowFallback) resolve(videoId, quality) else resolveFast(videoId, quality)
        }.onSuccess { stream ->
            Log.i(
                TAG,
                "prefetch $videoId ${quality}p: готово за " +
                    "${System.currentTimeMillis() - startedAt} мс ($path, ${stream.quality}p)",
            )
        }.onFailure { t ->
            Log.i(
                TAG,
                "prefetch $videoId ${quality}p: не вышло за " +
                    "${System.currentTimeMillis() - startedAt} мс ($path) — ${t.message}",
            )
        }
    }

    /** Только InnerTube: предзагрузка не имеет права запускать Python. */
    private suspend fun resolveFast(videoId: String, quality: Int): ResolvedStream {
        val key = cacheKey(videoId, quality)
        cached(key)?.let { return it }
        val stream = withTimeoutOrNull(INNERTUBE_TIMEOUT_MS) {
            resolveWithInnerTube(videoId, quality)
        } ?: throw StreamResolveException("InnerTube не ответил за ${INNERTUBE_TIMEOUT_MS / 1000} с")
        cache.put(key, CacheEntry(stream, System.currentTimeMillis()))
        return stream
    }

    /**
     * Принудительный резерв: yt-dlp, минуя кэш. Нужен, когда InnerTube отдал
     * ссылку, но googlevideo её не принял (например, 403 из-за проверки
     * клиента): тогда единственный способ — перейти на yt-dlp.
     */
    suspend fun resolveViaYtdlp(videoId: String, quality: Int): ResolvedStream {
        val key = cacheKey(videoId, quality)
        cache.remove(key)
        val startedAt = System.currentTimeMillis()
        val stream = resolveWithYtdlp(videoId, quality)
        cache.put(key, CacheEntry(stream, System.currentTimeMillis()))
        Log.i(
            TAG,
            "resolve $videoId ${quality}p: yt-dlp по запросу плеера, " +
                "${System.currentTimeMillis() - startedAt} мс",
        )
        return stream
    }

    /**
     * Поток для скачивания: максимальное качество не выше [quality].
     *
     * Отличается от [resolve] тем, что прогрессивный поток берётся только если
     * он уже достигает запрошенного качества. Иначе качаем видео и звук
     * раздельно и склеиваем: для 1080p прогрессивных потоков у YouTube нет.
     * Среди одинаковых по высоте форматов предпочитаем mp4/avc1 и m4a — их
     * проще и надёжнее склеить.
     */
    suspend fun resolveForDownload(videoId: String, quality: Int): ResolvedStream {
        if (videoId.isBlank()) throw StreamResolveException("Не указан идентификатор видео")
        val key = "dl|" + cacheKey(videoId, quality)
        cached(key)?.let { return it }

        val resolvedPlayer = playerInfoForDownload(videoId)
        val info = resolvedPlayer.info
        val userAgent = InnerTubeClient.userAgentFor(resolvedPlayer.client)
        if (!info.isPlayable) {
            throw StreamResolveException(
                info.playabilityReason ?: "видео недоступно для этого клиента",
            )
        }
        val playable = info.formats.filter { !it.url.isNullOrBlank() }
        if (playable.isEmpty()) throw StreamResolveException("YouTube не отдал ни одного потока")

        val videos = playable.filter { it.mimeType.startsWith("video/") }
        val audios = playable.filter { it.mimeType.startsWith("audio/") }

        val muxed = videos.filter { it.hasAudio && it.height in 1..quality }
            .maxByOrNull { it.height }
        if (muxed != null && muxed.height >= quality) {
            return ResolvedStream(
                videoUrl = muxed.url!!,
                videoMime = muxed.mimeType,
                quality = muxed.height,
                source = "InnerTube",
                title = info.title,
                author = info.author,
                userAgent = userAgent,
            ).also { cache.put(key, CacheEntry(it, System.currentTimeMillis())) }
        }

        val video = videos
            .filter { !it.hasAudio && it.height in 1..quality }
            .sortedWith(
                compareByDescending<PlayerFormat> { it.height }
                    .thenByDescending { it.mimeType.contains("avc1") },
            )
            .firstOrNull()
            ?: muxed
            ?: throw StreamResolveException("нет подходящего видеопотока")

        val audio = audios
            .sortedWith(
                compareByDescending<PlayerFormat> { it.mimeType.contains("mp4a") }
                    .thenByDescending { it.bitrate },
            )
            .firstOrNull()

        return ResolvedStream(
            videoUrl = video.url!!,
            audioUrl = audio?.url,
            videoMime = video.mimeType,
            audioMime = audio?.mimeType,
            quality = video.height,
            source = "InnerTube",
            title = info.title,
            author = info.author,
            userAgent = userAgent,
        ).also { cache.put(key, CacheEntry(it, System.currentTimeMillis())) }
    }

    /** Для скачивания берём первый клиент, который отдал готовые ссылки. */
    private suspend fun playerInfoForDownload(videoId: String): DownloadPlayer {
        var lastError: Throwable? = null
        for (client in InnerTubeClient.STREAM_CLIENTS) {
            val result = runCatching {
                this.client.player(videoId, client, DOWNLOAD_CLIENT_TIMEOUT_MS)
            }
            lastError = result.exceptionOrNull() ?: lastError
            val response = result.getOrNull() ?: continue
            val info = YouTubeParser.parsePlayer(response.json)
            if (info.urlFormats > 0) return DownloadPlayer(info, client)
        }
        throw StreamResolveException(
            lastError?.message ?: "YouTube не отдал ссылки на поток",
        )
    }

    /** Ответ player для скачивания вместе с клиентом, подписавшим ссылки (нужен его UA). */
    private data class DownloadPlayer(val info: PlayerInfo, val client: PlayerClient)

    // ---------------------------------------------------------------- yt-dlp

    private suspend fun resolveWithYtdlp(
        videoId: String,
        quality: Int,
    ): ResolvedStream {
        if (!waitForEngine()) {
            throw StreamResolveException(
                app.state.engine.value.error ?: "движок yt-dlp не готов",
            )
        }

        val cookies = cookiesFile()
        if (cookies != null) Log.i(TAG, "yt-dlp: cookies из ${cookies.absolutePath}")
        val proxy = VpnProxy.ytdlpProxy()
        if (proxy != null) Log.i(TAG, "yt-dlp: через $proxy")

        val request = YoutubeDLRequest("https://www.youtube.com/watch?v=$videoId").apply {
            addOption("-g")
            addOption("-f", formatSelector(quality))
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--no-check-certificates")
            addOption("--socket-timeout", "10")
            addOption("--retries", "1")
            addOption("--no-mtime")
            cookies?.let { addOption("--cookies", it.absolutePath) }
            proxy?.let { addOption("--proxy", it) }
        }

        val processId = "resolve-$videoId-${UUID.randomUUID()}"
        val startedAt = System.currentTimeMillis()
        val running = ytdlpScope.async {
            YoutubeDL.getInstance().execute(request, processId) { _, _, _ -> }
        }
        val response = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { running.await() }
        if (response == null) {
            // Блокирующий вызов не отменяется — останавливаем сам процесс.
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            running.cancel()
            throw StreamResolveException("не уложился в ${RESOLVE_TIMEOUT_MS / 1000} с")
        }
        val wallMs = System.currentTimeMillis() - startedAt
        if (response.exitCode != 0) {
            throw StreamResolveException(
                "код ${response.exitCode}: ${tail(response.err)}",
            )
        }

        val urls = response.out
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("http", ignoreCase = true) }
            .toList()
        val videoUrl = urls.firstOrNull()
            ?: throw StreamResolveException("yt-dlp не вернул ссылку")
        val audioUrl = urls.getOrNull(1)

        // python-старт измеряется при инициализации движка (YtApp.initEngine):
        // это отдельный процесс `python yt-dlp --version`, его время честно
        // показывает накладные расходы на запуск интерпретатора.
        val pythonMs = app.state.engine.value.pythonStartMs
        val processMs = response.elapsedTime.coerceAtLeast(0)
        val extractMs = if (pythonMs > 0 && processMs > pythonMs) processMs - pythonMs else 0
        Log.i(
            TAG,
            "yt-dlp: $videoId ${quality}p → ${urls.size} поток(а), " +
                "python-старт $pythonMs мс, извлечение $extractMs мс, " +
                "процесс $processMs мс, всего $wallMs мс",
        )
        return ResolvedStream(
            videoUrl = videoUrl,
            audioUrl = audioUrl,
            videoMime = mimeFromUrl(videoUrl),
            audioMime = audioUrl?.let(::mimeFromUrl),
            quality = quality,
            source = "yt-dlp",
        )
    }

    /**
     * Конкретный формат без перебора: сначала avc1+m4a (быстрее и совместимее
     * при склейке), затем любые, затем прогрессивный. Последний вариант —
     * только для старых видео, где раздельных потоков нет.
     */
    private fun formatSelector(quality: Int): String =
        "bv*[height<=$quality][vcodec^=avc1]+ba[acodec^=mp4a]/" +
            "bv*[height<=$quality]+ba/b[height<=$quality]"

    private suspend fun waitForEngine(): Boolean {
        if (app.state.engine.value.ready) return true
        val state = withTimeoutOrNull(ENGINE_WAIT_MS) {
            app.state.engine.first { it.ready || it.error != null }
        }
        return state?.ready == true
    }

    private fun cookiesFile() = runCatching {
        Cookies.writeNetscapeFile(app, app.settings.settings.value.cookiesRaw)
    }.getOrNull()

    // --------------------------------------------------------------- InnerTube

    /**
     * Перебирает клиентов по очереди. Первый клиент, который вернул форматы
     * с готовым `url`, побеждает; остальные не опрашиваются. Каждый шаг
     * пишется в лог с HTTP-кодом, статусом и числом форматов — это и есть
     * диагностика «почему не сработал InnerTube».
     */
    private suspend fun resolveWithInnerTube(videoId: String, quality: Int): ResolvedStream {
        val failures = mutableListOf<String>()
        for (client in InnerTubeClient.STREAM_CLIENTS) {
            val started = System.currentTimeMillis()
            val result = runCatching {
                this.client.player(videoId, client, CLIENT_TIMEOUT_MS)
            }
            val elapsed = System.currentTimeMillis() - started
            val response = result.getOrNull()
            if (response == null) {
                val error = result.exceptionOrNull()
                Log.i(
                    TAG,
                    "InnerTube ${client.label}: ошибка за $elapsed мс — " +
                        (error?.message ?: error?.javaClass?.simpleName ?: "нет ответа"),
                )
                failures += "${client.label}: ${friendly(error)}"
                continue
            }

            val info = YouTubeParser.parsePlayer(response.json)
            Log.i(
                TAG,
                "InnerTube ${client.label}: HTTP ${response.httpCode} · " +
                    "status=${info.playabilityStatus ?: "-"} · " +
                    "adaptive=${info.adaptiveFormats} · formats=${info.progressiveFormats} · " +
                    "url=${info.urlFormats} · cipher=${info.cipherFormats} · " +
                    "playable=${info.isPlayable} · $elapsed мс" +
                    (response.error?.let { " · error=$it" } ?: ""),
            )

            if (!info.isPlayable) {
                failures += "${client.label}: " + (
                    info.playabilityReason
                        ?: info.playabilityStatus
                        ?: response.error
                        ?: "недоступно"
                    )
                continue
            }
            if (info.cipherFormats > 0 && info.urlFormats == 0) {
                // Расшифровать подпись без JS мы не можем — пробуем другого клиента.
                failures += "${client.label}: ссылки зашифрованы (signatureCipher)"
                continue
            }
            val stream = streamFrom(info, quality)
            if (stream == null) {
                failures += "${client.label}: нет подходящего видеопотока"
                continue
            }
            // Ссылка подписана под UA этого клиента: ExoPlayer должен качать с ним же.
            return stream.copy(userAgent = InnerTubeClient.userAgentFor(client))
        }
        throw StreamResolveException(
            failures.joinToString("; ").ifBlank { "YouTube не отдал ни одного потока" },
        )
    }

    /**
     * Выбор форматов. До 720p предпочитаем прогрессивный поток — один URL,
     * без склейки, значит быстрее старт. Выше — видео и звук отдельно:
     * прогрессивных 1080p у YouTube нет.
     */
    private fun streamFrom(info: PlayerInfo, quality: Int): ResolvedStream? {
        val playable = info.formats.filter { !it.url.isNullOrBlank() }
        if (playable.isEmpty()) return null

        val videos = playable.filter { it.mimeType.startsWith("video/") }
        val audios = playable.filter { it.mimeType.startsWith("audio/") }

        val muxed = videos.filter { it.hasAudio && it.height in 1..quality }
            .maxByOrNull { it.height }
        if (muxed != null && quality <= 720 && muxed.height >= quality) {
            return ResolvedStream(
                videoUrl = muxed.url!!,
                videoMime = muxed.mimeType,
                quality = muxed.height,
                source = "InnerTube",
                title = info.title,
                author = info.author,
            )
        }

        val video = videos.filter { !it.hasAudio && it.height in 1..quality }
            .maxByOrNull { it.height }
            ?: muxed
            ?: videos.filter { !it.hasAudio }.minByOrNull { it.height }
            ?: return null

        // m4a надёжнее склеивается с avc1 на Android; при равенстве — битрейт.
        val audio = audios.maxByOrNull {
            (if (it.mimeType.contains("mp4a")) SCORE_MP4A else 0L) + it.bitrate
        }
        return ResolvedStream(
            videoUrl = video.url!!,
            audioUrl = audio?.url,
            videoMime = video.mimeType,
            audioMime = audio?.mimeType,
            quality = video.height,
            source = "InnerTube",
            title = info.title,
            author = info.author,
        )
    }

    // ------------------------------------------------------------------ helper

    private fun cached(key: String): ResolvedStream? {
        val entry = cache.get(key) ?: return null
        if (System.currentTimeMillis() - entry.at > CACHE_TTL_MS) {
            cache.remove(key)
            return null
        }
        return entry.stream
    }

    private fun ageSeconds(key: String): Long? {
        val entry = cache.get(key) ?: return null
        return (System.currentTimeMillis() - entry.at) / 1000
    }

    private fun cacheKey(videoId: String, quality: Int) = "$videoId|$quality"

    /** `mime=video%2Fmp4` из ссылки googlevideo помогает ExoPlayer выбрать экстрактор. */
    private fun mimeFromUrl(url: String): String? = runCatching {
        Uri.parse(url).getQueryParameter("mime")
    }.getOrNull()?.takeIf { it.contains('/') }

    private fun friendly(t: Throwable?): String {
        if (t == null) return "нет ответа"
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        val lower = raw.lowercase()
        return when {
            "sign in" in lower || "confirm your age" in lower ->
                "YouTube просит вход в аккаунт. Добавьте cookies в настройках."
            "unable to extract" in lower || "signature" in lower ->
                "встроенный yt-dlp не разобрал страницу видео"
            "403" in lower || "forbidden" in lower -> "YouTube отклонил запрос"
            "не уложился" in lower || "не ответил" in lower -> raw
            else -> tail(raw)
        }
    }

    private fun tail(text: String?): String {
        if (text.isNullOrBlank()) return "без подробностей"
        val trimmed = text.trim()
        return if (trimmed.length <= 300) trimmed else "…" + trimmed.takeLast(300)
    }

    companion object {
        private const val TAG = "StreamResolver"
        private const val CACHE_TTL_MS = 30L * 60 * 1000
        /** Таймаут одного клиента InnerTube: 2 секунды, как в задаче. */
        private const val CLIENT_TIMEOUT_MS = 2_000
        /** Общий предел быстрого пути: три клиента по 2 с плюс запас. */
        private const val INNERTUBE_TIMEOUT_MS = 6_500L
        private const val DOWNLOAD_CLIENT_TIMEOUT_MS = 6_000
        private const val RESOLVE_TIMEOUT_MS = 30_000L
        private const val ENGINE_WAIT_MS = 20_000L
        private const val MAX_ENTRIES = 16
        private const val SCORE_MP4A = 10_000_000L
    }
}
