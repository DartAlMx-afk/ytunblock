package ru.ytunblock.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("yt_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun load() = AppSettings(
        quality = prefs.getInt(KEY_QUALITY, 720),
        subfolder = prefs.getString(KEY_SUBFOLDER, "") ?: "",
        deleteAfterWatch = prefs.getBoolean(KEY_DELETE_AFTER_WATCH, false),
        cookiesRaw = prefs.getString(KEY_COOKIES, "") ?: "",
        demoMode = prefs.getBoolean(KEY_DEMO, false),
        searchHistory = readHistory(),
    )

    fun setQuality(quality: Int) {
        prefs.edit().putInt(KEY_QUALITY, quality).apply()
        _settings.value = _settings.value.copy(quality = quality)
    }

    fun setSubfolder(value: String) {
        val safe = value.replace('/', '_').replace('\\', '_').trim()
        prefs.edit().putString(KEY_SUBFOLDER, safe).apply()
        _settings.value = _settings.value.copy(subfolder = safe)
    }

    fun setDeleteAfterWatch(value: Boolean) {
        prefs.edit().putBoolean(KEY_DELETE_AFTER_WATCH, value).apply()
        _settings.value = _settings.value.copy(deleteAfterWatch = value)
    }

    fun setCookies(raw: String) {
        val value = raw.trim()
        prefs.edit().putString(KEY_COOKIES, value).apply()
        _settings.value = _settings.value.copy(cookiesRaw = value)
    }

    fun setDemoMode(value: Boolean) {
        prefs.edit().putBoolean(KEY_DEMO, value).apply()
        _settings.value = _settings.value.copy(demoMode = value)
    }

    fun addSearchQuery(query: String) {
        val value = query.trim()
        if (value.isBlank()) return
        val next = (listOf(value) + _settings.value.searchHistory.filterNot { it.equals(value, true) })
            .take(MAX_HISTORY)
        prefs.edit().putString(KEY_HISTORY, next.joinToString("\n")).apply()
        _settings.value = _settings.value.copy(searchHistory = next)
    }

    fun clearSearchHistory() {
        prefs.edit().remove(KEY_HISTORY).apply()
        _settings.value = _settings.value.copy(searchHistory = emptyList())
    }

    private fun readHistory(): List<String> =
        prefs.getString(KEY_HISTORY, "")
            ?.lines()
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.take(MAX_HISTORY)
            ?: emptyList()

    // --- «Открыли в YouTube, вернулись — спросить про отложенное» ---

    val pendingDeferredId: String?
        get() = prefs.getString(KEY_PENDING_ID, null)

    val pendingOpenedAt: Long
        get() = prefs.getLong(KEY_PENDING_AT, 0L)

    fun setPendingDeferred(id: String, at: Long) {
        prefs.edit().putString(KEY_PENDING_ID, id).putLong(KEY_PENDING_AT, at).apply()
    }

    fun clearPendingDeferred() {
        prefs.edit().remove(KEY_PENDING_ID).remove(KEY_PENDING_AT).apply()
    }

    var notificationAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIF_ASKED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_NOTIF_ASKED, value).apply()
        }

    /** Подсказки первого запуска показаны (или пропущены) — второй раз сами не открываются. */
    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()
        }

    private companion object {
        const val KEY_QUALITY = "quality"
        const val KEY_SUBFOLDER = "subfolder"
        const val KEY_DELETE_AFTER_WATCH = "delete_after_watch"
        const val KEY_PENDING_ID = "pending_deferred_id"
        const val KEY_PENDING_AT = "pending_deferred_at"
        const val KEY_NOTIF_ASKED = "notification_asked"
        const val KEY_ONBOARDING_DONE = "onboarding_done"
        const val KEY_COOKIES = "youtube_cookies"
        const val KEY_DEMO = "demo_mode"
        const val KEY_HISTORY = "search_history"
        const val MAX_HISTORY = 8
    }
}
