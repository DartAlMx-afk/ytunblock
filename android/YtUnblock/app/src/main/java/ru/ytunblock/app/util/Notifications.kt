package ru.ytunblock.app.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.R
import ru.ytunblock.app.ui.web.WebLibraryActivity
import ru.ytunblock.app.ui.web.WebShellActivity

object Notifications {

    const val CHANNEL_DOWNLOADS = "downloads"
    const val CHANNEL_VPN = "vpn_status"
    const val VPN_ATTENTION_ID = 1002

    // VPN-сервис занимает 1001, загрузки — 2001, туннель web-оболочки — 2002:
    // иначе уведомления foreground-сервисов перетирали бы друг друга.
    const val FOREGROUND_ID = 2001
    const val TUNNEL_FOREGROUND_ID = 2002

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_DOWNLOADS,
            "Скачивание видео",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Прогресс скачивания и готовые файлы"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun openAppIntent(context: Context, tab: String? = null): PendingIntent {
        val intent = when {
            BuildConfig.WEB_SHELL && tab == "downloads" ->
                Intent(context, WebLibraryActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(WebLibraryActivity.EXTRA_TAB, WebLibraryActivity.TAB_DOWNLOADS)
                }

            // Web-сборка: VPN-онбординга нет, любое уведомление ведёт в оболочку.
            BuildConfig.WEB_SHELL ->
                Intent(context, WebShellActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }

            else -> Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (tab != null) putExtra(MainActivity.EXTRA_OPEN_TAB, tab)
            }
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun preparing(context: Context, queued: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Подготовка к скачиванию")
            .setContentText(if (queued > 1) "В очереди: $queued" else "Запуск загрузки…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent(context, "downloads"))
            .build()

    fun progress(
        context: Context,
        itemId: String,
        title: String,
        quality: Int,
        progress: Float,
        queued: Int,
        cancelIntent: PendingIntent?,
    ): Notification {
        val percent = (progress * 100).toInt().coerceIn(0, 100)
        val builder = NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(
                if (queued > 1) "$percent% • ${quality}p • ещё $queued в очереди"
                else "$percent% • ${quality}p"
            )
            .setProgress(100, percent, progress <= 0f)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent(context, "downloads"))
        if (cancelIntent != null) {
            builder.addAction(R.drawable.ic_stat_download, "Отменить", cancelIntent)
        }
        return builder.build()
    }

    fun completed(context: Context, title: String): Notification =
        NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Скачано")
            .setContentText(title)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context, "downloads"))
            .build()

    fun failed(context: Context, title: String, error: String): Notification =
        NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Не удалось скачать")
            .setContentText(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(error))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, "downloads"))
            .build()

    /** После перезагрузки нужно согласие VPN — приглашаем открыть приложение. */
    fun vpnNeedsAttention(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_VPN,
                    "Обход YouTube",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "Состояние обхода YouTube" }
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_VPN)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle("Обход не включён")
            .setContentText("Нажмите, чтобы включить VPN")
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, "vpn"))
            .build()
        NotificationManagerCompat.from(context).notify(VPN_ATTENTION_ID, notification)
    }
}
