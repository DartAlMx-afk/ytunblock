package ru.ytunblock.app.player

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.net.ResolvedStream
import ru.ytunblock.app.net.StreamResolver
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.util.YouTubeMeta

/** Что сейчас играет — из ленты, поиска, канала или локальный файл. */
data class NowPlaying(
    val videoId: String,
    val title: String,
    val channel: String = "",
    val thumbnailUrl: String? = null,
    val quality: Int = 0,
    val isLocal: Boolean = false,
    val filePath: String? = null,
    val downloadId: String? = null,
    val queue: List<YtVideo> = emptyList(),
    val index: Int = -1,
    val source: String? = null,
) {
    val hasNext: Boolean get() = index >= 0 && index + 1 < queue.size
    val hasPrevious: Boolean get() = index > 0
}

sealed interface PlayState {
    data object Idle : PlayState
    data class Resolving(val stage: String, val hint: String? = null) : PlayState
    data object Ready : PlayState
    data class Error(val message: String) : PlayState
}

/**
 * Единая точка управления плеером: разрешение потока, очередь, сохранение
 * позиции и команды MediaController.
 *
 * Сам ExoPlayer живёт в [PlaybackService], поэтому экран можно закрыть —
 * звук и видео продолжатся, а вернуться можно через уведомление или
 * мини-плеер.
 */
class PlaybackController(
    private val app: YtApp,
    private val resolver: StreamResolver,
) {

    val now = MutableStateFlow<NowPlaying?>(null)
    val state = MutableStateFlow<PlayState>(PlayState.Idle)
    val connected = MutableStateFlow<MediaController?>(null)
    val speed = MutableStateFlow(1f)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val positions = PlaybackPositions(app)

    private var resolveJob: Job? = null
    private var prefetchJob: Job? = null
    /** Прогрев по нажатию на карточку: живёт отдельно, чтобы старт плеера его не гасил. */
    private var warmJob: Job? = null
    private var playStartedAt = 0L
    private var lastRequest: Request? = null
    private var pendingOpen: Request? = null
    private var pendingSeek: Long? = null
    private var pendingSpeed: Float? = null
    private var autoAdvanceGuard = false
    /** Один повтор через yt-dlp, если InnerTube-поток не открылся. */
    private var ytdlpRetryDone = false
    private var connecting = false

    private val controller: MediaController? get() = connected.value

    init {
        // MediaController/PlaybackService подключаем лениво — при первом
        // запуске воспроизведения (см. ensureConnected), чтобы холодный старт
        // web-оболочки не поднимал ExoPlayer и MediaSession.
        startPositionTicker()
    }

    private fun ensureConnected() {
        if (connected.value != null || connecting) return
        connect()
    }

    // ------------------------------------------------------------------ вход

    /**
     * @param startPositionMs стартовая позиция (web-оболочка передаёт её со
     *        страницы). 0 — обычное поведение: продолжаем с сохранённого места.
     */
    fun openNetwork(
        video: YtVideo,
        queue: List<YtVideo>,
        quality: Int,
        startPositionMs: Long = 0L,
    ) {
        val cleanQueue = (listOf(video) + queue.filterNot { it.videoId == video.videoId })
            .distinctBy { it.videoId }
            .take(MAX_QUEUE)
        val request = Request(
            videoId = video.videoId,
            title = video.title,
            channel = video.channelTitle,
            thumbnailUrl = YouTubeMeta.thumbnailUrl(video.videoId),
            quality = quality,
            isLocal = false,
            queue = cleanQueue,
            index = cleanQueue.indexOfFirst { it.videoId == video.videoId }.coerceAtLeast(0),
            startPositionMs = startPositionMs.coerceAtLeast(0L),
        )
        play(request)
    }

    fun openLocal(uri: Uri, title: String, filePath: String?, videoId: String = "", downloadId: String? = null) {
        val request = Request(
            videoId = videoId.ifBlank { filePath?.let { "file:$it" }.orEmpty() },
            title = title,
            channel = "",
            thumbnailUrl = null,
            quality = 0,
            isLocal = true,
            filePath = filePath,
            downloadId = downloadId,
            localUri = uri,
            queue = emptyList(),
            index = -1,
        )
        play(request)
    }

    fun retry() {
        val request = lastRequest ?: return
        play(request)
    }

    /**
     * Греет ссылку заранее — вызывается в момент нажатия на карточку.
     * Только InnerTube: если быстрый путь не сработал, ждать yt-dlp в фоне
     * незачем — он запустится по «Смотреть здесь» с честной подсказкой.
     */
    fun prefetchStream(videoId: String, quality: Int) {
        if (videoId.isBlank()) return
        if (now.value?.videoId == videoId) return
        // Один прогрев за раз: перебор карточек не должен плодить запросы.
        warmJob?.cancel()
        warmJob = scope.launch(Dispatchers.IO) {
            resolver.prefetch(videoId, quality, allowFallback = false)
        }
    }

    fun stop() {
        savePosition()
        resolveJob?.cancel()
        resolveJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        warmJob?.cancel()
        warmJob = null
        lastRequest = null
        pendingOpen = null
        pendingSeek = null
        pendingSpeed = null
        autoAdvanceGuard = false
        runCatching {
            controller?.stop()
            controller?.clearMediaItems()
        }
        now.value = null
        state.value = PlayState.Idle
    }

    // --------------------------------------------------------------- команды

    fun togglePlay() {
        ensureConnected()
        val c = controller ?: return
        when {
            c.playbackState == Player.STATE_ENDED -> {
                c.seekTo(0)
                c.play()
            }
            c.isPlaying -> c.pause()
            else -> c.play()
        }
    }

    fun seekBy(deltaMs: Long) {
        val c = controller ?: return
        val target = (c.currentPosition + deltaMs).coerceAtLeast(0L)
        c.seekTo(target)
        if (c.playbackState == Player.STATE_ENDED) c.play()
    }

    fun seekTo(positionMs: Long) {
        controller?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun setSpeed(value: Float) {
        val clamped = value.coerceIn(MIN_SPEED, MAX_SPEED)
        speed.value = clamped
        controller?.setPlaybackSpeed(clamped) ?: run { pendingSpeed = clamped }
    }

    fun setQuality(quality: Int) {
        val media = now.value ?: return
        if (media.isLocal || quality == media.quality) return
        val request = lastRequest ?: return
        val resumeAt = controller?.currentPosition ?: 0L
        play(request.copy(quality = quality), seekTo = resumeAt.takeIf { it > 0 })
    }

    fun next() {
        val media = now.value ?: return
        if (!media.hasNext) {
            app.state.emit("Это последнее видео в очереди")
            return
        }
        playFromQueue(media.queue, media.index + 1, media.quality)
    }

    fun previous() {
        val media = now.value ?: return
        if (!media.hasPrevious) {
            seekTo(0)
            return
        }
        playFromQueue(media.queue, media.index - 1, media.quality)
    }

    /** Переход внутри уже построенной очереди — без перестановки элементов. */
    private fun playFromQueue(queue: List<YtVideo>, index: Int, quality: Int) {
        val video = queue.getOrNull(index) ?: return
        play(
            Request(
                videoId = video.videoId,
                title = video.title,
                channel = video.channelTitle,
                thumbnailUrl = YouTubeMeta.thumbnailUrl(video.videoId),
                quality = quality,
                isLocal = false,
                queue = queue,
                index = index,
            ),
        )
    }

    fun savePositionNow() = savePosition()

    // ------------------------------------------------------------ внутреннее

    private data class Request(
        val videoId: String,
        val title: String,
        val channel: String,
        val thumbnailUrl: String?,
        val quality: Int,
        val isLocal: Boolean,
        val filePath: String? = null,
        val downloadId: String? = null,
        val localUri: Uri? = null,
        val queue: List<YtVideo> = emptyList(),
        val index: Int = -1,
        /** Разовая стартовая позиция; 0 — не задана. */
        val startPositionMs: Long = 0L,
    )

    private fun play(request: Request, seekTo: Long? = null) {
        ensureConnected()
        resolveJob?.cancel()
        resolveJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        autoAdvanceGuard = false
        ytdlpRetryDone = false
        savePosition()

        playStartedAt = System.currentTimeMillis()
        val startAt = request.startPositionMs.coerceAtLeast(0L)
        // Явная стартовая позиция главнее seekTo и сохранённой точки, и нужна
        // только один раз: повторный запуск (retry/качество) не должен откатывать.
        lastRequest = if (startAt > 0) request.copy(startPositionMs = 0L) else request
        pendingSeek = startAt.takeIf { it > 0 }
            ?: seekTo
            ?: if (request.videoId.isNotBlank()) {
                positions.get(request.videoId).takeIf { it > 0 }
            } else null

        now.value = NowPlaying(
            videoId = request.videoId,
            title = request.title,
            channel = request.channel,
            thumbnailUrl = request.thumbnailUrl,
            quality = request.quality,
            isLocal = request.isLocal,
            filePath = request.filePath,
            downloadId = request.downloadId,
            queue = request.queue,
            index = request.index,
        )

        if (request.isLocal) {
            startLocal(request)
        } else {
            resolveAndStart(request)
        }
    }

    private fun startLocal(request: Request) {
        val uri = request.localUri ?: run {
            state.value = PlayState.Error("Локальный файл не найден")
            return
        }
        val c = controller
        if (c == null) {
            pendingOpen = request
            state.value = PlayState.Resolving("Подключаем плеер…")
            return
        }
        val item = MediaItem.Builder()
            .setUri(uri)
            .setMediaMetadata(metadata(request, null))
            .build()
        c.setMediaItem(item)
        c.prepare()
        c.play()
        applySpeed(c)
        state.value = PlayState.Ready
        Log.i(TAG, "локальный файл: готов за ${System.currentTimeMillis() - playStartedAt} мс")
    }

    private fun resolveAndStart(request: Request) {
        // Сетевой резолв может уйти на резерв yt-dlp: готовим движок заранее,
        // но только при реальном воспроизведении, а не на старте приложения.
        app.initEngine()
        if (controller == null) {
            pendingOpen = request
            state.value = PlayState.Resolving("Подключаем плеер…")
            return
        }
        state.value = PlayState.Resolving("Подключаем поток…", "Обычно 1–2 секунды.")
        resolveJob = scope.launch {
            try {
                val stream = resolver.resolve(request.videoId, request.quality) { stage ->
                    state.value = PlayState.Resolving(stage.text, stage.hint)
                }
                if (!isActive) return@launch
                val media = now.value
                if (media == null || media.videoId != request.videoId) return@launch
                startNetworkPlayback(request, stream)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val current = now.value
                if (current == null || current.videoId != request.videoId) return@launch
                state.value = PlayState.Error(
                    t.message?.takeIf { it.isNotBlank() } ?: "Не удалось получить поток",
                )
            }
        }
    }

    private fun startNetworkPlayback(request: Request, stream: ResolvedStream) {
        val c = controller ?: run {
            pendingOpen = request
            return
        }
        // Диагностика 403: один раз на попытку — откуда поток и с каким UA.
        logStreamDiagnostics(stream)
        val builder = MediaItem.Builder()
            .setUri(stream.videoUrl)
            .setMediaMetadata(metadata(request, stream))
        stream.audioUrl?.takeIf { it.isNotBlank() }?.let { audio ->
            builder.setMediaId(MergingMediaSourceFactory.mediaIdWithAudio(audio))
        }
        stream.videoMime?.let { builder.setMimeType(it) }

        c.setMediaItem(builder.build())
        c.prepare()
        c.play()
        applySpeed(c)
        state.value = PlayState.Ready
        now.value = now.value?.copy(
            quality = if (stream.quality > 0) stream.quality else request.quality,
            source = stream.source,
            title = stream.title?.takeIf { it.isNotBlank() } ?: request.title,
            channel = stream.author?.takeIf { it.isNotBlank() } ?: request.channel,
        )
        Log.i(
            TAG,
            "поток готов за ${System.currentTimeMillis() - playStartedAt} мс " +
                "(${stream.source}, ${stream.quality}p, видео+звук=${stream.audioUrl != null})",
        )
        prefetchNext(request)
    }

    /**
     * Греет ссылку для следующего видео из очереди. Ровно один параллельный
     * резолв: при смене видео или остановке задача отменяется.
     */
    private fun prefetchNext(request: Request) {
        prefetchJob?.cancel()
        val next = request.queue.getOrNull(request.index + 1) ?: return
        if (next.videoId.isBlank()) return
        prefetchJob = scope.launch(Dispatchers.IO) {
            // Не мешаем старту текущего видео.
            delay(700)
            runCatching { resolver.prefetch(next.videoId, request.quality) }
        }
    }

    private fun metadata(request: Request, stream: ResolvedStream?): MediaMetadata {
        val art = request.thumbnailUrl
        val builder = MediaMetadata.Builder()
            .setTitle(stream?.title?.takeIf { it.isNotBlank() } ?: request.title)
            .setArtist(stream?.author?.takeIf { it.isNotBlank() } ?: request.channel)
        if (!art.isNullOrBlank()) builder.setArtworkUri(Uri.parse(art))
        // UA InnerTube-клиента, которым подписана ссылка googlevideo: ExoPlayer
        // обязан скачивать поток с тем же UA, иначе получает 403 (см. фабрику).
        stream?.userAgent?.takeIf { it.isNotBlank() }?.let { userAgent ->
            builder.setExtras(
                Bundle().apply { putString(MergingMediaSourceFactory.EXTRA_USER_AGENT, userAgent) },
            )
        }
        return builder.build()
    }

    // ------------------------------------------------------- диагностика 403

    /** Короткая сводка о потоке: источник, UA и безопасная часть URL (без подписей). */
    private fun logStreamDiagnostics(stream: ResolvedStream) {
        val ua = stream.userAgent?.replace('\n', ' ')?.take(120) ?: "default"
        Log.i(
            TAG,
            "stream: source=${stream.source} ua=$ua audio=${stream.audioUrl != null} " +
                "video=${redactStreamUrl(stream.videoUrl)}",
        )
        logUrlQuery("video", stream.videoUrl)
        stream.audioUrl?.takeIf { it.isNotBlank() }?.let {
            Log.i(TAG, "stream: audio=${redactStreamUrl(it)}")
            logUrlQuery("audio", it)
        }
    }

    /**
     * Query-параметры потока для диагностики 403: все имена ключей, кроме
     * подписей; значения безопасных ключей ([STREAM_LOG_PARAMS]); для pot —
     * только факт наличия и длина, для s/sp — только факт. sig/lsig/n/sparams
     * не пишем даже именами.
     */
    private fun logUrlQuery(label: String, raw: String) {
        runCatching {
            val uri = Uri.parse(raw)
            val names = uri.queryParameterNames.orEmpty()
                .map { it.lowercase() }
                .filterNot { it in STREAM_SECRET_PARAMS }
                .sorted()
            val details = buildList {
                for (key in STREAM_LOG_PARAMS) {
                    uri.getQueryParameter(key)?.takeIf { it.isNotEmpty() }?.let { value ->
                        add("$key=${value.replace('\n', ' ').take(64)}")
                    }
                }
                if ("pot" in names) {
                    val pot = uri.getQueryParameter("pot").orEmpty()
                    add("pot=present(len=${pot.length})")
                } else {
                    add("pot=absent")
                }
                for (key in STREAM_PRESENCE_PARAMS) {
                    add("$key=" + if (key in names) "present" else "absent")
                }
            }
            Log.i(
                TAG,
                "stream $label query: keys=[${names.joinToString(",")}] ${details.joinToString(" ")}",
            )
        }.onFailure {
            Log.i(TAG, "stream $label query: не разобран (${it.javaClass.simpleName})")
        }
    }

    /**
     * Ошибка плеера в лог: цепочка cause и, если виноват HTTP-источник,
     * код ответа, заголовки и тело (до 400 символов). URL — только хост и
     * безопасные query-параметры: подписи (sig/lsig/n/sparams) не пишем.
     */
    private fun logPlayerError(error: PlaybackException) {
        val chain = ArrayList<Throwable>(8)
        var current: Throwable? = error
        while (current != null && chain.size < 8 && chain.none { it === current }) {
            chain += current
            current = current.cause
        }
        Log.i(
            TAG,
            "ошибка: ${error.errorCodeName} (${error.errorCode}); " +
                chain.joinToString(" <- ") {
                    it.javaClass.simpleName + (it.message?.takeIf { m -> m.isNotBlank() }
                        ?.let { m -> ": ${m.replace('\n', ' ').take(160)}" } ?: "")
                },
        )
        val http = chain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull() ?: return
        val url = runCatching { http.dataSpec.uri.toString() }.getOrNull().orEmpty()
        Log.i(
            TAG,
            "HTTP ${http.responseCode}" +
                (http.responseMessage?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "") +
                " url=${redactStreamUrl(url)}",
        )
        // Если OkHttpDataSource/экстрактор положил UA в DataSpec — видно, какой ушёл.
        runCatching {
            val ua = http.dataSpec.httpRequestHeaders.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            if (!ua.isNullOrBlank()) Log.i(TAG, "HTTP request UA: ${ua.replace('\n', ' ').take(120)}")
        }
        val headers = http.headerFields.orEmpty()
        val interesting = headers.entries.filter { (key, _) ->
            val k = key.lowercase()
            k == "content-type" || k == "server" || k.startsWith("x-goog") || k == "via"
        }
        if (interesting.isNotEmpty()) {
            Log.i(
                TAG,
                "HTTP headers: " + interesting.joinToString("; ") { (k, v) ->
                    "$k=${v.joinToString(",").replace('\n', ' ').take(120)}"
                },
            )
        }
        val bodyBytes = http.responseBody
        val body = bodyBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
            String(bytes, 0, minOf(bytes.size, 600), Charsets.UTF_8)
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(400)
        }
        Log.i(
            TAG,
            "HTTP body(${bodyBytes?.size ?: 0} байт): ${body?.takeIf { it.isNotEmpty() } ?: "—"}",
        )
    }

    /** URL потока без подписей: схема, хост, путь и только безопасные параметры. */
    private fun redactStreamUrl(raw: String): String = runCatching {
        val uri = Uri.parse(raw)
        val safe = STREAM_LOG_PARAMS.mapNotNull { key ->
            uri.getQueryParameter(key)?.takeIf { it.isNotEmpty() }?.let { key + "=" + it.take(40) }
        }
        buildString {
            append(uri.scheme ?: "https").append("://").append(uri.host ?: "?")
            uri.path?.takeIf { it.length <= 64 }?.let(::append)
            if (safe.isNotEmpty()) append('?').append(safe.joinToString("&"))
        }
    }.getOrDefault("url(не разобран)")

    private fun applySpeed(c: MediaController) {
        val value = pendingSpeed
        if (value != null) {
            c.setPlaybackSpeed(value)
            pendingSpeed = null
        } else if (speed.value != 1f) {
            c.setPlaybackSpeed(speed.value)
        }
    }

    private fun connect() {
        connecting = true
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            connecting = false
            runCatching { future.get() }
                .onSuccess { controller ->
                    connected.value = controller
                    controller.addListener(playerListener)
                    pendingOpen?.let { request ->
                        pendingOpen = null
                        if (request.isLocal) startLocal(request) else resolveAndStart(request)
                    }
                }
                .onFailure { t ->
                    connected.value = null
                    state.value = PlayState.Error(
                        "Плеер недоступен: ${t.message ?: t.javaClass.simpleName}",
                    )
                }
        }, ContextCompat.getMainExecutor(app))
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    applyPendingSeek()
                    if (state.value !is PlayState.Error) state.value = PlayState.Ready
                }
                Player.STATE_ENDED -> {
                    savePosition(finished = true)
                    val media = now.value
                    if (media != null && media.hasNext && !autoAdvanceGuard) {
                        autoAdvanceGuard = true
                        app.state.emit("Следующее видео")
                        next()
                    }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            logPlayerError(error)
            val media = now.value
            val request = lastRequest
            // InnerTube отдал ссылку, но googlevideo её не принял (403 и т.п.) —
            // пробуем резерв один раз, иначе видео «не работает» при живом yt-dlp.
            if (media != null && !media.isLocal && !ytdlpRetryDone &&
                media.source == "InnerTube" && request != null
            ) {
                ytdlpRetryDone = true
                val resumeAt = controller?.currentPosition ?: 0L
                pendingSeek = resumeAt.takeIf { it > 3_000 }
                state.value = PlayState.Resolving(
                    "Поток не открылся — пробуем резерв",
                    "Обычно до 20 секунд.",
                )
                app.state.emit("InnerTube не открылся, пробуем yt-dlp")
                Log.i(TAG, "InnerTube-поток не открылся (${error.errorCodeName}), повтор через yt-dlp")
                resolveJob?.cancel()
                resolveJob = scope.launch {
                    try {
                        val stream = resolver.resolveViaYtdlp(request.videoId, request.quality)
                        if (!isActive) return@launch
                        startNetworkPlayback(request, stream)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        state.value = PlayState.Error(
                            t.message?.takeIf { it.isNotBlank() } ?: "Не удалось получить поток",
                        )
                    }
                }
                return
            }
            state.value = PlayState.Error(
                "Ошибка воспроизведения: ${error.errorCodeName}",
            )
            app.state.emit("Плеер: ${error.errorCodeName}")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) savePosition()
        }
    }

    private fun applyPendingSeek() {
        val c = controller ?: return
        val target = pendingSeek ?: return
        pendingSeek = null
        val duration = c.duration
        if (duration > 0 && target >= duration - 10_000) return
        c.seekTo(target)
    }

    private fun startPositionTicker() {
        scope.launch {
            while (isActive) {
                if (controller?.isPlaying == true) savePosition()
                delay(POSITION_TICK_MS)
            }
        }
    }

    private fun savePosition(finished: Boolean = false) {
        val media = now.value ?: return
        if (media.videoId.isBlank()) return
        val c = controller ?: return
        if (finished) {
            positions.clear(media.videoId)
            return
        }
        val position = c.currentPosition
        val duration = c.duration
        if (position <= 0) return
        positions.save(media.videoId, position, duration)
    }

    companion object {
        private const val TAG = "PlaybackController"
        private const val MAX_QUEUE = 60
        private const val POSITION_TICK_MS = 5_000L
        private const val MIN_SPEED = 0.5f
        private const val MAX_SPEED = 2f

        /**
         * Query-параметры googlevideo, значения которых безопасно писать в лог
         * (без подписей sig/lsig/n/sparams; pot/s/sp — только факт наличия).
         */
        private val STREAM_LOG_PARAMS = listOf(
            "c", "mn", "ms", "mv", "mvi", "pl", "mime", "itag", "clen", "expire",
            "ei", "oad", "gir", "cplatform", "ip",
        )

        /** Ключи, для которых пишем только факт наличия (потенциально подписи). */
        private val STREAM_PRESENCE_PARAMS = listOf("s", "sp")

        /** Подписи URL: не логируем даже имена ключей. */
        private val STREAM_SECRET_PARAMS = setOf(
            "sig", "lsig", "n", "sparams", "lsparams", "signature", "sig_param",
        )
    }
}
