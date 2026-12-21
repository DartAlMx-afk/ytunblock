package ru.ytunblock.app.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.R
import ru.ytunblock.app.ui.web.WebShellActivity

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

    override fun onCreate() {
        super.onCreate()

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
    }
}
