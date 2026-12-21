package ru.ytunblock.app

import android.app.Application
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.DeferredRepository
import ru.ytunblock.app.data.DownloadsRepository
import ru.ytunblock.app.data.SettingsRepository
import ru.ytunblock.app.diagnostics.DiagnosticsController
import ru.ytunblock.app.net.AppHttp
import ru.ytunblock.app.net.CookiesCheck
import ru.ytunblock.app.net.FeedController
import ru.ytunblock.app.net.InnerTubeClient
import ru.ytunblock.app.net.CommentsController
import ru.ytunblock.app.net.ReactionsController
import ru.ytunblock.app.net.StreamResolver
import ru.ytunblock.app.player.PlaybackController
import ru.ytunblock.app.util.Notifications
import ru.ytunblock.app.util.VpnProxy
import ru.ytunblock.app.util.YtdlpPatcher
import ru.ytunblock.app.net.Doh
import ru.ytunblock.app.updater.UpdateManager
import ru.ytunblock.app.vpn.VpnPrefs
import ru.ytunblock.app.vpn.VpnState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class YtApp : Application(), ImageLoaderFactory {

    lateinit var settings: SettingsRepository
        private set
    lateinit var deferred: DeferredRepository
        private set
    lateinit var downloads: DownloadsRepository
        private set
    lateinit var state: AppState
        private set
    lateinit var feeds: FeedController
        private set
    lateinit var client: InnerTubeClient
        private set
    lateinit var resolver: StreamResolver
        private set
    lateinit var playback: PlaybackController
        private set
    lateinit var reactions: ReactionsController
        private set
    lateinit var comments: CommentsController
        private set
    lateinit var diagnostics: DiagnosticsController
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineStarting = AtomicBoolean(false)
    private val dohProbing = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsRepository(this)
        deferred = DeferredRepository(File(filesDir, "deferred.json"))
        downloads = DownloadsRepository(File(filesDir, "downloads.json"))
        state = AppState(this)
        client = InnerTubeClient(
            cookiesProvider = { Cookies.toHeader(settings.settings.value.cookiesRaw).orEmpty() },
        )
        feeds = FeedController(
            client = client,
            settings = settings,
            scope = appScope,
            notify = { state.emit(it) },
        )
        reactions = ReactionsController(
            client = client,
            settings = settings,
            scope = appScope,
            notify = { state.emit(it) },
        )
        comments = CommentsController(
            client = client,
            settings = settings,
            scope = appScope,
            notify = { state.emit(it) },
        )
        resolver = StreamResolver(this, client)
        playback = PlaybackController(this, resolver)
        diagnostics = DiagnosticsController(this)
        VpnState.strategy.value = VpnPrefs.strategy(this)
        VpnState.autostart.value = VpnPrefs.autostart(this)
        VpnProxy.install()
        observeVpnProxy()
        refreshDohStatus(force = true)
        Notifications.createChannels(this)
        UpdateManager.install(this)
        // В web-сборке движок yt-dlp/ffmpeg нужен только как резерв для
        // плеера и загрузок — не тратим старт оболочки на Python. Нативные
        // сборки по-прежнему готовят движок сразу.
        if (!BuildConfig.WEB_SHELL) initEngine()
    }

    /**
     * Проверка DoH для экрана «Обход» и отчёта: провайдер, время и факт
     * подмены системного DNS. Не чаще раза в минуту, если не [force].
     */
    fun refreshDohStatus(force: Boolean = false) {
        val current = Doh.status.value
        if (!force && current != null &&
            System.currentTimeMillis() - current.checkedAt < DNS_RECHECK_MS
        ) {
            return
        }
        if (!dohProbing.compareAndSet(false, true)) return
        appScope.launch {
            try {
                Doh.probe(Doh.DEFAULT_HOST)
            } finally {
                dohProbing.set(false)
            }
        }
    }

    /**
     * Пока обход включён, запросы приложения идут в его SOCKS5, а не в tun:
     * так плеер, резолв и загрузки получают тот же обход без рекурсии.
     */
    private fun observeVpnProxy() {
        appScope.launch {
            var applied = -1
            while (true) {
                val port = VpnProxy.port()
                if (port != applied) {
                    applied = port
                    VpnProxy.applySystemProperties(port)
                }
                kotlinx.coroutines.delay(2_000)
            }
        }
    }

    /** Проверка cookies через главную страницу YouTube. Результат — в [AppState.cookieCheck]. */
    fun verifyCookies() {
        if (state.cookieCheck.value.running) return
        state.cookieCheck.value = CookieCheckState(running = true)
        appScope.launch {
            // Сначала проверяем сам youtubei — тот же путь, что у лент и плеера.
            val apiError = runCatching { client.browse("FEwhat_to_watch") }
                .exceptionOrNull()
                ?.message
                ?.takeIf { it.isNotBlank() }
            val result = CookiesCheck.run(settings.settings.value.cookiesRaw, apiError)
            state.cookieCheck.value = CookieCheckState(
                running = false,
                ok = result.ok,
                message = result.message,
                detail = result.detail,
            )
        }
    }

    fun initEngine() {
        if (state.engine.value.ready) return
        if (!engineStarting.compareAndSet(false, true)) return
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(this@YtApp)
                FFmpeg.getInstance().init(this@YtApp)
                YtdlpPatcher.applyIfNeeded(this@YtApp)
                // `version()` — чтение файла, а не запуск Python. Чтобы честно
                // измерить накладные расходы резервного пути, один раз
                // запускаем `python yt-dlp --version` и запоминаем время:
                // столько же тратит каждый вызов yt-dlp до начала извлечения.
                val probe = YoutubeDLRequest(emptyList<String>()).apply {
                    addOption("--version")
                }
                val started = System.nanoTime()
                val probeResponse = runCatching { YoutubeDL.getInstance().execute(probe) }
                val pythonStartMs = (System.nanoTime() - started) / 1_000_000
                val version = probeResponse.getOrNull()
                    ?.out
                    ?.trim()
                    ?.lineSequence()
                    ?.lastOrNull { it.isNotBlank() }
                    ?.takeIf { it.length < 64 }
                    ?: runCatching { YoutubeDL.getInstance().version(this@YtApp) }.getOrNull()
                Log.i(
                    TAG,
                    "движок yt-dlp готов, python-старт $pythonStartMs мс, " +
                        "версия ${version?.takeIf { it.isNotBlank() } ?: "неизвестна"}",
                )
                state.engine.value = EngineState(
                    ready = true,
                    error = null,
                    ytdlpVersion = version?.takeIf { it.isNotBlank() } ?: YtdlpPatcher.PATCH_VERSION,
                    pythonStartMs = pythonStartMs,
                )
            } catch (t: Throwable) {
                state.engine.value = EngineState(
                    ready = false,
                    error = t.message ?: t.javaClass.simpleName,
                )
            } finally {
                engineStarting.set(false)
            }
        }
    }

    /**
     * Coil тоже ходит через общий клиент: обложки i.ytimg.com резолвятся по DoH,
     * иначе при подменённом DNS превью оставались бы пустыми.
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(AppHttp.client)
        .crossfade(true)
        .build()

    companion object {
        lateinit var instance: YtApp
            private set

        private const val TAG = "YtApp"
        private const val DNS_RECHECK_MS = 60_000L
    }
}
