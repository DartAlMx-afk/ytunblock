package ru.ytunblock.app.vpn

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Process-wide VPN state. Сервис и активити живут в одном процессе,
 * поэтому обычного объекта достаточно.
 */
object VpnState {
    val running = MutableStateFlow(false)
    val statusText = MutableStateFlow("Выключено")
    val socksPort = MutableStateFlow(0)
    val stats = MutableStateFlow("")
    val strategy = MutableStateFlow(Strategies.default.id)
    val autostart = MutableStateFlow(false)
    val logs = MutableStateFlow<List<String>>(emptyList())

    private const val MAX_LINES = 500
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(tag: String, message: String) {
        val line = "${fmt.format(Date())} [$tag] $message"
        synchronized(this) {
            logs.value = (logs.value + line).takeLast(MAX_LINES)
        }
        Log.i("YtUnblock", "$tag: $message")
    }

    fun clearLog() {
        synchronized(this) { logs.value = emptyList() }
    }
}

/** Настройки VPN, общие для сервиса и экранов. */
object VpnPrefs {
    private const val PREFS = "vpn_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_STRATEGY = "strategy"
    private const val KEY_AUTOSTART = "autostart"
    private const val KEY_PENDING_START = "pending_start"
    const val KEY_ALLOW_SHELL = "allow_shell"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun strategy(context: Context): String =
        prefs(context).getString(KEY_STRATEGY, Strategies.default.id) ?: Strategies.default.id

    fun setStrategy(context: Context, id: String) {
        prefs(context).edit().putString(KEY_STRATEGY, id).apply()
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun autostart(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTOSTART, false)

    fun setAutostart(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTOSTART, value).apply()
    }

    /**
     * Android не сохраняет согласие VPN после перезагрузки, поэтому запуск из
     * BOOT_COMPLETED может потребовать диалога. Запоминаем намерение и
     * показываем уведомление: пользователь откроет приложение — туннель поднимется.
     */
    fun markPendingStart(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_PENDING_START, value).apply()
    }

    fun consumePendingStart(context: Context): Boolean {
        val value = prefs(context).getBoolean(KEY_PENDING_START, false)
        if (value) prefs(context).edit().putBoolean(KEY_PENDING_START, false).apply()
        return value
    }
}
