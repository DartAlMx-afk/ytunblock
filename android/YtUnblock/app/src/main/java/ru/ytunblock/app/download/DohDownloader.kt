package ru.ytunblock.app.download

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import ru.ytunblock.app.net.AppHttp
import ru.ytunblock.app.net.InnerTubeClient
import ru.ytunblock.app.net.ResolvedStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** Загрузка не удалась: сообщение показывается пользователю как есть. */
class DownloadException(message: String) : Exception(message)

/** Пользователь отменил загрузку. */
class DownloadCanceledException : Exception("Отменено")

/**
 * Прямая загрузка потоков YouTube нашим HTTP-клиентом.
 *
 * Зачем не yt-dlp: он резолвит имена системным `getaddrinfo`, то есть при
 * подмене DNS получает 198.51.100.254 и падает по таймауту. Здесь URL уже
 * получен через InnerTube (имена — через DoH), а соединение идёт на готовый
 * IP: через SOCKS5 обхода, если он включён.
 *
 * Умеет докачку (`Range` + `.part`), прогресс и склейку видео со звуком через
 * ffmpeg из комплекта youtubedl-android.
 */
class DohDownloader(private val context: Context) {

    private val client by lazy { AppHttp.forDownload() }

    /**
     * Качает поток и возвращает готовый файл.
     *
     * [itemId] — стабильный ключ очереди: по нему называются временные файлы,
     * поэтому повтор после обрыва продолжает с того же места.
     */
    suspend fun download(
        itemId: String,
        videoId: String,
        title: String,
        resolved: ResolvedStream,
        dir: File,
        onProgress: (Float) -> Unit,
        isCanceled: () -> Boolean,
    ): File = withContext(Dispatchers.IO) {
        val base = baseName(title, videoId)
        val videoPart = File(dir, ".$itemId.video.part")
        val audioUrl = resolved.audioUrl
        val audioPart = audioUrl?.let { File(dir, ".$itemId.audio.part") }

        try {
            if (isCanceled()) throw DownloadCanceledException()
            val userAgent = resolved.userAgent ?: InnerTubeClient.USER_AGENT
            val videoSize = probeSize(resolved.videoUrl, userAgent)
            if (isCanceled()) throw DownloadCanceledException()
            val audioSize = audioUrl?.let { probeSize(it, userAgent) } ?: 0L
            if (isCanceled()) throw DownloadCanceledException()
            val total = if (videoSize > 0 && (audioUrl == null || audioSize > 0)) {
                videoSize + audioSize
            } else {
                0L
            }
            val alreadyDone = videoPart.length() + (audioPart?.length() ?: 0)

            onProgress(if (total > 0) (alreadyDone.toFloat() / total).coerceIn(0f, 0.5f) else 0f)

            fetch(resolved.videoUrl, videoPart, userAgent, isCanceled) { written ->
                reportProgress(onProgress, total, written)
            }
            if (isCanceled()) throw DownloadCanceledException()

            if (audioPart != null) {
                fetch(requireNotNull(audioUrl), audioPart, userAgent, isCanceled) { written ->
                    reportProgress(onProgress, total, videoSize + written)
                }
                if (isCanceled()) throw DownloadCanceledException()
                onProgress(0.97f)
                val merged = merge(
                    video = videoPart,
                    audio = audioPart,
                    dir = dir,
                    base = base,
                    videoMime = resolved.videoMime,
                    audioMime = resolved.audioMime,
                    isCanceled = isCanceled,
                )
                if (isCanceled()) {
                    merged.delete()
                    throw DownloadCanceledException()
                }
                videoPart.delete()
                audioPart.delete()
                onProgress(1f)
                return@withContext merged
            }

            if (isCanceled()) throw DownloadCanceledException()
            val target = File(dir, "$base.${extensionFor(resolved.videoMime)}")
            moveTo(videoPart, target)
            if (isCanceled()) {
                target.delete()
                throw DownloadCanceledException()
            }
            onProgress(1f)
            target
        } catch (t: Throwable) {
            // При отмене или ошибке не оставляем .part и недособранные файлы.
            runCatching { videoPart.delete() }
            runCatching { audioPart?.delete() }
            throw t
        }
    }

    // ------------------------------------------------------------- скачивание

    private fun reportProgress(onProgress: (Float) -> Unit, total: Long, done: Long) {
        if (total <= 0) return
        onProgress((done.toFloat() / total).coerceIn(0f, 0.96f))
    }

    /** Полный размер потока: `Content-Range: bytes 0-0/12345` или Content-Length. */
    private fun probeSize(url: String, userAgent: String): Long {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Range", "bytes=0-0")
            .get()
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                parseTotal(response.header("Content-Range"))
                    ?: response.body?.contentLength()?.takeIf { it > 0 }
                    ?: 0L
            }
        }.getOrDefault(0L)
    }

    private fun parseTotal(contentRange: String?): Long? {
        val total = contentRange?.substringAfterLast('/')?.trim() ?: return null
        return total.toLongOrNull()?.takeIf { it > 0 }
    }

    /**
     * Докачивает [url] в [part]. Если файл уже есть — продолжает с его длины
     * (`Range`). Сервер может ответить 200 вместо 206: тогда начинаем заново.
     */
    private fun fetch(
        url: String,
        part: File,
        userAgent: String,
        isCanceled: () -> Boolean,
        onBytes: (Long) -> Unit,
    ) {
        var start = if (part.exists()) part.length() else 0L
        var restarted = false
        while (true) {
            if (isCanceled()) throw DownloadCanceledException()
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .get()
            if (start > 0) builder.header("Range", "bytes=$start-")
            try {
                client.newCall(builder.build()).execute().use { response ->
                    if (response.code == 416 && start > 0 && !restarted) {
                        // .part длиннее, чем отдаёт сервер — начинаем заново.
                        part.delete()
                        start = 0
                        restarted = true
                        throw RestartDownload()
                    }
                    if (!response.isSuccessful) {
                        throw DownloadException("HTTP ${response.code} от googlevideo")
                    }
                    if (response.code == 200 && start > 0) {
                        // Range не поддержан: файл придётся скачать целиком.
                        part.delete()
                        start = 0
                    }
                    val body = response.body ?: throw DownloadException("Пустой ответ googlevideo")
                    RandomAccessFile(part, "rw").use { file ->
                        file.seek(start)
                        var written = 0L
                        body.byteStream().use { input ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                if (isCanceled()) throw DownloadCanceledException()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                file.write(buffer, 0, read)
                                written += read
                                onBytes(start + written)
                            }
                        }
                    }
                    return
                }
            } catch (restart: RestartDownload) {
                continue
            }
        }
    }

    private class RestartDownload : Exception()

    // --------------------------------------------------------------- склейка

    private fun merge(
        video: File,
        audio: File,
        dir: File,
        base: String,
        videoMime: String?,
        audioMime: String?,
        isCanceled: () -> Boolean,
    ): File {
        val mp4Friendly = (videoMime == null || videoMime.startsWith("video/mp4")) &&
            (audioMime == null || audioMime.startsWith("audio/mp4"))
        val ffmpeg = ffmpegBinary()
        if (ffmpeg == null) {
            throw DownloadException(
                "Не найден ffmpeg для склейки видео и звука. " +
                    "Переустановите приложение или выберите качество 720p.",
            )
        }
        if (mp4Friendly) {
            if (isCanceled()) throw DownloadCanceledException()
            val mp4 = File(dir, "$base.mp4")
            if (runFfmpeg(ffmpeg, video, audio, mp4, faststart = true, isCanceled = isCanceled)) return mp4
        }
        if (isCanceled()) throw DownloadCanceledException()
        val mkv = File(dir, "$base.mkv")
        if (runFfmpeg(ffmpeg, video, audio, mkv, faststart = false, isCanceled = isCanceled)) return mkv
        throw DownloadException("ffmpeg не смог склеить видео и звук")
    }

    /** ffmpeg лежит в nativeLibraryDir как libffmpeg.so (обычный ELF). */
    private fun ffmpegBinary(): File? = File(
        context.applicationInfo.nativeLibraryDir,
        "libffmpeg.so",
    ).takeIf { it.isFile && it.canExecute() }

    private fun runFfmpeg(
        ffmpeg: File,
        video: File,
        audio: File,
        out: File,
        faststart: Boolean,
        isCanceled: () -> Boolean,
    ): Boolean {
        if (isCanceled()) throw DownloadCanceledException()
        if (out.exists()) out.delete()
        val command = mutableListOf(
            ffmpeg.absolutePath,
            "-hide_banner", "-nostdin", "-y",
            "-i", video.absolutePath,
            "-i", audio.absolutePath,
            "-map", "0:v:0", "-map", "1:a:0",
            "-c", "copy",
        )
        if (faststart) command += listOf("-movflags", "+faststart")
        command += out.absolutePath

        val process = try {
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = ffmpegLibraryPath() }
                .start()
        } catch (t: Throwable) {
            Log.w(TAG, "ffmpeg не запустился", t)
            return false
        }
        val log = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (log.length < 8_000) log.appendLine(line)
                }
            }
        }.apply { isDaemon = true; start() }

        // Ждём короткими порциями, чтобы отмена убивала ffmpeg без задержки.
        val deadline = System.currentTimeMillis() + FFMPEG_TIMEOUT_MS
        var finished = false
        while (true) {
            if (isCanceled()) {
                process.destroyForcibly()
                reader.join(1_000)
                runCatching { out.delete() }
                Log.i(TAG, "ffmpeg: отменено")
                throw DownloadCanceledException()
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val exited = runCatching {
                process.waitFor(minOf(200L, remaining), TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (exited) {
                finished = true
                break
            }
        }
        if (!finished) {
            process.destroyForcibly()
            reader.join(1_000)
            runCatching { out.delete() }
            Log.w(TAG, "ffmpeg: таймаут склейки")
            return false
        }
        reader.join(2_000)
        val ok = process.exitValue() == 0 && out.isFile && out.length() > 0
        if (!ok) {
            runCatching { out.delete() }
            Log.w(TAG, "ffmpeg: код ${process.exitValue()} · ${log.takeLast(400)}")
        } else {
            Log.i(TAG, "ffmpeg: склеено ${out.name} · ${out.length()} байт")
        }
        return ok
    }

    /** Библиотеки libav* распакованы youtubedl-android в no_backup. */
    private fun ffmpegLibraryPath(): String {
        val native = context.applicationInfo.nativeLibraryDir
        val unpacked = File(
            context.noBackupFilesDir,
            "youtubedl-android/packages/ffmpeg/usr/lib",
        )
        return if (unpacked.isDirectory) "$native:${unpacked.absolutePath}" else native
    }

    // ----------------------------------------------------------------- имена

    private fun baseName(title: String, videoId: String): String {
        val clean = title
            .map { if (it in FORBIDDEN || it.isISOControl()) '_' else it }
            .joinToString("")
            .trim()
            .trim('.')
            .take(120)
            .ifBlank { "video" }
        return if (videoId.isBlank()) clean else "$clean [$videoId]"
    }

    private fun extensionFor(mime: String?): String {
        val value = mime?.lowercase().orEmpty()
        return when {
            value.startsWith("video/webm") || value.startsWith("audio/webm") -> "webm"
            value.startsWith("audio/mp4") -> "m4a"
            else -> "mp4"
        }
    }

    private fun moveTo(part: File, target: File) {
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }

    companion object {
        private const val TAG = "DohDownloader"
        private const val FORBIDDEN = "\\/:*?\"<>|"
        private const val FFMPEG_TIMEOUT_MS = 180_000L
        private val HIDDEN_PART = Regex("""^\.([^.]+)\.(?:video|audio)\.part$""")
        private val BRACKET_ID = Regex("""\[([A-Za-z0-9_-]{6,})\]""")

        /** Удаляет временные `.part` конкретной загрузки (наши и yt-dlp). */
        fun deleteParts(root: File, itemId: String, videoId: String?) {
            if (!root.exists()) return
            val hiddenPrefix = ".$itemId."
            val marker = videoId?.takeIf { it.isNotBlank() }?.let { "[$it]" }
            runCatching {
                root.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".part") }
                    .forEach { file ->
                        val name = file.name
                        if (name.startsWith(hiddenPrefix) ||
                            (marker != null && name.contains(marker))
                        ) {
                            runCatching { file.delete() }
                        }
                    }
            }
        }

        /**
         * Чистит осиротевшие `.part` при старте сервиса: файл удаляется,
         * только если он не принадлежит активной (QUEUED/RUNNING) загрузке.
         */
        fun cleanupOrphanParts(root: File, isActive: (String?, String?) -> Boolean) {
            if (!root.exists()) return
            runCatching {
                root.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".part") }
                    .forEach { file ->
                        val name = file.name
                        val hiddenId = HIDDEN_PART.matchEntire(name)?.groupValues?.get(1)
                        val keep = if (hiddenId != null) {
                            isActive(hiddenId, null)
                        } else {
                            val videoId = BRACKET_ID.find(name)?.groupValues?.get(1)
                            isActive(null, videoId)
                        }
                        if (!keep) {
                            val deleted = runCatching { file.delete() }.getOrDefault(false)
                            if (deleted) Log.i(TAG, "удалён осиротевший .part: $name")
                        }
                    }
            }
        }
    }
}
