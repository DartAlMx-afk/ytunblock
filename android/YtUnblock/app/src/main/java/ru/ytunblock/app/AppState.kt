package ru.ytunblock.app

import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import ru.ytunblock.app.data.IncomingLink
import ru.ytunblock.app.util.YouTubeUrl
import java.io.File

data class EngineState(
    val ready: Boolean = false,
    val error: String? = null,
    val ytdlpVersion: String? = null,
    /** Сколько занял запуск `python yt-dlp --version` — накладные расходы yt-dlp. */
    val pythonStartMs: Long = 0,
)

/** Состояние кнопки «Проверить cookies» на экране настроек. */
data class CookieCheckState(
    val running: Boolean = false,
    val ok: Boolean? = null,
    val message: String? = null,
    val detail: String? = null,
)

class AppState(private val app: YtApp) {

    /** Ссылка, которую надо показать на экране «Скачать / Отложить». */
    val incoming = MutableStateFlow<IncomingLink?>(null)

    /** Локальный видеофайл, открытый через ACTION_VIEW (file://). */
    val localVideo = MutableStateFlow<Uri?>(null)

    /** id отложенного, про который надо спросить после возврата из YouTube. */
    val pendingPrompt = MutableStateFlow<String?>(null)

    val engine = MutableStateFlow(EngineState())

    /** Результат проверки cookies на экране настроек. */
    val cookieCheck = MutableStateFlow(CookieCheckState())

    /** Сообщения для snackbar. */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Запрос перейти на вкладку (например, из уведомления). */
    val requestedTab = MutableStateFlow<String?>(null)

    /**
     * URL для проверки извлечения cookies во встроенном WebView.
     * null — обычный вход через Google; адрес задаётся только отладочным extra.
     */
    val loginTestUrl = MutableStateFlow<String?>(null)

    /** Отладочный videoId: сразу открыть комментарии, не открывая плеер. */
    val debugCommentsVideo = MutableStateFlow<String?>(null)

    fun handleIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val data = intent.data
        if (intent.action == Intent.ACTION_VIEW && data != null && isLocalVideo(data, intent.type)) {
            localVideo.value = data
            incoming.value = null
            return true
        }
        val raw = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        return handleRawText(raw)
    }

    private fun isLocalVideo(uri: Uri, mimeType: String?): Boolean {
        // Другие приложения делятся файлами через content:// — это штатный путь.
        if (uri.scheme == "content") {
            return mimeType?.startsWith("video/") == true
        }
        if (uri.scheme != "file") return false
        val name = uri.lastPathSegment ?: return false
        return File(name).extension.lowercase() in VIDEO_EXTENSIONS
    }

    fun handleRawText(raw: String?): Boolean {
        val link = YouTubeUrl.extract(raw)
        if (link == null) {
            if (!raw.isNullOrBlank()) emit("Не удалось найти ссылку на видео YouTube")
            return false
        }
        incoming.value = link
        return true
    }

    fun dismissIncoming() {
        incoming.value = null
    }

    fun dismissLocalVideo() {
        localVideo.value = null
    }

    fun openInYouTube(videoId: String) {
        app.settings.setPendingDeferred(videoId, System.currentTimeMillis())
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(YouTubeUrl.watchUrl(videoId)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(intent) }
            .onFailure {
                app.settings.clearPendingDeferred()
                emit("Не удалось открыть YouTube на этом устройстве")
            }
    }

    /**
     * Вызывается из Activity.onResume. Если пользователь только что уходил в YouTube
     * по кнопке «Открыть», предлагаем убрать видео из отложенных.
     */
    fun onReturnToApp() {
        val id = app.settings.pendingDeferredId ?: return
        val openedAt = app.settings.pendingOpenedAt
        val elapsed = System.currentTimeMillis() - openedAt
        if (elapsed < 1500) return
        if (elapsed > 6 * 60 * 60 * 1000L || !app.deferred.contains(id)) {
            app.settings.clearPendingDeferred()
            return
        }
        pendingPrompt.value = id
    }

    fun answerPrompt(remove: Boolean) {
        val id = pendingPrompt.value
        pendingPrompt.value = null
        app.settings.clearPendingDeferred()
        if (remove && id != null) {
            app.deferred.remove(id)
            emit("Убрано из отложенных")
        }
    }

    fun emit(message: String) {
        messages.tryEmit(message)
    }

    private companion object {
        val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4v", "3gp")
    }
}
