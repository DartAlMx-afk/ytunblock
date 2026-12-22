package ru.ytunblock.app.web

import android.content.Context
import android.content.SharedPreferences

/**
 * Настройки web-оболочки (flavor `web`).
 *
 * Отдельный файл, а не [ru.ytunblock.app.vpn.VpnPrefs]: у web-сборки свой
 * applicationId, поэтому общие с VPN настройки всё равно не пересекаются,
 * а здесь хранится только то, что относится к standalone-туннелю.
 *
 * [strategyId] == null означает «рабочая стратегия ещё не подобрана»:
 * [WebTunnelService] в этом случае запускает [WebStrategyProbe].
 */
object WebPrefs {

    private const val PREFS = "web-prefs"
    private const val KEY_STRATEGY = "strategyId"
    private const val KEY_AUTO_DOWNLOAD_DEFERRED = "autoDownloadDeferred"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** id подобранной стратегии ciadpi или null, если подбора ещё не было. */
    fun strategyId(context: Context): String? =
        prefs(context).getString(KEY_STRATEGY, null)?.takeIf { it.isNotBlank() }

    fun setStrategyId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_STRATEGY, id).apply()
    }

    /**
     * Автоматически ставить в загрузку новое видео, добавленное в «Отложенные»
     * (как «Скачивать отложенные автоматически» на ПК). По умолчанию включено.
     */
    fun autoDownloadDeferred(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_DOWNLOAD_DEFERRED, true)

    fun setAutoDownloadDeferred(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_DOWNLOAD_DEFERRED, enabled).apply()
    }

    /** Сброс: следующий старт туннеля снова подберёт стратегию. */
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_STRATEGY).apply()
    }
}
