package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import ru.ytunblock.app.data.DeferredItem
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.net.AuthText
import ru.ytunblock.app.net.FeedState
import ru.ytunblock.app.net.LibraryFeed
import ru.ytunblock.app.net.PlaylistFeedState
import ru.ytunblock.app.net.YtPlaylist
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.components.AuthRequiredState
import ru.ytunblock.app.ui.components.EmptyState
import ru.ytunblock.app.ui.components.ErrorState
import ru.ytunblock.app.ui.components.MainMenuButton
import ru.ytunblock.app.ui.components.VideoFeed
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons

/** Вкладки «Библиотеки»: три сетевые и две локальные. */
enum class LibrarySection(val label: String) {
    SUBSCRIPTIONS("Подписки"),
    HISTORY("История"),
    PLAYLISTS("Плейлисты"),
    DEFERRED("Отложенные"),
    DOWNLOADS("Загрузки"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    section: LibrarySection,
    onSectionChange: (LibrarySection) -> Unit,
    subscriptions: FeedState,
    history: FeedState,
    playlists: PlaylistFeedState,
    deferred: List<DeferredItem>,
    downloads: List<DownloadItem>,
    quality: Int,
    onRefreshLibrary: (LibraryFeed) -> Unit,
    onLoadMoreLibrary: (LibraryFeed) -> Unit,
    onRefreshPlaylists: () -> Unit,
    onLoadMorePlaylists: () -> Unit,
    onPlaylistClick: (YtPlaylist) -> Unit,
    onEnableDemo: () -> Unit,
    onDisableDemo: () -> Unit,
    onVideoClick: (YtVideo) -> Unit,
    onDefer: (YtVideo) -> Unit,
    onDownload: (YtVideo) -> Unit,
    onChannelClick: (YtVideo) -> Unit,
    onOpenDeferred: (String) -> Unit,
    onDownloadDeferred: (DeferredItem) -> Unit,
    onDeleteDeferred: (String) -> Unit,
    onClearDeferred: () -> Unit,
    onWatchDownload: (String) -> Unit,
    onRetryDownload: (DownloadItem) -> Unit,
    onCancelDownload: (DownloadItem) -> Unit,
    onDeleteDownload: (DownloadItem) -> Unit,
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
    onLogin: () -> Unit,
    onOpenDiagnostics: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val deferredIds = deferred.map { it.id }.toSet()
    val current = when (section) {
        LibrarySection.SUBSCRIPTIONS -> subscriptions
        LibrarySection.HISTORY -> history
        else -> null
    }
    val demo = when (section) {
        LibrarySection.SUBSCRIPTIONS, LibrarySection.HISTORY -> current?.demo == true
        LibrarySection.PLAYLISTS -> playlists.demo
        else -> false
    }
    val canRefresh = section == LibrarySection.SUBSCRIPTIONS ||
        section == LibrarySection.HISTORY ||
        section == LibrarySection.PLAYLISTS
    val needsAuth = when (section) {
        LibrarySection.SUBSCRIPTIONS, LibrarySection.HISTORY -> current?.needsAuth == true
        LibrarySection.PLAYLISTS -> playlists.needsAuth
        else -> false
    }

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("Библиотека", fontWeight = FontWeight.SemiBold)
                    Text(
                        when (section) {
                            LibrarySection.SUBSCRIPTIONS -> "Ваши подписки"
                            LibrarySection.HISTORY -> "Недавно просмотренные"
                            LibrarySection.PLAYLISTS -> "Плейлисты аккаунта"
                            LibrarySection.DEFERRED -> "${deferred.size} отложено"
                            LibrarySection.DOWNLOADS -> "${downloads.size} файлов"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                if (canRefresh && !demo && !needsAuth) {
                    IconButton(onClick = {
                        when (section) {
                            LibrarySection.SUBSCRIPTIONS -> onRefreshLibrary(LibraryFeed.SUBSCRIPTIONS)
                            LibrarySection.HISTORY -> onRefreshLibrary(LibraryFeed.HISTORY)
                            else -> onRefreshPlaylists()
                        }
                    }) {
                        Icon(
                            AppIcons.Refresh,
                            contentDescription = "Обновить",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                MainMenuButton(onOpenVpn = onOpenVpn, onOpenSettings = onOpenSettings)
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
            ),
        )

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            LibrarySection.entries.forEach { entry ->
                FilterChip(
                    selected = section == entry,
                    onClick = { onSectionChange(entry) },
                    label = { Text(entry.label, fontSize = 12.sp, maxLines = 1) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Accent.copy(alpha = 0.18f),
                        selectedLabelColor = Accent,
                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                )
            }
        }

        when (section) {
            LibrarySection.SUBSCRIPTIONS -> VideoFeed(
                state = subscriptions,
                deferredIds = deferredIds,
                onRetry = { onRefreshLibrary(LibraryFeed.SUBSCRIPTIONS) },
                onEnableDemo = onEnableDemo,
                onDisableDemo = onDisableDemo,
                onLoadMore = { onLoadMoreLibrary(LibraryFeed.SUBSCRIPTIONS) },
                onVideoClick = onVideoClick,
                onDefer = onDefer,
                onDownload = onDownload,
                onChannelClick = onChannelClick,
                onOpenAuth = onOpenSettings,
                onLogin = onLogin,
                onDiagnostics = onOpenDiagnostics,
                emptyTitle = "Подписок пока нет",
                emptyText = "Подпишитесь на каналы в YouTube — новые видео появятся здесь.",
            )

            LibrarySection.HISTORY -> VideoFeed(
                state = history,
                deferredIds = deferredIds,
                onRetry = { onRefreshLibrary(LibraryFeed.HISTORY) },
                onEnableDemo = onEnableDemo,
                onDisableDemo = onDisableDemo,
                onLoadMore = { onLoadMoreLibrary(LibraryFeed.HISTORY) },
                onVideoClick = onVideoClick,
                onDefer = onDefer,
                onDownload = onDownload,
                onChannelClick = onChannelClick,
                onOpenAuth = onOpenSettings,
                onLogin = onLogin,
                onDiagnostics = onOpenDiagnostics,
                emptyTitle = "История пуста",
                emptyText = "Просмотренные видео появятся здесь, если вход в аккаунт выполнен.",
            )

            LibrarySection.PLAYLISTS -> PlaylistFeed(
                state = playlists,
                onRetry = onRefreshPlaylists,
                onLoadMore = onLoadMorePlaylists,
                onEnableDemo = onEnableDemo,
                onDisableDemo = onDisableDemo,
                onPlaylistClick = onPlaylistClick,
                onOpenSettings = onOpenSettings,
                onLogin = onLogin,
                onDiagnostics = onOpenDiagnostics,
            )

            LibrarySection.DEFERRED -> DeferredScreen(
                items = deferred,
                quality = quality,
                onOpenInYouTube = onOpenDeferred,
                onDownload = onDownloadDeferred,
                onDelete = onDeleteDeferred,
                onClearAll = onClearDeferred,
                onOpenVpn = onOpenVpn,
                onOpenSettings = onOpenSettings,
                embedded = true,
            )

            LibrarySection.DOWNLOADS -> DownloadsScreen(
                items = downloads,
                onWatch = onWatchDownload,
                onRetry = onRetryDownload,
                onCancel = onCancelDownload,
                onDelete = onDeleteDownload,
                onOpenVpn = onOpenVpn,
                onOpenSettings = onOpenSettings,
                embedded = true,
            )
        }
    }
}

// ------------------------------------------------------------------ плейлисты

@Composable
private fun PlaylistFeed(
    state: PlaylistFeedState,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onEnableDemo: () -> Unit,
    onDisableDemo: () -> Unit,
    onPlaylistClick: (YtPlaylist) -> Unit,
    onOpenSettings: () -> Unit,
    onLogin: () -> Unit,
    onDiagnostics: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize()) {
        if (state.demo) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Демо-данные — сеть не используется",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDisableDemo) {
                    Text("Выключить", fontSize = 12.sp, color = Accent)
                }
            }
        }
        when {
            state.loading && state.items.isEmpty() -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(30.dp))
            }

            state.needsAuth -> AuthRequiredState(
                modifier = Modifier.weight(1f),
                onLogin = onLogin,
                onOpenSettings = onOpenSettings,
            )

            state.error != null && state.items.isEmpty() -> ErrorState(
                title = state.error.title,
                detail = state.error.detail,
                onRetry = onRetry,
                onDemo = if (state.demo) null else onEnableDemo,
                onDiagnostics = onDiagnostics,
            )

            state.items.isEmpty() -> EmptyState(
                icon = AppIcons.Playlist,
                title = "Плейлистов пока нет",
                text = "Создайте плейлист в YouTube — он появится здесь списком.",
                modifier = Modifier.weight(1f),
            )

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.items, key = { it.id }) { playlist ->
                    PlaylistRow(playlist, onClick = { onPlaylistClick(playlist) })
                }
                item(key = "footer") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            state.loadingMore -> CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                color = Accent,
                                strokeWidth = 2.dp,
                            )

                            state.continuation != null -> TextButton(onClick = onLoadMore) {
                                Text("Показать ещё", color = Accent)
                            }

                            else -> Text(
                                "Плейлисты открываются в YouTube — здесь только список",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistRow(playlist: YtPlaylist, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(104.dp)
                .height(60.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (!playlist.thumbnailUrl.isNullOrBlank()) {
                AsyncImage(
                    model = playlist.thumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF2A1B1B), Color(0xFF16181D)),
                            )
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        AppIcons.Playlist,
                        contentDescription = null,
                        tint = Accent.copy(alpha = 0.7f),
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                playlist.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            playlist.metaText?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(3.dp))
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            AppIcons.OpenInNew,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}
