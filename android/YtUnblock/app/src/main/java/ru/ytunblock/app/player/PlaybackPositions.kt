package ru.ytunblock.app.player

import android.content.Context

/**
 * Позиции просмотра по videoId. Хранится только на устройстве.
 *
 * Правила: позиция меньше 10 секунд или почти конец видео не запоминается —
 * иначе «продолжить» предлагало бы начало или финальные титры.
 */
class PlaybackPositions(context: Context) {

    private val prefs = context.getSharedPreferences("yt_play_positions", Context.MODE_PRIVATE)

    /** Сохранённая позиция в миллисекундах; 0 — продолжать не с чего. */
    fun get(videoId: String): Long {
        if (videoId.isBlank()) return 0
        return prefs.getLong(key(videoId), 0L).coerceAtLeast(0L)
    }

    fun save(videoId: String, positionMs: Long, durationMs: Long) {
        if (videoId.isBlank()) return
        if (positionMs < MIN_SAVE_MS || (durationMs > 0 && positionMs > durationMs - END_GUARD_MS)) {
            // Досмотрели или только начали — продолжать не нужно.
            clear(videoId)
            return
        }
        prefs.edit()
            .putLong(key(videoId), positionMs)
            .putLong(timeKey(videoId), System.currentTimeMillis())
            .apply()
        pruneIfNeeded()
    }

    fun clear(videoId: String) {
        if (videoId.isBlank()) return
        prefs.edit().remove(key(videoId)).remove(timeKey(videoId)).apply()
    }

    private fun key(videoId: String) = "pos_$videoId"

    private fun timeKey(videoId: String) = "at_$videoId"

    /**
     * SharedPreferences не имеет счётчика записей — при переполнении
     * удаляем самые старые позиции, чтобы файл не рос бесконечно.
     */
    private fun pruneIfNeeded() {
        val all = prefs.all
        val stamps = all.entries
            .filter { it.key.startsWith("at_") }
            .mapNotNull { entry -> (entry.value as? Long)?.let { entry.key.removePrefix("at_") to it } }
        if (stamps.size <= MAX_ENTRIES) return

        val editor = prefs.edit()
        stamps.sortedBy { it.second }
            .take(stamps.size - MAX_ENTRIES)
            .forEach { (videoId, _) ->
                editor.remove(key(videoId)).remove(timeKey(videoId))
            }
        editor.apply()
    }

    private companion object {
        const val MIN_SAVE_MS = 10_000L
        const val END_GUARD_MS = 15_000L
        const val MAX_ENTRIES = 300
    }
}
