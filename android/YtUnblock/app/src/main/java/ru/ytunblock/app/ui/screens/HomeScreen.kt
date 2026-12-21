package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ytunblock.app.net.FeedState
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.components.MainMenuButton
import ru.ytunblock.app.ui.components.VideoFeed
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: FeedState,
    deferredIds: Set<String>,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onEnableDemo: () -> Unit,
    onDisableDemo: () -> Unit,
    onLoadMore: () -> Unit,
    onVideoClick: (YtVideo) -> Unit,
    onDefer: (YtVideo) -> Unit,
    onDownload: (YtVideo) -> Unit,
    onChannelClick: (YtVideo) -> Unit,
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            AppIcons.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.width(9.dp))
                    Column {
                        Text("YtUnblock", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(
                            "YouTube",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            actions = {
                if (!state.demo) {
                    IconButton(onClick = onRefresh) {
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
            onChannelClick = onChannelClick,
            onDiagnostics = onOpenDiagnostics,
            emptyTitle = "Рекомендаций пока нет",
            emptyText = "Обновите ленту или зайдите в поиск.",
        )
    }
}
