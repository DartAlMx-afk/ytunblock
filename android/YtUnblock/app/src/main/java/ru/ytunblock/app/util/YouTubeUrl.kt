package ru.ytunblock.app.util

import android.net.Uri
import ru.ytunblock.app.data.IncomingLink

object YouTubeUrl {

    private val urlRegex = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val idRegex = Regex("""^[A-Za-z0-9_-]{11}$""")

    fun watchUrl(videoId: String) = "https://www.youtube.com/watch?v=$videoId"

    /**
     * Достаёт ссылку на видео из произвольного текста (share из YouTube),
     * поддерживает youtu.be, /watch, /shorts, /live, /embed, /v.
     */
    fun extract(raw: String?): IncomingLink? {
        if (raw.isNullOrBlank()) return null
        val candidate = urlRegex.find(raw)?.value
            ?: raw.trim().takeIf { it.startsWith("http", ignoreCase = true) }
            ?: return null
        val cleaned = candidate.trimEnd('.', ',', ')', ']', '>', '"', '\'')

        val uri = runCatching { Uri.parse(cleaned) }.getOrNull() ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return null

        val id = when {
            host == "youtu.be" -> uri.pathSegments.firstOrNull()
            host == "youtube.com" || host == "music.youtube.com" ||
                host == "youtube-nocookie.com" -> videoIdFromYoutube(uri)
            else -> null
        }
        if (id == null || !idRegex.matches(id)) return null
        return IncomingLink(videoId = id, url = watchUrl(id))
    }

    private fun videoIdFromYoutube(uri: Uri): String? {
        uri.getQueryParameter("v")?.let { return it }
        val segments = uri.pathSegments
        return when (segments.firstOrNull()) {
            "shorts", "live", "embed", "v" -> segments.getOrNull(1)
            else -> null
        }
    }
}
