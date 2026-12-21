package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.ytunblock.app.data.DeferredItem
import ru.ytunblock.app.ui.components.EmptyState
import ru.ytunblock.app.ui.components.MainMenuButton
import ru.ytunblock.app.ui.components.VideoThumbnail
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeferredScreen(
    items: List<DeferredItem>,
    quality: Int,
    onOpenInYouTube: (String) -> Unit,
    onDownload: (DeferredItem) -> Unit,
    onDelete: (String) -> Unit,
    onClearAll: () -> Unit,
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    var confirmClear by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize()) {
        if (!embedded) {
            TopAppBar(
                title = {
                    Column {
                        Text("Отложенные")
                        if (items.isNotEmpty()) {
                            Text(
                                "${items.size} видео",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    if (items.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }) {
                            Text("Очистить", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    MainMenuButton(onOpenVpn = onOpenVpn, onOpenSettings = onOpenSettings)
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        } else if (items.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${items.size} видео · свайп в сторону — удалить",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { confirmClear = true }) {
                    Text("Очистить", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        if (items.isEmpty()) {
            EmptyState(
                icon = AppIcons.Schedule,
                title = "Пока ничего не отложено",
                text = "Поделитесь ссылкой из YouTube и выберите «Отложить» — видео появится здесь.",
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    DeferredCard(
                        item = item,
                        quality = quality,
                        onOpenInYouTube = { onOpenInYouTube(item.id) },
                        onDownload = { onDownload(item) },
                        onDelete = { onDelete(item.id) },
                    )
                }
                item {
                    Text(
                        text = "Свайп в сторону — удалить. Приложение не видит, досмотрели ли вы видео " +
                            "в YouTube, поэтому после возврата спросит об этом.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить список?") },
            text = { Text("Все отложенные ссылки будут удалены. Скачанные файлы останутся.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    onClearAll()
                }) { Text("Удалить всё") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Отмена") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeferredCard(
    item: DeferredItem,
    quality: Int,
    onOpenInYouTube: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value != SwipeToDismissBoxValue.Settled) {
                onDelete()
                true
            } else false
        },
        positionalThreshold = { distance -> distance * 0.4f },
    )

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = true,
        enableDismissFromEndToStart = true,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.18f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    AppIcons.Delete,
                    contentDescription = "Удалить",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        },
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp)) {
                Row {
                    VideoThumbnail(
                        videoId = item.id,
                        modifier = Modifier.width(120.dp).height(68.dp),
                        corner = 10.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Добавлено ${formatDate(item.addedAt)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onOpenInYouTube) {
                        Icon(AppIcons.OpenInNew, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Открыть в YouTube")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDownload) {
                        Icon(AppIcons.Download, null, modifier = Modifier.size(16.dp), tint = Accent)
                        Spacer(Modifier.width(6.dp))
                        Text("Скачать " + "$quality" + "p", color = Accent)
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
}

internal fun formatDate(timestamp: Long): String {
    if (timestamp <= 0) return "—"
    val format = SimpleDateFormat("d MMM, HH:mm", Locale("ru"))
    return format.format(Date(timestamp))
}
