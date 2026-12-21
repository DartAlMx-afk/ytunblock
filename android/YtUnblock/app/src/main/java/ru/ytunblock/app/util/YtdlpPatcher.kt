package ru.ytunblock.app.util

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File

/**
 * youtubedl-android 0.14.0 несёт yt-dlp 2022.09.01 — он уже не понимает современный YouTube.
 * Кладём рядом свой yt-dlp 2024.10.22 (последний, совместимый со встроенным Python 3.8)
 * и подменяем файл, который библиотека распаковывает при инициализации.
 */
object YtdlpPatcher {

    const val PATCH_VERSION = "2024.10.22"
    private const val TAG = "YtdlpPatcher"
    private const val ASSET_NAME = "ytdlp_patch"
    private const val PREFS = "yt_engine"
    private const val KEY_PATCH = "ytdlp_patch_version"

    fun applyIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val target = resolveYtdlpPath()
        if (target == null) {
            Log.w(TAG, "Не удалось найти путь yt-dlp через рефлексию — патч пропущен")
            return
        }
        if (prefs.getString(KEY_PATCH, null) == PATCH_VERSION &&
            target.exists() && target.length() > 1_000_000
        ) {
            return
        }
        val tmp = File(target.parentFile, "yt-dlp.new")
        try {
            context.assets.open(ASSET_NAME).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "Не удалось удалить старый yt-dlp")
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.setExecutable(true)
            prefs.edit().putString(KEY_PATCH, PATCH_VERSION).apply()
            Log.i(TAG, "yt-dlp обновлён до $PATCH_VERSION")
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось применить патч yt-dlp", t)
            tmp.delete()
        }
    }

    private fun resolveYtdlpPath(): File? = runCatching {
        val field = YoutubeDL::class.java.getDeclaredField("ytdlpPath")
        field.isAccessible = true
        field.get(YoutubeDL.getInstance()) as? File
    }.getOrNull()
}
