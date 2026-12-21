package ru.ytunblock.app.net

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import ru.ytunblock.app.data.Cookies
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

data class CookieCheckResult(
    val ok: Boolean?,
    val message: String,
    val detail: String? = null,
    /** Значение признака `LOGGED_IN` из HTML YouTube: null — не нашли. */
    val loggedIn: Boolean? = null,
)

/**
 * Проверка cookies «по-настоящему»: обычный GET главной YouTube с заголовком
 * Cookie. В HTML есть признак `LOGGED_IN`, поэтому видно не только «сервер
 * ответил», но и то, принял ли он вход.
 *
 * Логин через `youtubei/v1/account/account_menu` не используем: у него
 * меняется контракт, и ошибка 400 выглядела бы как «cookies не работают».
 */
object CookiesCheck {

    private const val TAG = "CookiesCheck"
    private const val MAX_BODY = 3_000_000

    suspend fun run(raw: String, apiError: String? = null): CookieCheckResult = withContext(Dispatchers.IO) {
        if (raw.isBlank()) {
            return@withContext CookieCheckResult(
                ok = false,
                message = "Cookies не заданы — запросы идут как гость",
            )
        }
        val header = Cookies.toHeader(raw)
            ?: return@withContext CookieCheckResult(
                ok = false,
                message = "Не удалось разобрать строку cookies",
                detail = "Нужен заголовок Cookie или файл cookies.txt в формате Netscape.",
            )

        val request = Request.Builder()
            .url("https://www.youtube.com/?hl=ru")
            .header("Cookie", header)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
            .header("User-Agent", InnerTubeClient.USER_AGENT)
            .get()
            .build()
        try {
            val http = AppHttp.withTimeout(15_000)
            val body = http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext CookieCheckResult(
                        ok = false,
                        message = "YouTube ответил HTTP ${response.code}",
                        detail = "Проверьте обход: без него youtube.com может быть недоступен.",
                    )
                }
                val stream = response.body?.byteStream() ?: return@withContext CookieCheckResult(
                    ok = null,
                    message = "YouTube ответил пустым телом",
                )
                stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(8 * 1024)
                    val out = StringBuilder()
                    while (out.length < MAX_BODY) {
                        val read = reader.read(buffer)
                        if (read <= 0) break
                        out.append(buffer, 0, read)
                        // Признак входа обычно встречается в начале страницы.
                        if (out.contains("\"LOGGED_IN\"")) break
                    }
                    out.toString()
                }
            }

            val loggedIn = LOGGED_IN.find(body)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull()
            val account = ACCOUNT_NAME.find(body)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

            val result = when (loggedIn) {
                true -> CookieCheckResult(
                    ok = true,
                    message = if (account != null) "Вход активен: $account" else "Вход активен",
                    detail = "YouTube принял cookies.",
                    loggedIn = true,
                )
                false -> CookieCheckResult(
                    ok = false,
                    message = "YouTube ответил, но вход не активен",
                    detail = "Cookies устарели или неполные: нужны SID, HSID, SSID, SAPISID.",
                    loggedIn = false,
                )
                null -> CookieCheckResult(
                    ok = null,
                    message = "YouTube ответил, но страница без признака входа",
                    detail = "Сеть работает. Статус аккаунта подтвердить не удалось.",
                    loggedIn = null,
                )
            }
            val apiNote = when {
                apiError == null -> "youtubei/v1/browse отвечает."
                else -> "youtubei/v1/browse: $apiError"
            }
            Log.i(TAG, "проверка cookies: loggedIn=$loggedIn, account=${account != null}, $apiNote")
            result.copy(detail = listOfNotNull(result.detail, apiNote).joinToString(" "))
        } catch (t: Throwable) {
            Log.w(TAG, "проверка cookies не удалась", t)
            when (t) {
                is UnknownHostException -> CookieCheckResult(
                    ok = false,
                    message = "Нет связи с YouTube",
                    detail = "Проверьте интернет или включите обход.",
                )
                is SocketTimeoutException -> CookieCheckResult(
                    ok = false,
                    message = "YouTube не ответил за 20 секунд",
                    detail = "Скорее всего, запрос блокируется — включите обход.",
                )
                is IOException -> CookieCheckResult(
                    ok = false,
                    message = "Сеть недоступна",
                    detail = t.message,
                )
                else -> CookieCheckResult(
                    ok = false,
                    message = "Проверка не удалась",
                    detail = t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private val LOGGED_IN = Regex("\"LOGGED_IN\"\\s*:\\s*(true|false)")
    private val ACCOUNT_NAME = Regex("\"ACCOUNT_NAME\"\\s*:\\s*\"([^\"]{1,80})\"")
}
