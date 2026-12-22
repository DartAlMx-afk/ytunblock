package ru.ytunblock.app.player

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.R
import ru.ytunblock.app.ui.web.WebShellActivity
import ru.ytunblock.app.web.TunnelLog
import ru.ytunblock.app.web.WebPlayback

/**
 * Фоновый плеер. Держит ExoPlayer и MediaSession, поэтому воспроизведение
 * продолжается при выключенном экране и уходе из приложения, а в уведомлении
 * и на экране блокировки есть обложка и кнопки управления.
 *
 * Аудио-фокус обрабатывает сам ExoPlayer: при звонке воспроизведение
 * ставится на паузу и возвращается, когда фокус отдают обратно.
 */
@UnstableApi
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var playRequestedAt = 0L

    /**
     * Гонка audio focus в web-оболочке: при уходе в фон Chromium (WebView в
     * том же процессе) может на мгновение перезапросить audio focus уже после
     * старта ExoPlayer. ExoPlayer получает AUDIOFOCUS_LOSS и встаёт на паузу,
     * хотя страница уже остановлена. Через короткую задержку возвращаем фокус
     * и продолжаем, если приложение всё ещё в фоне и плеер не остановлен.
     */
    private val reclaimFocusRunnable = Runnable {
        val player = session?.player ?: return@Runnable
        if (!WebPlayback.isAppInBackground()) return@Runnable
        if (player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            return@Runnable
        }
        Log.i(TAG, "фон: AUDIOFOCUS_LOSS от WebView — возвращаем фокус и продолжаем")
        TunnelLog.add("player", "фон: AUDIOFOCUS_LOSS от WebView — возвращаем звук")
        player.play()
    }

    override fun onCreate() {
        super.onCreate()

        // Android 12+: если система запретила поднять mediaPlayback foreground
        // из фона, Media3 не падает, а сообщает сюда. Логируем и оставляем звук
        // играть на привязанном сервисе; при возврате в приложение уведомление
        // поднимется штатно. В web-сборке обычно действует исключение: туннель
        // (WebTunnelService) уже держит собственный foreground-сервис.
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                Log.w(TAG, "foreground mediaPlayback запрещён из фона — играем без FGS")
                TunnelLog.add(
                    "player",
                    "foreground mediaPlayback запрещён системой — звук продолжается без FGS",
                )
            }
        })

        val player = ExoPlayer.Builder(this)
            // Из-за раздельных видео- и аудиопотоков YouTube.
            .setMediaSourceFactory(MergingMediaSourceFactory(this))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_PLAYBACK)
                .setChannelName(R.string.notification_channel_playback)
                .build(),
        )

        session = MediaSession.Builder(this, player)
            .setSessionActivity(openPlayerIntent())
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    playRequestedAt = SystemClock.elapsedRealtime()
                    return
                }
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) return
                if (!WebPlayback.isAppInBackground()) return
                val elapsed = SystemClock.elapsedRealtime() - playRequestedAt
                if (playRequestedAt <= 0L || elapsed < 0L || elapsed > WEB_FOCUS_RACE_WINDOW_MS) return
                Log.i(TAG, "фон: AUDIOFOCUS_LOSS через $elapsed мс после старта — пробуем вернуть звук")
                mainHandler.removeCallbacks(reclaimFocusRunnable)
                mainHandler.postDelayed(reclaimFocusRunnable, WEB_FOCUS_RETRY_MS)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // После stop()+prepare() playWhenReady может остаться true с
                // прошлого запуска (событие onPlayWhenReadyChanged не придёт),
                // поэтому момент старта запоминаем и по состоянию плеера.
                if (player.playWhenReady &&
                    (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY)
                ) {
                    playRequestedAt = SystemClock.elapsedRealtime()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) playRequestedAt = SystemClock.elapsedRealtime()
            }
        })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /**
     * Если пользователь смахнул приложение из «недавних», а музыка/видео
     * играет — оставляем воспроизведение. Если нет — сервис закрывается.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(reclaimFocusRunnable)
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    private fun openPlayerIntent(): PendingIntent {
        // В web-сборке уведомление и экран блокировки ведут в WebShellActivity:
        // MainActivity там только переадресует и закрывается.
        val intent = if (BuildConfig.WEB_SHELL) {
            Intent(this, WebShellActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, "player")
            }
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_PLAYBACK = "playback"
        private const val TAG = "YtuPlaybackService"

        /** Окно после старта, в котором Chromium WebView может отобрать audio focus. */
        private const val WEB_FOCUS_RACE_WINDOW_MS = 4_000L

        /** Задержка перед возвратом фокуса: Chromium успевает его отпустить. */
        private const val WEB_FOCUS_RETRY_MS = 300L
    }
}
