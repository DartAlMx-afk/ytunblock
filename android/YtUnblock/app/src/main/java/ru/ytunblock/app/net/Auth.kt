package ru.ytunblock.app.net

import java.security.MessageDigest
import java.util.Locale

/**
 * Авторизация запросов InnerTube от имени аккаунта.
 *
 * YouTube принимает заголовок
 * `Authorization: SAPISIDHASH <unixtime>_<sha1("<unixtime> <SAPISID> <origin>")>`,
 * где SAPISID берётся из cookies. Без него работают только гостевые вызовы
 * (`browse`, `search`, `next`, `player`), а лайки, подписки и комментарии
 * отклоняются.
 *
 * В cookies Chrome/расширений есть несколько вариантов имени:
 * приоритет у `__Secure-3PAPISID` — именно его использует сайт
 * `www.youtube.com` (origin с тройкой).
 */
object Auth {

    const val ORIGIN = "https://www.youtube.com"

    /** Имя cookie с ключом подписи; порядок важен. */
    private val SAPISID_NAMES = listOf("__Secure-3PAPISID", "SAPISID", "__Secure-1PAPISID")

    /** Значение SAPISID из заголовка Cookie или null. */
    fun sapisid(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        val values = cookieHeader.split(';').mapNotNull { chunk ->
            val item = chunk.trim()
            val index = item.indexOf('=')
            if (index <= 0) null else item.substring(0, index).trim() to item.substring(index + 1).trim()
        }
        for (name in SAPISID_NAMES) {
            values.firstOrNull { it.first == name && it.second.isNotBlank() }?.let { return it.second }
        }
        return null
    }

    /** Есть ли из чего собрать подпись. */
    fun hasAuth(cookieHeader: String): Boolean = sapisid(cookieHeader) != null

    /**
     * Заголовок `Authorization` или null, если cookies не позволяют подписать
     * запрос. Время — unix-секунды, origin по умолчанию `https://www.youtube.com`.
     */
    fun authorization(
        cookieHeader: String,
        origin: String = ORIGIN,
        timestampSeconds: Long = System.currentTimeMillis() / 1000,
    ): String? {
        val sapisid = sapisid(cookieHeader) ?: return null
        val ts = timestampSeconds.toString()
        val hash = sha1("$ts $sapisid $origin")
        return "SAPISIDHASH ${ts}_$hash"
    }

    /** SHA-1 в нижнем hex — формат, который ожидает YouTube. */
    internal fun sha1(text: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            digest.forEach { byte ->
                append(String.format(Locale.US, "%02x", byte.toInt() and 0xFF))
            }
        }
    }
}
