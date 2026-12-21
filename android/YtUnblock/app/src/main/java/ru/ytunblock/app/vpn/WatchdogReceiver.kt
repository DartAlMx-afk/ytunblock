package ru.ytunblock.app.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import ru.ytunblock.app.util.Notifications

/**
 * Поднимает туннель после перезагрузки (если включён автозапуск)
 * или после обновления приложения, если туннель был включён.
 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
        val shouldStart = VpnPrefs.isEnabled(context) || (boot && VpnPrefs.autostart(context))
        if (!shouldStart) return

        VpnState.log("watchdog", "проверка: туннель должен быть активен")

        // После перезагрузки система может снова запросить согласие VPN.
        // Сервис не может показать этот диалог — зовём пользователя в приложение.
        val needsConsent = runCatching { VpnService.prepare(context) != null }.getOrDefault(false)
        if (needsConsent) {
            VpnPrefs.markPendingStart(context, true)
            Notifications.vpnNeedsAttention(context)
            VpnState.log("watchdog", "нужно разрешение VPN — показано уведомление")
            return
        }

        val svc = Intent(context, YtVpnService::class.java)
            .setAction(YtVpnService.ACTION_START)
            .putExtra(YtVpnService.EXTRA_STRATEGY, VpnPrefs.strategy(context))
        runCatching { ContextCompat.startForegroundService(context, svc) }
            .onFailure { VpnState.log("watchdog", "не удалось стартовать: ${it.message}") }
    }
}
