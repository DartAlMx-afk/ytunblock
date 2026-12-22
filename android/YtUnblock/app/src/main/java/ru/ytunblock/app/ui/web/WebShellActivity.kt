package ru.ytunblock.app.ui.web

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.updater.UpdateManager
import ru.ytunblock.app.util.YouTubeUrl
import ru.ytunblock.app.web.TunnelLog
import ru.ytunblock.app.web.WebPlayback
import ru.ytunblock.app.web.WebPrefs
import ru.ytunblock.app.web.WebTunnelController
import java.util.concurrent.Executor

/**
 * Web-оболочка: m.youtube.com внутри WebView, весь трафик — через локальный
 * прокси обхода (WebTunnelController → WebTunnelService).
 *
 * Нативный интерфейс приложения не используется; кнопки сайта дергают
 * нативные действия через [WebBridge] (JavascriptInterface `YtuNative`).
 */
class WebShellActivity :
    Activity(),
    WebBridge.BackgroundHandler,
    WebBridge.UpdateHandler,
    WebPlayback.PageControl {

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var loadingView: TextView
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var fullscreenHost: FrameLayout

    private lateinit var errorBanner: FrameLayout
    private lateinit var errorBannerText: TextView
    private lateinit var logButton: TextView
    private lateinit var logOverlay: FrameLayout
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private var logJob: Job? = null
    /** Куда вернуть фокус с пульта после закрытия лога. */
    private var logFocusView: View? = null
    private var logReturnFocus: View? = null

    private lateinit var bridge: WebBridge

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainExecutor = Executor { runOnUiThread(it) }

    private var tunnelJob: Job? = null
    private var retryJob: Job? = null
    private var tunnelWatchJob: Job? = null
    private var eventsJob: Job? = null
    private var statusJob: Job? = null
    /** Отложенная пауза WebView после ухода в фон (см. onPause). */
    private var webPauseJob: Job? = null
    private var webPaused = false

    private var proxyApplied = false
    /** Идёт намеренный перезапуск туннеля — падение порта в это время не ошибка. */
    @Volatile
    private var retryInProgress = false
    /** Порт туннеля, 0 — ещё не готов. */
    private var port = 0
    private var startUrl: String = HOME_URL
    /** Ссылка из onNewIntent, пока прокси ещё не применён. */
    private var pendingJump: String? = null

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var injectedJs: String? = null
    private var injectLoaded = false
    /** inject.js уже отработал в текущем документе. */
    private var injectedForDocument = false
    /** Диагностика вьюпорта пишется один раз на документ. */
    private var viewportLogged = false
    /** Оболочка на экране: свернутая не должна дёргать JS. */
    private var pageVisible = false
    /** Активность на переднем плане (onResume…onPause): авто-фон не должен срабатывать в UI. */
    private var inForeground = false
    /** Нативный плеер запущен автоматически при уходе в фон — вернуть звук на страницу при возврате. */
    private var autoBackground = false

    private var lastBackAt = 0L
    private var lastProgress = 0
    /** Главный фрейм упал: onPageFinished не должен прятать баннер. */
    private var mainFrameFailed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        applySystemBars()
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        startUrl = urlFromIntent(intent)
        buildUi()
        applyWindowInsets()
        configureWebView()

        bridge = WebBridge(applicationContext, webView)
        bridge.setBackgroundHandler(this)
        bridge.setUpdateHandler(this)
        WebPlayback.setPageControl(this)
        // Интерфейс обязан быть добавлен до первой загрузки страницы.
        webView.addJavascriptInterface(bridge, "YtuNative")
        webView.webViewClient = shellClient
        webView.webChromeClient = shellChrome

        watchTunnelStatus()
        watchTunnelHealth()
        startTunnel()
        askNotificationPermission()
        // Автопроверка обновлений в фоне, не блокирует загрузку YouTube.
        UpdateManager.autoCheck(this)
    }

    /** Android 13+: без разрешения системные уведомления обхода и плеера скрыты. */
    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) return
        // Спрашиваем один раз, а не на каждом onCreate.
        val prefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIF_ASKED, false)) return
        var requested = false
        runCatching {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            requested = true
        }.onFailure {
            Log.d(TAG, "запрос POST_NOTIFICATIONS не отправлен: ${it.javaClass.simpleName}")
        }
        if (requested) prefs.edit().putBoolean(KEY_NOTIF_ASKED, true).apply()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = urlFromIntent(intent)
        // Обычный перезапуск без ссылки не должен сбрасывать ленту.
        if (target == HOME_URL && intent.data == null) return
        startUrl = target
        if (proxyApplied) webView.loadUrl(target) else pendingJump = target
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        WebPlayback.setAppInBackground(false)
        webPauseJob?.cancel()
        webPauseJob = null
        if (webPaused && ::webView.isInitialized) {
            runCatching { webView.onResume() }
            webPaused = false
        }
        startEventPump()
        // Страховка к visibilitychange: вернуть тикер страницы и снять латч
        // скрытия, если WebView не прислал событие visible.
        if (::webView.isInitialized) {
            webView.evaluateJavascript(ON_SHOWN_JS, null)
        }
        focusWebView()
        reconcileAutoBackground()
        // Вернулись из настроек разрешения на установку — доустановим скачанный APK.
        UpdateManager.onActivityResumed(this)
    }

    override fun onPause() {
        // В фоне не крутим опрос состояния плеера.
        val hidden = ::webView.isInitialized && !isFinishing && !isDestroyed
        pageVisible = false
        inForeground = false
        WebPlayback.setAppInBackground(true)
        eventsJob?.cancel()
        eventsJob = null
        // Авто-фон запускаем ДО любых пауз/очисток и до super.onPause(): пока
        // Activity ещё на переднем плане, JS и мост живы, а на Android 12
        // старт foreground-сервиса плеера разрешён. WebView.onPause() сразу
        // здесь не вызываем: он останавливает JS-таймеры страницы, и
        // __ytuOnHidden / BG_PAUSE_JS могут не успеть до старта плеера.
        if (hidden) runCatching { webView.evaluateJavascript(ON_HIDDEN_JS, null) }
        runCatching { CookieManager.getInstance().flush() }
        // Паузу WebView откладываем: даём ON_HIDDEN_JS и BG_PAUSE_JS отработать
        // в живом JS, затем останавливаем рендер/таймеры и отпускаем audio
        // focus Chromium. Он всё равно может кратко перезапросить фокус уже
        // после старта ExoPlayer — этот случай обрабатывает PlaybackService
        // (возврат фокуса при AUDIOFOCUS_LOSS в фоне). onResume отменяет
        // отложенную паузу или возобновляет WebView.
        webPauseJob?.cancel()
        webPauseJob = scope.launch {
            delay(WEB_PAUSE_DELAY_MS)
            webPauseJob = null
            if (!inForeground && !isFinishing && !isDestroyed && ::webView.isInitialized) {
                runCatching { webView.onPause() }
                webPaused = true
            }
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // Повторная страховка к visibilitychange и onPause: экран погас или
        // ушли в Home. JS идемпотентен (hiddenBgSent) и сам решает, играет ли
        // видео; при выходе (Back) не трогаем.
        if (::webView.isInitialized && !isFinishing && !isDestroyed) {
            runCatching { webView.evaluateJavascript(ON_HIDDEN_JS, null) }
        }
    }

    override fun onDestroy() {
        pageVisible = false
        WebPlayback.setAppInBackground(false)
        WebPlayback.setPageControl(null)
        if (::bridge.isInitialized) {
            bridge.setBackgroundHandler(null)
            bridge.setUpdateHandler(null)
        }
        tunnelJob?.cancel()
        retryJob?.cancel()
        tunnelWatchJob?.cancel()
        eventsJob?.cancel()
        statusJob?.cancel()
        logJob?.cancel()
        scope.cancel()
        clearProxy()
        hideFullscreen()
        runCatching {
            webView.removeJavascriptInterface("YtuNative")
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        handleBack()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(BG) }

        webView = WebView(this).apply {
            setBackgroundColor(BG)
            // Фокус с пульта/D-pad должен попадать в страницу, а не теряться на корне.
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(webView, frame())

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(ACCENT)
        }
        root.addView(progressBar, FrameLayout.LayoutParams(MATCH_PARENT, dp(3), Gravity.TOP))

        loadingView = TextView(this).apply {
            text = "Подключаем обход…"
            setTextColor(TEXT)
            textSize = 16f
            gravity = Gravity.CENTER
            setBackgroundColor(BG)
        }
        root.addView(loadingView, frame())

        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BG)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
        }
        errorText = TextView(this).apply {
            setTextColor(TEXT)
            textSize = 15f
            gravity = Gravity.CENTER
        }
        errorPanel.addView(errorText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        errorPanel.addView(
            Button(this).apply {
                text = "Повторить"
                setOnClickListener { retryTunnel() }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(20) },
        )
        // Постоянной кнопки «лог» поверх YouTube больше нет: лог и сброс стратегии
        // доступны с экрана ошибки туннеля и из баннера ошибки.
        errorPanel.addView(
            Button(this).apply {
                text = "Лог"
                setOnClickListener { openLog() }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) },
        )
        root.addView(errorPanel, frame())

        errorBanner = buildErrorBanner()
        root.addView(
            errorBanner,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
                topMargin = dp(8)
            },
        )

        // Маленькая кнопка диагностики: не мешает капсуле инъекции справа.
        // По умолчанию скрыта, чтобы не висеть поверх YouTube; лог открывается
        // кнопкой «Лог» в баннере ошибки и на экране ошибки туннеля (openLog).
        logButton = TextView(this).apply {
            text = "лог"
            textSize = 11f
            setTextColor(0xFFE9E9E9.toInt())
            gravity = Gravity.CENTER
            alpha = 0.55f
            visibility = View.GONE
            setBackground(roundBackground(0xFF15181C.toInt(), 18))
            setOnClickListener { openLog() }
        }
        root.addView(
            logButton,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(10)
                bottomMargin = dp(10)
            },
        )

        fullscreenHost = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        root.addView(fullscreenHost, frame())

        logOverlay = buildLogOverlay()
        root.addView(logOverlay, frame())

        setContentView(root)
    }

    // ---------------------------------------------------- системные панели

    /**
     * Тема задаёт прозрачные бары, а на API 35 edge-to-edge включается
     * принудительно. Возвращаем обычный режим и цвет фона: содержимое и
     * нативные элементы не должны уезжать под статус-бар и жесты.
     */
    @Suppress("DEPRECATION")
    private fun applySystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    /**
     * Страховка для API 35, где decor-fits игнорируется: раздаём insets
     * вручную. На старых версиях они приходят нулевыми и ничего не меняют.
     */
    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val left = maxOf(bars.left, cut.left)
            val top = maxOf(bars.top, cut.top)
            val right = maxOf(bars.right, cut.right)
            val bottom = maxOf(bars.bottom, cut.bottom)

            // Вьюпорт WebView — внутри безопасной зоны: поля, а не padding,
            // чтобы ширина вью оставалась ровно шириной вьюпорта.
            setFrameMargins(webView, left = left, top = top, right = right, bottom = bottom)

            setFrameMargins(progressBar, left = 0, top = top, right = 0, bottom = 0)
            setFrameMargins(
                errorBanner,
                left = left + dp(8),
                top = top + dp(8),
                right = right + dp(8),
                bottom = 0,
            )
            setFrameMargins(
                logButton,
                left = left + dp(10),
                top = 0,
                right = 0,
                bottom = bottom + dp(10),
            )
            logOverlay.setPadding(left, top, right, bottom)
            loadingView.setPadding(left, top, right, bottom)
            errorPanel.setPadding(
                dp(24) + left,
                dp(24) + top,
                dp(24) + right,
                dp(24) + bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun setFrameMargins(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.leftMargin == left && lp.topMargin == top &&
            lp.rightMargin == right && lp.bottomMargin == bottom
        ) {
            return
        }
        lp.leftMargin = left
        lp.topMargin = top
        lp.rightMargin = right
        lp.bottomMargin = bottom
        view.layoutParams = lp
    }

    // ---------------------------------------------------------- диагностика

    private fun buildErrorBanner(): FrameLayout {
        val banner = FrameLayout(this).apply {
            setBackgroundColor(0xF0101216.toInt())
            visibility = View.GONE
        }
        banner.addView(
            View(this).apply { setBackgroundColor(ACCENT) },
            FrameLayout.LayoutParams(dp(4), MATCH_PARENT),
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(4), dp(8))
        }
        errorBannerText = TextView(this).apply {
            setTextColor(0xFFFFE3E3.toInt())
            textSize = 12f
            maxLines = 3
            setLineSpacing(0f, 1.1f)
        }
        content.addView(
            errorBannerText,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        content.addView(bannerButton("Повторить") {
            hideErrorBanner()
            retryTunnel()
        })
        content.addView(bannerButton("Лог") { openLog() })
        banner.addView(
            content,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { leftMargin = dp(4) },
        )
        return banner
    }

    private fun bannerButton(text: String, action: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(0xFFFF7A7A.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { action() }
        }

    private fun buildLogOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(0xF0000000.toInt())
            visibility = View.GONE
            isClickable = true
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        overlay.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topBar.addView(
            TextView(this).apply {
                text = "Лог"
                setTextColor(TEXT)
                textSize = 13f
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        topBar.addView(barButton("Копировать") { copyLog() })
        topBar.addView(barButton("Очистить") {
            TunnelLog.clear()
            renderLog(scrollToBottom = true)
        })
        // Первая точка фокуса внутри оверлея для пульта/D-pad.
        val closeTop = barButton("Закрыть") { closeLog() }
        logFocusView = closeTop
        topBar.addView(closeTop)
        panel.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        logScroll = ScrollView(this).apply { isFillViewport = true }
        logText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10.5f
            setTextColor(0xFFD4D4D4.toInt())
            setLineSpacing(0f, 1.12f)
            setTextIsSelectable(true)
        }
        logScroll.addView(logText, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Стратегия подбирается при первом старте; кнопка — если провайдер
        // сменил поведение и сохранённая стратегия перестала работать.
        panel.addView(
            bottomButton("Сброс стратегии") { resetStrategy() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
        )

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        bottomBar.addView(
            bottomButton("Копировать") { copyLog() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(4) },
        )
        bottomBar.addView(
            bottomButton("Закрыть") { closeLog() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(4) },
        )
        panel.addView(
            bottomBar,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
        )
        return overlay
    }

    private fun barButton(text: String, action: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(0xFFFFD1D1.toInt())
            setPadding(dp(6), dp(8), dp(6), dp(8))
            setOnClickListener { action() }
        }

    private fun bottomButton(text: String, action: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(TEXT)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setBackground(roundBackground(0xFF20242A.toInt(), 10))
            setOnClickListener { action() }
        }

    private fun roundBackground(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun openLog() {
        if (logOverlay.visibility == View.VISIBLE) return
        logReturnFocus = currentFocus
        renderLog(scrollToBottom = true)
        logOverlay.visibility = View.VISIBLE
        // На TV фокус должен уйти внутрь оверлея, а не остаться на кнопке под ним.
        logFocusView?.requestFocus()
        logJob?.cancel()
        logJob = scope.launch {
            while (isActive) {
                delay(500)
                renderLog()
            }
        }
    }

    private fun closeLog() {
        logJob?.cancel()
        logJob = null
        logOverlay.visibility = View.GONE
        val back = logReturnFocus
        logReturnFocus = null
        if (back != null && back.isShown) back.requestFocus() else focusWebView()
    }

    /** Перерисовка раз в 500 мс; автоскролл — только если пользователь у низа. */
    private fun renderLog(scrollToBottom: Boolean = false) {
        val stickToBottom = scrollToBottom || isLogAtBottom()
        val text = TunnelLog.snapshot().joinToString("\n")
        if (logText.text?.toString() == text) return
        logText.text = text
        if (stickToBottom) logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun isLogAtBottom(): Boolean {
        val child = logScroll.getChildAt(0) ?: return true
        return logScroll.height + logScroll.scrollY >= child.height - dp(24)
    }

    private fun copyLog() {
        val text = TunnelLog.snapshot().joinToString("\n").ifBlank { "лог пуст" }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("YtUnblock", text))
        toast("Скопировано")
    }

    /**
     * Пока виден loadingView, показываем в нём статус сервиса: при первом
     * запуске там идёт «Подбираем стратегию N/6…». Подписка событийная —
     * без постоянного опроса по таймеру.
     */
    private fun watchTunnelStatus() {
        statusJob?.cancel()
        statusJob = scope.launch {
            WebTunnelController.status.collect { status ->
                renderLoadingStatus(status)
            }
        }
    }

    private fun renderLoadingStatus(statusRaw: String) {
        if (!::loadingView.isInitialized || loadingView.visibility != View.VISIBLE) return
        val status = statusRaw.trim()
        val text = if (status.isBlank() || status == "Выключено") {
            "Подключаем обход…"
        } else {
            "Подключаем обход…\n$status"
        }
        if (loadingView.text?.toString() != text) loadingView.text = text
    }

    /** Сбрасывает подобранную стратегию и перезапускает туннель с подбором. */
    private fun resetStrategy() {
        WebPrefs.clear(this)
        TunnelLog.add("web", "стратегия сброшена пользователем — перезапуск с подбором")
        toast("Стратегия сброшена, перезапуск")
        closeLog()
        retryTunnel()
    }

    private fun showErrorBanner(message: String) {
        errorBannerText.text = message
        errorBanner.visibility = View.VISIBLE
    }

    private fun hideErrorBanner() {
        errorBanner.visibility = View.GONE
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // HTTPS-страницы YouTube не должны грузить http-подресурсы.
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Ширина layout viewport = ширине WebView: без «широкого» вьюпорта
            // и overview-режима, которые давали планшетную вёрстку и зум.
            useWideViewPort = false
            loadWithOverviewMode = false
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = MOBILE_UA
        }
        // Зум «по умолчанию»: страница сама задаёт масштаб через viewport.
        webView.setInitialScale(0)
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
    }

    // -------------------------------------------------------------- tunnel

    private fun startTunnel() {
        port = 0
        retryInProgress = false
        showLoading(true)
        TunnelLog.add("web", "старт туннеля, ждём до ${TUNNEL_TIMEOUT_MS / 1000} с")
        TunnelLog.add(
            "web",
            "стратегия web: ${WebPrefs.strategyId(this) ?: "не подобрана (будет автоподбор)"}",
        )
        runCatching { WebTunnelController.start(this) }
            .onFailure {
                Log.w(TAG, "туннель не стартовал: ${it.message}")
                TunnelLog.add("web", "WebTunnelController.start: ${it.message ?: it.javaClass.simpleName}")
            }

        tunnelJob?.cancel()
        tunnelJob = scope.launch {
            // Ждём либо порт, либо явный отказ сервиса — не 60 секунд впустую.
            val result = withTimeoutOrNull(TUNNEL_TIMEOUT_MS) {
                combine(WebTunnelController.httpPort, WebTunnelController.status) { p, s ->
                    p to s
                }.first { (p, s) ->
                    p > 0 || s == "Ошибка" || s == "Выключено" || s.startsWith("остановлен")
                }
            }
            if (!isActive) return@launch
            val ready = result?.first ?: 0
            if (result == null || ready <= 0) {
                val status = result?.second?.trim().orEmpty()
                    .ifBlank { WebTunnelController.status.value.orEmpty().trim() }
                TunnelLog.add("web", "туннель не запустился: ${status.ifBlank { "таймаут" }}")
                val message = buildString {
                    if (result != null) {
                        append("Обход не запустился.")
                    } else {
                        append("Обход не запустился за ")
                        append(TUNNEL_TIMEOUT_MS / 1000)
                        append(" с.")
                    }
                    if (status.isNotBlank()) append('\n').append(status)
                }
                showError(message)
                return@launch
            }
            port = ready
            TunnelLog.add("web", "туннель готов, HTTP-прокси $ready")
            applyProxy(ready)
        }
    }

    private fun retryTunnel() {
        if (isFinishing || isDestroyed) return
        TunnelLog.add("web", "повтор: перезапуск туннеля")
        retryJob?.cancel()
        tunnelJob?.cancel()
        tunnelJob = null
        retryInProgress = true
        errorPanel.visibility = View.GONE
        showLoading(true)
        clearProxy()
        retryJob = scope.launch {
            runCatching { WebTunnelController.stop(this@WebShellActivity) }
            // Cleanup ciadpi/прокси может занять секунды: ждём финальный статус.
            withTimeoutOrNull(6_000) {
                WebTunnelController.status.first {
                    it == "Выключено" || it == "Ошибка" || it.startsWith("остановлен")
                }
            }
            if (!isActive) return@launch
            // Даём сервису завершиться: иначе start() уйдёт в экземпляр,
            // который уже останавливается.
            delay(700)
            if (!isActive || isFinishing || isDestroyed) return@launch
            startTunnel()
        }
    }

    /**
     * Следит за туннелем после успешного старта: если порт пропал (ciadpi умер
     * или сервис остановился), снимаем ProxyOverride и показываем ошибку с
     * кнопкой «Повторить», а не оставляем WebView на мёртвом порту.
     */
    private fun watchTunnelHealth() {
        tunnelWatchJob?.cancel()
        tunnelWatchJob = scope.launch {
            var hadPort = WebTunnelController.httpPort.value > 0
            WebTunnelController.httpPort.collect { p ->
                if (p > 0) {
                    hadPort = true
                    return@collect
                }
                if (!hadPort) return@collect
                hadPort = false
                if (isFinishing || isDestroyed) return@collect
                if (retryInProgress || retryJob?.isActive == true) return@collect
                val status = WebTunnelController.status.value.trim()
                TunnelLog.add(
                    "web",
                    "туннель остановился после старта (${status.ifBlank { "нет статуса" }})",
                )
                tunnelJob?.cancel()
                port = 0
                clearProxy()
                showError("Обход остановился: ${status.ifBlank { "неизвестная причина" }}")
            }
        }
    }

    private fun applyProxy(proxyPort: Int) {
        if (isFinishing || isDestroyed) return
        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        }.getOrDefault(false)
        if (!supported) {
            Log.w(TAG, "PROXY_OVERRIDE не поддерживается — открываю без прокси")
            TunnelLog.add("web", "PROXY_OVERRIDE не поддерживается — без прокси")
            loadStart()
            return
        }

        val config = ProxyConfig.Builder()
            .addProxyRule("127.0.0.1:$proxyPort")
            .addBypassRule("127.0.0.1")
            .build()

        val epoch = ++proxyEpoch
        proxyPending = true
        val listener = Runnable {
            onProxyOverrideResult(proxyPort, epoch, applied = true)
        }
        runCatching {
            ProxyController.getInstance().setProxyOverride(config, mainExecutor, listener)
        }.onFailure {
            Log.w(TAG, "прокси не включился: ${it.message}")
            TunnelLog.add("web", "прокси не включился: ${it.message ?: it.javaClass.simpleName}")
            onProxyOverrideResult(proxyPort, epoch, applied = false)
        }
    }

    /**
     * Колбэк ProxyController: результат мог прийти уже после clearProxy(),
     * нового applyProxy() или onDestroy(). Устаревший/мёртвый запрос не должен
     * оставлять процессный ProxyOverride включённым.
     */
    private fun onProxyOverrideResult(proxyPort: Int, epoch: Int, applied: Boolean) {
        if (epoch != proxyEpoch) {
            if (!proxyPending && !proxyAppliedGlobal) clearProxyOverrideNow()
            TunnelLog.add("web", "устаревший applyProxy (epoch=$epoch) проигнорирован")
            return
        }
        proxyPending = false
        if (!applied) {
            proxyApplied = false
            proxyAppliedGlobal = false
            TunnelLog.add("web", "прокси не включился — грузим без прокси")
            if (isFinishing || isDestroyed) return
            loadStart()
            return
        }
        if (isFinishing || isDestroyed) {
            proxyApplied = false
            proxyAppliedGlobal = false
            clearProxyOverrideNow()
            TunnelLog.add("web", "прокси применён к уничтоженной Activity — снят")
            return
        }
        proxyApplied = true
        proxyAppliedGlobal = true
        TunnelLog.add("web", "прокси применён: 127.0.0.1:$proxyPort")
        val target = pendingJump ?: startUrl
        pendingJump = null
        startUrl = target
        loadStart()
    }

    private fun clearProxyOverrideNow() {
        runCatching {
            ProxyController.getInstance()
                .clearProxyOverride(mainExecutor, Runnable { })
        }.onFailure {
            Log.w(TAG, "clearProxyOverride: ${it.message}")
        }
    }

    private fun clearProxy() {
        proxyEpoch++
        val hadProxy = proxyApplied || proxyPending || proxyAppliedGlobal
        proxyApplied = false
        proxyPending = false
        proxyAppliedGlobal = false
        if (!hadProxy) return
        TunnelLog.add("web", "прокси снят")
        clearProxyOverrideNow()
    }

    private fun loadStart() {
        // Прокси мог примениться уже после onDestroy — WebView тогда не трогаем.
        if (isDestroyed || isFinishing) return
        loadingView.visibility = View.GONE
        pendingJump = null
        TunnelLog.add("web", "loadUrl($startUrl)")
        runCatching { webView.loadUrl(startUrl) }
            .onFailure {
                TunnelLog.add("web", "loadUrl: ${it.message ?: it.javaClass.simpleName}")
                showError("Не удалось открыть страницу: ${it.message}")
            }
    }

    private fun showLoading(show: Boolean) {
        loadingView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            progressBar.visibility = View.GONE
            errorPanel.visibility = View.GONE
            renderLoadingStatus(WebTunnelController.status.value)
        }
    }

    private fun showError(message: String) {
        loadingView.visibility = View.GONE
        progressBar.visibility = View.GONE
        errorText.text = message.ifBlank { "Не удалось запустить обход." }
        errorPanel.visibility = View.VISIBLE
        TunnelLog.add("web", "показан экран ошибки: ${message.replace('\n', ' ').take(160)}")
    }

    // ------------------------------------------------------------- clients

    private val shellClient = object : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
        ): Boolean {
            val uri = request?.url ?: return false
            // Подгрузы iframe/скриптов не должны уходить во внешние приложения.
            if (!request.isForMainFrame) return false
            if (isInternal(uri)) return false
            return openExternal(uri.toString())
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            mainFrameFailed = false
            lastProgress = 0
            // Новый документ: инъекцию и диагностику вьюпорта делаем заново.
            injectedForDocument = false
            viewportLogged = false
            hideErrorBanner()
            TunnelLog.add("web", "onPageStarted ${shortUrl(url)}")
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            progressBar.visibility = View.GONE
            loadingView.visibility = View.GONE
            errorPanel.visibility = View.GONE
            TunnelLog.add(
                "web",
                "onPageFinished ${shortUrl(url)} progress=$lastProgress" +
                    if (mainFrameFailed) " (с ошибкой)" else "",
            )
            if (!mainFrameFailed) hideErrorBanner()
            val web = view ?: return
            logViewport(web)
            focusWebView()
            if (!injectedForDocument) inject(web, url)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            bridge.onUrlChanged(url.orEmpty())
            // SPA-переходы YouTube не вызывают onPageFinished — досылаем мост,
            // но только если в этом документе его ещё нет.
            view?.let { if (!injectedForDocument) inject(it, url) }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            val main = request?.isForMainFrame == true
            val code = error?.errorCode ?: 0
            val description = error?.description?.toString().orEmpty().ifBlank { "неизвестно" }
            TunnelLog.add(
                "web",
                "onReceivedError${if (main) " [main]" else ""} $code $description " +
                    "${shortUrl(request?.url?.toString())}",
            )
            if (main) {
                lastProgress = 0
                mainFrameFailed = true
                showErrorBanner("Ошибка: $description ($code)")
            }
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?,
        ) {
            if (request?.isForMainFrame == true) {
                TunnelLog.add(
                    "web",
                    "HTTP-ошибка ${errorResponse?.statusCode ?: 0} [main] " +
                        shortUrl(request.url?.toString()),
                )
            }
        }
    }

    private val shellChrome = object : WebChromeClient() {

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            lastProgress = newProgress
            progressBar.progress = newProgress
            progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?,
        ): Boolean {
            // target=_blank / popup: своего окна у оболочки нет — грузим тут же.
            val msg = resultMsg ?: return false
            val transport = msg.obj as? WebView.WebViewTransport ?: return false
            transport.webView = webView
            msg.sendToTarget()
            return true
        }

        override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
            if (view == null) return
            if (customView != null) {
                callback?.onCustomViewHidden()
                return
            }
            customView = view
            customViewCallback = callback
            webView.visibility = View.INVISIBLE
            progressBar.visibility = View.GONE
            fullscreenHost.addView(
                view,
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
            )
            fullscreenHost.visibility = View.VISIBLE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        override fun onHideCustomView() {
            hideFullscreen()
        }
    }

    private fun hideFullscreen() {
        val view = customView ?: return
        fullscreenHost.removeView(view)
        fullscreenHost.visibility = View.GONE
        if (::webView.isInitialized) webView.visibility = View.VISIBLE
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        runCatching { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // --------------------------------------------------------- фокус и клавиши

    /**
     * Возвращает фокус в WebView (пульт/D-pad, клавиатура). Если фокус уже
     * внутри страницы или открыт нативный оверлей/экран ошибки — не отбираем.
     */
    private fun focusWebView() {
        if (!::webView.isInitialized || isFinishing || isDestroyed) return
        if (webView.hasFocus()) return
        if (::logOverlay.isInitialized && logOverlay.visibility == View.VISIBLE) return
        if (::errorPanel.isInitialized && errorPanel.visibility == View.VISIBLE) return
        webView.requestFocus()
    }

    /**
     * Медиа-клавиши пульта/гарнитуры: пока нативный фоновый плеер активен,
     * управляют им; иначе уходят в WebView. D-pad, Enter и Back не перехватываем —
     * их штатно обрабатывает Chromium/WebView.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleMediaKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun handleMediaKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val toggle = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        val play = code == KeyEvent.KEYCODE_MEDIA_PLAY
        val pause = code == KeyEvent.KEYCODE_MEDIA_PAUSE
        if (!toggle && !play && !pause) return false
        if (!WebPlayback.isNativeActive()) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val playback = (application as? YtApp)?.playback ?: return false
            val controller = playback.connected.value
            when {
                toggle -> playback.togglePlay()
                play -> if (controller != null && !controller.isPlaying) playback.togglePlay()
                pause -> if (controller != null && controller.isPlaying) playback.togglePlay()
            }
        }
        // ACTION_UP тоже гасим, чтобы клавиша не сработала второй раз в странице.
        return true
    }

    // ------------------------------------------------------------- routing

    /** Домены, которые остаются внутри оболочки (иначе видео и вход сломаются). */
    private fun isInternal(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "https" && scheme != "http") return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty()

        if (host == "youtu.be") return true
        if (host == "youtube.com" || host.endsWith(".youtube.com")) return true
        if (host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")) return true
        if (host == "gstatic.com" || host.endsWith(".gstatic.com")) return true
        if (host == "googlevideo.com" || host.endsWith(".googlevideo.com")) return true
        if (host == "ytimg.com" || host.endsWith(".ytimg.com")) return true
        if (host == "ggpht.com" || host.endsWith(".ggpht.com")) return true
        if (host == "googleusercontent.com" || host.endsWith(".googleusercontent.com")) return true
        if (host == "googleapis.com" || host.endsWith(".googleapis.com")) return true
        if (host == "accounts.google.com" || host == "accounts.youtube.com") return true
        // google.com — только страницы входа, остальное (поиск, карты) — наружу.
        if (host == "google.com" || host.endsWith(".google.com")) {
            return path.startsWith("/accounts")
        }
        return false
    }

    private fun openExternal(url: String): Boolean {
        if (url.isBlank()) return false
        if (url.startsWith("about:", true) ||
            url.startsWith("javascript:", true) ||
            url.startsWith("data:", true)
        ) {
            return true
        }

        val fromIntentUri = url.startsWith("intent:", true)
        val parsed = if (fromIntentUri) {
            runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull()
        } else {
            runCatching { Intent(Intent.ACTION_VIEW, Uri.parse(url)) }.getOrNull()
        } ?: return false

        val fallbackUrl = if (fromIntentUri) {
            parsed.getStringExtra("browser_fallback_url")
        } else {
            null
        }

        // intent:-ссылки из страницы — только безопасный неявный BROWSABLE-просмотр:
        // без явного компонента/пакета/селектора и только разрешённые схемы.
        val data = parsed.data
        val scheme = data?.scheme?.lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "mailto" && scheme != "tel") {
            Log.w(TAG, "внешняя ссылка отклонена: схема ${scheme ?: "нет"}")
            TunnelLog.add("web", "внешняя ссылка отклонена: схема ${scheme ?: "нет"}")
            return true
        }

        val intent = Intent(Intent.ACTION_VIEW, data).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            component = null
            selector = null
            `package` = null
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (fromIntentUri) {
                // Дополнительные extras из intent: не переносим — только просмотр URL.
                replaceExtras(android.os.Bundle())
            }
        }

        return try {
            startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            if (!fallbackUrl.isNullOrBlank()) {
                openExternal(fallbackUrl)
            } else {
                toast("Нет приложения для этой ссылки")
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "внешняя ссылка не открылась: ${t.javaClass.simpleName}")
            true
        }
    }

    private fun toast(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    private fun handleBack() {
        // На API 33+ возможен и callback, и onBackPressed — гасим дубль.
        val now = SystemClock.uptimeMillis()
        if (now - lastBackAt < 250) return
        lastBackAt = now

        // Сначала закрываем диагностический оверлей, он выше всего остального.
        if (::logOverlay.isInitialized && logOverlay.visibility == View.VISIBLE) {
            closeLog()
            return
        }
        if (customView != null) {
            shellChrome.onHideCustomView()
            return
        }
        if (!::webView.isInitialized) {
            finish()
            return
        }
        // Сначала пробуем закрыть панель внутри страницы. JS отвечает "true",
        // если панель была открыта; иначе — обычный переход назад.
        webView.evaluateJavascript(
            "(function(){try{return !!(window.YtuClosePanel&&window.YtuClosePanel())}catch(e){return false}})()",
        ) { result ->
            if (result == "true") return@evaluateJavascript
            if (webView.canGoBack()) webView.goBack() else finish()
        }
    }

    // ------------------------------------------------------------ js bridge

    private fun inject(view: WebView, url: String?) {
        if (injectedForDocument) return
        if (url == null || !url.startsWith("http")) return
        val script = injectScript() ?: return
        injectedForDocument = true
        val wrapped = "try{\n$script\n}catch(e){console.warn('YtuInject: '+e)}"
        view.evaluateJavascript(wrapped, null)
    }

    private fun injectScript(): String? {
        if (!injectLoaded) {
            injectLoaded = true
            injectedJs = runCatching {
                assets.open(INJECT_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull()
            if (injectedJs == null) {
                Log.i(TAG, "assets/web/inject.js отсутствует — инъекция пока пропущена")
            }
        }
        return injectedJs
    }

    /** Диагностика вьюпорта: одна строка в лог на документ (проверка на устройстве). */
    private fun logViewport(view: WebView) {
        if (viewportLogged) return
        viewportLogged = true
        view.evaluateJavascript(VIEWPORT_JS) { raw ->
            val text = decodeJsString(raw).orEmpty().trim()
            if (text.isNotEmpty()) TunnelLog.add("web", "viewport: $text")
        }
    }

    private fun startEventPump() {
        pageVisible = true
        if (eventsJob?.isActive == true) return
        eventsJob = scope.launch {
            var last = ""
            while (isActive) {
                val json = runCatching { WebPlayback.stateJson() }.getOrDefault("")
                if (json.isNotBlank() && json != last) {
                    last = json
                    // Свернутая оболочка состояние помнит, но JS не дёргает.
                    if (pageVisible && !isFinishing && !isDestroyed) bridge.pushEvent(json)
                }
                delay(1_000)
            }
        }
    }

    // ------------------------------------------------------------ «Фон»

    /**
     * Запрос «Фон» из страницы: сначала пауза и снятие позиции со страницы,
     * затем нативный плеер с этой позиции.
     *
     * @param startPositionMs позиция из payload JS (DOM-позиция важнее; 0 — неизвестна).
     * @param auto true — страница сама уходит в фон (экран погас / Home / onStop);
     *        false оставлен для совместимости со старыми вызовами.
     * @return true — команда принята; итог придёт из JS-колбэка.
     */
    override fun onBackgroundRequest(
        videoId: String,
        title: String?,
        channel: String?,
        startPositionMs: Long,
        auto: Boolean,
    ): Boolean {
        if (videoId.isBlank() || isFinishing || isDestroyed) return false
        // Авто-запрос поверх уже работающего нативного плеера (например,
        // повторный onStop) ничего не переключает: страница уже на паузе/mute.
        if (auto && WebPlayback.isNativeActive()) {
            TunnelLog.add("web", "фон(авто): нативный плеер уже активен — пропуск")
            return true
        }
        val posted = webView.post {
            if (isFinishing || isDestroyed) return@post
            webView.evaluateJavascript(BG_PAUSE_JS) { raw ->
                val data = parseJsJson(raw)
                if (data?.optBoolean("ok") != true) {
                    TunnelLog.add("web", "фон: на странице нет <video>")
                    if (!auto) toast("Фон: на странице нет видео")
                    return@evaluateJavascript
                }
                if (auto) {
                    if (WebPlayback.isNativeActive()) {
                        TunnelLog.add("web", "фон(авто): нативный плеер уже активен — пропуск")
                        return@evaluateJavascript
                    }
                    // Пока страница отвечала, пользователь уже вернулся в приложение.
                    if (inForeground) {
                        TunnelLog.add("web", "фон(авто): запрос устарел (снова в приложении)")
                        resumePageVideo()
                        return@evaluateJavascript
                    }
                }
                var position = data.optLong("positionMs", 0L).coerceAtLeast(0L)
                // DOM не отдал позицию — берём присланную страницей из payload.
                if (position <= 0L && startPositionMs > 0L) position = startPositionMs
                // Флаг нужен только для совместимости: из страницы приходит auto=true.
                if (!auto) autoBackground = false
                if (!WebPlayback.play(this, videoId, title, channel, position)) {
                    TunnelLog.add("web", "фон: плеер не принял команду (auto=$auto)")
                    if (auto) {
                        autoBackground = false
                    } else {
                        toast("Фон: не удалось запустить плеер")
                    }
                    // Страница уже на паузе и замьючена BG_PAUSE_JS — возвращаем ей звук.
                    resumePageVideo()
                    return@evaluateJavascript
                }
                if (auto) {
                    autoBackground = true
                    TunnelLog.add("web", "фон(авто): нативный плеер запущен с $position мс")
                }
            }
        }
        if (!posted) TunnelLog.add("web", "фон: WebView недоступен")
        return posted
    }

    /**
     * Возврат в приложение при активном нативном фоне — неважно, авто это
     * (экран погас / уход) или локальное воспроизведение из библиотеки.
     * Страница в этот момент стоит на паузе и замьючена, звук идёт из нативного плеера: просим
     * страницу продолжить видео с его позиции. JS вернул true — нативный
     * плеер останавливаем; false — он играет дальше (двойного звука нет).
     * Если нативный плеер не активен (на старте — Idle), ничего не делаем.
     * Если же авто-фон успел запуститься и завершился в фоне, возвращаем
     * странице звук: она осталась на паузе и замьючена BG_PAUSE_JS.
     */
    private fun reconcileAutoBackground() {
        if (!WebPlayback.isNativeActive()) {
            if (autoBackground) {
                autoBackground = false
                TunnelLog.add("web", "фон: нативный плеер не активен, страница возобновлена")
                resumePageVideo()
            }
            return
        }
        if (!::webView.isInitialized) return
        val manual = !autoBackground
        val position = WebPlayback.currentPositionMs()
        val js = "(function(){try{return !!(window.__ytuResumeFromBackground&&" +
            "window.__ytuResumeFromBackground($position,true))}catch(e){return false}})()"
        TunnelLog.add(
            "web",
            "фон: возврат в приложение (${if (manual) "ручной" else "авто"}), позиция $position мс",
        )
        webView.post {
            if (isFinishing || isDestroyed) return@post
            webView.evaluateJavascript(js) { raw ->
                if (raw == "true") {
                    if (inForeground) {
                        runCatching { YtApp.instance.playback.stop() }
                        autoBackground = false
                        TunnelLog.add("web", "фон: страница продолжила, нативный плеер остановлен")
                    } else {
                        // Пока страница отвечала, снова ушли в фон: оставляем нативный
                        // звук, а страницу опять ставим на паузу и mute.
                        webView.evaluateJavascript(BG_PAUSE_JS, null)
                    }
                } else {
                    TunnelLog.add("web", "фон: страница не продолжила — остаётся нативный плеер")
                }
            }
        }
    }

    /** Ручная проверка обновлений из меню страницы (JS action `checkUpdate`). */
    override fun onCheckUpdate() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            UpdateManager.checkAndPrompt(this, manual = true)
        }
    }

    /** Ошибка нативного плеера: возвращаем видео на странице (mute → off, play). */
    override fun resumePageVideo() {
        if (isFinishing || isDestroyed || !::webView.isInitialized) return
        webView.post { webView.evaluateJavascript(BG_RESUME_JS, null) }
    }

    private fun parseJsJson(raw: String?): JSONObject? {
        val text = decodeJsString(raw) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /** evaluateJavascript отдаёт JS-строку JSON-литералом — снимаем кавычки. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return when (val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()) {
            is String -> value
            is JSONObject -> value.toString()
            else -> null
        }
    }

    // -------------------------------------------------------------- intent

    private fun urlFromIntent(intent: Intent?): String {
        val raw = intent?.dataString ?: return HOME_URL
        val link = YouTubeUrl.extract(raw)
        if (link != null) return "https://m.youtube.com/watch?v=${link.videoId}"
        // Ссылка на канал/плейлист — открываем как есть, если домен свой.
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        if (uri != null && isInternal(uri)) return raw
        return HOME_URL
    }

    /** URL без query: строки лога короче, параметры не нужны. */
    private fun shortUrl(url: String?): String {
        val text = url?.trim().orEmpty()
        if (text.isEmpty()) return "—"
        val cut = text.indexOf('?')
        val base = if (cut > 0) text.substring(0, cut) else text
        return if (base.length > 90) base.take(87) + "…" else base
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun frame(): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)

    private companion object {
        const val TAG = "YtuWebShell"
        const val HOME_URL = "https://m.youtube.com"
        const val INJECT_ASSET = "web/inject.js"
        /** Первый запуск включает подбор стратегии (до 40 с) + старт ciadpi. */
        const val TUNNEL_TIMEOUT_MS = 60_000L

        /** Задержка webView.onPause() после onPause: JS успевает отправить авто-фон. */
        const val WEB_PAUSE_DELAY_MS = 350L

        /** Мобильный Chrome: по UA с "; wv" YouTube отдаёт урезанную страницу. */
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        /** Пауза страницы + позиция для нативного плеера (ответ — JSON-строка). */
        const val BG_PAUSE_JS =
            "(function(){var v=document.querySelector('video');if(!v)return '{\"ok\":false}';" +
                "var t=Math.round((v.currentTime||0)*1000);try{v.pause();}catch(e){}" +
                "var all=document.querySelectorAll('video');for(var i=0;i<all.length;i++)" +
                "{try{all[i].muted=true;}catch(e){}}" +
                "return JSON.stringify({ok:true,positionMs:t});})()"

        // Страховка к visibilitychange: экран погас или ушли в Home (вызывается
        // из onPause до пауз WebView и повторно из onStop). JS сам проверяет,
        // реально ли играет видео, и один раз просит авто-фон.
        const val ON_HIDDEN_JS =
            "(function(){try{window.__ytuOnHidden&&window.__ytuOnHidden()}catch(e){}})()"

        // Страховка к visibilitychange visible при возврате в приложение.
        const val ON_SHOWN_JS =
            "(function(){try{window.__ytuOnShown&&window.__ytuOnShown()}catch(e){}})()"

        /** Код запроса POST_NOTIFICATIONS в WebShellActivity. */
        const val REQUEST_NOTIFICATIONS = 2001

        /** Локальные настройки UI оболочки (не путать с WebPrefs стратегии). */
        const val UI_PREFS = "web_shell_ui"
        const val KEY_NOTIF_ASKED = "notification_permission_asked"

        // Process-wide состояние ProxyController: доступ только с main-потока.
        private var proxyEpoch = 0
        private var proxyPending = false
        private var proxyAppliedGlobal = false

        /** Возврат на страницу при ошибке нативного плеера. */
        const val BG_RESUME_JS =
            "(function(){var all=document.querySelectorAll('video');" +
                "for(var i=0;i<all.length;i++){try{all[i].muted=false;}catch(e){}}" +
                "var v=document.querySelector('video');" +
                "if(v){try{v.play();}catch(e){}}return true;})()"

        const val VIEWPORT_JS =
            "(function(){try{var vv=window.visualViewport;" +
                "return 'innerWidth='+window.innerWidth+', dpr='+window.devicePixelRatio+" +
                "', visualViewport.scale='+(vv?vv.scale:0)+', scrollWidth='+" +
                "document.documentElement.scrollWidth;}catch(e){return 'error: '+e}})()"

        val BG = 0xFF0B0D10.toInt()
        val TEXT = 0xFFF1F1F1.toInt()
        val ACCENT = 0xFFFF3D3D.toInt()
    }
}
