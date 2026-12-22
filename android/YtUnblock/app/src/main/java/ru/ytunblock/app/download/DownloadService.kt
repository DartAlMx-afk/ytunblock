package ru.ytunblock.app.download

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.data.DownloadStatus
import ru.ytunblock.app.data.DownloadsRepository
import ru.ytunblock.app.data.Storage
import ru.ytunblock.app.util.Notifications
import ru.ytunblock.app.util.VpnProxy
import ru.ytunblock.app.util.YouTubeUrl
import java.io.File
import java.util.UUID

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerLock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var worker: Job? = null
    private var lastStartId = 0
    private lateinit var app: YtApp
    private lateinit var repo: DownloadsRepository

    override fun onCreate() {
        super.onCreate()
        app = application as YtApp
        repo = app.downloads
        // Осиротевшие .part от прошлых прерванных загрузок не должны копиться.
        scope.launch {
            runCatching {
                DohDownloader.cleanupOrphanParts(File(filesDir, "downloads")) { id, videoId ->
                    repo.items.value.any { item ->
                        val active = item.status == DownloadStatus.QUEUED ||
                            item.status == DownloadStatus.RUNNING
                        active && when {
                            id != null -> item.id == id
                            videoId != null -> item.videoId == videoId || item.videoId.isBlank()
                            else -> false
                        }
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(workerLock) { lastStartId = startId }
        startForegroundCompat(Notifications.preparing(this, queuedCount()))

        when (intent?.action) {
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_ID)?.let(::cancel)
            else -> {
                val url = intent?.getStringExtra(EXTRA_URL)
                if (!url.isNullOrBlank()) {
                    enqueue(
                        url = url,
                        title = intent.getStringExtra(EXTRA_TITLE),
                        quality = intent.getIntExtra(EXTRA_QUALITY, app.settings.settings.value.quality),
                    )
                }
            }
        }
        ensureWorker()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        worker?.cancel()
        worker = null
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- worker

    private fun ensureWorker() {
        synchronized(workerLock) {
            if (worker?.isActive == true) {
                // Будим воркер, если он ждёт в idle-паузе.
                wake.trySend(Unit)
                return
            }
            // Сбрасываем устаревший сигнал, чтобы новый воркер выждал паузу простоя.
            while (wake.tryReceive().isSuccess) {
                // drain
            }
            worker = scope.launch { runWorker() }
        }
    }

    private fun nextQueued(): DownloadItem? =
        repo.items.value
            .filter { it.status == DownloadStatus.QUEUED }
            .minByOrNull { it.createdAt }

    private suspend fun runWorker() {
        var idleRounds = 0
        while (currentCoroutineContext().isActive) {
            val next = nextQueued()
            if (next == null) {
                idleRounds++
                if (idleRounds >= 2) {
                    // Проверяем очередь и запоминаем startId под локом: новый
                    // enqueue либо увидит воркер живым, либо создаст новый.
                    val stopId = synchronized(workerLock) {
                        if (nextQueued() != null) {
                            -1
                        } else {
                            worker = null
                            lastStartId
                        }
                    }
                    if (stopId >= 0) {
                        withContext(Dispatchers.Main) {
                            val stillCurrent = synchronized(workerLock) {
                                lastStartId == stopId && worker == null
                            }
                            if (stillCurrent) {
                                Log.i(TAG, "очередь пуста — останавливаем сервис (startId=$stopId)")
                                ServiceCompat.stopForeground(
                                    this@DownloadService,
                                    ServiceCompat.STOP_FOREGROUND_REMOVE,
                                )
                                stopSelf(stopId)
                            } else {
                                Log.i(TAG, "остановка отменена: пришёл новый старт")
                            }
                        }
                        return
                    }
                    idleRounds = 0
                    continue
                }
                // Устаревшие сигналы (enqueue пришёл, пока шла загрузка, и уже
                // обработан) не должны сокращать паузу простоя.
                while (wake.tryReceive().isSuccess) {
                    // drain
                }
                withTimeoutOrNull(IDLE_WAIT_MS) { wake.receive() }
                continue
            }
            idleRounds = 0
            download(next)
        }
    }

    private fun enqueue(url: String, title: String?, quality: Int) {
        val videoId = YouTubeUrl.extract(url)?.videoId.orEmpty()
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            videoId = videoId,
            url = url,
            title = title?.takeIf { it.isNotBlank() } ?: "Видео YouTube",
            quality = quality,
            status = DownloadStatus.QUEUED,
            createdAt = System.currentTimeMillis(),
        )
        // Единая точка дедупликации: даже если два интента пришли почти
        // одновременно, в очереди не появится второй записи на то же видео.
        synchronized(repo) {
            if (videoId.isNotBlank() && repo.findBlocking(videoId) != null) {
                Log.i(TAG, "загрузка $videoId пропущена: уже в очереди/идёт/готова")
                return
            }
            repo.add(item)
        }
        notifyProgress(item, 0f)
    }

    /** Атомарно (под монитором репозитория) меняет запись и сохраняет её. */
    private fun updateItem(id: String, transform: (DownloadItem) -> DownloadItem?): DownloadItem? {
        synchronized(repo) {
            val current = repo.find(id) ?: return null
            val next = transform(current) ?: return null
            repo.update(next)
            return next
        }
    }

    private fun isCanceled(id: String): Boolean =
        repo.find(id)?.status != DownloadStatus.RUNNING

    private fun deletePartsBlocking(item: DownloadItem) {
        runCatching {
            DohDownloader.deleteParts(File(filesDir, "downloads"), item.id, item.videoId)
        }
    }

    private fun deletePartsAsync(item: DownloadItem) {
        val root = File(filesDir, "downloads")
        Thread({
            runCatching { DohDownloader.deleteParts(root, item.id, item.videoId) }
        }, "ytu-parts-clean").apply { isDaemon = true }.start()
    }

    private suspend fun download(item: DownloadItem) {
        val started = updateItem(item.id) { current ->
            if (current.status == DownloadStatus.QUEUED) {
                current.copy(status = DownloadStatus.RUNNING, progress = 0f, error = null)
            } else {
                null
            }
        }
        if (started == null) {
            Log.i(TAG, "загрузка ${item.id} пропущена: уже не в очереди")
            return
        }

        val settings = app.settings.settings.value
        val dir = Storage.downloadsDir(this, settings.subfolder)
        if (!dir.exists() && !dir.mkdirs()) {
            fail(item, "Не удалось создать папку ${dir.absolutePath}")
            return
        }

        var lastNotifyAt = 0L
        var lastPercent = -1
        val onProgress: (Float) -> Unit = { raw ->
            val p = raw.coerceIn(0f, 1f)
            if (!isCanceled(item.id)) {
                repo.updateProgress(item.id, p)
                val percent = (p * 100).toInt()
                val now = System.currentTimeMillis()
                if (percent != lastPercent && (now - lastNotifyAt > 800 || p >= 1f)) {
                    lastPercent = percent
                    lastNotifyAt = now
                    notifyProgress(item, p)
                }
            }
        }

        // 1. Основной путь: InnerTube-ссылки + DoH-клиент. DNS системы не нужен,
        //    соединение идёт на настоящий IP через SOCKS5 обхода.
        val startedAt = System.currentTimeMillis()
        val viaDoh = runCatching {
            val resolved = app.resolver.resolveForDownload(item.videoId, item.quality)
            if (isCanceled(item.id)) throw DownloadCanceledException()
            DohDownloader(this).download(
                itemId = item.id,
                videoId = item.videoId,
                title = item.title,
                resolved = resolved,
                dir = dir,
                onProgress = onProgress,
                isCanceled = { isCanceled(item.id) },
            )
        }
        viaDoh.getOrNull()?.let { file ->
            complete(item, file, startedAt)
            return
        }
        val dohError = viaDoh.exceptionOrNull()
        if (dohError is DownloadCanceledException || isCanceled(item.id)) {
            deletePartsBlocking(item)
            return
        }
        Log.w(TAG, "прямая загрузка через DoH не удалась: ${dohError?.message}")

        // 2. Резервный путь — yt-dlp. Он резолвит имена сам, через системный
        //    DNS; если тот подменён, честно сообщаем об этом, а не «таймаут».
        val engineReady = waitForEngine(item.id)
        if (isCanceled(item.id)) {
            deletePartsBlocking(item)
            return
        }
        if (!engineReady) {
            fail(item, "Движок загрузки не готов: ${app.state.engine.value.error ?: "неизвестная ошибка"}")
            return
        }
        if (isCanceled(item.id)) {
            deletePartsBlocking(item)
            return
        }

        val template = File(dir, "%(title).120B [%(id)s].%(ext)s").absolutePath
        val request = YoutubeDLRequest(item.url).apply {
            addOption("-o", template)
            addOption("-f", formatFor(item.quality))
            addOption("--merge-output-format", "mp4")
            addOption("--no-playlist")
            addOption("--newline")
            addOption("--no-mtime")
            addOption("--retries", "3")
            addOption("--fragment-retries", "3")
            addOption("--socket-timeout", "20")
            addOption("--concurrent-fragments", "3")
            // Cookies понадобятся для возрастных, приватных и участнических видео.
            Cookies.writeNetscapeFile(this@DownloadService, settings.cookiesRaw)?.let { file ->
                addOption("--cookies", file.absolutePath)
                Log.i(TAG, "yt-dlp получит cookies: ${file.absolutePath}")
            }
            VpnProxy.ytdlpProxy()?.let { addOption("--proxy", it) }
        }

        try {
            val response = YoutubeDL.getInstance().execute(request, item.id) { progress, _, _ ->
                onProgress(progress)
            }
            if (isCanceled(item.id)) {
                // Загрузку отменили/удалили, пока работал yt-dlp: готовый файл
                // не должен оставаться сиротой.
                findOutput(dir, item.videoId, startedAt)?.let { runCatching { it.delete() } }
                deletePartsBlocking(item)
                return
            }
            if (response.exitCode != 0) {
                fail(item, twoPathError(dohError, "yt-dlp: ${tail(response.err)}"))
                return
            }
            val file = findOutput(dir, item.videoId, startedAt)
            if (file == null) {
                fail(item, "Файл не найден в ${dir.absolutePath}\n${tail(response.err)}")
                return
            }
            complete(item, file, startedAt)
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            if (isCanceled(item.id)) {
                deletePartsBlocking(item)
                return
            }
            fail(item, twoPathError(dohError, friendlyError(t)))
        }
    }

    private fun complete(item: DownloadItem, file: File, startedAt: Long) {
        val done = updateItem(item.id) { current ->
            if (current.status == DownloadStatus.RUNNING) {
                current.copy(
                    status = DownloadStatus.DONE,
                    progress = 1f,
                    filePath = file.absolutePath,
                    error = null,
                )
            } else {
                null
            }
        }
        if (done == null) {
            // Загрузку отменили/удалили, пока шла склейка или финализация:
            // не воскрешаем запись в DONE и убираем готовый файл.
            Log.i(TAG, "результат ${file.name} отброшен: загрузка уже не активна")
            runCatching { file.delete() }
            deletePartsBlocking(item)
            return
        }
        deletePartsBlocking(item)
        notifyFinal(done, success = true)
        Log.i(TAG, "Скачано: ${file.absolutePath} за ${System.currentTimeMillis() - startedAt} мс")
    }

    /**
     * Ошибка с двумя путями: что сказал DoH-клиент и что yt-dlp. Если yt-dlp
     * упал на резолве имени — прямо говорим про системный DNS.
     */
    private fun twoPathError(dohError: Throwable?, fallback: String): String {
        val head = dohError?.message?.takeIf { it.isNotBlank() }
            ?.let { "Прямая загрузка через DoH: $it" }
            ?: "Прямая загрузка через DoH не удалась"
        val tail = if (looksLikeDnsFailure(fallback)) {
            "Резервный yt-dlp не смог получить адрес узла: он резолвит имена через " +
                "системный DNS, а тот отдаёт подменённый адрес (например, 198.51.100.x).\n$fallback"
        } else {
            fallback
        }
        return "$head\n$tail"
    }

    private fun looksLikeDnsFailure(text: String): Boolean {
        val lower = text.lowercase()
        return DNS_FAILURES.any { it in lower }
    }

    /** Ждёт движок, но просыпается и при отмене/удалении загрузки. */
    private suspend fun waitForEngine(itemId: String): Boolean {
        if (app.state.engine.value.ready) return true
        if (isCanceled(itemId)) return false
        val result = withTimeoutOrNull(90_000) {
            combine(app.state.engine, repo.items) { engine, items ->
                val canceled = items.firstOrNull { it.id == itemId }?.status != DownloadStatus.RUNNING
                when {
                    canceled -> EngineWait.CANCELED
                    engine.ready -> EngineWait.READY
                    engine.error != null -> EngineWait.FAILED
                    else -> null
                }
            }.filterNotNull().first()
        }
        return result == EngineWait.READY
    }

    private enum class EngineWait { READY, FAILED, CANCELED }

    private fun formatFor(quality: Int): String =
        "bestvideo[height<=$quality][ext=mp4]+bestaudio[ext=m4a]/" +
            "bestvideo[height<=$quality]+bestaudio/" +
            "best[height<=$quality]/best"

    private fun findOutput(dir: File, videoId: String, since: Long): File? {
        val files = dir.listFiles { file -> file.isFile }?.toList().orEmpty()
            .filter { it.extension.lowercase() in VIDEO_EXTENSIONS && it.lastModified() >= since - 5_000 }
        if (files.isEmpty()) return null
        val matching = if (videoId.isBlank()) emptyList() else files.filter { it.name.contains(videoId) }
        val pool = matching.ifEmpty { files }
        return pool.maxWithOrNull(
            compareBy<File> { it.extension.equals("mp4", ignoreCase = true) }.thenBy { it.length() }
        )
    }

    private fun fail(item: DownloadItem, message: String) {
        val clean = message.trim().takeLast(800)
        val failed = updateItem(item.id) { current ->
            if (current.status == DownloadStatus.RUNNING) {
                current.copy(status = DownloadStatus.ERROR, error = clean, progress = 0f)
            } else {
                null
            }
        }
        if (failed == null) {
            deletePartsBlocking(item)
            return
        }
        deletePartsBlocking(item)
        notifyFinal(failed, success = false, error = clean)
        Log.w(TAG, "Ошибка загрузки ${item.url}: $clean")
    }

    private fun cancel(id: String) {
        val item = repo.find(id)
        runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        updateItem(id) { current ->
            if (current.status == DownloadStatus.QUEUED || current.status == DownloadStatus.RUNNING) {
                current.copy(status = DownloadStatus.CANCELED, progress = 0f, error = "Отменено")
            } else {
                null
            }
        }
        val root = File(filesDir, "downloads")
        val videoId = item?.videoId
        scope.launch {
            runCatching { DohDownloader.deleteParts(root, id, videoId) }
        }
        Log.i(TAG, "отмена загрузки $id")
        // Foreground-уведомление (свой ID 2001) не отменяем здесь: воркер сам
        // обновит его для следующей загрузки или снимет при остановке.
    }

    // --------------------------------------------------- лимит Android 15 ---

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onTimeout(startId: Int) {
        handleFgsTimeout(startId)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) {
            handleFgsTimeout(startId)
        } else {
            stopSelf(startId)
        }
    }

    /**
     * Android 15: у dataSync-FGS истёк лимит времени. Помечаем активные
     * загрузки ошибкой, убиваем процессы и останавливаем сервис.
     */
    private fun handleFgsTimeout(startId: Int) {
        Log.w(TAG, "истёк лимит foreground-времени dataSync (startId=$startId)")
        val active = repo.items.value.filter {
            it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED
        }
        active.forEach { item ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(item.id) }
            val failed = updateItem(item.id) { current ->
                if (current.status == DownloadStatus.RUNNING || current.status == DownloadStatus.QUEUED) {
                    current.copy(status = DownloadStatus.ERROR, error = TIMEOUT_ERROR, progress = 0f)
                } else {
                    null
                }
            }
            if (failed != null) {
                deletePartsAsync(item)
                notifyFinal(failed, success = false, error = TIMEOUT_ERROR)
            }
        }
        synchronized(workerLock) {
            worker?.cancel()
            worker = null
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun friendlyError(t: Throwable): String {
        val raw = t.message ?: t.javaClass.simpleName
        val lower = raw.lowercase()
        return when {
            "unable to extract" in lower || "signature" in lower ->
                "YouTube изменил формат страницы, встроенный yt-dlp не смог разобрать видео.\n${tail(raw)}"
            "403" in lower || "forbidden" in lower ->
                "YouTube отклонил запрос. Обычно помогает обновление yt-dlp.\n${tail(raw)}"
            "unable to download" in lower ->
                "Не удалось скачать поток.\n${tail(raw)}"
            else -> tail(raw)
        }
    }

    private fun tail(text: String?): String {
        if (text.isNullOrBlank()) return "Без подробностей"
        val trimmed = text.trim()
        return if (trimmed.length <= 800) trimmed else "…" + trimmed.takeLast(800)
    }

    // --------------------------------------------------------- notifications

    private fun queuedCount(): Int =
        repo.items.value.count { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        ServiceCompat.startForeground(this, Notifications.FOREGROUND_ID, notification, type)
    }

    private fun notifyProgress(item: DownloadItem, progress: Float) {
        val notification = Notifications.progress(
            context = this,
            itemId = item.id,
            title = item.title,
            quality = item.quality,
            progress = progress,
            queued = queuedCount(),
            cancelIntent = cancelIntent(item.id),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForegroundCompat(notification)
        } else {
            NotificationManagerCompat.from(this).notify(Notifications.FOREGROUND_ID, notification)
        }
    }

    private fun notifyFinal(item: DownloadItem, success: Boolean, error: String? = null) {
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        val notification = if (success) {
            Notifications.completed(this, item.title)
        } else {
            Notifications.failed(this, item.title, error ?: "Ошибка загрузки")
        }
        manager.notify(item.id.hashCode(), notification)
    }

    private fun cancelIntent(id: String): PendingIntent {
        val intent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_ID, id)
        }
        return PendingIntent.getForegroundService(
            this,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val IDLE_WAIT_MS = 1_200L
        private const val TIMEOUT_ERROR = "Загрузка прервана системой: истёк лимит фонового времени"
        private const val ACTION_ENQUEUE = "ru.ytunblock.app.action.ENQUEUE"
        private const val ACTION_CANCEL = "ru.ytunblock.app.action.CANCEL"
        private const val EXTRA_URL = "extra_url"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_QUALITY = "extra_quality"
        private const val EXTRA_ID = "extra_id"

        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4a", "mp3", "opus")

        /** Признаки того, что yt-dlp упал именно на резолве имени. */
        private val DNS_FAILURES = listOf(
            "getaddrinfo",
            "name or service not known",
            "temporary failure in name resolution",
            "nodename nor servname",
            "failed to resolve",
            "unable to download webpage",
            "unknown host",
            "no address associated with hostname",
        )

        fun enqueue(context: Context, url: String, title: String?, quality: Int) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_QUALITY, quality)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun retry(context: Context, item: DownloadItem) {
            enqueue(context, item.url, item.title, item.quality)
        }

        fun cancel(context: Context, itemId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_ID, itemId)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
