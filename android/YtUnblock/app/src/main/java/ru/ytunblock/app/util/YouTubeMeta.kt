package ru.ytunblock.app.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import ru.ytunblock.app.net.AppHttp
import java.net.URLEncoder

/** Название и превью видео через публичный oEmbed YouTube. */
object YouTubeMeta {

    fun thumbnailUrl(videoId: String) = "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"

    suspend fun fetchTitle(videoId: String): String? = withContext(Dispatchers.IO) {
        try {
            val target = URLEncoder.encode(YouTubeUrl.watchUrl(videoId), "UTF-8")
            val request = Request.Builder()
                .url("https://www.youtube.com/oembed?format=json&url=$target")
                .header("User-Agent", "YtUnblock/1.0 (Android)")
                .get()
                .build()
            // DoH: имя youtube.com не зависит от системного резолвера.
            AppHttp.withTimeout(8_000).newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                JSONObject(body).optString("title").takeIf { it.isNotBlank() }
            }
        } catch (_: Throwable) {
            null
        }
    }
}
