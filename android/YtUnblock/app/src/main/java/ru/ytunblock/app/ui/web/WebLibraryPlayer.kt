package ru.ytunblock.app.ui.web

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import ru.ytunblock.app.player.NowPlaying
import ru.ytunblock.app.player.PlayState
import ru.ytunblock.app.player.PlaybackController
import ru.ytunblock.app.ui.theme.AppIcons
import java.util.Locale

/**
 * Полноэкранный плеер для скачанных файлов внутри web-библиотеки
 * (мокап android/design/mockup/05-player.png).
 *
 * Управление идёт через общий [PlaybackController] → MediaController → ExoPlayer
 * в [ru.ytunblock.app.player.PlaybackService], поэтому работает и в фоне.
 */
@UnstableApi
@Composable
fun WebLibraryPlayer(
    playback: PlaybackController,
    now: NowPlaying,
    playState: PlayState,
    controller: MediaController?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    author: String? = null,
    fallbackDurationMs: Long = 0L,
) {
    var isPlaying by remember { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var savedVolume by remember { mutableFloatStateOf(1f) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }

    // Сброс позиции при смене ролика.
    LaunchedEffect(now.videoId) {
        position = 0L
        duration = 0L
    }

    // Состояние плеера — по событиям Player.Listener, без постоянного опроса.
    DisposableEffect(controller, now.videoId) {
        val player = controller
        if (player == null) {
            onDispose { }
        } else {
            val sync = {
                isPlaying = player.isPlaying
                isBuffering = player.playbackState == Player.STATE_BUFFERING
                val volume = player.volume
                isMuted = volume <= 0.001f
                if (volume > 0.001f) savedVolume = volume
                val actualDuration = player.duration
                if (actualDuration > 0) duration = actualDuration
                if (!dragging) position = player.currentPosition.coerceAtLeast(0L)
            }
            val listener = object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    sync()
                }
            }
            player.addListener(listener)
            sync()
            onDispose { player.removeListener(listener) }
        }
    }

    // Позицию обновляем только пока идёт воспроизведение (2 раза в секунду).
    LaunchedEffect(controller, now.videoId, isPlaying) {
        val player = controller ?: return@LaunchedEffect
        if (!isPlaying) return@LaunchedEffect
        while (isActive) {
            if (!dragging) position = player.currentPosition.coerceAtLeast(0L)
            val actualDuration = player.duration
            if (actualDuration > 0) duration = actualDuration
            delay(500)
        }
    }

    fun toggleMute() {
        val player = controller ?: return
        val current = player.volume
        if (current > 0.001f) {
            savedVolume = current
            player.volume = 0f
            isMuted = true
        } else {
            val restore = if (savedVolume > 0.001f) savedVolume else 1f
            player.volume = restore.coerceIn(0f, 1f)
            isMuted = false
        }
    }

    val ready = playState is PlayState.Ready
    val effectiveDuration = duration.takeIf { it > 0 } ?: fallbackDurationMs
    val total = effectiveDuration.coerceAtLeast(1L)
    val displayedMs = (if (dragging) dragValue else position.toFloat())
        .coerceIn(0f, total.toFloat())
        .toLong()
    val fraction = (displayedMs.toFloat() / total.toFloat()).coerceIn(0f, 1f)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(YtUi.Bg),
    ) {
        PlayerTopBar(title = now.title, onClose = onClose)

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            if (ready) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = 720.dp)
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .background(Color.Black),
                        contentAlignment = Alignment.Center,
                    ) {
                        VideoSurface(controller, Modifier.fillMaxSize())
                        if (isBuffering) {
                            CircularProgressIndicator(
                                color = YtUi.Red,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(30.dp),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f))
                                    .border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                                    .clickable(role = Role.Button) { playback.togglePlay() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) AppIcons.Pause else AppIcons.PlayArrow,
                                    contentDescription = if (isPlaying) "Пауза" else "Играть",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 220.dp)
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when (playState) {
                        is PlayState.Resolving -> StatusMessage(
                            title = playState.stage,
                            detail = playState.hint,
                        )

                        PlayState.Idle -> StatusMessage(title = "Подключаем…")

                        is PlayState.Error -> ErrorMessage(
                            message = playState.message,
                            onRetry = { playback.retry() },
                            onClose = onClose,
                        )

                        PlayState.Ready -> Unit
                    }
                }
            }

            // Заголовок и мета: автор · длительность + чип «Скачано».
            val durationForMeta = effectiveDuration
            val metaText = buildList {
                author?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                if (durationForMeta > 0) add(formatPlayerTime(durationForMeta))
            }.joinToString(" · ").ifBlank { "Локальный файл" }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, top = 16.dp),
            ) {
                Text(
                    text = now.title,
                    color = YtUi.Text,
                    fontSize = 19.sp,
                    lineHeight = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.2).sp,
                )
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = metaText,
                        color = YtUi.Dim,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(7.dp))
                    Row(
                        modifier = Modifier
                            .height(22.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(YtUi.GreenDot.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(YtUi.GreenDot),
                        )
                        Text(
                            text = "Скачано",
                            color = YtUi.Green,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            if (ready) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val cardShape = RoundedCornerShape(18.dp)
                    Column(
                        modifier = Modifier
                            .widthIn(max = 720.dp)
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(YtUi.Card)
                            .border(1.dp, YtUi.Line, cardShape)
                            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 14.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFF1F1F1))
                                    .clickable(role = Role.Button) { playback.togglePlay() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) AppIcons.Pause else AppIcons.PlayArrow,
                                    contentDescription = if (isPlaying) "Пауза" else "Играть",
                                    tint = Color(0xFF0F0F0F),
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                            Spacer(Modifier.width(13.dp))
                            Column(Modifier.weight(1f)) {
                                SeekBar(
                                    progress = fraction,
                                    enabled = effectiveDuration > 0,
                                    onSeekStart = { value ->
                                        dragging = true
                                        dragValue = value * total
                                    },
                                    onSeekMove = { value ->
                                        dragValue = value * total
                                    },
                                    onSeekEnd = { value ->
                                        val target = (value * total).toLong()
                                            .coerceIn(0L, effectiveDuration.coerceAtLeast(0L))
                                        playback.seekTo(target)
                                        position = target
                                        dragging = false
                                    },
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = formatPlayerTime(displayedMs),
                                        color = YtUi.Dim,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = formatPlayerTime(effectiveDuration),
                                        color = YtUi.Dim,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(top = 12.dp),
                            thickness = 1.dp,
                            color = Color.White.copy(alpha = 0.07f),
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                modifier = Modifier
                                    .height(32.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable(
                                        enabled = controller != null,
                                        role = Role.Button,
                                        onClick = { toggleMute() },
                                    )
                                    .padding(horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (isMuted) AppIcons.VolumeOff else AppIcons.VolumeUp,
                                    contentDescription = if (isMuted) "Включить звук" else "Выключить звук",
                                    tint = if (isMuted) YtUi.Error else YtUi.Dim,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    text = if (isMuted) "Без звука" else "Громкость",
                                    color = if (isMuted) YtUi.Error else YtUi.Dim,
                                    fontSize = 11.5.sp,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .height(28.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(YtUi.Chip)
                                    .clickable(role = Role.Button, onClick = onClose)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = AppIcons.ArrowBack,
                                    contentDescription = null,
                                    tint = YtUi.Text,
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = "К загрузкам",
                                    color = YtUi.Text,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    Text(
                        text = "Воспроизведение из загрузок · без интернета",
                        color = Color(0xFF777777),
                        fontSize = 10.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 12.dp, start = 18.dp, end = 18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerTopBar(title: String, onClose: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(start = 6.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = AppIcons.ArrowBack,
                contentDescription = "Назад",
                tint = YtUi.Text,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = title,
            color = YtUi.Text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(start = 2.dp),
        )
        Box(
            modifier = Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(18.dp))
                .clickable(role = Role.Button, onClick = onClose)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Закрыть",
                color = YtUi.Dim,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

/**
 * Слайдер перемотки в стиле мокапа: трек 4dp, красная активная часть,
 * круглая ручка 14dp с полупрозрачным ореолом. Тап и перетаскивание.
 */
@Composable
private fun SeekBar(
    progress: Float,
    enabled: Boolean,
    onSeekStart: (Float) -> Unit,
    onSeekMove: (Float) -> Unit,
    onSeekEnd: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentEnabled by rememberUpdatedState(enabled)
    val currentStart by rememberUpdatedState(onSeekStart)
    val currentMove by rememberUpdatedState(onSeekMove)
    val currentEnd by rememberUpdatedState(onSeekEnd)
    val currentProgress by rememberUpdatedState(progress.coerceIn(0f, 1f))
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(24.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled) return@awaitEachGesture
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    var value = (down.position.x / width).coerceIn(0f, 1f)
                    currentStart(value)
                    down.consume()
                    drag(down.id) { change ->
                        value = (change.position.x / width).coerceIn(0f, 1f)
                        currentMove(value)
                        change.consume()
                    }
                    currentEnd(value)
                }
            },
    ) {
        val width = size.width
        val centerY = size.height / 2f
        val trackHeight = 4.dp.toPx()
        val trackRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f)
        val fraction = currentProgress
        val activeWidth = (width * fraction).coerceIn(0f, width)

        drawRoundRect(
            color = YtUi.Track,
            topLeft = Offset(0f, centerY - trackHeight / 2f),
            size = Size(width, trackHeight),
            cornerRadius = trackRadius,
        )
        if (activeWidth > 0f) {
            drawRoundRect(
                color = YtUi.Red,
                topLeft = Offset(0f, centerY - trackHeight / 2f),
                size = Size(activeWidth, trackHeight),
                cornerRadius = trackRadius,
            )
        }
        val thumbX = activeWidth.coerceIn(0f, width)
        drawCircle(
            color = YtUi.Red.copy(alpha = 0.2f),
            radius = 10.dp.toPx(),
            center = Offset(thumbX, centerY),
        )
        drawCircle(
            color = YtUi.Red,
            radius = 7.dp.toPx(),
            center = Offset(thumbX, centerY),
        )
    }
}

@Composable
private fun StatusMessage(
    title: String,
    detail: String? = null,
) {
    Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(
            color = YtUi.Red,
            strokeWidth = 2.dp,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            color = YtUi.Text,
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
        )
        detail?.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(6.dp))
            Text(
                text = it,
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ErrorMessage(
    message: String,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            AppIcons.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(44.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Не удалось включить видео",
            color = YtUi.Text,
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = message,
            color = Color.White.copy(alpha = 0.75f),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRetry, shape = RoundedCornerShape(12.dp)) {
                Icon(AppIcons.Refresh, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Повторить")
            }
            OutlinedButton(onClick = onClose, shape = RoundedCornerShape(12.dp)) {
                Text("Закрыть")
            }
        }
    }
}

@UnstableApi
@Composable
private fun VideoSurface(controller: MediaController?, modifier: Modifier = Modifier) {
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
        onRelease = { view -> view.player = null },
        modifier = modifier,
    )
}

private fun formatPlayerTime(ms: Long): String {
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
