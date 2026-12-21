package ru.ytunblock.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import ru.ytunblock.app.net.FeedState
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.util.YouTubeMeta

/**
 * Общий список видео: главная, поиск и канал используют один и тот же
 * компонент, поэтому карточки и состояния ведут себя одинаково.
 */
@Composable
fun VideoFeed(
    state: FeedState,
    deferredIds: Set<String>,
    onRetry: () -> Unit,
    onEnableDemo: () -> Unit,
    onDisableDemo: () -> Unit,
    onLoadMore: () -> Unit,
    onVideoClick: (YtVideo) -> Unit,
    onDefer: (YtVideo) -> Unit,
    onDownload: (YtVideo) -> Unit,
    onChannelClick: (YtVideo) -> Unit,
    onOpenAuth: (() -> Unit)? = null,
    onLogin: (() -> Unit)? = null,
    onDiagnostics: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null,
    emptyTitle: String = "Ничего не найдено",
    emptyText: String = "Попробуйте изменить запрос.",
    showChannelLink: Boolean = true,
) {
    Column(modifier = modifier.fillMaxSize()) {
        if (header != null) header()
        if (state.demo) {
            DemoBanner(onDisable = onDisableDemo)
        }

        when {
            state.loading && state.items.isEmpty() -> LoadingState()

            state.needsAuth -> AuthRequiredState(
                modifier = Modifier.weight(1f),
                onLogin = onLogin,
                onOpenSettings = { onOpenAuth?.invoke() },
            )

            state.error != null && state.items.isEmpty() -> ErrorState(
                title = state.error.title,
                detail = state.error.detail,
                onRetry = onRetry,
                onDemo = if (state.demo) null else onEnableDemo,
                onDiagnostics = onDiagnostics,
            )

            state.items.isEmpty() -> EmptyState(
                icon = AppIcons.Search,
                title = emptyTitle,
                text = emptyText,
                modifier = Modifier.weight(1f),
            )

            else -> FeedList(
                state = state,
                deferredIds = deferredIds,
                onLoadMore = onLoadMore,
                onVideoClick = onVideoClick,
                onDefer = onDefer,
                onDownload = onDownload,
                onChannelClick = onChannelClick,
                showChannelLink = showChannelLink,
            )
        }
    }
}

@Composable
private fun FeedList(
    state: FeedState,
    deferredIds: Set<String>,
    onLoadMore: () -> Unit,
    onVideoClick: (YtVideo) -> Unit,
    onDefer: (YtVideo) -> Unit,
    onDownload: (YtVideo) -> Unit,
    onChannelClick: (YtVideo) -> Unit,
    showChannelLink: Boolean,
) {
    val listState = rememberLazyListState()
    val shouldLoadMore by remember(listState, state.items.size, state.continuation) {
        derivedStateOf {
            if (state.continuation == null) return@derivedStateOf false
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= info.totalItemsCount - 3
        }
    }
    LaunchedEffect(shouldLoadMore, state.items.size) {
        if (shouldLoadMore) onLoadMore()
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(state.items, key = { it.videoId }) { video ->
            VideoCard(
                video = video,
                deferred = deferredIds.contains(video.videoId),
                showChannelLink = showChannelLink,
                onClick = { onVideoClick(video) },
                onDefer = { onDefer(video) },
                onDownload = { onDownload(video) },
                onChannelClick = { onChannelClick(video) },
            )
        }
        item(key = "footer") {
            FeedFooter(state)
        }
    }
}

@Composable
private fun FeedFooter(state: FeedState) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            state.loadingMore -> CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                color = Accent,
                strokeWidth = 2.dp,
            )

            state.continuation == null && state.items.isNotEmpty() ->
                Text(
                    "Это всё, что удалось загрузить",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
    }
}

@Composable
private fun DemoBanner(onDisable: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Brush.horizontalGradient(listOf(Color(0xFF2A1B1B), Color(0xFF1E1E22))))
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(Accent),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            "Демо-данные — сеть не используется",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDisable) {
            Text("Выключить", fontSize = 12.sp, color = Accent)
        }
    }
}

@Composable
private fun LoadingState() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(32.dp))
        Spacer(Modifier.height(12.dp))
        Text(
            "Загружаем видео…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun ErrorState(
    title: String,
    detail: String?,
    onRetry: () -> Unit,
    onDemo: (() -> Unit)?,
    onDiagnostics: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                AppIcons.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(30.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        if (!detail.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(18.dp))
        Button(onClick = onRetry, shape = RoundedCornerShape(12.dp)) {
            Icon(AppIcons.Refresh, null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text("Повторить")
        }
        if (onDemo != null) {
            TextButton(onClick = onDemo) {
                Text("Посмотреть демо-режим", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (onDiagnostics != null) {
            TextButton(onClick = onDiagnostics) {
                Text("Открыть проверку", color = Accent)
            }
        }
    }
}

// ------------------------------------------------------------------ карточка

@Composable
private fun VideoCard(
    video: YtVideo,
    deferred: Boolean,
    showChannelLink: Boolean,
    onClick: () -> Unit,
    onDefer: () -> Unit,
    onDownload: () -> Unit,
    onChannelClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF1A1D22)),
        ) {
            Thumbnail(video.videoId)
            if (video.durationText != null || video.isLive) {
                Text(
                    text = if (video.isLive) "LIVE" else video.durationText.orEmpty(),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xCC000000))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(
            video.title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 21.sp,
        )
        Spacer(Modifier.height(3.dp))

        val meta = video.metaText
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (showChannelLink && video.channelId != null) {
                    Modifier.clickable(onClick = onChannelClick).padding(vertical = 2.dp)
                } else {
                    Modifier.padding(vertical = 2.dp)
                },
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onDefer, enabled = !deferred, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Icon(
                    imageVector = if (deferred) AppIcons.CheckCircle else AppIcons.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (deferred) MaterialTheme.colorScheme.onSurfaceVariant else Accent,
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    if (deferred) "В отложенных" else "Отложить",
                    fontSize = 12.sp,
                    color = if (deferred) MaterialTheme.colorScheme.onSurfaceVariant else Accent,
                )
            }
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = onDownload, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Icon(AppIcons.Download, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(5.dp))
                Text("Скачать", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (showChannelLink && video.channelTitle.isNotBlank()) "Канал ›" else "",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = if (showChannelLink && video.channelId != null) {
                    Modifier.clickable(onClick = onChannelClick).padding(6.dp)
                } else {
                    Modifier.padding(6.dp)
                },
            )
        }
    }
}

@Composable
private fun Thumbnail(videoId: String) {
    SubcomposeAsyncImage(
        model = YouTubeMeta.thumbnailUrl(videoId),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
        loading = { ThumbPlaceholder(videoId) },
        error = { ThumbPlaceholder(videoId) },
    )
}

@Composable
private fun ThumbPlaceholder(videoId: String) {
    val palettes = remember {
        listOf(
            listOf(Color(0xFF24303C), Color(0xFF12161B)),
            listOf(Color(0xFF3A2626), Color(0xFF1A1212)),
            listOf(Color(0xFF2A2A3A), Color(0xFF14141D)),
            listOf(Color(0xFF1F332C), Color(0xFF101915)),
        )
    }
    val colors = palettes[(videoId.hashCode().absoluteValue) % palettes.size]
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.linearGradient(colors)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            AppIcons.PlayCircle,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.22f),
            modifier = Modifier.size(46.dp),
        )
    }
}

private val Int.absoluteValue: Int
    get() = if (this == Int.MIN_VALUE) 0 else if (this < 0) -this else this
