package ru.ytunblock.app.data

import android.content.Context
import java.io.File

/**
 * Cookies для запросов к YouTube.
 *
 * Поддерживаются два формата вставки:
 *  - сырой заголовок `Cookie: SID=...; HSID=...` (или просто `SID=...; HSID=...`);
 *  - Netscape / cookies.txt: строки из 7 полей через табуляцию
 *    `domain  includeSubdomains  path  secure  expiry  name  value`.
 *
 * Хранится исходный текст: из него собирается и заголовок для InnerTube,
 * и файл cookies.txt для yt-dlp (загрузки и резолв потока).
 */
object Cookies {

    private val AUTH_COOKIES = listOf(
        "__Secure-3PAPISID",
        "SAPISID",
        "SID",
        "HSID",
        "SSID",
        "__Secure-3PSID",
        "__Secure-1PSID",
    )

    /** Есть ли что отправлять в заголовке Cookie. */
    fun isPresent(raw: String): Boolean = toHeader(raw) != null

    /** Похоже ли, что этого достаточно для входа в аккаунт. */
    fun isSignedIn(raw: String): Boolean {
        val header = toHeader(raw) ?: return false
        return AUTH_COOKIES.any { name ->
            header.split(';').any { it.trim().startsWith("$name=") }
        }
    }

    /** Короткое описание состояния для экрана настроек. */
    fun statusText(raw: String): String = when {
        raw.isBlank() -> "Вход не выполнен"
        isSignedIn(raw) -> "Вход активен"
        isPresent(raw) -> "Cookies сохранены, но данных входа не видно"
        else -> "Не удалось разобрать cookies"
    }

    /**
     * Возвращает значение заголовка `Cookie` или null, если cookies нет.
     * Netscape-формат фильтруется по доменам YouTube/Google и сроку действия.
     */
    fun toHeader(raw: String): String? {
        val pairs = toPairs(raw) ?: return null
        if (pairs.isEmpty()) return null
        return pairs.joinToString("; ") { "${it.first}=${it.second}" }
    }

    /**
     * Собирает файл в формате Netscape для `yt-dlp --cookies` и возвращает его.
     * null — cookies нет или строку не удалось разобрать.
     *
     * Файл пишется только владельцу приложения в filesDir. Домен ограничен
     * `.youtube.com`: остальным сайтам cookies не нужны.
     */
    fun writeNetscapeFile(context: Context, raw: String): File? {
        val pairs = toPairs(raw) ?: return null
        if (pairs.isEmpty()) return null
        val text = buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine("# Сформировано YtUnblock из сохранённых cookies.")
            appendLine("# Домен ограничен .youtube.com; срок действия — год с момента записи.")
            val expiry = System.currentTimeMillis() / 1000 + 365L * 24 * 60 * 60
            pairs.forEach { (name, value) ->
                if (name.isBlank()) return@forEach
                append(".youtube.com\tTRUE\t/\tTRUE\t")
                append(expiry)
                append('\t')
                append(name.replace('\t', ' ').replace('\n', ' '))
                append('\t')
                append(value.replace('\t', ' ').replace('\n', ' ').replace("\r", " "))
                append('\n')
            }
        }
        val file = File(context.filesDir, COOKIES_FILE_NAME)
        return try {
            file.writeText(text, Charsets.UTF_8)
            // Только владелец приложения.
            runCatching { file.setReadable(false, false) }
            runCatching { file.setReadable(true, true) }
            runCatching { file.setWritable(true, true) }
            file
        } catch (t: Throwable) {
            null
        }
    }

    /** Удаляет временный cookies.txt (например, после выхода из аккаунта). */
    fun clearNetscapeFile(context: Context) {
        runCatching { File(context.filesDir, COOKIES_FILE_NAME).delete() }
    }

    private fun toPairs(raw: String): List<Pair<String, String>>? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        val lines = text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            // В экспорте Chrome HttpOnly-cookies начинаются с «#HttpOnly_» —
            // это данные, а не комментарий.
            .map { if (it.startsWith("#HttpOnly_")) it.removePrefix("#HttpOnly_") else it }
            .filterNot { it.startsWith("#") }
        val pairs = if (lines.any { isNetscapeLine(it) }) {
            parseNetscape(lines)
        } else {
            parseRaw(text)
        }
        return pairs.takeIf { it.isNotEmpty() }
    }

    private const val COOKIES_FILE_NAME = "cookies.txt"

    private fun isNetscapeLine(line: String): Boolean {
        val fields = line.split('\t')
        return fields.size >= 7 && fields[0].isNotBlank()
    }

    private fun parseNetscape(lines: List<String>): List<Pair<String, String>> {
        val now = System.currentTimeMillis() / 1000
        val result = LinkedHashMap<String, String>()
        for (line in lines) {
            val f = line.split('\t')
            if (f.size < 7) continue
            val domain = f[0].trim().lowercase()
            if (!(domain.contains("youtube.com") || domain.contains("google.com"))) continue
            val expiry = f[4].trim().toLongOrNull() ?: 0L
            if (expiry > 0 && expiry < now) continue
            val name = f[5].trim()
            val value = f.subList(6, f.size).joinToString("\t").trim()
            if (name.isEmpty()) continue
            result[name] = value
        }
        return result.map { it.key to it.value }
    }

    private fun parseRaw(text: String): List<Pair<String, String>> {
        val body = text
            .replace("\r", "")
            .replace("\n", "; ")
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .trim()
        if (body.isEmpty()) return emptyList()
        val result = LinkedHashMap<String, String>()
        body.split(';').forEach { chunk ->
            val item = chunk.trim()
            if (item.isEmpty()) return@forEach
            val index = item.indexOf('=')
            if (index <= 0) return@forEach
            val name = item.substring(0, index).trim()
            val value = item.substring(index + 1).trim()
            if (name.isEmpty()) return@forEach
            result[name] = value
        }
        return result.map { it.key to it.value }
    }
}
