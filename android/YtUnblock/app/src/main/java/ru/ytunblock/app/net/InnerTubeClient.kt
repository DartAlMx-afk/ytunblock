package ru.ytunblock.app.net

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Клиент внутреннего API YouTube (`/youtubei/v1/...`) от имени WEB-клиента.
 *
 * Гостевые ответы кэшируются в памяти по телу запроса — при переключении
 * вкладок и возврате на экран повторный запрос не выполняется. В ключ входит
 * отпечаток cookies, поэтому смена аккаунта не показывает чужие данные.
 * Авторизованные вызовы (лайки, подписки, комментарии, ленты библиотеки)
 * не кэшируются вовсе: кэш живёт только в памяти процесса, на диск ничего
 * не пишется, но и внутри сессии повторно отдавать ответы нельзя.
 *
 * Cookies подставляются на каждый запрос, поэтому сохранение/очистка входа
 * действует сразу.
 */
class InnerTubeClient(
    private val cookiesProvider: () -> String,
) {

    private val cache = LruCache<String, JSONObject>(MAX_CACHED_PAGES)

    /** Есть ли cookies, из которых можно собрать SAPISIDHASH. */
    fun canAuthorize(): Boolean = Auth.hasAuth(cookiesProvider())

    suspend fun browse(
        browseId: String,
        continuation: String? = null,
        params: String? = null,
        authenticated: Boolean = false,
    ): JSONObject {
        val body = JSONObject().apply {
            put("context", context(web))
            if (continuation.isNullOrBlank()) {
                put("browseId", browseId)
                if (!params.isNullOrBlank()) put("params", params)
            } else {
                put("continuation", continuation)
            }
        }
        // Авторизованные ленты (подписки, история, плейлисты) не кэшируем.
        return post(
            "browse",
            body,
            useCache = !authenticated,
            client = web,
            auth = authenticated,
        )
    }

    suspend fun search(query: String, continuation: String? = null): JSONObject {
        val body = JSONObject().apply {
            put("context", context(web))
            if (continuation.isNullOrBlank()) {
                put("query", query)
                // Фильтр «Видео» — сервер отдаёт только ролики, без каналов и плейлистов.
                put("params", "EgIQAQ==")
            } else {
                put("continuation", continuation)
            }
        }
        return post("search", body, client = web)
    }

    /**
     * Метаданные и ссылки на потоки. Клиент выбирает вызывающая сторона:
     * WEB и старый ANDROID всё чаще отдают `signatureCipher` (нужен JS),
     * поэтому резолвер перебирает [STREAM_CLIENTS].
     *
     * [timeoutMs] ограничивает соединение и чтение: запрос идёт через OkHttp,
     * у которого таймауты задаются самим клиентом.
     *
     * Возвращает ещё и HTTP-код с временем ответа — это нужно диагностике,
     * чтобы отличить блокировку сети от отказа YouTube.
     */
    suspend fun player(
        videoId: String,
        client: PlayerClient = PlayerClient.WEB,
        timeoutMs: Int? = null,
    ): InnerTubeResponse {
        val target = clientFor(client)
        val body = JSONObject().apply {
            put("context", context(target))
            put("videoId", videoId)
            // Встраиваемому клиенту YouTube требует embedUrl, иначе UNPLAYABLE.
            if (target.thirdParty) {
                put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com/"))
            }
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        // player не кэшируем: ссылки на потоки одноразовые.
        return postResponse("player", body, target, timeoutMs)
    }

    /**
     * Лайк/дизлайк видео. [action] — `like`, `dislike`, `removelike`,
     * `removedislike`: YouTube использует один и тот же путь `like/<action>`.
     */
    suspend fun react(videoId: String, action: String): JSONObject {
        require(action in REACTIONS) { "Неизвестное действие: $action" }
        val body = JSONObject().apply {
            put("context", context(web))
            put("target", JSONObject().put("videoId", videoId))
        }
        return post("like/$action", body, useCache = false, client = web, auth = true)
    }

    /** Подписка/отписка канала. Ответ может содержать `subscribed`. */
    suspend fun setSubscription(channelId: String, subscribe: Boolean): JSONObject {
        val body = JSONObject().apply {
            put("context", context(web))
            put("channelIds", JSONArray().put(channelId))
        }
        val endpoint = if (subscribe) "subscription/subscribe" else "subscription/unsubscribe"
        return post(endpoint, body, useCache = false, client = web, auth = true)
    }

    /**
     * Комментарии: первый вызов — по `videoId`, следующие — по `continuation`.
     * Чтение доступно и без входа (гостевой режим YouTube).
     */
    suspend fun comments(videoId: String, continuation: String? = null): JSONObject {
        val body = JSONObject().apply {
            put("context", context(web))
            if (continuation.isNullOrBlank()) put("videoId", videoId) else put("continuation", continuation)
        }
        return post("next", body, useCache = false, client = web)
    }

    /**
     * Отправка комментария. [createParams] — токен из ответа комментариев;
     * если его нет, отправляем без него (YouTube может отклонить — это
     * показывается пользователю как ошибка, чтение при этом продолжает работать).
     */
    suspend fun createComment(videoId: String, text: String, createParams: String?): JSONObject {
        val body = JSONObject().apply {
            put("context", context(web))
            put("videoId", videoId)
            put("commentText", text)
            if (!createParams.isNullOrBlank()) put("createCommentParams", createParams)
        }
        return post("comment/create_comment", body, useCache = false, client = web, auth = true)
    }

    /** Сбрасывает кэш, например после смены cookies, демо-режима или действий с аккаунтом. */
    fun clearCache() = cache.evictAll()

    private fun context(client: Client): JSONObject = JSONObject().apply {
        put(
            "client",
            JSONObject(client.baseContext.toString()).apply {
                put("hl", "ru")
                put("gl", "RU")
                put("originalUrl", "https://www.youtube.com/")
            },
        )
    }

    private suspend fun post(
        endpoint: String,
        body: JSONObject,
        useCache: Boolean = true,
        client: Client = web,
        auth: Boolean = false,
        timeoutMs: Int? = null,
    ): JSONObject =
        withContext(Dispatchers.IO) {
            val cookieHeader = cookiesProvider()
            val key = client.name + "\u0000" + endpoint + "\u0000" + cookieFingerprint(cookieHeader) +
                "\u0000" + body.toString()
            if (useCache) cache.get(key)?.let { return@withContext it }

            val raw = request(
                endpoint = endpoint,
                payload = body.toString(),
                client = client,
                cookieHeader = cookieHeader,
                auth = auth,
                timeoutMs = timeoutMs,
            )
            if (raw.code == 401 || raw.code == 403) throw AuthRequiredException()
            if (raw.code !in 200..299) {
                val serverMessage = runCatching { JSONObject(raw.body) }
                    .getOrNull()
                    ?.optJSONObject("error")
                    ?.let { it.optString("message").ifBlank { it.optString("status") } }
                    ?.takeIf { it.isNotBlank() }
                throw InnerTubeException(
                    serverMessage?.let { "YouTube ответил: $it" }
                        ?: "YouTube ответил: HTTP ${raw.code}",
                )
            }
            val json = parse(raw)
            throwIfError(json)
            if (useCache) cache.put(key, json)
            json
        }

    /**
     * Ответ `player` вместе с HTTP-кодом. Ошибку YouTube не бросаем: резолвер
     * сам решает, пробовать ли следующий клиент, и пишет статус в лог.
     */
    private suspend fun postResponse(
        endpoint: String,
        body: JSONObject,
        client: Client,
        timeoutMs: Int?,
    ): InnerTubeResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val raw = request(
            endpoint = endpoint,
            payload = body.toString(),
            client = client,
            cookieHeader = cookiesProvider(),
            auth = false,
            timeoutMs = timeoutMs,
        )
        val json = parse(raw)
        InnerTubeResponse(
            json = json,
            httpCode = raw.code,
            elapsedMs = System.currentTimeMillis() - started,
            error = json.optJSONObject("error")?.let {
                it.optString("message").takeIf { message -> message.isNotBlank() }
                    ?: it.optString("status").takeIf { status -> status.isNotBlank() }
            },
        )
    }

    private fun parse(raw: RawResponse): JSONObject {
        if (raw.body.isBlank()) throw InnerTubeException("Пустой ответ YouTube (HTTP ${raw.code})")
        return try {
            JSONObject(raw.body)
        } catch (t: Throwable) {
            throw InnerTubeException(
                if (raw.code in 200..299) "YouTube вернул неожиданный ответ"
                else "YouTube ответил: HTTP ${raw.code}",
            )
        }
    }

    private fun throwIfError(json: JSONObject) {
        if (!json.has("error")) return
        val error = json.optJSONObject("error")
        val status = error?.optString("status").orEmpty()
        throw InnerTubeException(
            error?.optString("message")?.takeIf { it.isNotBlank() }
                ?: status.ifBlank { "YouTube отклонил запрос" },
        )
    }

    /** Отпечаток cookies для ключа кэша: гостевой режим и аккаунты не смешиваются. */
    private fun cookieFingerprint(cookieHeader: String): String =
        if (cookieHeader.isBlank()) "guest" else cookieHeader.hashCode().toUInt().toString(16)

    private fun request(
        endpoint: String,
        payload: String,
        client: Client,
        cookieHeader: String,
        auth: Boolean,
        timeoutMs: Int? = null,
    ): RawResponse {
        if (auth && !Auth.hasAuth(cookieHeader)) throw AuthRequiredException()
        val body = payload.toByteArray(Charsets.UTF_8)
        val builder = Request.Builder()
            .url("$BASE_URL/youtubei/v1/$endpoint?prettyPrint=false")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("X-YouTube-Client-Name", client.xName)
            .header("X-YouTube-Client-Version", client.version)
            .header("Accept", "application/json")
            .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
            .header("Origin", Auth.ORIGIN)
            .header("Referer", "https://www.youtube.com/")
            .header("User-Agent", client.userAgent)
        if (cookieHeader.isNotBlank()) {
            builder.header("Cookie", cookieHeader)
            builder.header("X-Goog-AuthUser", "0")
            Auth.authorization(cookieHeader)?.let { builder.header("Authorization", it) }
        }
        // OkHttp-клиент с DoH: имя www.youtube.com резолвит наш DNS, а не системный.
        val http = if (timeoutMs != null) AppHttp.withTimeout(timeoutMs) else AppHttp.client
        try {
            http.newCall(builder.build()).execute().use { response ->
                return RawResponse(
                    code = response.code,
                    body = response.body?.string().orEmpty(),
                )
            }
        } catch (t: Throwable) {
            throw when (t) {
                is InnerTubeException, is AuthRequiredException -> t
                is UnknownHostException -> InnerTubeException("Нет связи с YouTube: ${t.message.orEmpty()}")
                is SocketTimeoutException -> InnerTubeException("YouTube не отвечает")
                is InterruptedIOException -> InnerTubeException("YouTube не отвечает")
                is IOException -> InnerTubeException("Сеть недоступна")
                else -> t
            }
        }
    }

    private class RawResponse(val code: Int, val body: String)

    private class Client(
        val name: String,
        val xName: String,
        val version: String,
        val userAgent: String,
        val baseContext: JSONObject,
        val thirdParty: Boolean = false,
    )

    companion object {
        private const val BASE_URL = "https://www.youtube.com"

        private val REACTIONS = setOf("like", "dislike", "removelike", "removedislike")

        /**
         * Порядок перебора клиентов для потока. Первый, у кого playable=true
         * и есть готовый `url` (без `signatureCipher`), станет источником;
         * клиенты только с cipher-форматами пропускаются.
         *
         * Сначала идут клиенты, которым googlevideo, по данным yt-dlp, не
         * требует PO-токен: TVHTML5, VISIONOS, IOS_PRODUCER; затем IOS и
         * ANDROID_VR. WEB/ANDROID почти всегда шифруют ссылку и в переборе
         * не участвуют.
         */
        val STREAM_CLIENTS = listOf(
            PlayerClient.TVHTML5,
            PlayerClient.VISIONOS,
            PlayerClient.IOS_PRODUCER,
            PlayerClient.IOS,
            PlayerClient.ANDROID_VR,
        )

        /**
         * User-Agent клиента, от имени которого запрошен поток. Ссылки
         * googlevideo подписаны под этот UA, поэтому качать их нужно с ним же.
         */
        fun userAgentFor(client: PlayerClient): String = clientFor(client).userAgent

        /**
         * Версия WEB-клиента. YouTube относится к ней терпимо, но если запросы
         * начнут отклоняться — обновите строку: формат `2.YYYYMMDD.00.00`.
         */
        const val CLIENT_VERSION = "2.20260708.00.00"

        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // Версии и UA клиентов — по актуальным данным yt-dlp (extractor/youtube).
        // Если YouTube начнёт отвечать LOGIN_REQUIRED — обновляйте здесь.
        private const val ANDROID_CLIENT_VERSION = "21.26.364"
        private const val ANDROID_UA =
            "com.google.android.youtube/$ANDROID_CLIENT_VERSION (Linux; U; Android 11) gzip"

        private const val VR_CLIENT_VERSION = "1.65.10"
        private const val VR_UA =
            "com.google.android.apps.youtube.vr.oculus/$VR_CLIENT_VERSION " +
                "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

        private const val IOS_CLIENT_VERSION = "21.26.4"
        private const val IOS_UA =
            "com.google.ios.youtube/$IOS_CLIENT_VERSION " +
                "(iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

        // TVHTML5 (Cobalt): googlevideo не требует PO-токен для этого клиента.
        private const val TV_CLIENT_VERSION = "7.20260707.07.00"
        private const val TV_UA =
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold " +
                "(unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)"

        private const val VISIONOS_CLIENT_VERSION = "1.02"
        private const val VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"

        private const val IOS_PRODUCER_CLIENT_VERSION = "0.147.945"
        private const val IOS_PRODUCER_UA =
            "com.google.ios.youtubeproducer/$IOS_PRODUCER_CLIENT_VERSION " +
                "(iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

        // Встраиваемый TV-клиент: в переборе потоков больше не участвует,
        // оставлен для совместимости (enum TV_EMBEDDED).
        private const val TV_EMBEDDED_CLIENT_VERSION = "2.0"
        private const val TV_EMBEDDED_UA = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"

        private val web = Client(
            name = "WEB",
            xName = "1",
            version = CLIENT_VERSION,
            userAgent = USER_AGENT,
            baseContext = JSONObject().apply {
                put("clientName", "WEB")
                put("clientVersion", CLIENT_VERSION)
                put("userAgent", USER_AGENT)
                put("platform", "DESKTOP")
            },
        )

        private val android = Client(
            name = "ANDROID",
            xName = "3",
            version = ANDROID_CLIENT_VERSION,
            userAgent = ANDROID_UA,
            baseContext = JSONObject().apply {
                put("clientName", "ANDROID")
                put("clientVersion", ANDROID_CLIENT_VERSION)
                put("androidSdkVersion", 30)
                put("osName", "Android")
                put("osVersion", "11")
                put("userAgent", ANDROID_UA)
                put("platform", "MOBILE")
            },
        )

        private val androidVr = Client(
            name = "ANDROID_VR",
            xName = "28",
            version = VR_CLIENT_VERSION,
            userAgent = VR_UA,
            baseContext = JSONObject().apply {
                put("clientName", "ANDROID_VR")
                put("clientVersion", VR_CLIENT_VERSION)
                put("androidSdkVersion", 32)
                put("osName", "Android")
                put("osVersion", "12L")
                put("deviceMake", "Oculus")
                put("deviceModel", "Quest 3")
                put("userAgent", VR_UA)
            },
        )

        private val ios = Client(
            name = "IOS",
            xName = "5",
            version = IOS_CLIENT_VERSION,
            userAgent = IOS_UA,
            baseContext = JSONObject().apply {
                put("clientName", "IOS")
                put("clientVersion", IOS_CLIENT_VERSION)
                put("deviceMake", "Apple")
                put("deviceModel", "iPhone16,2")
                put("osName", "iPhone")
                put("osVersion", "18.3.2.22D82")
                put("userAgent", IOS_UA)
            },
        )

        private val tvEmbedded = Client(
            name = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            xName = "85",
            version = TV_EMBEDDED_CLIENT_VERSION,
            userAgent = TV_EMBEDDED_UA,
            thirdParty = true,
            baseContext = JSONObject().apply {
                put("clientName", "TVHTML5_SIMPLY_EMBEDDED_PLAYER")
                put("clientVersion", TV_EMBEDDED_CLIENT_VERSION)
                put("userAgent", TV_EMBEDDED_UA)
                put("platform", "TV")
            },
        )

        // TVHTML5 (Cobalt): без thirdParty, обычный player-запрос.
        private val tv = Client(
            name = "TVHTML5",
            xName = "7",
            version = TV_CLIENT_VERSION,
            userAgent = TV_UA,
            baseContext = JSONObject().apply {
                put("clientName", "TVHTML5")
                put("clientVersion", TV_CLIENT_VERSION)
                put("userAgent", TV_UA)
            },
        )

        private val visionOs = Client(
            name = "VISIONOS",
            xName = "101",
            version = VISIONOS_CLIENT_VERSION,
            userAgent = VISIONOS_UA,
            baseContext = JSONObject().apply {
                put("clientName", "VISIONOS")
                put("clientVersion", VISIONOS_CLIENT_VERSION)
                put("deviceMake", "Apple")
                put("deviceModel", "RealityDevice17,1")
                put("osName", "visionOS")
                put("osVersion", "26.5.23O471")
                put("userAgent", VISIONOS_UA)
            },
        )

        private val iosProducer = Client(
            name = "IOS_PRODUCER",
            xName = "92",
            version = IOS_PRODUCER_CLIENT_VERSION,
            userAgent = IOS_PRODUCER_UA,
            baseContext = JSONObject().apply {
                put("clientName", "IOS_PRODUCER")
                put("clientVersion", IOS_PRODUCER_CLIENT_VERSION)
                put("deviceMake", "Apple")
                put("deviceModel", "iPhone16,2")
                put("osName", "iPhone")
                put("osVersion", "18.3.2.22D82")
                put("userAgent", IOS_PRODUCER_UA)
            },
        )

        private fun clientFor(client: PlayerClient): Client = when (client) {
            PlayerClient.WEB -> web
            PlayerClient.ANDROID -> android
            PlayerClient.ANDROID_VR -> androidVr
            PlayerClient.IOS -> ios
            PlayerClient.TVHTML5 -> tv
            PlayerClient.VISIONOS -> visionOs
            PlayerClient.IOS_PRODUCER -> iosProducer
            PlayerClient.TV_EMBEDDED -> tvEmbedded
        }

        private const val MAX_CACHED_PAGES = 8

        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
    }
}

/** Клиент `player`, от имени которого запрашиваются ссылки на поток. */
enum class PlayerClient(val label: String) {
    ANDROID_VR("ANDROID_VR"),
    IOS("IOS"),
    TVHTML5("TVHTML5"),
    VISIONOS("VISIONOS"),
    IOS_PRODUCER("IOS_PRODUCER"),
    TV_EMBEDDED("TVHTML5_SIMPLY_EMBEDDED_PLAYER"),
    ANDROID("ANDROID"),
    WEB("WEB"),
}

/** Разобранный ответ `player` вместе с HTTP-кодом и временем — для диагностики. */
class InnerTubeResponse(
    val json: JSONObject,
    val httpCode: Int,
    val elapsedMs: Long,
    /** Текст ошибки YouTube, если сервер вернул `{"error": …}`. */
    val error: String? = null,
)
