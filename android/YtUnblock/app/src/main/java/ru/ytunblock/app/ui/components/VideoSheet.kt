package ru.ytunblock.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import ru.ytunblock.app.net.ReactionState
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.util.YouTubeMeta

/** Нижний лист с действиями по видео — открывается по нажатию на карточку. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoSheet(
    video: YtVideo,
    deferred: Boolean,
    quality: Int,
    reaction: ReactionState,
    canReact: Boolean,
    onDismiss: () -> Unit,
    onWatch: () -> Unit,
    onDefer: () -> Unit,
    onDownload: () -> Unit,
    onOpenChannel: () -> Unit,
    onOpenInYouTube: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    onComments: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    fun close(action: () -> Unit) {
        scope.launch {
            sheetState.hide()
            action()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 28.dp)) {
            Row {
                AsyncImage(
                    model = YouTubeMeta.thumbnailUrl(video.videoId),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(132.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF1A1D22)),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        video.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (video.durationText != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            video.durationText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            if (video.metaText.isNotBlank()) {
                Text(
                    video.metaText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (video.channelId != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { close(onOpenChannel) }
                        .padding(vertical = 4.dp),
                ) {
                    Icon(
                        AppIcons.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "Перейти на канал",
                        style = MaterialTheme.typography.bodySmall,
                        color = Accent,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = reaction.liked,
                    onClick = onLike,
                    enabled = canReact && !reaction.pending,
                    label = { Text("Нравится", fontSize = 12.sp) },
                    leadingIcon = {
                        Icon(AppIcons.ThumbUp, null, modifier = Modifier.size(16.dp))
                    },
                    colors = reactionChipColors(),
                )
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    selected = reaction.disliked,
                    onClick = onDislike,
                    enabled = canReact && !reaction.pending,
                    label = { Text("Не нравится", fontSize = 12.sp) },
                    leadingIcon = {
                        Icon(AppIcons.ThumbDown, null, modifier = Modifier.size(16.dp))
                    },
                    colors = reactionChipColors(),
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { close(onComments) }) {
                    Icon(AppIcons.Comment, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Комментарии", fontSize = 12.sp, color = Accent)
                }
            }
            if (!canReact) {
                Text(
                    "Нужен вход: вставьте cookies в настройках, чтобы ставить отметки.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { close(onWatch) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AppIcons.PlayArrow, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Смотреть здесь")
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { close(onDefer) },
                enabled = !deferred,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    if (deferred) AppIcons.CheckCircle else AppIcons.Schedule,
                    null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(if (deferred) "Уже в отложенных" else "Отложить")
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { close(onDownload) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AppIcons.Download, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Скачать ${quality}p")
            }
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = { close(onOpenInYouTube) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AppIcons.OpenInNew, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Открыть в YouTube", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun reactionChipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = Accent.copy(alpha = 0.18f),
    selectedLabelColor = Accent,
    selectedLeadingIconColor = Accent,
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    iconColor = MaterialTheme.colorScheme.onSurfaceVariant,
)
