package ru.ytunblock.app.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import ru.ytunblock.app.net.CommentsState
import ru.ytunblock.app.net.ReactionState
import ru.ytunblock.app.player.NowPlaying
import ru.ytunblock.app.player.PlayState
import ru.ytunblock.app.player.PlaybackController
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import java.util.Locale

/**
 * Экран плеера: локальный файл или поток YouTube. Управление идёт через
 * [PlaybackController] → MediaController → ExoPlayer в фоновом сервисе.
 */
@UnstableApi
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    playback: PlaybackController,
    now: NowPlaying,
    playState: PlayState,
    controller: MediaController?,
    deleteAfterWatch: Boolean,
    reaction: ReactionState,
    comments: CommentsState,
    signedIn: Boolean,
    onCloseScreen: () -> Unit,
    onStop: () -> Unit,
    onWatched90: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    onOpenComments: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var landscape by remember {
        mutableStateOf(activity?.resources?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }
    var isPlaying by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var speed by remember { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var watchedSent by remember(now.videoId, now.filePath) { mutableStateOf(false) }

    BackHandler { onCloseScreen() }

    DisposableEffect(Unit) {
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            playback.savePositionNow()
        }
    }

    LaunchedEffect(controller, now.videoId) {
        position = 0L
        duration = 0L
        while (true) {
            val player = controller
            if (player != null) {
                isPlaying = player.isPlaying
                val actualDuration = player.duration
                if (actualDuration > 0) duration = actualDuration
                if (!dragging) position = player.currentPosition.coerceAtLeast(0L)
                speed = player.playbackParameters.speed
                if (now.isLocal && !watchedSent && duration > 0 && position >= duration * 0.9) {
                    watchedSent = true
                    onWatched90()
                }
            }
            delay(400)
        }
    }

    fun toggleFullscreen() {
        val next = !landscape
        activity?.requestedOrientation = if (next) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        landscape = next
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        when (playState) {
            is PlayState.Error, is PlayState.Resolving, PlayState.Idle -> {
                // Даже если поток ещё не подключён (или сеть недоступна),
                // показываем превью, название, оценки и комментарии.
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    PlayerStatus(
                        now = now,
                        state = playState,
                        onRetry = { playback.retry() },
                        onClose = onCloseScreen,
                        onStop = onStop,
                        compact = true,
                    )
                    if (!now.isLocal && now.videoId.isNotBlank()) {
                        InfoPanel(
                            now = now,
                            speed = speed,
                            deleteAfterWatch = deleteAfterWatch,
                            reaction = reaction,
                            comments = comments,
                            signedIn = signedIn,
                            onSpeed = { playback.setSpeed(it) },
                            onQuality = { playback.setQuality(it) },
                            onBackground = onCloseScreen,
                            onNext = { playback.next() },
                            onStop = onStop,
                            onLike = onLike,
                            onDislike = onDislike,
                            onOpenComments = onOpenComments,
                            modifier = Modifier.fillMaxWidth(),
                            scrollable = false,
                        )
                    }
                }
            }

            PlayState.Ready -> {
                if (landscape) {
                    Box(Modifier.fillMaxSize()) {
                        VideoSurface(controller)
                        LandscapeOverlay(
                            now = now,
                            isPlaying = isPlaying,
                            position = position,
                            duration = duration,
                            speed = speed,
                            dragging = dragging,
                            dragValue = dragValue,
                            onDrag = { dragging = true; dragValue = it },
                            onDragFinished = {
                                playback.seekTo(dragValue.toLong())
                                position = dragValue.toLong()
                                dragging = false
                            },
                            onTogglePlay = { playback.togglePlay() },
                            onSeekBy = { playback.seekBy(it) },
                            onSpeed = { playback.setSpeed(it) },
                            onQuality = { playback.setQuality(it) },
                            onBackground = onCloseScreen,
                            onStop = onStop,
                            onFullscreen = { toggleFullscreen() },
                            onNext = { playback.next() },
                            reaction = reaction,
                            signedIn = signedIn,
                            onLike = onLike,
                            onDislike = onDislike,
                        )
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f),
                        ) {
                            VideoSurface(controller)
                            PortraitOverlay(
                                now = now,
                                isPlaying = isPlaying,
                                position = position,
                                duration = duration,
                                dragging = dragging,
                                dragValue = dragValue,
                                onDrag = { dragging = true; dragValue = it },
                                onDragFinished = {
                                    playback.seekTo(dragValue.toLong())
                                    position = dragValue.toLong()
                                    dragging = false
                                },
                                onTogglePlay = { playback.togglePlay() },
                                onSeekBy = { playback.seekBy(it) },
                                onClose = onCloseScreen,
                                onStop = onStop,
                                onFullscreen = { toggleFullscreen() },
                            )
                        }
                        InfoPanel(
                            now = now,
                            speed = speed,
                            deleteAfterWatch = deleteAfterWatch,
                            reaction = reaction,
                            comments = comments,
                            signedIn = signedIn,
                            onSpeed = { playback.setSpeed(it) },
                            onQuality = { playback.setQuality(it) },
                            onBackground = onCloseScreen,
                            onNext = { playback.next() },
                            onStop = onStop,
                            onLike = onLike,
                            onDislike = onDislike,
                            onOpenComments = onOpenComments,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ поверхность

@Composable
private fun VideoSurface(controller: MediaController?) {
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setBackgroundColor(android.graphics.Color.BLACK)
                keepScreenOn = true
            }
        },
        update = { view -> view.player = controller },
        modifier = Modifier.fillMaxSize(),
    )
}

// ------------------------------------------------------------------- оверлеи

@Composable
private fun PortraitOverlay(
    now: NowPlaying,
    isPlaying: Boolean,
    position: Long,
    duration: Long,
    dragging: Boolean,
    dragValue: Float,
    onDrag: (Float) -> Unit,
    onDragFinished: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onClose: () -> Unit,
    onStop: () -> Unit,
    onFullscreen: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        TopGradient {
            IconButton(onClick = onClose) {
                Icon(AppIcons.ArrowBack, contentDescription = "Свернуть в фон", tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = now.title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                now.channel.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = onFullscreen) {
                Icon(AppIcons.Fullscreen, contentDescription = "На весь экран", tint = Color.White)
            }
            IconButton(onClick = onStop) {
                Icon(AppIcons.Close, contentDescription = "Остановить", tint = Color.White)
            }
        }

        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            CenterControls(isPlaying = isPlaying, onTogglePlay = onTogglePlay, onSeekBy = onSeekBy)
        }

        BottomGradient {
            SeekRow(
                position = position,
                duration = duration,
                dragging = dragging,
                dragValue = dragValue,
                onDrag = onDrag,
                onDragFinished = onDragFinished,
            )
        }
    }
}

@Composable
private fun LandscapeOverlay(
    now: NowPlaying,
    isPlaying: Boolean,
    position: Long,
    duration: Long,
    speed: Float,
    dragging: Boolean,
    dragValue: Float,
    onDrag: (Float) -> Unit,
    onDragFinished: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onSpeed: (Float) -> Unit,
    onQuality: (Int) -> Unit,
    onBackground: () -> Unit,
    onStop: () -> Unit,
    onFullscreen: () -> Unit,
    onNext: () -> Unit,
    reaction: ReactionState,
    signedIn: Boolean,
    onLike: () -> Unit,
    onDislike: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        TopGradient {
            IconButton(onClick = onBackground) {
                Icon(AppIcons.ArrowBack, contentDescription = "Свернуть в фон", tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    now.title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(now.channel.ifBlank { if (now.isLocal) "Локальный файл" else "YouTube" })
                        if (now.quality > 0) append(" • ${now.quality}p")
                        now.source?.let { append(" • $it") }
                    },
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
            if (now.hasNext) {
                IconButton(onClick = onNext) {
                    Icon(AppIcons.SkipNext, contentDescription = "Следующее", tint = Color.White)
                }
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            CenterControls(isPlaying = isPlaying, onTogglePlay = onTogglePlay, onSeekBy = onSeekBy)
        }
        BottomGradient {
            SeekRow(
                position = position,
                duration = duration,
                dragging = dragging,
                dragValue = dragValue,
                onDrag = onDrag,
                onDragFinished = onDragFinished,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onLike, enabled = signedIn && !reaction.pending) {
                    Icon(
                        AppIcons.ThumbUp,
                        contentDescription = "Нравится",
                        tint = if (reaction.liked) Accent else Color.White,
                    )
                }
                IconButton(onClick = onDislike, enabled = signedIn && !reaction.pending) {
                    Icon(
                        AppIcons.ThumbDown,
                        contentDescription = "Не нравится",
                        tint = if (reaction.disliked) Accent else Color.White,
                    )
                }
                TextButton(onClick = { onSpeed(nextSpeed(speed)) }) {
                    Text("${formatSpeed(speed)}×", color = Color.White)
                }
                if (!now.isLocal) {
                    TextButton(onClick = { onQuality(nextQuality(now.quality)) }) {
                        Text("${now.quality}p", color = Color.White)
                    }
                }
                TextButton(onClick = onBackground) {
                    Icon(AppIcons.Headset, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("В фон", color = Color.White)
                }
                TextButton(onClick = onStop) {
                    Text("Стоп", color = Color.White)
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onFullscreen) {
                    Icon(AppIcons.FullscreenExit, contentDescription = "Выйти из полноэкранного", tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun TopGradient(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = 0.8f), Color.Transparent),
                )
            )
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun BottomGradient(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)),
                )
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        content = content,
    )
}

@Composable
private fun CenterControls(
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    onSeekBy: (Long) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleButton(text = "−10", description = "Назад на 10 секунд") { onSeekBy(-10_000) }
        IconButton(
            onClick = onTogglePlay,
            modifier = Modifier
                .size(68.dp)
                .background(Color.Black.copy(alpha = 0.45f), CircleShape),
            colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White),
        ) {
            Icon(
                imageVector = if (isPlaying) AppIcons.Pause else AppIcons.PlayArrow,
                contentDescription = if (isPlaying) "Пауза" else "Играть",
                modifier = Modifier.size(40.dp),
            )
        }
        CircleButton(text = "+10", description = "Вперёд на 10 секунд") { onSeekBy(10_000) }
    }
}

@Composable
private fun CircleButton(text: String, description: String, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(52.dp)
            .semantics { contentDescription = description }
            .background(Color.Black.copy(alpha = 0.4f), CircleShape),
        colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White),
    ) {
        Text(text, color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SeekRow(
    position: Long,
    duration: Long,
    dragging: Boolean,
    dragValue: Float,
    onDrag: (Float) -> Unit,
    onDragFinished: () -> Unit,
) {
    val max = duration.coerceAtLeast(1L).toFloat()
    Slider(
        value = (if (dragging) dragValue else position.toFloat()).coerceIn(0f, max),
        onValueChange = onDrag,
        onValueChangeFinished = onDragFinished,
        valueRange = 0f..max,
        enabled = duration > 0,
        colors = SliderDefaults.colors(
            thumbColor = Accent,
            activeTrackColor = Accent,
            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(formatTime(if (dragging) dragValue.toLong() else position), color = Color.White, style = MaterialTheme.typography.labelSmall)
        Text(formatTime(duration), color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall)
    }
}

// --------------------------------------------------------------- информация

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InfoPanel(
    now: NowPlaying,
    speed: Float,
    deleteAfterWatch: Boolean,
    reaction: ReactionState,
    comments: CommentsState,
    signedIn: Boolean,
    onSpeed: (Float) -> Unit,
    onQuality: (Int) -> Unit,
    onBackground: () -> Unit,
    onNext: () -> Unit,
    onStop: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    onOpenComments: () -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
) {
    val scrollState = rememberScrollState()
    Column(
        modifier
            .fillMaxWidth()
            .then(if (scrollable) Modifier.verticalScroll(scrollState) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            now.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            buildString {
                append(now.channel.ifBlank { if (now.isLocal) "Локальный файл" else "YouTube" })
                if (now.quality > 0) append(" • ${now.quality}p")
                now.source?.let { append(" • $it") }
            },
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.65f),
        )

        if (!now.isLocal) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = reaction.liked,
                    onClick = onLike,
                    enabled = signedIn && !reaction.pending,
                    label = { Text("Нравится") },
                    leadingIcon = { Icon(AppIcons.ThumbUp, null, modifier = Modifier.size(16.dp)) },
                    colors = chipColors(),
                )
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    selected = reaction.disliked,
                    onClick = onDislike,
                    enabled = signedIn && !reaction.pending,
                    label = { Text("Не нравится") },
                    leadingIcon = { Icon(AppIcons.ThumbDown, null, modifier = Modifier.size(16.dp)) },
                    colors = chipColors(),
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onOpenComments) {
                    Icon(AppIcons.Comment, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        if (comments.loaded) "Комментарии (${comments.items.size})" else "Комментарии",
                        fontSize = 12.sp,
                        color = Accent,
                    )
                }
            }
            if (!signedIn) {
                Text(
                    "Нужен вход: вставьте cookies в настройках, чтобы ставить отметки.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.55f),
                )
            }

            Spacer(Modifier.height(12.dp))
            Text("Качество", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(360, 720, 1080).forEach { quality ->
                    FilterChip(
                        selected = now.quality == quality,
                        onClick = { onQuality(quality) },
                        label = { Text("${quality}p") },
                        colors = chipColors(),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Text("Скорость", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
        Spacer(Modifier.height(4.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SPEEDS.forEach { value ->
                FilterChip(
                    selected = kotlin.math.abs(speed - value) < 0.01f,
                    onClick = { onSpeed(value) },
                    label = { Text("${formatSpeed(value)}×") },
                    colors = chipColors(),
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onBackground, shape = RoundedCornerShape(12.dp)) {
                Icon(AppIcons.Headset, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("В фон")
            }
            OutlinedButton(onClick = onStop, shape = RoundedCornerShape(12.dp)) {
                Icon(AppIcons.Close, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Стоп")
            }
        }

        if (now.hasNext) {
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onNext,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AppIcons.SkipNext, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Следующее: ${now.queue.getOrNull(now.index + 1)?.title.orEmpty()}", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            text = buildString {
                append("Позиция сохраняется автоматически — можно вернуться к видео с того же места.")
                if (now.isLocal && deleteAfterWatch) append("\nФайл удалится после 90% просмотра.")
            },
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.5f),
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun chipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = Accent.copy(alpha = 0.22f),
    selectedLabelColor = Accent,
    labelColor = Color.White.copy(alpha = 0.85f),
)

// ---------------------------------------------------------------- состояния

@Composable
private fun PlayerStatus(
    now: NowPlaying,
    state: PlayState,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    var dots by remember { mutableIntStateOf(1) }
    LaunchedEffect(state) {
        if (state !is PlayState.Resolving) return@LaunchedEffect
        while (true) {
            delay(420)
            dots = dots % 3 + 1
        }
    }

    Column(
        modifier = modifier.then(
            if (compact) {
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(24.dp)
            },
        ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = if (compact) Arrangement.Top else Arrangement.Center,
    ) {
        when (state) {
            is PlayState.Resolving -> {
                // Скелетон: превью и название видны сразу, пока идёт резолв.
                if (!now.isLocal && now.thumbnailUrl != null) {
                    AsyncImage(
                        model = now.thumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF1A1D22)),
                    )
                    Spacer(Modifier.height(14.dp))
                }
                Text(
                    now.title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (now.channel.isNotBlank() || now.quality > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        buildString {
                            append(now.channel.ifBlank { "YouTube" })
                            if (now.quality > 0) append(" • ${now.quality}p")
                        },
                        color = Color.White.copy(alpha = 0.6f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(20.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        color = Accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        (if (now.isLocal) "Подключаем файл" else "Подключаем поток") + ".".repeat(dots),
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    state.stage,
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                state.hint?.let { hint ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        hint,
                        color = Color.White.copy(alpha = 0.45f),
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            is PlayState.Error -> {
                Icon(
                    AppIcons.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(44.dp),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "Не удалось включить видео",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    state.message,
                    color = Color.White.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                Button(onClick = onRetry, shape = RoundedCornerShape(12.dp)) {
                    Icon(AppIcons.Refresh, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Повторить")
                }
            }

            else -> CircularProgressIndicator(color = Accent)
        }

        if (state !is PlayState.Resolving) {
            Spacer(Modifier.height(22.dp))
            Text(
                now.title,
                color = Color.White.copy(alpha = 0.65f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onClose, shape = RoundedCornerShape(12.dp)) {
                Text("В фон")
            }
            TextButton(onClick = onStop) {
                Text("Закрыть", color = Color.White.copy(alpha = 0.7f))
            }
        }
    }
}

// ------------------------------------------------------------------- helper

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private val QUALITIES = listOf(360, 720, 1080)

private fun nextSpeed(current: Float): Float {
    val index = SPEEDS.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
    return SPEEDS[(index + 1).mod(SPEEDS.size)]
}

private fun nextQuality(current: Int): Int {
    val index = QUALITIES.indexOfFirst { it == current }.let { if (it < 0) 1 else it }
    return QUALITIES[(index + 1).mod(QUALITIES.size)]
}

private fun formatSpeed(value: Float): String =
    if (value == value.toInt().toFloat()) "${value.toInt()}" else String.format(Locale.US, "%.2f", value).trimEnd('0')

private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
