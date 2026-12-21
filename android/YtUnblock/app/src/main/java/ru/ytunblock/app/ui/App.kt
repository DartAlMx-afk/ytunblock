package ru.ytunblock.app.ui

import android.app.Activity
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.DeferredItem
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.download.DownloadService
import ru.ytunblock.app.net.LibraryFeed
import ru.ytunblock.app.net.Doh
import ru.ytunblock.app.net.ReactionState
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.components.CommentsSheet
import ru.ytunblock.app.ui.components.MiniPlayer
import ru.ytunblock.app.ui.components.VideoSheet
import ru.ytunblock.app.ui.screens.ChannelScreen
import ru.ytunblock.app.ui.screens.DiagnosticsScreen
import ru.ytunblock.app.ui.screens.HomeScreen
import ru.ytunblock.app.ui.screens.IncomingScreen
import ru.ytunblock.app.ui.screens.LibraryScreen
import ru.ytunblock.app.ui.screens.LibrarySection
import ru.ytunblock.app.ui.screens.LoginWebViewScreen
import ru.ytunblock.app.ui.screens.OnboardingScreen
import ru.ytunblock.app.ui.screens.PlayerScreen
import ru.ytunblock.app.ui.screens.SearchScreen
import ru.ytunblock.app.ui.screens.SettingsScreen
import ru.ytunblock.app.ui.screens.VpnScreen
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.vpn.VpnState
import java.io.File

enum class Tab(val label: String, val icon: ImageVector) {
    HOME("Главная", AppIcons.Home),
    SEARCH("Поиск", AppIcons.Search),
    LIBRARY("Библиотека", AppIcons.Library),
}

/** Экраны, которые открываются поверх нижней навигации. */
private enum class Overlay { VPN, SETTINGS, LOGIN, DIAGNOSTICS }

@Composable
fun YtUnblockApp(
    app: YtApp,
    onToggleVpn: () -> Unit,
    onSelectVpnStrategy: (String) -> Unit,
    onVpnAutostart: (Boolean) -> Unit,
) {
    val settings by app.settings.settings.collectAsStateWithLifecycle()
    val deferred by app.deferred.items.collectAsStateWithLifecycle()
    val downloads by app.downloads.items.collectAsStateWithLifecycle()
    val incoming by app.state.incoming.collectAsStateWithLifecycle()
    val localVideo by app.state.localVideo.collectAsStateWithLifecycle()
    val pendingPrompt by app.state.pendingPrompt.collectAsStateWithLifecycle()
    val engine by app.state.engine.collectAsStateWithLifecycle()
    val cookieCheck by app.state.cookieCheck.collectAsStateWithLifecycle()
    val requestedTab by app.state.requestedTab.collectAsStateWithLifecycle()
    val loginTestUrl by app.state.loginTestUrl.collectAsStateWithLifecycle()
    val diagnosticsState by app.diagnostics.state.collectAsStateWithLifecycle()

    val nowPlaying by app.playback.now.collectAsStateWithLifecycle()
    val playState by app.playback.state.collectAsStateWithLifecycle()
    val mediaController by app.playback.connected.collectAsStateWithLifecycle()

    val homeFeed by app.feeds.home.collectAsStateWithLifecycle()
    val searchFeed by app.feeds.search.collectAsStateWithLifecycle()
    val channelFeed by app.feeds.channel.collectAsStateWithLifecycle()
    val libraryFeeds by app.feeds.library.collectAsStateWithLifecycle()
    val playlistFeed by app.feeds.playlists.collectAsStateWithLifecycle()

    val reactions by app.reactions.states.collectAsStateWithLifecycle()
    val commentsState by app.comments.state.collectAsStateWithLifecycle()

    val vpnRunning by VpnState.running.collectAsStateWithLifecycle()
    val vpnStatus by VpnState.statusText.collectAsStateWithLifecycle()
    val vpnStats by VpnState.stats.collectAsStateWithLifecycle()
    val vpnPort by VpnState.socksPort.collectAsStateWithLifecycle()
    val vpnStrategy by VpnState.strategy.collectAsStateWithLifecycle()
    val vpnAutostart by VpnState.autostart.collectAsStateWithLifecycle()
    val vpnLogs by VpnState.logs.collectAsStateWithLifecycle()
    val dohStatus by Doh.status.collectAsStateWithLifecycle()

    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var librarySection by rememberSaveable { mutableStateOf(LibrarySection.SUBSCRIPTIONS) }
    var overlay by rememberSaveable { mutableStateOf<Overlay?>(null) }
    var channelId by rememberSaveable { mutableStateOf<String?>(null) }
    var channelTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    var sheetVideo by remember { mutableStateOf<YtVideo?>(null) }
    var commentsVideoId by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    // Онбординг показывается один раз; повторно — из настроек.
    var showOnboarding by rememberSaveable { mutableStateOf(!app.settings.onboardingDone) }
    // «Проверка» помнит, откуда её открыли, чтобы «Назад» вернул туда же.
    var diagnosticsFromSettings by rememberSaveable { mutableStateOf(false) }

    // Запуск из web-оболочки: EXTRA_OPEN_SCREEN сразу открывает нужный экран.
    // Слушаем ON_RESUME — так срабатывает и повторный intent у singleTask-activity.
    val hostActivity = LocalContext.current as? Activity
    var openScreen by remember { mutableStateOf<String?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(hostActivity, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && openScreen == null) {
                openScreen = hostActivity?.intent?.getStringExtra(MainActivity.EXTRA_OPEN_SCREEN)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(openScreen) {
        val screen = openScreen ?: return@LaunchedEffect
        when (screen) {
            "settings" -> overlay = Overlay.SETTINGS
            "diagnostics" -> {
                diagnosticsFromSettings = false
                overlay = Overlay.DIAGNOSTICS
            }
        }
        // Extra одноразовый: иначе каждый возврат в приложение открывал бы экран снова.
        hostActivity?.intent?.removeExtra(MainActivity.EXTRA_OPEN_SCREEN)
        openScreen = null
    }

    if (showOnboarding) {
        OnboardingScreen(
            onDone = {
                app.settings.onboardingDone = true
                showOnboarding = false
            },
            modifier = Modifier.fillMaxSize(),
        )
        return
    }

    val deferredIds = remember(deferred) { deferred.map { it.id }.toSet() }
    val signedIn = Cookies.isSignedIn(settings.cookiesRaw)
    val canReact = signedIn || settings.demoMode

    LaunchedEffect(Unit) {
        app.state.messages.collect { message -> snackbarHostState.showSnackbar(message) }
    }

    LaunchedEffect(Unit) {
        app.feeds.ensureHome()
    }

    LaunchedEffect(tab) {
        if (tab == Tab.HOME) app.feeds.ensureHome()
    }

    // Библиотека грузит только открытую вкладку: подписки/история/плейлисты.
    LaunchedEffect(tab, librarySection) {
        if (tab != Tab.LIBRARY) return@LaunchedEffect
        when (librarySection) {
            LibrarySection.SUBSCRIPTIONS -> app.feeds.ensureLibrary(LibraryFeed.SUBSCRIPTIONS)
            LibrarySection.HISTORY -> app.feeds.ensureLibrary(LibraryFeed.HISTORY)
            LibrarySection.PLAYLISTS -> app.feeds.ensurePlaylists()
            else -> Unit
        }
    }

    // После восстановления процесса открытый канал нужно загрузить заново.
    LaunchedEffect(channelId) {
        val id = channelId ?: return@LaunchedEffect
        val loaded = app.feeds.channel.value.channel?.id
        if (loaded != id) app.feeds.openChannel(id, channelTitle)
    }

    // Комментарии открываются из листа карточки и из плеера.
    LaunchedEffect(commentsVideoId) {
        commentsVideoId?.let { app.comments.open(it) }
    }

    // Отладочный videoId: открыть комментарии без плеера и ленты.
    val debugComments by app.state.debugCommentsVideo.collectAsStateWithLifecycle()
    LaunchedEffect(debugComments) {
        val id = debugComments ?: return@LaunchedEffect
        commentsVideoId = id
        app.state.debugCommentsVideo.value = null
    }

    // Отладочный URL из adb сразу открывает экран входа в тестовом режиме.
    LaunchedEffect(loginTestUrl) {
        if (loginTestUrl != null) overlay = Overlay.LOGIN
    }

    LaunchedEffect(requestedTab) {
        when (requestedTab) {
            "vpn" -> overlay = Overlay.VPN
            "settings" -> overlay = Overlay.SETTINGS
            "downloads" -> {
                librarySection = LibrarySection.DOWNLOADS
                tab = Tab.LIBRARY
            }

            "deferred" -> {
                librarySection = LibrarySection.DEFERRED
                tab = Tab.LIBRARY
            }

            "library" -> tab = Tab.LIBRARY
            "subscriptions" -> {
                librarySection = LibrarySection.SUBSCRIPTIONS
                tab = Tab.LIBRARY
            }

            "history" -> {
                librarySection = LibrarySection.HISTORY
                tab = Tab.LIBRARY
            }

            "playlists" -> {
                librarySection = LibrarySection.PLAYLISTS
                tab = Tab.LIBRARY
            }

            "search" -> tab = Tab.SEARCH
            "home" -> tab = Tab.HOME
            "player" -> if (app.playback.now.value != null) playerOpen = true
            "diagnostics" -> {
                diagnosticsFromSettings = false
                overlay = Overlay.DIAGNOSTICS
            }

            "onboarding" -> showOnboarding = true
            null -> Unit
        }
        if (requestedTab != null) app.state.requestedTab.value = null
    }

    // Открыли «Проверку» впервые — сразу запускаем; повторный вход показывает отчёт.
    LaunchedEffect(overlay) {
        if (overlay == Overlay.DIAGNOSTICS) {
            val current = app.diagnostics.state.value
            if (!current.running && !current.finished) app.diagnostics.start()
        }
        // На экране «Обход» нужен свежий статус DNS (не чаще раза в минуту).
        if (overlay == Overlay.VPN) app.refreshDohStatus()
    }

    // Плеер остановлен или очищен — экран плеера больше не нужен.
    LaunchedEffect(nowPlaying) {
        if (nowPlaying == null) playerOpen = false
    }

    // ACTION_VIEW с локальным файлом: играем через общий сервис, чтобы работал фон.
    LaunchedEffect(localVideo) {
        val uri = localVideo ?: return@LaunchedEffect
        val filePath = uri.path?.takeIf { uri.scheme == "file" }
        val file = filePath?.let(::File)
        if (file != null && !file.exists()) {
            app.state.emit("Файл не найден на диске")
            app.state.dismissLocalVideo()
            return@LaunchedEffect
        }
        val title = localMediaTitle(app, uri) ?: "Локальное видео"
        playerOpen = true
        app.playback.openLocal(
            uri = uri,
            title = title,
            filePath = filePath,
            videoId = if (filePath == null) "uri:$uri" else "",
        )
        app.state.dismissLocalVideo()
    }

    /** Очередь автоперехода: текущая лента, поиск, канал или библиотека. */
    fun queueFor(video: YtVideo): List<YtVideo> {
        val items = when {
            channelId != null -> channelFeed.items
            tab == Tab.SEARCH -> searchFeed.items
            tab == Tab.LIBRARY -> when (librarySection) {
                LibrarySection.SUBSCRIPTIONS -> libraryFeeds[LibraryFeed.SUBSCRIPTIONS]?.items.orEmpty()
                LibrarySection.HISTORY -> libraryFeeds[LibraryFeed.HISTORY]?.items.orEmpty()
                else -> emptyList()
            }

            else -> homeFeed.items
        }
        return (listOf(video) + items.filterNot { it.videoId == video.videoId })
            .distinctBy { it.videoId }
    }

    fun watchVideo(video: YtVideo) {
        sheetVideo = null
        playerOpen = true
        app.playback.openNetwork(video, queueFor(video), settings.quality)
    }

    /**
     * Нажатие на карточку: открываем описание и сразу греем ссылку.
     * К моменту «Смотреть здесь» InnerTube обычно уже ответил, и плеер
     * стартует без экрана «Подключаем поток…».
     */
    fun openVideoSheet(video: YtVideo) {
        sheetVideo = video
        app.playback.prefetchStream(video.videoId, settings.quality)
    }

    fun watchDownload(item: DownloadItem) {
        val path = item.filePath
        if (path == null) {
            app.state.emit("У этого видео нет файла на диске")
            return
        }
        val file = File(path)
        if (!file.exists()) {
            app.state.emit("Файл не найден — возможно, он удалён")
            return
        }
        playerOpen = true
        app.playback.openLocal(
            uri = Uri.fromFile(file),
            title = item.title,
            filePath = path,
            videoId = item.videoId,
            downloadId = item.id,
        )
    }

    fun openChannel(video: YtVideo) {
        val id = video.channelId ?: return
        sheetVideo = null
        channelTitle = video.channelTitle
        channelId = id
        app.feeds.openChannel(id, video.channelTitle)
    }

    fun deferVideo(video: YtVideo) {
        app.deferred.add(
            DeferredItem(
                id = video.videoId,
                url = video.url,
                title = video.title,
                addedAt = System.currentTimeMillis(),
            )
        )
        sheetVideo = null
        app.state.emit("Отложено")
    }

    fun downloadVideo(video: YtVideo) {
        DownloadService.enqueue(app, video.url, video.title, settings.quality)
        sheetVideo = null
        app.state.emit("Скачивание запущено (${settings.quality}p)")
    }

    /** Сброс всего, что зависит от cookies: ленты, отметки, комментарии. */
    fun resetAccountState() {
        app.feeds.reset()
        app.reactions.reset()
        app.comments.reset()
        commentsVideoId = null
        // Если пользователь остался на библиотеке, сразу перезагружаем её вкладку:
        // после входа данные должны появиться, после выхода — «Нужен вход».
        if (tab == Tab.LIBRARY) {
            when (librarySection) {
                LibrarySection.SUBSCRIPTIONS -> app.feeds.ensureLibrary(LibraryFeed.SUBSCRIPTIONS)
                LibrarySection.HISTORY -> app.feeds.ensureLibrary(LibraryFeed.HISTORY)
                LibrarySection.PLAYLISTS -> app.feeds.ensurePlaylists()
                else -> Unit
            }
        }
    }

    fun enableDemo() {
        app.settings.setDemoMode(true)
        resetAccountState()
        app.feeds.loadHome()
    }

    fun disableDemo() {
        app.settings.setDemoMode(false)
        resetAccountState()
        app.feeds.loadHome()
    }

    val chromeVisible = incoming == null && channelId == null && overlay == null &&
        !playerOpen && sheetVideo == null && commentsVideoId == null

    BackHandler(enabled = sheetVideo != null) { sheetVideo = null }
    BackHandler(enabled = sheetVideo == null && channelId != null && !playerOpen) {
        channelId = null
        channelTitle = null
    }
    BackHandler(enabled = sheetVideo == null && overlay != null && !playerOpen) {
        overlay = null
    }
    BackHandler(
        enabled = sheetVideo == null && channelId == null && overlay == null &&
            incoming == null && !playerOpen && tab != Tab.HOME,
    ) {
        if (tab == Tab.LIBRARY && librarySection != LibrarySection.SUBSCRIPTIONS) {
            librarySection = LibrarySection.SUBSCRIPTIONS
        } else {
            tab = Tab.HOME
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    actionColor = Accent,
                )
            }
        },
        bottomBar = {
            Column {
                val media = nowPlaying
                if (media != null && !playerOpen && incoming == null) {
                    MiniPlayer(
                        now = media,
                        controller = mediaController,
                        onExpand = { playerOpen = true },
                        onTogglePlay = { app.playback.togglePlay() },
                        onStop = { app.playback.stop() },
                    )
                }
                if (chromeVisible) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                    ) {
                        Tab.entries.forEach { entry ->
                            NavigationBarItem(
                                selected = tab == entry,
                                onClick = { tab = entry },
                                icon = { Icon(entry.icon, contentDescription = entry.label) },
                                label = { Text(entry.label, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Accent,
                                    selectedTextColor = Accent,
                                    indicatorColor = Accent.copy(alpha = 0.16f),
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        val media = nowPlaying
        when {
            media != null && playerOpen -> PlayerScreen(
                playback = app.playback,
                now = media,
                playState = playState,
                controller = mediaController,
                deleteAfterWatch = settings.deleteAfterWatch,
                reaction = reactions[media.videoId] ?: ReactionState(),
                comments = commentsState,
                signedIn = canReact,
                onCloseScreen = { playerOpen = false },
                onStop = {
                    app.playback.stop()
                    playerOpen = false
                },
                onLike = { app.reactions.toggleLike(media.videoId) },
                onDislike = { app.reactions.toggleDislike(media.videoId) },
                onOpenComments = {
                    if (media.videoId.isNotBlank()) commentsVideoId = media.videoId
                    else app.state.emit("Для локального файла комментариев нет")
                },
                onWatched90 = {
                    val deleteFile = settings.deleteAfterWatch
                    media.downloadId?.let { id ->
                        app.downloads.find(id)?.let { item ->
                            app.downloads.update(item.copy(watched = true))
                        }
                    }
                    if (deleteFile && media.filePath != null) {
                        runCatching { File(media.filePath!!).delete() }
                        media.downloadId?.let { app.downloads.remove(it) }
                        app.state.emit("Просмотрено 90% — файл удалён")
                        app.playback.stop()
                        playerOpen = false
                    } else {
                        app.state.emit("Просмотрено 90%")
                    }
                },
            )

            incoming != null -> IncomingScreen(
                link = incoming!!,
                settings = settings,
                engine = engine,
                onDefer = { title ->
                    val link = incoming!!
                    app.deferred.add(
                        DeferredItem(
                            id = link.videoId,
                            url = link.url,
                            title = title ?: "Видео YouTube",
                            addedAt = System.currentTimeMillis(),
                        )
                    )
                    app.state.dismissIncoming()
                    librarySection = LibrarySection.DEFERRED
                    tab = Tab.LIBRARY
                    app.state.emit("Отложено")
                },
                onDownload = { title ->
                    val link = incoming!!
                    DownloadService.enqueue(app, link.url, title, settings.quality)
                    app.state.dismissIncoming()
                    librarySection = LibrarySection.DOWNLOADS
                    tab = Tab.LIBRARY
                    app.state.emit("Скачивание запущено (${settings.quality}p)")
                },
                onOpenInYouTube = { app.state.openInYouTube(incoming!!.videoId) },
                onClose = { app.state.dismissIncoming() },
                modifier = Modifier.padding(innerPadding),
            )

            overlay == Overlay.VPN -> VpnScreen(
                running = vpnRunning,
                status = vpnStatus,
                stats = vpnStats,
                port = vpnPort,
                strategyId = vpnStrategy,
                logs = vpnLogs,
                onToggle = onToggleVpn,
                onSelectStrategy = onSelectVpnStrategy,
                onClearLog = { VpnState.clearLog() },
                onBack = { overlay = null },
                dns = dohStatus,
                modifier = Modifier.padding(innerPadding),
            )

            overlay == Overlay.LOGIN -> LoginWebViewScreen(
                startUrl = loginTestUrl,
                onDone = { raw ->
                    app.settings.setCookies(raw)
                    resetAccountState()
                    if (!app.settings.settings.value.demoMode) app.feeds.loadHome()
                    app.state.loginTestUrl.value = null
                    overlay = Overlay.SETTINGS
                    app.state.emit("Вход выполнен — cookies сохранены")
                    app.verifyCookies()
                },
                onCancel = {
                    app.state.loginTestUrl.value = null
                    overlay = Overlay.SETTINGS
                },
                onManual = {
                    app.state.loginTestUrl.value = null
                    overlay = Overlay.SETTINGS
                    app.state.emit("Вставьте cookies вручную в поле «Cookies»")
                },
            )

            overlay == Overlay.DIAGNOSTICS -> DiagnosticsScreen(
                state = diagnosticsState,
                onRun = { app.diagnostics.start() },
                onMessage = { app.state.emit(it) },
                onBack = {
                    overlay = if (diagnosticsFromSettings) Overlay.SETTINGS else null
                },
                modifier = Modifier.padding(innerPadding),
            )

            overlay == Overlay.SETTINGS -> SettingsScreen(
                settings = settings,
                engine = engine,
                cookieCheck = cookieCheck,
                downloads = downloads,
                vpnAutostart = vpnAutostart,
                vpnStrategy = vpnStrategy,
                vpnRunning = vpnRunning,
                onQuality = { app.settings.setQuality(it) },
                onSubfolder = { app.settings.setSubfolder(it) },
                onDeleteAfterWatch = { app.settings.setDeleteAfterWatch(it) },
                onVpnAutostart = onVpnAutostart,
                onVpnStrategy = onSelectVpnStrategy,
                onRetryEngine = { app.initEngine() },
                onClearFinished = { app.downloads.clearFinished() },
                onMessage = { app.state.emit(it) },
                onCookiesSave = { raw ->
                    app.settings.setCookies(raw)
                    resetAccountState()
                    if (!app.settings.settings.value.demoMode) app.feeds.loadHome()
                },
                onCookiesClear = {
                    app.settings.setCookies("")
                    Cookies.clearNetscapeFile(app)
                    resetAccountState()
                    if (!app.settings.settings.value.demoMode) app.feeds.loadHome()
                },
                onVerifyCookies = { app.verifyCookies() },
                onGoogleLogin = { overlay = Overlay.LOGIN },
                onDemoMode = { enabled ->
                    app.settings.setDemoMode(enabled)
                    resetAccountState()
                    app.feeds.loadHome()
                },
                onOpenVpn = { overlay = Overlay.VPN },
                onOpenDiagnostics = {
                    diagnosticsFromSettings = true
                    overlay = Overlay.DIAGNOSTICS
                },
                onShowOnboarding = {
                    overlay = null
                    showOnboarding = true
                },
                onBack = { overlay = null },
                modifier = Modifier.padding(innerPadding),
            )

            channelId != null -> ChannelScreen(
                state = channelFeed,
                deferredIds = deferredIds,
                signedIn = canReact,
                onBack = {
                    channelId = null
                    channelTitle = null
                },
                onRetry = { channelId?.let { app.feeds.openChannel(it, channelTitle) } },
                onEnableDemo = { enableDemo() },
                onDisableDemo = { disableDemo() },
                onLoadMore = { app.feeds.loadMoreChannel() },
                onToggleSubscribe = { app.feeds.toggleSubscription() },
                onVideoClick = { openVideoSheet(it) },
                onDefer = { deferVideo(it) },
                onDownload = { downloadVideo(it) },
                onOpenVpn = { overlay = Overlay.VPN },
                onOpenSettings = { overlay = Overlay.SETTINGS },
                onOpenDiagnostics = {
                    diagnosticsFromSettings = false
                    overlay = Overlay.DIAGNOSTICS
                },
                modifier = Modifier.padding(innerPadding),
            )

            else -> when (tab) {
                Tab.HOME -> HomeScreen(
                    state = homeFeed,
                    deferredIds = deferredIds,
                    onRefresh = { app.feeds.loadHome() },
                    onRetry = { app.feeds.loadHome() },
                    onEnableDemo = { enableDemo() },
                    onDisableDemo = { disableDemo() },
                    onLoadMore = { app.feeds.loadMoreHome() },
                    onVideoClick = { openVideoSheet(it) },
                    onDefer = { deferVideo(it) },
                    onDownload = { downloadVideo(it) },
                    onChannelClick = { openChannel(it) },
                    onOpenVpn = { overlay = Overlay.VPN },
                    onOpenSettings = { overlay = Overlay.SETTINGS },
                    onOpenDiagnostics = {
                        diagnosticsFromSettings = false
                        overlay = Overlay.DIAGNOSTICS
                    },
                    modifier = Modifier.padding(innerPadding),
                )

                Tab.SEARCH -> SearchScreen(
                    state = searchFeed,
                    history = settings.searchHistory,
                    initialQuery = app.feeds.currentQuery,
                    deferredIds = deferredIds,
                    onSearch = { app.feeds.search(it) },
                    onClearHistory = { app.settings.clearSearchHistory() },
                    onRetry = {
                        val query = app.feeds.currentQuery
                        if (query.isBlank()) app.feeds.clearSearch() else app.feeds.search(query)
                    },
                    onEnableDemo = { enableDemo() },
                    onDisableDemo = { disableDemo() },
                    onLoadMore = { app.feeds.loadMoreSearch() },
                    onVideoClick = { openVideoSheet(it) },
                    onDefer = { deferVideo(it) },
                    onDownload = { downloadVideo(it) },
                    onChannelClick = { openChannel(it) },
                    onOpenVpn = { overlay = Overlay.VPN },
                    onOpenSettings = { overlay = Overlay.SETTINGS },
                    onOpenDiagnostics = {
                        diagnosticsFromSettings = false
                        overlay = Overlay.DIAGNOSTICS
                    },
                    modifier = Modifier.padding(innerPadding),
                )

                Tab.LIBRARY -> LibraryScreen(
                    section = librarySection,
                    onSectionChange = { librarySection = it },
                    subscriptions = libraryFeeds[LibraryFeed.SUBSCRIPTIONS] ?: ru.ytunblock.app.net.FeedState(),
                    history = libraryFeeds[LibraryFeed.HISTORY] ?: ru.ytunblock.app.net.FeedState(),
                    playlists = playlistFeed,
                    deferred = deferred,
                    downloads = downloads,
                    quality = settings.quality,
                    onRefreshLibrary = { app.feeds.loadLibrary(it) },
                    onLoadMoreLibrary = { app.feeds.loadMoreLibrary(it) },
                    onRefreshPlaylists = { app.feeds.loadPlaylists() },
                    onLoadMorePlaylists = { app.feeds.loadMorePlaylists() },
                    onPlaylistClick = {
                        app.state.emit("Плейлист «${it.title}»: список доступен, открытие — в YouTube")
                    },
                    onEnableDemo = { enableDemo() },
                    onDisableDemo = { disableDemo() },
                    onVideoClick = { openVideoSheet(it) },
                    onDefer = { deferVideo(it) },
                    onDownload = { downloadVideo(it) },
                    onChannelClick = { openChannel(it) },
                    onOpenDeferred = { app.state.openInYouTube(it) },
                    onDownloadDeferred = { item ->
                        DownloadService.enqueue(app, item.url, item.title, settings.quality)
                        app.state.emit("Скачивание запущено (${settings.quality}p)")
                    },
                    onDeleteDeferred = { app.deferred.remove(it) },
                    onClearDeferred = { app.deferred.clear() },
                    onWatchDownload = { id -> downloads.firstOrNull { it.id == id }?.let(::watchDownload) },
                    onRetryDownload = { DownloadService.retry(app, it) },
                    onCancelDownload = { DownloadService.cancel(app, it.id) },
                    onDeleteDownload = { item ->
                        item.filePath?.let { path -> runCatching { File(path).delete() } }
                        app.downloads.remove(item.id)
                        app.state.emit("Удалено")
                    },
                    onOpenVpn = { overlay = Overlay.VPN },
                    onOpenSettings = { overlay = Overlay.SETTINGS },
                    onLogin = { overlay = Overlay.LOGIN },
                    onOpenDiagnostics = {
                        diagnosticsFromSettings = false
                        overlay = Overlay.DIAGNOSTICS
                    },
                    modifier = Modifier.padding(innerPadding),
                )
            }
        }
    }

    val video = sheetVideo
    if (video != null) {
        val reaction = reactions[video.videoId] ?: ReactionState()
        VideoSheet(
            video = video,
            deferred = deferredIds.contains(video.videoId),
            quality = settings.quality,
            reaction = reaction,
            canReact = canReact,
            onDismiss = { sheetVideo = null },
            onWatch = { watchVideo(video) },
            onDefer = { deferVideo(video) },
            onDownload = { downloadVideo(video) },
            onOpenChannel = { openChannel(video) },
            onOpenInYouTube = {
                sheetVideo = null
                app.state.openInYouTube(video.videoId)
            },
            onLike = { app.reactions.toggleLike(video.videoId) },
            onDislike = { app.reactions.toggleDislike(video.videoId) },
            onComments = {
                sheetVideo = null
                commentsVideoId = video.videoId
            },
        )
    }

    if (commentsVideoId != null) {
        CommentsSheet(
            state = commentsState,
            signedIn = canReact,
            onDismiss = { commentsVideoId = null },
            onSend = { text, onSent -> app.comments.send(text, onSent) },
            onLoadMore = { app.comments.loadMore() },
            onRetry = { app.comments.retry() },
            onOpenSettings = {
                commentsVideoId = null
                overlay = Overlay.SETTINGS
            },
        )
    }

    if (pendingPrompt != null) {
        AlertDialog(
            onDismissRequest = { app.state.answerPrompt(false) },
            title = { Text("Посмотрели видео?") },
            text = {
                Text("Мы не видим, что происходит в приложении YouTube, поэтому спрашиваем сами. " +
                    "Убрать видео из отложенных?")
            },
            confirmButton = {
                TextButton(onClick = { app.state.answerPrompt(true) }) {
                    Text("Да, убрать")
                }
            },
            dismissButton = {
                TextButton(onClick = { app.state.answerPrompt(false) }) {
                    Text("Нет")
                }
            },
        )
    }
}

/** Имя локального файла: для content:// спрашиваем у ContentResolver. */
private fun localMediaTitle(context: android.content.Context, uri: Uri): String? {
    if (uri.scheme == "file") {
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }
    return runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() }
}
