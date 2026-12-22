package ru.ytunblock.app.ui.web

import android.media.MediaMetadataRetriever
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.ytunblock.app.data.DeferredItem
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.data.DownloadStatus
import ru.ytunblock.app.data.Storage
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.util.YouTubeMeta
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Тёмная тема YouTube для экранов «Отложенные»/«Загрузки» web-сборки
 * (мокап android/design/mockup/03-deferred.png, 04-downloads.png).
 * Отдельный файл, чтобы не трогать общие нативные DeferredScreen/DownloadsScreen.
 */
internal object YtUi {
    val Bg = Color(0xFF0F0F0F)
    val Card = Color(0xFF181818)
    val Chip = Color(0xFF272727)
    val Text = Color(0xFFF1F1F1)
    val Dim = Color(0xFFAAAAAA)
    val Line = Color.White.copy(alpha = 0.065f)
    val Red = Color(0xFFFF0033)
    val Green = Color(0xFF7EE2A8)
    val GreenDot = Color(0xFF4CC97D)
    val Error = Color(0xFFFF7A8E)
    val Track = Color(0xFF3A3A3A)
}

/** Метаданные локального файла (длительность и автор из тегов). */
internal data class LocalMediaMeta(
    val durationMs: Long = 0L,
    val artist: String? = null,
)

/** Наличие и размер файла на диске; null — ещё проверяется в фоне. */
internal data class LocalFileInfo(
    val exists: Boolean,
    val size: Long,
)

/** Проверка файла (exists/length) в IO, не в композиции и не на main. */
@Composable
internal fun rememberLocalFileInfo(path: String?): LocalFileInfo? {
    val state = produceState<LocalFileInfo?>(initialValue = null, path) {
        value = if (path.isNullOrBlank()) {
            LocalFileInfo(exists = false, size = 0L)
        } else {
            withContext(Dispatchers.IO) {
                val file = File(path)
                val exists = runCatching { file.exists() }.getOrDefault(false)
                LocalFileInfo(
                    exists = exists,
                    size = if (exists) runCatching { file.length() }.getOrDefault(0L) else 0L,
                )
            }
        }
    }
    return state.value
}

@Composable
internal fun rememberLocalMediaMeta(path: String?): LocalMediaMeta? {
    val state = produceState<LocalMediaMeta?>(initialValue = null, path) {
        value = if (path.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) { readLocalMediaMeta(path) }
        }
    }
    return state.value
}

private fun readLocalMediaMeta(path: String): LocalMediaMeta? {
    if (!File(path).exists()) return null
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        val durationMs = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()
            ?.coerceAtLeast(0L) ?: 0L
        val artist = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        LocalMediaMeta(durationMs, artist)
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { retriever.release() }
    }
}

/** Короткая длительность для карточек: «0:19», «9:56», «1:02:03». */
internal fun formatShortDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

private fun formatAddedAt(timestamp: Long): String {
    if (timestamp <= 0) return "—"
    return runCatching {
        SimpleDateFormat("d MMM", Locale("ru")).format(Date(timestamp))
    }.getOrDefault("—")
}

// ------------------------------------------------------------------ шапка

@Composable
internal fun WebLibraryHeader(
    title: String,
    count: String,
    clearEnabled: Boolean,
    onBack: () -> Unit,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(start = 6.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                AppIcons.ArrowBack,
                contentDescription = "Назад",
                tint = YtUi.Text,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = title,
            color = YtUi.Text,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.3).sp,
            maxLines = 1,
            modifier = Modifier.padding(start = 2.dp),
        )
        Text(
            text = count,
            color = YtUi.Dim,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(start = 4.dp, top = 3.dp),
        )
        Spacer(Modifier.weight(1f))
        if (clearEnabled) {
            val tint = YtUi.Dim
            Row(
                modifier = Modifier
                    .height(36.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(role = Role.Button, onClick = onClear)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    AppIcons.DeleteOutline,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "Очистить",
                    color = tint,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun WebLibraryTabs(
    deferredCount: Int,
    downloadsCount: String,
    selectedTab: String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LibraryTab(
            label = "Отложенные",
            count = deferredCount.toString(),
            icon = AppIcons.BookmarkBorder,
            active = selectedTab == WebLibraryActivity.TAB_DEFERRED,
            onClick = { onSelect(WebLibraryActivity.TAB_DEFERRED) },
        )
        LibraryTab(
            label = "Загрузки",
            count = downloadsCount,
            icon = AppIcons.Download,
            active = selectedTab == WebLibraryActivity.TAB_DOWNLOADS,
            onClick = { onSelect(WebLibraryActivity.TAB_DOWNLOADS) },
        )
    }
}

@Composable
private fun LibraryTab(
    label: String,
    count: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (active) Color(0xFFF1F1F1) else YtUi.Chip
    val fg = if (active) Color(0xFF0F0F0F) else YtUi.Text
    val countColor = if (active) Color(0xFF606060) else YtUi.Dim
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
        Text(text = label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(text = count, color = countColor, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

// ------------------------------------------------------------- пустое состояние

@Composable
internal fun WebLibraryEmpty(isDownloads: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .padding(start = 16.dp, end = 16.dp, top = 24.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.02f))
            .dashedBorder(Color.White.copy(alpha = 0.16f), radius = 16.dp)
            .padding(horizontal = 18.dp, vertical = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(YtUi.Chip),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isDownloads) AppIcons.Download else AppIcons.BookmarkBorder,
                contentDescription = null,
                tint = YtUi.Dim,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = "Здесь пока пусто",
                color = YtUi.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = if (isDownloads) {
                    "Скачивайте видео кнопкой «Скачать» в меню YtUnblock"
                } else {
                    "Добавляйте видео кнопкой «Отложить» в меню YtUnblock"
                },
                color = YtUi.Dim,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }
    }
}

private fun Modifier.dashedBorder(color: Color, radius: Dp, stroke: Dp = 1.dp): Modifier =
    drawBehind {
        val strokePx = stroke.toPx()
        val inset = strokePx / 2f
        val corner = CornerRadius(radius.toPx(), radius.toPx())
        val path = Path().apply {
            addRoundRect(
                RoundRect(
                    left = inset,
                    top = inset,
                    right = size.width - inset,
                    bottom = size.height - inset,
                    cornerRadius = corner,
                ),
            )
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(
                width = strokePx,
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(8.dp.toPx(), 6.dp.toPx()),
                    0f,
                ),
            ),
        )
    }

// --------------------------------------------------------------- отложенные

/**
 * Компактный переключатель автозагрузки новых отложенных видео (аналог
 * настройки ПК, по умолчанию включён). Лежит над списком «Отложенных».
 */
@Composable
internal fun AutoDownloadDeferredRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
            .fillMaxWidth()
            .height(52.dp)
            .clip(shape)
            .background(YtUi.Card)
            .border(1.dp, YtUi.Line, shape)
            // Вся строка — один переключатель (accessibility): нажатие в любом
            // месте меняет состояние ровно один раз; Switch — только индикатор.
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "Автозагрузка отложенных",
                color = YtUi.Text,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Text(
                text = "Новые видео из «Отложенных» скачиваются сразу",
                color = YtUi.Dim,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = YtUi.Bg,
                checkedTrackColor = YtUi.GreenDot,
                uncheckedThumbColor = YtUi.Dim,
                uncheckedTrackColor = YtUi.Chip,
                uncheckedBorderColor = YtUi.Line,
            ),
        )
    }
}

@Composable
internal fun DeferredList(
    items: List<DeferredItem>,
    onWatch: (DeferredItem) -> Unit,
    onDownload: (DeferredItem) -> Unit,
    onDelete: (DeferredItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) {
        WebLibraryEmpty(isDownloads = false, modifier = modifier)
        return
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(items, key = { it.id }) { item ->
            DeferredCard(
                item = item,
                onWatch = { onWatch(item) },
                onDownload = { onDownload(item) },
                onDelete = { onDelete(item) },
            )
        }
    }
}

@Composable
private fun DeferredCard(
    item: DeferredItem,
    onWatch: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(YtUi.Card)
            .border(1.dp, YtUi.Line, shape)
            .padding(10.dp),
    ) {
        VideoThumb(
            videoId = item.id,
            durationText = null,
            width = 136.dp,
            height = 78.dp,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 11.dp)
                .defaultMinSize(minHeight = 78.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                CardTitle(item.title)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "YouTube",
                        color = YtUi.Dim,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                    )
                    MetaDot()
                    Text(
                        text = "добавлено ${formatAddedAt(item.addedAt)}",
                        color = YtUi.Dim,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
            Row(
                modifier = Modifier.padding(top = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PillButton(
                    text = "Смотреть",
                    icon = AppIcons.PlayArrow,
                    light = true,
                    iconSize = 12.dp,
                    onClick = onWatch,
                )
                IconSquareButton(
                    icon = AppIcons.Download,
                    description = "Скачать",
                    tint = Color(0xFFC9C9C9),
                    onClick = onDownload,
                )
                IconSquareButton(
                    icon = AppIcons.DeleteOutline,
                    description = "Удалить",
                    tint = Color(0xFF8F8F8F),
                    background = Color.Transparent,
                    onClick = onDelete,
                )
            }
        }
    }
}

// ----------------------------------------------------------------- загрузки

@Composable
internal fun DownloadsList(
    items: List<DownloadItem>,
    onWatch: (DownloadItem) -> Unit,
    onRetry: (DownloadItem) -> Unit,
    onCancel: (DownloadItem) -> Unit,
    onDelete: (DownloadItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) {
        WebLibraryEmpty(isDownloads = true, modifier = modifier)
        return
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(items, key = { it.id }) { item ->
            DownloadCard(
                item = item,
                onWatch = { onWatch(item) },
                onRetry = { onRetry(item) },
                onCancel = { onCancel(item) },
                onDelete = { onDelete(item) },
            )
        }
        item(key = "__downloads_note") {
            Text(
                text = "Файлы хранятся в приложении и доступны без интернета",
                color = Color(0xFF6E6E6E),
                fontSize = 10.5.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, start = 18.dp, end = 18.dp),
            )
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
    val shape = RoundedCornerShape(14.dp)
    // exists()/length() — только в фоне (produceState + Dispatchers.IO).
    val fileInfo = rememberLocalFileInfo(
        if (item.status == DownloadStatus.DONE) item.filePath else null,
    )
    val fileExists = fileInfo?.exists == true
    val meta = rememberLocalMediaMeta(
        if (item.status == DownloadStatus.DONE && fileExists) item.filePath else null,
    )
    val durationText = meta?.durationMs?.takeIf { it > 0 }?.let(::formatShortDuration)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(YtUi.Card)
            .border(1.dp, YtUi.Line, shape)
            .padding(10.dp),
    ) {
        VideoThumb(
            videoId = item.videoId,
            durationText = durationText,
            width = 136.dp,
            height = 78.dp,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 11.dp)
                .defaultMinSize(minHeight = 78.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                CardTitle(item.title)
                DownloadMetaRow(
                    item = item,
                    fileInfo = fileInfo,
                    durationText = durationText,
                )
                when (item.status) {
                    DownloadStatus.DONE -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 7.dp)
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(YtUi.GreenDot),
                        )
                    }

                    DownloadStatus.RUNNING, DownloadStatus.QUEUED -> {
                        val progress = item.progress.coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 7.dp)
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(YtUi.Track),
                        ) {
                            if (progress > 0f) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(progress)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(YtUi.Red),
                                )
                            }
                        }
                    }

                    else -> Unit
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (item.status) {
                    DownloadStatus.DONE -> {
                        PillButton(
                            text = "Смотреть",
                            icon = AppIcons.PlayArrow,
                            light = true,
                            iconSize = 12.dp,
                            onClick = onWatch,
                        )
                    }

                    DownloadStatus.RUNNING, DownloadStatus.QUEUED -> {
                        PillButton(
                            text = "Отмена",
                            icon = AppIcons.Close,
                            light = false,
                            iconSize = 13.dp,
                            onClick = onCancel,
                        )
                    }

                    DownloadStatus.ERROR, DownloadStatus.CANCELED -> {
                        PillButton(
                            text = "Повторить",
                            icon = AppIcons.Refresh,
                            light = true,
                            iconSize = 13.dp,
                            onClick = onRetry,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                IconSquareButton(
                    icon = AppIcons.DeleteOutline,
                    description = "Удалить",
                    tint = Color(0xFF8F8F8F),
                    background = Color.Transparent,
                    onClick = onDelete,
                )
            }
        }
    }
}

@Composable
private fun DownloadMetaRow(
    item: DownloadItem,
    fileInfo: LocalFileInfo?,
    durationText: String?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        when (item.status) {
            DownloadStatus.DONE -> {
                StatusDot(YtUi.GreenDot)
                val missing = fileInfo != null && !fileInfo.exists
                Text(
                    text = if (missing) "Файл не найден" else "Готово",
                    color = YtUi.Green,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                if (fileInfo != null && fileInfo.exists && fileInfo.size > 0) {
                    MetaDot()
                    Text(
                        text = Storage.formatBytes(fileInfo.size),
                        color = YtUi.Dim,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                    )
                }
                if (durationText != null) {
                    MetaDot()
                    Text(
                        text = durationText,
                        color = YtUi.Dim,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                    )
                }
            }

            DownloadStatus.RUNNING, DownloadStatus.QUEUED -> {
                StatusDot(YtUi.Red)
                Text(
                    text = if (item.status == DownloadStatus.RUNNING) "Скачивание" else "В очереди",
                    color = if (item.status == DownloadStatus.RUNNING) YtUi.Red else YtUi.Dim,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "${(item.progress.coerceIn(0f, 1f) * 100).toInt()}%",
                    color = Color(0xFFC9C9C9),
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }

            DownloadStatus.ERROR -> {
                StatusDot(YtUi.Error)
                Text(
                    text = "Ошибка загрузки",
                    color = YtUi.Error,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                if (durationText != null) {
                    MetaDot()
                    Text(
                        text = durationText,
                        color = YtUi.Dim,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                    )
                }
            }

            DownloadStatus.CANCELED -> {
                StatusDot(Color(0xFF8F8F8F))
                Text(
                    text = "Отменено",
                    color = YtUi.Dim,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

// ------------------------------------------------------------ общие элементы

@Composable
private fun CardTitle(title: String) {
    Text(
        text = title,
        color = YtUi.Text,
        fontSize = 13.5.sp,
        lineHeight = 17.5.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.05).sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun VideoThumb(
    videoId: String,
    durationText: String?,
    width: Dp,
    height: Dp,
) {
    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF222222)),
    ) {
        if (videoId.isNotBlank()) {
            AsyncImage(
                model = YouTubeMeta.thumbnailUrl(videoId),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF2A2A33), Color(0xFF1A1A1F)),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = AppIcons.PlayCircle,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.25f),
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        if (!durationText.isNullOrBlank()) {
            Text(
                text = durationText,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.82f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun MetaDot(color: Color = Color(0xFF777777)) {
    Box(
        modifier = Modifier
            .size(3.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun StatusDot(color: Color) {
    Box(
        modifier = Modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun PillButton(
    text: String,
    icon: ImageVector?,
    light: Boolean,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val bg = if (light) Color(0xFFF1F1F1) else YtUi.Chip
    val fg = if (light) Color(0xFF0F0F0F) else YtUi.Text
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(iconSize),
            )
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun IconSquareButton(
    icon: ImageVector,
    description: String,
    tint: Color,
    background: Color = YtUi.Chip,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(background)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
    }
}
