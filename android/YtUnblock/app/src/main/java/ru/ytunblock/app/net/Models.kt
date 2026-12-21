package ru.ytunblock.app.net

/** Видео в ленте, поиске или на канале. */
data class YtVideo(
    val videoId: String,
    val title: String,
    val channelTitle: String = "",
    val channelId: String? = null,
    val durationText: String? = null,
    val viewsText: String? = null,
    val publishedText: String? = null,
    val isLive: Boolean = false,
) {
    val url: String get() = "https://www.youtube.com/watch?v=$videoId"

    /** Подпись под названием: канал · просмотры · когда. */
    val metaText: String
        get() = listOfNotNull(
            channelTitle.takeIf { it.isNotBlank() },
            viewsText?.takeIf { it.isNotBlank() },
            publishedText?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
}

/** Шапка канала. */
data class YtChannel(
    val id: String,
    val title: String,
    val avatarUrl: String? = null,
    /** null — состояние подписки неизвестно (гость или старая разметка). */
    val subscribed: Boolean? = null,
    /** false — YouTube не предлагает подписку (свой канал, гостевой режим). */
    val canSubscribe: Boolean = true,
)

/** Плейлист в списке «Библиотека → Плейлисты». */
data class YtPlaylist(
    val id: String,
    val title: String,
    val metaText: String? = null,
    val thumbnailUrl: String? = null,
)

/** Комментарий под видео. */
data class YtComment(
    val id: String,
    val author: String,
    val text: String,
    val publishedText: String? = null,
    val likesText: String? = null,
)

/** Разобранная страница InnerTube. */
data class ParsedFeed(
    val videos: List<YtVideo> = emptyList(),
    val continuation: String? = null,
    val channel: YtChannel? = null,
    val subscribed: Boolean? = null,
    val canSubscribe: Boolean = true,
)

/** Разобранная страница плейлистов. */
data class ParsedPlaylists(
    val playlists: List<YtPlaylist> = emptyList(),
    val continuation: String? = null,
)

/** Разобранная страница комментариев. */
data class ParsedComments(
    val comments: List<YtComment> = emptyList(),
    val continuation: String? = null,
    /** Токен, который YouTube требует в `comment/create_comment`, если он есть. */
    val createParams: String? = null,
)

/** Одно видео из endpoint player (нужно плееру). */
data class PlayerInfo(
    val videoId: String,
    val title: String,
    val lengthSeconds: Int,
    val author: String,
    val isPlayable: Boolean,
    val formats: List<PlayerFormat> = emptyList(),
    /** `playabilityStatus.status`: OK, LOGIN_REQUIRED, ERROR, UNPLAYABLE… */
    val playabilityStatus: String? = null,
    /** Причина отказа playabilityStatus, если видео недоступно. */
    val playabilityReason: String? = null,
    /** Сколько форматов пришло в `adaptiveFormats` и в `formats` (для диагностики). */
    val adaptiveFormats: Int = 0,
    val progressiveFormats: Int = 0,
    val isLive: Boolean = false,
) {
    /** Форматы с готовым `url`: их можно отдать плееру без расшифровки подписи. */
    val urlFormats: Int get() = formats.count { !it.url.isNullOrBlank() }

    /** Форматы только с `signatureCipher`/`cipher`: нужен JS-дешифратор. */
    val cipherFormats: Int get() = formats.count { it.isCipher }
}

data class PlayerFormat(
    val itag: Int,
    val mimeType: String,
    val qualityLabel: String?,
    val bitrate: Long,
    val url: String?,
    /** Высота кадра для видеопотоков (0 для аудио). */
    val height: Int = 0,
    val fps: Int = 0,
    val contentLength: Long = 0,
    /** У прогрессивного потока есть и видео, и звук. */
    val hasAudio: Boolean = false,
    /**
     * Ссылка зашифрована: `url` нет, есть `signatureCipher`/`cipher`.
     * Без JS-дешифратора (n/sig) такой формат бесполезен — нужен другой клиент.
     */
    val isCipher: Boolean = false,
)

open class InnerTubeException(message: String) : Exception(message)

/**
 * Сессия без входа: cookies отсутствуют или YouTube ответил 401/403.
 * Экраны показывают «Нужен вход: вставьте cookies», а не техническую ошибку.
 */
class AuthRequiredException :
    InnerTubeException("Нужен вход: вставьте cookies в настройках («Аккаунт YouTube»).")

/** Единые тексты для мест, где нужен вход. */
object AuthText {
    const val REQUIRED = "Нужен вход: вставьте cookies"
    const val DETAIL = "Откройте «Настройки → Аккаунт YouTube» и вставьте cookies браузера."

    fun isAuthError(t: Throwable): Boolean =
        t is AuthRequiredException || (t is InnerTubeException && t.message?.contains("Нужен вход") == true)
}
