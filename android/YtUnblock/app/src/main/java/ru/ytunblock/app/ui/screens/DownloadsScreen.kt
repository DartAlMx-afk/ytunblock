package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.data.DownloadStatus
import ru.ytunblock.app.data.Storage
import ru.ytunblock.app.ui.components.EmptyState
import ru.ytunblock.app.ui.components.MainMenuButton
import ru.ytunblock.app.ui.components.VideoThumbnail
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    items: List<DownloadItem>,
    onWatch: (String) -> Unit,
    onRetry: (DownloadItem) -> Unit,
    onCancel: (DownloadItem) -> Unit,
    onDelete: (DownloadItem) -> Unit,
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    val active = items.count { it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED }

    Column(modifier = modifier.fillMaxSize()) {
        if (!embedded) {
            TopAppBar(
                title = {
                    Column {
                        Text("Загрузки")
                        if (items.isNotEmpty()) {
                            Text(
                                if (active > 0) "Активных: $active" else "Файлы в памяти приложения",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                actions = {
                    MainMenuButton(onOpenVpn = onOpenVpn, onOpenSettings = onOpenSettings)
                },
            )
        } else if (active > 0) {
            Text(
                "Активных загрузок: $active",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        if (items.isEmpty()) {
            EmptyState(
                icon = AppIcons.Download,
                title = "Загрузок пока нет",
                text = "Поделитесь ссылкой из YouTube и нажмите «Скачать». Файл появится здесь.",
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    DownloadCard(
                        item = item,
                        onWatch = { onWatch(item.id) },
                        onRetry = { onRetry(item) },
                        onCancel = { onCancel(item) },
                        onDelete = { onDelete(item) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadCard(
    item: DownloadItem,
    onWatch: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val file = item.filePath?.let(::File)
    val fileExists = file?.exists() == true

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row {
                VideoThumbnail(
                    videoId = item.videoId,
                    modifier = Modifier.width(120.dp).height(68.dp),
                    corner = 10.dp,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${item.quality}p",
                            style = MaterialTheme.typography.labelSmall,
                            color = Accent,
                        )
                        if (item.status == DownloadStatus.DONE) {
                            Text(
                                text = " • ${Storage.formatBytes(file?.length() ?: 0L)}" +
                                    if (item.watched) " • просмотрено" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (item.status == DownloadStatus.RUNNING) {
                            Text(
                                text = " • ${(item.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        text = statusText(item, fileExists),
                        style = MaterialTheme.typography.labelSmall,
                        color = when (item.status) {
                            DownloadStatus.ERROR -> MaterialTheme.colorScheme.error
                            DownloadStatus.DONE -> Color(0xFF6FD08C)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (item.status == DownloadStatus.RUNNING || item.status == DownloadStatus.QUEUED) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = Accent,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }

            if (item.status == DownloadStatus.ERROR && !item.error.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = item.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (item.status) {
                    DownloadStatus.DONE -> {
                        FilledTonalButton(
                            onClick = onWatch,
                            enabled = fileExists,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(AppIcons.PlayArrow, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Смотреть")
                        }
                    }

                    DownloadStatus.RUNNING, DownloadStatus.QUEUED -> {
                        TextButton(onClick = onCancel) {
                            Text("Отменить", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    DownloadStatus.ERROR, DownloadStatus.CANCELED -> {
                        TextButton(onClick = onRetry) {
                            Icon(AppIcons.Refresh, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Повторить")
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                if (!fileExists) {
                    Text(
                        text = if (item.status == DownloadStatus.DONE) "Файл удалён" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        AppIcons.Delete,
                        contentDescription = "Удалить",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

private fun statusText(item: DownloadItem, fileExists: Boolean): String = when (item.status) {
    DownloadStatus.QUEUED -> "В очереди"
    DownloadStatus.RUNNING -> if (item.progress <= 0f) "Подготовка…" else "Скачивается…"
    DownloadStatus.DONE -> if (fileExists) "Готово" else "Файл не найден на диске"
    DownloadStatus.ERROR -> "Ошибка"
    DownloadStatus.CANCELED -> "Отменено"
}
