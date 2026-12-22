package ru.ytunblock.app.ui.web

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.data.DownloadStatus
import ru.ytunblock.app.download.DownloadService
import ru.ytunblock.app.ui.theme.YtTheme
import ru.ytunblock.app.util.YouTubeUrl
import ru.ytunblock.app.web.WebPrefs
import java.io.File

/** Фоновые удаления файлов библиотеки: не блокируют main и переживают закрытие экрана. */
private val libraryIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private fun deleteFileAsync(path: String?) {
    if (path.isNullOrBlank()) return
    libraryIoScope.launch { runCatching { File(path).delete() } }
}

/**
 * «Отложенные» и «Загрузки» внутри web-сборки: тёмная тема YouTube поверх
 * общих репозиториев и фонового плеера. Открывается только изнутри
 * приложения (WebBridge, уведомления о загрузках), наружу не экспортируется.
 */
class WebLibraryActivity : ComponentActivity() {

    private var requestedTab by mutableStateOf(TAB_DEFERRED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        requestedTab = normalizeTab(intent?.getStringExtra(EXTRA_TAB))
        val app = application as YtApp
        setContent {
            YtTheme {
                WebLibraryScreen(
                    app = app,
                    requestedTab = requestedTab,
                    onOpenInYouTube = ::openInWebShell,
                    onClose = { finish() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedTab = normalizeTab(intent.getStringExtra(EXTRA_TAB))
    }

    /** Открывает ролик в web-оболочке (WebShellActivity singleTask загрузит ссылку). */
    private fun openInWebShell(idOrUrl: String) {
        val url = if (idOrUrl.startsWith("http://", true) || idOrUrl.startsWith("https://", true)) {
            idOrUrl
        } else {
            YouTubeUrl.watchUrl(idOrUrl)
        }
        val target = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setClass(this@WebLibraryActivity, WebShellActivity::class.java)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(target) }
            .onFailure { Log.w(TAG, "не удалось открыть видео в оболочке: ${it.message}") }
        finish()
    }

    companion object {
        private const val TAG = "YtuWebLibrary"

        const val EXTRA_TAB = "library_tab"
        const val TAB_DEFERRED = "deferred"
        const val TAB_DOWNLOADS = "downloads"

        fun normalizeTab(value: String?): String =
            if (value == TAB_DOWNLOADS) TAB_DOWNLOADS else TAB_DEFERRED
    }
}

@Composable
private fun WebLibraryScreen(
    app: YtApp,
    requestedTab: String,
    onOpenInYouTube: (String) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val deferred by app.deferred.items.collectAsStateWithLifecycle()
    val downloads by app.downloads.items.collectAsStateWithLifecycle()
    val settings by app.settings.settings.collectAsStateWithLifecycle()
    val now by app.playback.now.collectAsStateWithLifecycle()
    val playState by app.playback.state.collectAsStateWithLifecycle()
    val controller by app.playback.connected.collectAsStateWithLifecycle()

    var tab by rememberSaveable {
        mutableStateOf(WebLibraryActivity.normalizeTab(requestedTab))
    }
    LaunchedEffect(requestedTab) {
        tab = WebLibraryActivity.normalizeTab(requestedTab)
    }

    // Локальный плеер открывается только по «Смотреть» на этом экране:
    // фоновое воспроизведение из web-оболочки библиотека не трогает.
    var playerOpen by remember { mutableStateOf(false) }
    var localStarted by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var autoDownloadDeferred by remember {
        mutableStateOf(WebPrefs.autoDownloadDeferred(context.applicationContext))
    }

    fun closePlayer() {
        if (localStarted) {
            app.playback.stop()
            localStarted = false
        }
        playerOpen = false
    }

    // Плеер остановлен из уведомления/системы — просто закрываем оверлей.
    LaunchedEffect(now) {
        if (now == null && playerOpen) {
            playerOpen = false
            localStarted = false
        }
    }

    // Уход с экрана (Back/закрытие) во время локального просмотра — стоп.
    DisposableEffect(Unit) {
        onDispose {
            if (localStarted) app.playback.stop()
        }
    }

    BackHandler {
        if (playerOpen) closePlayer() else onClose()
    }

    fun watch(item: DownloadItem) {
        if (item.status != DownloadStatus.DONE) return
        val path = item.filePath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(context, "Файл не найден на диске", Toast.LENGTH_SHORT).show()
            return
        }
        app.downloads.update(item.copy(watched = true))
        app.playback.openLocal(
            uri = Uri.fromFile(file),
            title = item.title,
            filePath = path,
            videoId = item.videoId,
            downloadId = item.id,
        )
        localStarted = true
        playerOpen = true
    }

    fun retry(item: DownloadItem) {
        val appContext = context.applicationContext
        val existing = app.downloads.findBlocking(item.videoId)
        if (existing != null && existing.id != item.id) {
            Toast.makeText(context, "Скачивание уже идёт", Toast.LENGTH_SHORT).show()
            return
        }
        app.initEngine()
        if (item.status == DownloadStatus.CANCELED || item.status == DownloadStatus.ERROR) {
            val path = item.filePath
            app.downloads.remove(item.id)
            if (path == null) {
                DownloadService.retry(appContext, item)
            } else {
                // Удаляем старый файл в фоне и только потом запускаем повтор,
                // чтобы не гоняться с новой загрузкой за тот же путь.
                libraryIoScope.launch {
                    runCatching { File(path).delete() }
                    withContext(Dispatchers.Main) {
                        DownloadService.retry(appContext, item)
                    }
                }
            }
        } else {
            DownloadService.retry(appContext, item)
        }
    }

    fun deleteDownload(item: DownloadItem) {
        app.downloads.remove(item.id)
        deleteFileAsync(item.filePath)
    }

    fun clearDownloads() {
        // Активные сначала отменяем и оставляем в списке дочерними статусами
        // «Отменено»: DownloadService/DohDownloader должны увидеть отмену в
        // репозитории и корректно остановиться, не оставляя файл-сироту.
        downloads.forEach { item ->
            if (item.status == DownloadStatus.RUNNING || item.status == DownloadStatus.QUEUED) {
                DownloadService.cancel(context.applicationContext, item.id)
            } else {
                app.downloads.remove(item.id)
                deleteFileAsync(item.filePath)
            }
        }
    }

    val activeDownloads = downloads.count {
        it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED
    }
    val downloadsCount = if (activeDownloads > 0) "$activeDownloads/${downloads.size}" else "${downloads.size}"

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(YtUi.Bg),
    ) {
        val media = now
        if (playerOpen && media != null) {
            val localMeta = rememberLocalMediaMeta(media.filePath)
            WebLibraryPlayer(
                playback = app.playback,
                now = media,
                playState = playState,
                controller = controller,
                onClose = ::closePlayer,
                author = localMeta?.artist?.takeIf { it.isNotBlank() }
                    ?: media.channel.takeIf { it.isNotBlank() },
                fallbackDurationMs = localMeta?.durationMs ?: 0L,
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                val isDownloads = tab == WebLibraryActivity.TAB_DOWNLOADS
                WebLibraryHeader(
                    title = if (isDownloads) "Загрузки" else "Отложенные",
                    count = if (isDownloads) downloadsCount else deferred.size.toString(),
                    clearEnabled = if (isDownloads) downloads.isNotEmpty() else deferred.isNotEmpty(),
                    onBack = onClose,
                    onClear = { confirmClear = true },
                )
                WebLibraryTabs(
                    deferredCount = deferred.size,
                    downloadsCount = downloadsCount,
                    selectedTab = tab,
                    onSelect = { tab = it },
                )
                when (tab) {
                    WebLibraryActivity.TAB_DOWNLOADS -> DownloadsList(
                        items = downloads,
                        onWatch = ::watch,
                        onRetry = ::retry,
                        onCancel = { DownloadService.cancel(context.applicationContext, it.id) },
                        onDelete = ::deleteDownload,
                        modifier = Modifier.fillMaxSize(),
                    )

                    else -> Column(Modifier.fillMaxSize()) {
                        AutoDownloadDeferredRow(
                            checked = autoDownloadDeferred,
                            onCheckedChange = { enabled ->
                                autoDownloadDeferred = enabled
                                WebPrefs.setAutoDownloadDeferred(
                                    context.applicationContext,
                                    enabled,
                                )
                            },
                        )
                        DeferredList(
                            items = deferred,
                            onWatch = { onOpenInYouTube(it.id) },
                            onDownload = { item ->
                                val existing = app.downloads.findBlocking(item.id)
                                if (existing != null) {
                                    val message = if (existing.status == DownloadStatus.DONE) {
                                        "Уже скачано"
                                    } else {
                                        "Скачивание уже идёт"
                                    }
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                } else {
                                    app.initEngine()
                                    runCatching {
                                        DownloadService.enqueue(
                                            context.applicationContext,
                                            item.url,
                                            item.title,
                                            settings.quality,
                                        )
                                    }.onSuccess {
                                        Toast.makeText(context, "Скачивание начато", Toast.LENGTH_SHORT).show()
                                    }.onFailure {
                                        Toast.makeText(context, "Не удалось начать скачивание", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                tab = WebLibraryActivity.TAB_DOWNLOADS
                            },
                            onDelete = { app.deferred.remove(it.id) },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    if (confirmClear) {
        val downloadsTab = tab == WebLibraryActivity.TAB_DOWNLOADS
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = YtUi.Card,
            titleContentColor = YtUi.Text,
            textContentColor = YtUi.Dim,
            title = {
                Text(if (downloadsTab) "Очистить загрузки?" else "Очистить список?")
            },
            text = {
                Text(
                    if (downloadsTab) {
                        "Завершённые и отменённые загрузки и их файлы будут удалены. " +
                            "Активные загрузки будут отменены."
                    } else {
                        "Все отложенные ссылки будут удалены. Скачанные файлы останутся."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    if (downloadsTab) clearDownloads() else app.deferred.clear()
                }) {
                    Text("Удалить всё", color = YtUi.Error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("Отмена", color = ComposeColor(0xFFAAAAAA))
                }
            },
        )
    }
}
