package ru.ytunblock.app.ui.web

import android.content.Context
import android.content.Intent
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.DeferredItem
import ru.ytunblock.app.data.DownloadStatus
import ru.ytunblock.app.download.DownloadService
import ru.ytunblock.app.util.YouTubeUrl
import ru.ytunblock.app.web.TunnelLog
import ru.ytunblock.app.web.WebPlayback
import ru.ytunblock.app.web.WebPrefs
import ru.ytunblock.app.web.WebTunnelController
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * Мост между m.youtube.com внутри WebView и нативным приложением.
 *
 * Все методы, вызываемые из JS, работают в фоновом потоке WebView и обязаны
 * возвращать только строку JSON — исключения наружу не выпускаем.
 */
class WebBridge(
    private val context: Context,
    private val webView: WebView,
) {

    /**
     * Действия уровня экрана (фоновый плеер). Activity реализует интерфейс
     * и регистрируется слабой ссылкой — мост не держит её жёстко.
     */
    interface BackgroundHandler {
        /**
         * true — команда принята; результат придёт из JS-колбэка.
         *
         * @param startPositionMs позиция со страницы из payload (0 — неизвестна).
         * @param auto запрос от страницы при уходе в фон (скрытие экрана,
         *        Home/onStop); страница всегда шлёт true, false оставлен для
         *        совместимости со старыми вызовами.
         */
        fun onBackgroundRequest(
            videoId: String,
            title: String?,
            channel: String?,
            startPositionMs: Long,
            auto: Boolean,
        ): Boolean
    }

    @Volatile
    private var backgroundHandler: WeakReference<BackgroundHandler>? = null

    fun setBackgroundHandler(handler: BackgroundHandler?) {
        backgroundHandler = handler?.let { WeakReference(it) }
    }

    /** Проверка обновлений из меню страницы (action `checkUpdate`). */
    interface UpdateHandler {
        fun onCheckUpdate()
    }

    @Volatile
    private var updateHandler: WeakReference<UpdateHandler>? = null

    fun setUpdateHandler(handler: UpdateHandler?) {
        updateHandler = handler?.let { WeakReference(it) }
    }

    private val app: YtApp get() = context.applicationContext as YtApp

    /** Недавние автозагрузки из «Отложенных»: защита от дублей до появления записи в репозитории. */
    private val recentAutoDeferred = ConcurrentHashMap<String, Long>()

    /** Сериализует проверку и постановку автозагрузки, чтобы два defer не создали дубль. */
    private val autoDeferredLock = Any()

    /** Первый запрос страницы: окружение, версия, состояние туннеля. */
    @JavascriptInterface
    fun hello(): String = try {
        JSONObject().apply {
            put("ok", true)
            put("version", BuildConfig.VERSION_NAME)
            put("tunnel", WebTunnelController.isRunning())
            put("httpPort", WebTunnelController.httpPort.value)
            put("signedIn", isSignedIn())
            put("autoDownloadDeferred", WebPrefs.autoDownloadDeferred(context))
            put("mode", "web")
        }.toString()
    } catch (t: Throwable) {
        fail(t)
    }

    /**
     * Единая точка действий страницы.
     *
     * Ожидаемый payload: {"videoId": "...", "url": "...", "title": "...",
     * "channel": "...", "message": "..."} — набор полей зависит от action.
     */
    @JavascriptInterface
    fun pageAction(action: String, payloadJson: String): String {
        val payload = parse(payloadJson)
        return try {
            when (action) {
                "background" -> {
                    val videoId = videoIdOf(payload)
                    if (videoId.isBlank()) {
                        TunnelLog.add("web", "фон: страница не передала videoId")
                        fail("не удалось определить видео")
                    } else {
                        val handler = backgroundHandler?.get()
                        when {
                            handler == null -> {
                                TunnelLog.add("web", "фон: оболочка недоступна")
                                fail("оболочка недоступна")
                            }
                            handler.onBackgroundRequest(
                                videoId,
                                payload.optString("title").takeIf { it.isNotBlank() },
                                payload.optString("channel").takeIf { it.isNotBlank() },
                                payload.optLong("positionMs", 0L).coerceAtLeast(0L),
                                payload.optBoolean("auto", false),
                            ) -> ok()
                            else -> {
                                TunnelLog.add("web", "фон: команда не принята")
                                fail("не удалось запустить воспроизведение")
                            }
                        }
                    }
                }

                "warm" -> {
                    WebPlayback.warm(videoIdOf(payload), settings().quality)
                    ok()
                }

                "defer" -> {
                    val videoId = videoIdOf(payload)
                    if (videoId.isBlank()) {
                        TunnelLog.add("web", "отложить: страница не передала videoId")
                        fail("не удалось определить видео")
                    } else {
                        val url = payload.optString("url")
                            .ifBlank { YouTubeUrl.watchUrl(videoId) }
                        val title = payload.optString("title")
                            .ifBlank { "Видео YouTube" }
                        app.deferred.add(
                            DeferredItem(
                                id = videoId,
                                url = url,
                                title = title,
                                addedAt = System.currentTimeMillis(),
                            ),
                        )
                        // Как на ПК: новое отложенное видео сразу ставится на
                        // скачивание, если автозагрузка включена (по умолчанию).
                        val auto = maybeAutoDownloadDeferred(videoId, url, title)
                        val existing = if (auto) null else app.downloads.findBlocking(videoId)
                        JSONObject().apply {
                            put("ok", true)
                            put("autoDownload", auto)
                            if (existing != null) {
                                put(
                                    "downloadState",
                                    if (existing.status == DownloadStatus.DONE) "done" else "active",
                                )
                            }
                        }.toString()
                    }
                }

                "download" -> {
                    val videoId = videoIdOf(payload)
                    if (videoId.isBlank()) {
                        TunnelLog.add("web", "загрузка: страница не передала videoId")
                        fail("не удалось определить видео")
                    } else {
                        val existing = app.downloads.findBlocking(videoId)
                        if (existing != null) {
                            val state = if (existing.status == DownloadStatus.DONE) "done" else "active"
                            TunnelLog.add(
                                "web",
                                "загрузка $videoId: уже ${if (state == "done") "скачано" else "в очереди/идёт"} — дубль не создаём",
                            )
                            JSONObject().apply {
                                put("ok", true)
                                put("state", state)
                                put("progress", (existing.progress.coerceIn(0f, 1f) * 100f).toDouble())
                            }.toString()
                        } else {
                            val url = payload.optString("url").ifBlank { YouTubeUrl.watchUrl(videoId) }
                            val title = payload.optString("title").takeIf { it.isNotBlank() }
                            val started = runCatching {
                                // Движок yt-dlp в web-сборке инициализируется лениво:
                                // загрузке он может понадобиться как резервный путь.
                                app.initEngine()
                                DownloadService.enqueue(
                                    context = context,
                                    url = url,
                                    title = title,
                                    quality = settings().quality,
                                )
                            }
                            if (started.isSuccess) {
                                JSONObject().apply {
                                    put("ok", true)
                                    put("state", "queued")
                                }.toString()
                            } else {
                                val message = started.exceptionOrNull()?.message
                                    ?: "не удалось запустить загрузку"
                                TunnelLog.add("web", "загрузка $videoId не поставлена: $message")
                                fail(message)
                            }
                        }
                    }
                }

                "downloadState" -> {
                    val videoId = videoIdOf(payload)
                    val item = if (videoId.isBlank()) null else app.downloads.latestForVideo(videoId)
                    JSONObject().apply {
                        put("ok", true)
                        put(
                            "state",
                            when (item?.status) {
                                DownloadStatus.QUEUED -> "queued"
                                DownloadStatus.RUNNING -> "running"
                                DownloadStatus.DONE -> "done"
                                DownloadStatus.ERROR -> "error"
                                DownloadStatus.CANCELED -> "canceled"
                                null -> "none"
                            },
                        )
                        put("progress", ((item?.progress ?: 0f).coerceIn(0f, 1f) * 100f).toDouble())
                        put("error", item?.error ?: JSONObject.NULL)
                    }.toString()
                }

                "getAutoDownloadDeferred" -> JSONObject().apply {
                    put("ok", true)
                    put("value", WebPrefs.autoDownloadDeferred(context))
                }.toString()

                "setAutoDownloadDeferred" -> {
                    val enabled = if (payload.has("value")) {
                        payload.optBoolean("value", true)
                    } else {
                        payload.optBoolean("enabled", true)
                    }
                    WebPrefs.setAutoDownloadDeferred(context, enabled)
                    TunnelLog.add(
                        "web",
                        "автозагрузка отложенных: ${if (enabled) "вкл" else "выкл"}",
                    )
                    JSONObject().apply {
                        put("ok", true)
                        put("value", enabled)
                    }.toString()
                }

                "isDeferred" -> {
                    val videoId = videoIdOf(payload)
                    if (videoId.isBlank()) value(false) else value(app.deferred.contains(videoId))
                }

                "isDownloaded" -> {
                    val videoId = videoIdOf(payload)
                    if (videoId.isBlank()) {
                        value(false)
                    } else {
                        // «Скачано» — только завершённая загрузка, а не ошибка/отмена.
                        value(
                            app.downloads.items.value.any {
                                it.videoId == videoId && it.status == DownloadStatus.DONE
                            },
                        )
                    }
                }

                "status" -> JSONObject().apply {
                    put("ok", true)
                    put("tunnel", WebTunnelController.isRunning())
                    put("httpPort", WebTunnelController.httpPort.value)
                    put("signedIn", isSignedIn())
                }.toString()

                "openDeferred" -> {
                    openLibrary(WebLibraryActivity.TAB_DEFERRED)
                    ok()
                }

                "openDownloads" -> {
                    openLibrary(WebLibraryActivity.TAB_DOWNLOADS)
                    ok()
                }

                "openSettings" -> {
                    openMain { putExtra(MainActivity.EXTRA_OPEN_SCREEN, "settings") }
                    ok()
                }

                "openDiagnostics" -> {
                    openMain { putExtra(MainActivity.EXTRA_OPEN_SCREEN, "diagnostics") }
                    ok()
                }

                "checkUpdate" -> {
                    val handler = updateHandler?.get()
                    if (handler == null) {
                        TunnelLog.add("web", "обновление: оболочка недоступна")
                        fail("оболочка недоступна")
                    } else {
                        handler.onCheckUpdate()
                        ok()
                    }
                }

                "playerState" -> WebPlayback.stateJson()

                "playPause" -> {
                    app.playback.togglePlay()
                    ok()
                }

                "stop" -> {
                    app.playback.stop()
                    ok()
                }

                "toast" -> {
                    val message = payload.optString("message").ifBlank { payload.optString("text") }
                    if (message.isNotBlank()) {
                        // JS-поток без Looper: тост ставим в очередь WebView.
                        webView.post {
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    ok()
                }

                else -> JSONObject().apply {
                    put("ok", false)
                    put("error", "unknown action")
                }.toString()
            }
        } catch (t: Throwable) {
            fail(t)
        }
    }

    /** Диагностика из JS. Секретов сюда попадать не должно. */
    @JavascriptInterface
    fun log(level: String, message: String) {
        Log.d(TAG, "[${level.take(8)}] ${message.take(2_000)}")
    }

    /** Задел: страница сообщила о смене URL. Полный адрес не пишем — только хост. */
    @JavascriptInterface
    fun onUrlChanged(url: String) {
        Log.d(TAG, "страница: ${hostOf(url)}")
    }

    /**
     * Kotlin → JS: состояние плеера.
     * Вызывается с главного потока, WebView уничтожается вместе с activity.
     */
    fun pushEvent(json: String) {
        if (json.isBlank()) return
        val quoted = JSONObject.quote(json)
        webView.post {
            if (!webView.isAttachedToWindow) return@post
            webView.evaluateJavascript(
                "window.YtuNativeEvent&&window.YtuNativeEvent($quoted)",
                null,
            )
        }
    }

    // ------------------------------------------------------------- helpers

    /**
     * Автозагрузка нового отложенного видео. Не ставит дубль, если это видео
     * уже скачивается или готово; ошибка/отмена не мешает новой попытке.
     * @return true — загрузка поставлена в очередь этим вызовом.
     */
    private fun maybeAutoDownloadDeferred(videoId: String, url: String, title: String): Boolean {
        if (!WebPrefs.autoDownloadDeferred(context)) {
            TunnelLog.add("web", "автозагрузка отложенного $videoId: выключена в настройках")
            return false
        }
        val now = System.currentTimeMillis()
        synchronized(autoDeferredLock) {
            val last = recentAutoDeferred[videoId]
            if (last != null && now - last < AUTO_DEFERRED_DEDUPE_MS) {
                TunnelLog.add("web", "автозагрузка отложенного $videoId: повтор пропущен")
                return false
            }
            // Единая проверка с ручной загрузкой: QUEUED/RUNNING/DONE не
            // дублируем, ERROR/CANCELED можно повторить.
            if (app.downloads.findBlocking(videoId) != null) {
                TunnelLog.add("web", "автозагрузка отложенного $videoId: уже есть в загрузках")
                return false
            }
            val quality = settings().quality
            // Движок yt-dlp — лениво, как в ручной загрузке: он резервный путь.
            // Метку ставим только после успешной постановки: при ошибке
            // повторная попытка не должна блокироваться на 10 секунд.
            val started = runCatching {
                app.initEngine()
                DownloadService.enqueue(
                    context = context,
                    url = url,
                    title = title,
                    quality = quality,
                )
            }
            if (started.isFailure) {
                recentAutoDeferred.remove(videoId)
                val message = started.exceptionOrNull()?.message ?: "неизвестная ошибка"
                TunnelLog.add("web", "автозагрузка отложенного $videoId не поставлена: $message")
                return false
            }
            recentAutoDeferred[videoId] = now
            if (recentAutoDeferred.size > 128) {
                recentAutoDeferred.entries.removeIf { now - it.value > AUTO_DEFERRED_DEDUPE_MS }
            }
            TunnelLog.add("web", "автозагрузка отложенного $videoId поставлена (${quality}p)")
            return true
        }
    }

    private fun settings() = app.settings.settings.value

    private fun currentCookies(): String = settings().cookiesRaw

    /**
     * Cookies из WebView (m.youtube.com): вход в аккаунт определяется по ним,
     * а не только по вручную вставленным cookies из настроек. Если WebView
     * cookies пусты/не содержат входа — остаётся прежняя проверка settings.
     */
    private fun isSignedIn(): Boolean {
        val web = runCatching {
            CookieManager.getInstance().getCookie(YOUTUBE_ORIGIN)
        }.getOrNull().orEmpty()
        if (web.isNotBlank() && Cookies.isSignedIn(web)) return true
        return Cookies.isSignedIn(currentCookies())
    }

    private fun videoIdOf(payload: JSONObject): String {
        val direct = payload.optString("videoId")
        if (direct.isNotBlank()) return direct
        return YouTubeUrl.extract(payload.optString("url"))?.videoId.orEmpty()
    }

    private fun parse(raw: String): JSONObject =
        runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrDefault(JSONObject())

    private fun openMain(configure: Intent.() -> Unit) {
        // В web-оболочке нативного UI нет: переходы в MainActivity не запускаем.
        if (BuildConfig.WEB_SHELL) {
            Log.d(TAG, "переход в нативный экран пропущен: активна web-оболочка")
            return
        }
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply(configure)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "не удалось открыть MainActivity: ${it.message}") }
    }

    /**
     * «Отложенные»/«Загрузки»: в web-сборке — собственный Compose-экран
     * поверх оболочки, в нативной — прежняя вкладка MainActivity.
     */
    private fun openLibrary(tab: String) {
        if (!BuildConfig.WEB_SHELL) {
            openMain { putExtra(MainActivity.EXTRA_OPEN_TAB, tab) }
            return
        }
        val appContext = context.applicationContext
        val intent = Intent(appContext, WebLibraryActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WebLibraryActivity.EXTRA_TAB, tab)
        runCatching { appContext.startActivity(intent) }
            .onFailure { Log.w(TAG, "не удалось открыть WebLibraryActivity: ${it.message}") }
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "—"

    private fun ok(): String = JSONObject().apply { put("ok", true) }.toString()

    private fun value(result: Boolean): String = JSONObject().apply {
        put("ok", true)
        put("value", result)
    }.toString()

    private fun fail(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
    }.toString()

    private fun fail(t: Throwable): String =
        fail(t.message ?: t.javaClass.simpleName)

    private companion object {
        const val TAG = "YtuWeb"
        const val YOUTUBE_ORIGIN = "https://www.youtube.com"
        const val AUTO_DEFERRED_DEDUPE_MS = 10_000L
    }
}
