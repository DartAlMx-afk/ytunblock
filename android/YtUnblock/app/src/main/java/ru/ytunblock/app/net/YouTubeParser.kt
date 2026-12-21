package ru.ytunblock.app.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * Разбор ответов InnerTube через org.json.
 *
 * YouTube отдаёт несколько поколений разметки одновременно: старые
 * `videoRenderer` и новые `lockupViewModel`, разные варианты шапки канала.
 * Поэтому парсер не привязан к фиксированному пути: он обходит дерево и
 * собирает подходящие объекты, сохраняя порядок документа.
 */
object YouTubeParser {

    fun parseFeed(root: JSONObject): ParsedFeed {
        val videos = LinkedHashMap<String, YtVideo>()
        var continuation: String? = null
        var channel: YtChannel? = null

        walk(root) { node ->
            node.optJSONObject("videoRenderer")?.let { renderer ->
                parseVideoRenderer(renderer)?.let { video -> videos.putIfAbsent(video.videoId, video) }
            }
            node.optJSONObject("compactVideoRenderer")?.let { renderer ->
                parseVideoRenderer(renderer)?.let { video -> videos.putIfAbsent(video.videoId, video) }
            }
            node.optJSONObject("lockupViewModel")?.let { lockup ->
                parseLockup(lockup)?.let { video -> videos.putIfAbsent(video.videoId, video) }
            }
            node.optJSONObject("channelMetadataRenderer")?.let { meta ->
                if (channel == null) channel = parseChannelMetadata(meta)
            }
            if (continuation == null) {
                continuation = node.optJSONObject("continuationItemRenderer")
                    ?.optJSONObject("continuationEndpoint")
                    ?.optJSONObject("continuationCommand")
                    ?.optString("token")
                    ?.takeIf { it.isNotBlank() }
            }
        }

        // Шапку канала иногда отдают только в pageHeaderViewModel.
        if (channel == null) channel = findPageHeaderChannel(root)

        val (subscribed, canSubscribe) = findSubscriptionState(root)
        return ParsedFeed(
            videos = videos.values.toList(),
            continuation = continuation,
            channel = channel,
            subscribed = subscribed,
            canSubscribe = canSubscribe,
        )
    }

    /** Плейлисты библиотеки: старый `gridPlaylistRenderer` и новый `lockupViewModel`. */
    fun parsePlaylists(root: JSONObject): ParsedPlaylists {
        val playlists = LinkedHashMap<String, YtPlaylist>()
        var continuation: String? = null

        walk(root) { node ->
            node.optJSONObject("gridPlaylistRenderer")?.let { grid ->
                val id = grid.optString("playlistId").takeIf { it.isNotBlank() } ?: return@let
                val title = grid.optJSONObject("title")?.text().orEmpty()
                val count = grid.optJSONObject("videoCountText")?.text()
                    ?: grid.optJSONObject("videoCountShortText")?.text()
                val thumb = grid.optJSONObject("thumbnail")?.optJSONArray("thumbnails")?.lastUrl()
                playlists.putIfAbsent(
                    id,
                    YtPlaylist(
                        id = id,
                        title = title.ifBlank { "Плейлист" },
                        metaText = count,
                        thumbnailUrl = thumb,
                    ),
                )
            }
            node.optJSONObject("playlistRenderer")?.let { row ->
                val id = row.optString("playlistId").takeIf { it.isNotBlank() } ?: return@let
                val title = row.optJSONObject("title")?.text().orEmpty()
                val count = row.optJSONObject("videoCountText")?.text()
                    ?: row.optJSONObject("shortBylineText")?.text()
                val thumb = row.optJSONObject("thumbnail")?.optJSONArray("thumbnails")?.lastUrl()
                playlists.putIfAbsent(
                    id,
                    YtPlaylist(
                        id = id,
                        title = title.ifBlank { "Плейлист" },
                        metaText = count,
                        thumbnailUrl = thumb,
                    ),
                )
            }
            node.optJSONObject("lockupViewModel")?.let { lockup ->
                val type = lockup.optString("contentType").uppercase()
                if (type.isNotBlank() && !type.contains("PLAYLIST") && !type.contains("COLLECTION")) return@let
                val id = lockup.optString("contentId").takeIf { it.isNotBlank() } ?: return@let
                val meta = lockup.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
                val title = meta?.optJSONObject("title")?.optString("content").orEmpty()
                val parts = mutableListOf<String>()
                meta?.optJSONObject("metadata")
                    ?.optJSONObject("contentMetadataViewModel")
                    ?.optJSONArray("metadataRows")?.let { rows ->
                        for (i in 0 until rows.length()) {
                            val rowParts = rows.optJSONObject(i)?.optJSONArray("metadataParts") ?: continue
                            for (j in 0 until rowParts.length()) {
                                rowParts.optJSONObject(j)?.optJSONObject("text")
                                    ?.optString("content")
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { parts += it }
                            }
                        }
                    }
                val thumb = findFirstThumbnail(lockup)
                playlists.putIfAbsent(
                    id,
                    YtPlaylist(
                        id = id,
                        title = title.ifBlank { "Плейлист" },
                        metaText = parts.firstOrNull(),
                        thumbnailUrl = thumb,
                    ),
                )
            }
            if (continuation == null) {
                continuation = node.optJSONObject("continuationItemRenderer")
                    ?.optJSONObject("continuationEndpoint")
                    ?.optJSONObject("continuationCommand")
                    ?.optString("token")
                    ?.takeIf { it.isNotBlank() }
            }
        }

        return ParsedPlaylists(playlists.values.toList(), continuation)
    }

    /**
     * Комментарии. YouTube отдаёт два вида разметки: старый
     * `commentRenderer` (текст прямо в узле) и новый `commentViewModel`,
     * где текст лежит в `frameworkUpdates.entityBatchUpdate` по ключу
     * `commentEntityPayload.key`. Учитываются оба.
     */
    fun parseComments(root: JSONObject): ParsedComments {
        val comments = LinkedHashMap<String, YtComment>()
        val entities = HashMap<String, JSONObject>()
        val tokens = mutableListOf<String>()
        var sectionContinuation: String? = null
        var createParams: String? = null

        fun readToken(node: JSONObject) {
            node.optJSONObject("continuationItemRenderer")
                ?.optJSONObject("continuationEndpoint")
                ?.optJSONObject("continuationCommand")
                ?.optString("token")
                ?.takeIf { it.isNotBlank() }
                ?.let { tokens += it }
        }

        walk(root) { node ->
            readToken(node)

            // Текст и автор нового вида комментариев.
            node.optJSONObject("commentEntityPayload")?.let { payload ->
                val key = payload.optString("key").takeIf { it.isNotBlank() } ?: return@let
                entities[key] = payload
            }

            node.optJSONObject("commentRenderer")?.let { renderer ->
                val id = renderer.optString("commentId").takeIf { it.isNotBlank() } ?: return@let
                val author = renderer.optJSONObject("authorText")?.text().orEmpty()
                val text = renderer.optJSONObject("contentText")?.text().orEmpty()
                if (text.isBlank()) return@let
                comments.putIfAbsent(
                    id,
                    YtComment(
                        id = id,
                        author = author.ifBlank { "Пользователь" },
                        text = text,
                        publishedText = renderer.optJSONObject("publishedTimeText")?.text(),
                        likesText = renderer.optJSONObject("voteCount")?.text(),
                    ),
                )
            }

            node.optJSONObject("commentViewModel")?.let { viewModel ->
                val id = viewModel.optString("commentId").takeIf { it.isNotBlank() } ?: return@let
                val entity = entities[id]
                val properties = entity?.optJSONObject("properties")
                val text = properties?.optJSONObject("content")?.optString("content")
                    ?.takeIf { it.isNotBlank() }
                    ?: viewModel.optJSONObject("contentText")?.text()
                    ?: ""
                if (text.isBlank()) return@let
                val author = entity?.optJSONObject("author")?.optString("displayName")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Пользователь"
                val likes = entity?.optJSONObject("toolbar")?.let { toolbar ->
                    toolbar.optString("likeCountNotliked").takeIf { it.isNotBlank() && it != "0" }
                        ?: toolbar.optString("likeCountLiked").takeIf { it.isNotBlank() && it != "0" }
                }
                comments.putIfAbsent(
                    id,
                    YtComment(
                        id = id,
                        author = author,
                        text = text,
                        publishedText = properties?.optString("publishedTime")?.takeIf { it.isNotBlank() }
                            ?: viewModel.optString("publishedTimeText").takeIf { it.isNotBlank() },
                        likesText = likes,
                    ),
                )
            }

            if (sectionContinuation == null && node.optString("sectionIdentifier") == "comment-item-section") {
                val continuations = node.optJSONArray("continuations")
                if (continuations != null) {
                    for (i in 0 until continuations.length()) {
                        val item = continuations.optJSONObject(i) ?: continue
                        val token = item.optJSONObject("nextContinuationData")?.optString("continuation")
                            ?.takeIf { it.isNotBlank() }
                            ?: item.optJSONObject("reloadContinuationData")?.optString("continuation")
                                ?.takeIf { it.isNotBlank() }
                        if (token != null) {
                            sectionContinuation = token
                            break
                        }
                    }
                }
            }

            if (createParams == null) {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "createCommentParams" || key == "commentCreateParams") {
                        val value = node.optString(key).takeIf { it.isNotBlank() }
                        if (value != null) {
                            createParams = value
                            break
                        }
                    }
                }
            }
        }

        // На странице продолжения других секций нет: последний токен — следующий десяток комментариев.
        val continuation = sectionContinuation
            ?: tokens.lastOrNull().takeIf { comments.isNotEmpty() }

        return ParsedComments(comments.values.toList(), continuation, createParams)
    }

    fun parsePlayer(root: JSONObject): PlayerInfo {
        val details = root.optJSONObject("videoDetails")
        val playability = root.optJSONObject("playabilityStatus")
        val status = playability?.optString("status")?.takeIf { it.isNotBlank() }
        val formats = mutableListOf<PlayerFormat>()

        fun collect(array: JSONArray?) {
            if (array == null) return
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                // Современный YouTube всё чаще отдаёт `signatureCipher`/`cipher`
                // вместо готового `url`. Такие форматы помечаем, чтобы диагностика
                // показала причину, а резолвер попробовал клиента без шифрования.
                val direct = item.optString("url").takeIf { it.isNotBlank() }
                val cipher = item.optString("signatureCipher").takeIf { it.isNotBlank() }
                    ?: item.optString("cipher").takeIf { it.isNotBlank() }
                formats += PlayerFormat(
                    itag = item.optInt("itag"),
                    mimeType = item.optString("mimeType"),
                    qualityLabel = item.optString("qualityLabel").takeIf { it.isNotBlank() },
                    bitrate = item.optLong("bitrate"),
                    url = direct,
                    height = item.optInt("height"),
                    fps = item.optInt("fps"),
                    contentLength = item.optString("contentLength").toLongOrNull() ?: 0L,
                    hasAudio = item.has("audioQuality") || item.has("audioSampleRate"),
                    isCipher = direct == null && cipher != null,
                )
            }
        }

        val streaming = root.optJSONObject("streamingData")
        val adaptive = streaming?.optJSONArray("adaptiveFormats")
        val progressive = streaming?.optJSONArray("formats")
        collect(adaptive)
        collect(progressive)

        return PlayerInfo(
            videoId = details?.optString("videoId").orEmpty(),
            title = details?.optString("title").orEmpty(),
            lengthSeconds = details?.optString("lengthSeconds")?.toIntOrNull() ?: 0,
            author = details?.optString("author").orEmpty(),
            isPlayable = status == null || status == "OK",
            formats = formats,
            playabilityStatus = status,
            playabilityReason = playability?.optString("reason")?.takeIf { it.isNotBlank() },
            adaptiveFormats = adaptive?.length() ?: 0,
            progressiveFormats = progressive?.length() ?: 0,
            isLive = details?.optBoolean("isLiveContent") == true,
        )
    }

    // ------------------------------------------------------------- video nodes

    private fun parseVideoRenderer(o: JSONObject): YtVideo? {
        val id = o.optString("videoId").takeIf { it.isNotBlank() } ?: return null
        val title = o.optJSONObject("title")?.text()?.takeIf { it.isNotBlank() } ?: "Видео YouTube"
        val byline = o.optJSONObject("ownerText") ?: o.optJSONObject("longBylineText")
        val channelRun = byline?.optJSONArray("runs")?.optJSONObject(0)
        val channelTitle = channelRun?.optString("text").orEmpty()
        val channelId = channelRun
            ?.optJSONObject("navigationEndpoint")
            ?.optJSONObject("browseEndpoint")
            ?.optString("browseId")
            ?.takeIf { it.isNotBlank() }

        val views = o.optJSONObject("viewCountText")?.text()?.takeIf { it.isNotBlank() }
        val published = o.optJSONObject("publishedTimeText")?.optString("simpleText")
            ?.takeIf { it.isNotBlank() }
        val duration = o.optJSONObject("lengthText")?.text()?.takeIf { it.isNotBlank() }
        val live = o.optJSONArray("badges").containsBadge("LIVE") ||
            o.optJSONArray("thumbnailOverlays")?.toString()?.contains("LIVE") == true

        return YtVideo(
            videoId = id,
            title = title,
            channelTitle = channelTitle,
            channelId = channelId,
            durationText = duration,
            viewsText = views,
            publishedText = published,
            isLive = live,
        )
    }

    private fun parseLockup(o: JSONObject): YtVideo? {
        val type = o.optString("contentType")
        if (type.isNotBlank() && !type.contains("VIDEO")) return null
        val id = o.optString("contentId").takeIf { it.isNotBlank() } ?: return null
        if (id.length !in 6..20) return null

        val meta = o.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
        val title = meta?.optJSONObject("title")?.optString("content")?.takeIf { it.isNotBlank() }
            ?: "Видео YouTube"

        val rows = meta?.optJSONObject("metadata")
            ?.optJSONObject("contentMetadataViewModel")
            ?.optJSONArray("metadataRows")
        val parts = mutableListOf<String>()
        if (rows != null) {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val rowParts = row.optJSONArray("metadataParts") ?: continue
                for (j in 0 until rowParts.length()) {
                    val text = rowParts.optJSONObject(j)
                        ?.optJSONObject("text")
                        ?.optString("content")
                        ?.takeIf { it.isNotBlank() }
                    if (text != null) parts += text
                }
            }
        }

        val channelTitle = parts.firstOrNull { it.length < 80 && !it.contains("просмотр") } ?: ""
        val views = parts.firstOrNull { it.contains("просмотр") || it.contains("view", true) }
        val published = parts.firstOrNull { it.contains("назад") || it.contains("ago", true) }

        val duration = findBadgeText(o)
        val avatarChannelId = findChannelId(o)

        return YtVideo(
            videoId = id,
            title = title,
            channelTitle = channelTitle,
            channelId = avatarChannelId,
            durationText = duration,
            viewsText = views,
            publishedText = published,
            isLive = type.contains("LIVE") || duration == null,
        )
    }

    private fun findBadgeText(root: JSONObject): String? {
        var result: String? = null
        walk(root) { node ->
            if (result != null) return@walk
            node.optJSONObject("thumbnailBadgeViewModel")?.optString("text")
                ?.takeIf { it.isNotBlank() && it.any { c -> c.isDigit() } }
                ?.let { result = it }
        }
        return result
    }

    private fun findChannelId(root: JSONObject): String? {
        var result: String? = null
        walk(root) { node ->
            if (result != null) return@walk
            val browseId = node.optJSONObject("browseEndpoint")?.optString("browseId")
            if (!browseId.isNullOrBlank() && browseId.startsWith("UC")) result = browseId
        }
        return result
    }

    // ----------------------------------------------------------- channel nodes

    /**
     * Состояние подписки. Старый `subscribeButtonRenderer` отдаёт `subscribed`
     * явно; в новом `pageHeaderViewModel` кнопка — обычный `buttonViewModel`,
     * и состояние читается по подписи («Подписаться» / «Вы подписаны»).
     */
    private fun findSubscriptionState(root: JSONObject): Pair<Boolean?, Boolean> {
        var subscribed: Boolean? = null
        var canSubscribe = true

        walk(root) { node ->
            node.optJSONObject("subscribeButtonRenderer")?.let { button ->
                if (button.has("subscribed")) subscribed = button.optBoolean("subscribed")
                if (button.has("enabled") && !button.optBoolean("enabled", true)) canSubscribe = false
            }
            node.optJSONObject("subscribeButtonViewModel")?.let { model ->
                if (model.has("subscribed")) subscribed = model.optBoolean("subscribed")
            }
            val button = node.optJSONObject("buttonViewModel") ?: node.optJSONObject("buttonRenderer")
            if (button != null && subscribed == null) {
                val label = buildString {
                    append(button.optString("title"))
                    append(' ')
                    append(button.optString("accessibilityText"))
                    button.optJSONObject("text")?.text()?.let { append(' ').append(it) }
                }.lowercase()
                when {
                    label.contains("вы подписан") || label.contains("отписат") ||
                        label.contains("unsubscribe") || label.contains("subscribed") -> subscribed = true
                    label.contains("подписат") || label.contains("subscribe") -> subscribed = false
                }
                if (button.optBoolean("isDisabled") || (button.has("enabled") && !button.optBoolean("enabled", true))) {
                    canSubscribe = false
                }
            }
        }
        return subscribed to canSubscribe
    }

    private fun findFirstThumbnail(root: JSONObject): String? {
        var result: String? = null
        walk(root) { node ->
            if (result != null) return@walk
            node.optJSONObject("thumbnail")?.optJSONArray("thumbnails")?.lastUrl()?.let { result = it }
            node.optJSONObject("image")?.optJSONArray("sources")?.lastUrl()?.let { result = it }
        }
        return result
    }

    /**
     * Токен для `comment/create_comment`, если YouTube не прислал свой.
     * Формат — protobuf `{1: {1: videoId}}`, закодированный в base64:
     * так его формирует веб-клиент.
     */
    fun createCommentParams(videoId: String): String? {
        if (videoId.isBlank()) return null
        val id = videoId.toByteArray(Charsets.UTF_8)
        val inner = protobufString(1, id)
        val outer = protobufString(1, inner)
        return android.util.Base64.encodeToString(outer, android.util.Base64.NO_WRAP)
    }

    private fun protobufString(field: Int, value: ByteArray): ByteArray {
        val tag = ((field shl 3) or 2).toByte()
        val body = ByteArray(2 + value.size)
        body[0] = tag
        body[1] = value.size.toByte()
        value.copyInto(body, 2)
        return body
    }

    private fun parseChannelMetadata(meta: JSONObject): YtChannel? {
        val id = meta.optString("externalId").takeIf { it.isNotBlank() } ?: return null
        val title = meta.optString("title").takeIf { it.isNotBlank() } ?: "Канал"
        val avatar = meta.optJSONObject("avatar")
            ?.optJSONArray("thumbnails")
            ?.lastUrl()
        return YtChannel(id = id, title = title, avatarUrl = avatar)
    }

    private fun findPageHeaderChannel(root: JSONObject): YtChannel? {
        var channel: YtChannel? = null
        walk(root) { node ->
            if (channel != null) return@walk
            val header = node.optJSONObject("pageHeaderViewModel") ?: return@walk
            val title = header.optJSONObject("title")
                ?.optJSONObject("dynamicTextViewModel")
                ?.optJSONObject("text")
                ?.optString("content")
                ?.takeIf { it.isNotBlank() }
                ?: return@walk
            val avatar = header.optJSONObject("image")
                ?.optJSONObject("decoratedAvatarViewModel")
                ?.optJSONObject("avatar")
                ?.optJSONObject("avatarViewModel")
                ?.optJSONObject("image")
                ?.optJSONArray("sources")
                ?.lastUrl()
            channel = YtChannel(id = "", title = title, avatarUrl = avatar)
        }
        return channel
    }

    // ------------------------------------------------------------------ helper

    /** Текст `{simpleText}` или `{runs:[{text}]}`. */
    fun JSONObject.text(): String? {
        optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        val runs = optJSONArray("runs") ?: return null
        val builder = StringBuilder()
        for (i in 0 until runs.length()) {
            builder.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return builder.toString().takeIf { it.isNotBlank() }
    }

    private fun JSONArray.lastUrl(): String? {
        for (i in length() - 1 downTo 0) {
            val url = optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() }
            if (url != null) return url
        }
        return null
    }

    private fun JSONArray?.containsBadge(label: String): Boolean {
        val array = this ?: return false
        for (i in 0 until array.length()) {
            val badge = array.optJSONObject(i) ?: continue
            val text = badge.optJSONObject("metadataBadgeRenderer")
                ?.optString("style")
                ?.plus(" ")
                ?.plus(badge.optJSONObject("metadataBadgeRenderer")?.optJSONObject("label")?.text())
            if (text?.contains(label, ignoreCase = true) == true) return true
        }
        return false
    }

    /**
     * Обход дерева в порядке документа: сначала объект, затем его поля.
     * Итеративный стек — глубина ответов YouTube доходит до десятков уровней.
     */
    private fun walk(root: JSONObject, visit: (JSONObject) -> Unit) {
        val stack = ArrayDeque<Any>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val node = stack.removeLast()) {
                is JSONObject -> {
                    visit(node)
                    val keys = node.keys()
                    val children = buildList<Any> {
                        while (keys.hasNext()) {
                            val value = node.opt(keys.next())
                            if (value is JSONObject) add(value)
                            else if (value is JSONArray) add(value)
                        }
                    }
                    for (i in children.indices.reversed()) stack.addLast(children[i])
                }
                is JSONArray -> {
                    for (i in node.length() - 1 downTo 0) {
                        node.opt(i)?.let { stack.addLast(it) }
                    }
                }
            }
        }
    }
}
