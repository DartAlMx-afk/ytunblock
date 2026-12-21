package ru.ytunblock.app.data

import org.json.JSONObject

/** Ссылка, пришедшая из YouTube (share / VIEW). */
data class IncomingLink(
    val videoId: String,
    val url: String,
)

/** Отложенное видео. */
data class DeferredItem(
    val id: String,          // videoId
    val url: String,
    val title: String,
    val addedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("url", url)
        put("title", title)
        put("addedAt", addedAt)
    }

    companion object {
        fun fromJson(o: JSONObject) = DeferredItem(
            id = o.optString("id"),
            url = o.optString("url"),
            title = o.optString("title").ifBlank { "Видео YouTube" },
            addedAt = o.optLong("addedAt"),
        )
    }
}

enum class DownloadStatus {
    QUEUED, RUNNING, DONE, ERROR, CANCELED
}

/** Загрузка (файл в filesDir/downloads). */
data class DownloadItem(
    val id: String,              // uuid
    val videoId: String,
    val url: String,
    val title: String,
    val quality: Int,
    val status: DownloadStatus,
    val progress: Float = 0f,
    val filePath: String? = null,
    val error: String? = null,
    val createdAt: Long,
    val watched: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("videoId", videoId)
        put("url", url)
        put("title", title)
        put("quality", quality)
        put("status", status.name)
        put("progress", progress.toDouble())
        put("filePath", filePath)
        put("error", error)
        put("createdAt", createdAt)
        put("watched", watched)
    }

    companion object {
        fun fromJson(o: JSONObject) = DownloadItem(
            id = o.optString("id"),
            videoId = o.optString("videoId"),
            url = o.optString("url"),
            title = o.optString("title").ifBlank { "Видео YouTube" },
            quality = o.optInt("quality", 720),
            status = runCatching { DownloadStatus.valueOf(o.optString("status")) }
                .getOrDefault(DownloadStatus.ERROR),
            progress = o.optDouble("progress", 0.0).toFloat(),
            filePath = o.optString("filePath").takeIf { it.isNotBlank() && it != "null" },
            error = o.optString("error").takeIf { it.isNotBlank() && it != "null" },
            createdAt = o.optLong("createdAt"),
            watched = o.optBoolean("watched"),
        )
    }
}

data class AppSettings(
    val quality: Int = 720,
    val subfolder: String = "",
    val deleteAfterWatch: Boolean = false,
    val cookiesRaw: String = "",
    val demoMode: Boolean = false,
    val searchHistory: List<String> = emptyList(),
)
