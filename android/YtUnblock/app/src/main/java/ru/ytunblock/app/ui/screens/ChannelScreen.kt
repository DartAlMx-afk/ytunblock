package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import ru.ytunblock.app.net.FeedState
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.components.MainMenuButton
import ru.ytunblock.app.ui.components.VideoFeed
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelScreen(
    state: FeedState,
    deferredIds: Set<String>,
    signedIn: Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onEnableDemo: () -> Unit,
    onDisableDemo: () -> Unit,
    onLoadMore: () -> Unit,
    onToggleSubscribe: () -> Unit,
    onVideoClick: (YtVideo) -> Unit,
    onDefer: (YtVideo) -> Unit,
    onDownload: (YtVideo) -> Unit,
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val channel = state.channel

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    channel?.title ?: "Канал",
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(
                        AppIcons.ArrowBack,
                        contentDescription = "Назад",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = { MainMenuButton(onOpenVpn = onOpenVpn, onOpenSettings = onOpenSettings) },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
            ),
        )

        VideoFeed(
            state = state,
            deferredIds = deferredIds,
            onRetry = onRetry,
            onEnableDemo = onEnableDemo,
            onDisableDemo = onDisableDemo,
            onLoadMore = onLoadMore,
            onVideoClick = onVideoClick,
            onDefer = onDefer,
            onDownload = onDownload,
            onChannelClick = {},
            onDiagnostics = onOpenDiagnostics,
            emptyTitle = "На канале нет видео",
            emptyText = "Возможно, канал скрыл список или он пуст.",
            showChannelLink = false,
            header = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelAvatar(state)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            channel?.title ?: "Канал YouTube",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                state.subscribing -> "Меняем подписку…"
                                !state.loaded -> "Загружаем канал…"
                                channel?.subscribed == true -> "Вы подписаны · видео канала"
                                else -> "Видео канала"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!signedIn && !state.demo && channel?.canSubscribe != false) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Нужен вход для подписки",
                                style = MaterialTheme.typography.labelSmall,
                                color = Accent.copy(alpha = 0.85f),
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    SubscribeButton(
                        subscribed = channel?.subscribed == true,
                        enabled = (signedIn || state.demo) &&
                            !state.subscribing &&
                            !channel?.id.isNullOrBlank() &&
                            channel?.canSubscribe != false,
                        onClick = onToggleSubscribe,
                    )
                }
            },
        )
    }
}

@Composable
private fun ChannelAvatar(state: FeedState) {
    val avatar = state.channel?.avatarUrl
    val modifier = Modifier
        .size(56.dp)
        .clip(CircleShape)
        .background(MaterialTheme.colorScheme.surfaceVariant)

    if (!avatar.isNullOrBlank()) {
        SubcomposeAsyncImage(
            model = avatar,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
            loading = { AvatarFallback() },
            error = { AvatarFallback() },
        )
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            AvatarFallback()
        }
    }
}

@Composable
private fun AvatarFallback() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            AppIcons.Person,
            contentDescription = null,
            tint = Accent.copy(alpha = 0.8f),
            modifier = Modifier.size(26.dp),
        )
    }
}

/**
 * Кнопка подписки. Пока идёт запрос, кнопка неактивна; при отсутствии входа
 * она тоже неактивна и рядом в шапке видно «Нужен вход для подписки».
 */
@Composable
private fun SubscribeButton(
    subscribed: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
    val shape = RoundedCornerShape(12.dp)
    if (subscribed) {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            shape = shape,
            contentPadding = contentPadding,
        ) {
            Icon(AppIcons.CheckCircle, null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Вы подписаны", fontSize = 12.sp, maxLines = 1)
        }
    } else {
        Button(
            onClick = onClick,
            enabled = enabled,
            shape = shape,
            contentPadding = contentPadding,
        ) {
            Icon(AppIcons.Person, null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Подписаться", fontSize = 12.sp, maxLines = 1)
        }
    }
}
