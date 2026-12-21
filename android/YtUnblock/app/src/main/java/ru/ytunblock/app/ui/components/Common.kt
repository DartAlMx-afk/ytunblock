package ru.ytunblock.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import ru.ytunblock.app.net.AuthText
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.ui.theme.SurfaceElevated
import ru.ytunblock.app.util.YouTubeMeta

@Composable
fun VideoThumbnail(
    videoId: String,
    modifier: Modifier = Modifier,
    corner: Dp = 10.dp,
) {
    AsyncImage(
        model = YouTubeMeta.thumbnailUrl(videoId),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier
            .clip(RoundedCornerShape(corner))
            .background(SurfaceElevated),
    )
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(30.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 4.dp, vertical = 6.dp),
    )
}

/**
 * Единое пустое состояние «нужен вход»: используется в библиотеке и на
 * экранах, которые без cookies бесполезны. Ведёт в настройки аккаунта,
 * а не в повтор сетевого запроса.
 */
@Composable
fun AuthRequiredState(
    modifier: Modifier = Modifier,
    title: String = AuthText.REQUIRED,
    text: String = AuthText.DETAIL,
    onLogin: (() -> Unit)? = null,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = AppIcons.Lock,
                contentDescription = null,
                tint = Accent,
                modifier = Modifier.size(30.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (onLogin != null) {
            androidx.compose.material3.Button(
                onClick = onLogin,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Icon(AppIcons.Person, null, modifier = Modifier.size(17.dp))
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                Text("Войти через Google")
            }
            TextButton(onClick = onOpenSettings) {
                Text("Вставить cookies вручную", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            androidx.compose.material3.Button(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Icon(AppIcons.Settings, null, modifier = Modifier.size(17.dp))
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                Text("Открыть настройки")
            }
        }
    }
}
