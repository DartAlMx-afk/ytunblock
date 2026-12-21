package ru.ytunblock.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.ytunblock.app.EngineState
import ru.ytunblock.app.data.AppSettings
import ru.ytunblock.app.data.IncomingLink
import ru.ytunblock.app.ui.components.VideoThumbnail
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.util.YouTubeMeta

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IncomingScreen(
    link: IncomingLink,
    settings: AppSettings,
    engine: EngineState,
    onDefer: (String?) -> Unit,
    onDownload: (String?) -> Unit,
    onOpenInYouTube: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)
    var title by remember(link.videoId) { mutableStateOf<String?>(null) }
    var loadingTitle by remember(link.videoId) { mutableStateOf(true) }

    LaunchedEffect(link.videoId) {
        title = YouTubeMeta.fetchTitle(link.videoId)
        loadingTitle = false
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Скачать или отложить") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(AppIcons.Close, contentDescription = "Закрыть")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            VideoThumbnail(
                videoId = link.videoId,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
                corner = 16.dp,
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (loadingTitle) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = Accent,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Загружаем название…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = title ?: "Видео YouTube",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = link.url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (!engine.ready && engine.error != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f),
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Загрузка недоступна: ${engine.error.take(200)}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Text(
                text = "Качество: ${settings.quality}p" +
                    if (settings.subfolder.isNotBlank()) " • папка «${settings.subfolder}»" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = { onDownload(title) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(AppIcons.Download, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Скачать (${settings.quality}p)", fontWeight = FontWeight.SemiBold)
            }

            OutlinedButton(
                onClick = { onDefer(title) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(AppIcons.Schedule, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Отложить")
            }

            TextButton(
                onClick = onOpenInYouTube,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AppIcons.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Открыть в YouTube")
            }

            Text(
                text = "«Отложить» сохранит ссылку в приложении. Когда вы вернётесь из YouTube, " +
                    "приложение спросит, посмотрели ли вы видео.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
    }
}
