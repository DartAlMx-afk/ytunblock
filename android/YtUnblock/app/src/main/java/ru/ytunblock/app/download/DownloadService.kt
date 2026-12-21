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
import kotlinx.coroutines.delay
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
    private var worker: Job? = null
    private lateinit var app: YtApp
    private lateinit var repo: DownloadsRepository

    override fun onCreate() {
        super.onCreate()
        app = application as YtApp
        repo = app.downloads
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- worker

    private fun ensureWorker() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            var idleRounds = 0
            while (isActive) {
                val next = repo.items.value
                    .filter { it.status == DownloadStatus.QUEUED }
                    .minByOrNull { it.createdAt }
                if (next == null) {
                    idleRounds++
                    if (idleRounds >= 2) break
                    delay(1200)
                    continue
                }
                idleRounds = 0
                download(next)
            }
            withContext(Dispatchers.Main) {
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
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
        repo.add(item)
        notifyProgress(item, 0f)
    }

    private suspend fun download(item: DownloadItem) {
        repo.update(item.copy(status = DownloadStatus.RUNNING, progress = 0f, error = null))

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
            repo.updateProgress(item.id, p)
            val percent = (p * 100).toInt()
            val now = System.currentTimeMillis()
            if (percent != lastPercent && (now - lastNotifyAt > 800 || p >= 1f)) {
                lastPercent = percent
                lastNotifyAt = now
                notifyProgress(item, p)
            }
        }

        // 1. Основной путь: InnerTube-ссылки + DoH-клиент. DNS системы не нужен,
        //    соединение идёт на настоящий IP через SOCKS5 обхода.
        val startedAt = System.currentTimeMillis()
        val viaDoh = runCatching {
            val resolved = app.resolver.resolveForDownload(item.videoId, item.quality)
            DohDownloader(this).download(
                itemId = item.id,
                videoId = item.videoId,
                title = item.title,
                resolved = resolved,
                dir = dir,
                onProgress = onProgress,
                isCanceled = { repo.find(item.id)?.status == DownloadStatus.CANCELED },
            )
        }
        viaDoh.getOrNull()?.let { file ->
            complete(item, file, startedAt)
            return
        }
        val dohError = viaDoh.exceptionOrNull()
        if (dohError is DownloadCanceledException ||
            repo.find(item.id)?.status == DownloadStatus.CANCELED
        ) {
            return
        }
        Log.w(TAG, "прямая загрузка через DoH не удалась: ${dohError?.message}")

        // 2. Резервный путь — yt-dlp. Он резолвит имена сам, через системный
        //    DNS; если тот подменён, честно сообщаем об этом, а не «таймаут».
        val engineReady = waitForEngine()
        if (!engineReady) {
            fail(item, "Движок загрузки не готов: ${app.state.engine.value.error ?: "неизвестная ошибка"}")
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
            val current = repo.find(item.id)
            if (current?.status == DownloadStatus.CANCELED) return
            fail(item, twoPathError(dohError, friendlyError(t)))
        }
    }

    private fun complete(item: DownloadItem, file: File, startedAt: Long) {
        val done = item.copy(
            status = DownloadStatus.DONE,
            progress = 1f,
            filePath = file.absolutePath,
            error = null,
        )
        repo.update(done)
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

    private suspend fun waitForEngine(): Boolean {
        if (app.state.engine.value.ready) return true
        val state = withTimeoutOrNull(90_000) {
            app.state.engine.first { it.ready || it.error != null }
        }
        return state?.ready == true
    }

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
        val current = repo.find(item.id) ?: return
        if (current.status == DownloadStatus.CANCELED) return
        val clean = message.trim().takeLast(800)
        val failed = current.copy(status = DownloadStatus.ERROR, error = clean, progress = 0f)
        repo.update(failed)
        notifyFinal(failed, success = false, error = clean)
        Log.w(TAG, "Ошибка загрузки ${item.url}: $clean")
    }

    private fun cancel(id: String) {
        val item = repo.find(id) ?: return
        YoutubeDL.getInstance().destroyProcessById(id)
        if (item.status == DownloadStatus.QUEUED || item.status == DownloadStatus.RUNNING) {
            repo.update(item.copy(status = DownloadStatus.CANCELED, progress = 0f, error = "Отменено"))
        }
        NotificationManagerCompat.from(this).cancel(Notifications.FOREGROUND_ID)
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
