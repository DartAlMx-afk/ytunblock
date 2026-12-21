package ru.ytunblock.app.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.SettingsRepository

data class FeedError(
    val title: String,
    val detail: String? = null,
)

/**
 * Состояние одной ленты. Экраны читают его как StateFlow — при переключении
 * вкладок список и позиция continuation остаются на месте.
 *
 * [needsAuth] — лента доступна только с входом, а cookies не заданы:
 * экран показывает «Нужен вход» вместо технической ошибки.
 */
data class FeedState(
    val items: List<YtVideo> = emptyList(),
    val channel: YtChannel? = null,
    val continuation: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: FeedError? = null,
    val demo: Boolean = false,
    val loaded: Boolean = false,
    val needsAuth: Boolean = false,
    val subscribing: Boolean = false,
)

/** Cостояние списка плейлистов (они не видео, поэтому отдельный тип). */
data class PlaylistFeedState(
    val items: List<YtPlaylist> = emptyList(),
    val continuation: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: FeedError? = null,
    val demo: Boolean = false,
    val loaded: Boolean = false,
    val needsAuth: Boolean = false,
)

/** Ленты библиотеки: для всех нужен вход, кроме демо-режима. */
enum class LibraryFeed(val title: String, val browseId: String) {
    SUBSCRIPTIONS("Подписки", "FEsubscriptions"),
    HISTORY("История", "FEhistory"),
    PLAYLISTS("Плейлисты", "FEplaylists"),
}

/**
 * Загрузка главной, поиска, канала и библиотеки. Сетевые ответы кэшируются в
 * [InnerTubeClient], здесь только состояние и склейка страниц.
 */
class FeedController(
    private val client: InnerTubeClient,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit = {},
) {

    private val _home = MutableStateFlow(FeedState())
    val home: StateFlow<FeedState> = _home.asStateFlow()

    private val _search = MutableStateFlow(FeedState())
    val search: StateFlow<FeedState> = _search.asStateFlow()

    private val _channel = MutableStateFlow(FeedState())
    val channel: StateFlow<FeedState> = _channel.asStateFlow()

    private val _library = MutableStateFlow(
        LibraryFeed.entries.associateWith { FeedState() },
    )
    val library: StateFlow<Map<LibraryFeed, FeedState>> = _library.asStateFlow()

    private val _playlists = MutableStateFlow(PlaylistFeedState())
    val playlists: StateFlow<PlaylistFeedState> = _playlists.asStateFlow()

    private var homeJob: Job? = null
    private var searchJob: Job? = null
    private var channelJob: Job? = null
    private var subscriptionJob: Job? = null
    private var libraryJob: Job? = null
    private var playlistsJob: Job? = null

    private var lastQuery: String = ""

    val currentQuery: String get() = lastQuery

    private fun signedIn(): Boolean = Cookies.isSignedIn(settings.settings.value.cookiesRaw)

    private fun demoMode(): Boolean = settings.settings.value.demoMode

    // ------------------------------------------------------------------ главная

    fun ensureHome() {
        val state = _home.value
        if (!state.loaded && !state.loading && state.error == null) loadHome()
    }

    fun loadHome() {
        homeJob?.cancel()
        if (demoMode()) {
            _home.value = FeedState(loading = true, demo = true, loaded = true)
            homeJob = scope.launch {
                delay(220)
                _home.value = FeedState(
                    items = DemoData.homePage(1),
                    continuation = DemoData.homeContinuation(1),
                    demo = true,
                    loaded = true,
                )
            }
            return
        }
        _home.value = FeedState(loading = true)
        homeJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(client.browse(HOME_BROWSE_ID))
                _home.value = FeedState(
                    items = page.videos,
                    continuation = page.continuation,
                    loaded = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _home.value = FeedState(error = toError(t))
            }
        }
    }

    fun loadMoreHome() {
        val state = _home.value
        val token = state.continuation ?: return
        if (state.loading || state.loadingMore) return

        if (state.demo) {
            val nextPage = demoPage(token) ?: return
            _home.value = state.copy(loadingMore = true)
            homeJob = scope.launch {
                delay(220)
                val merged = (state.items + DemoData.homePage(nextPage)).distinctBy { it.videoId }
                _home.value = state.copy(
                    items = merged,
                    continuation = DemoData.homeContinuation(nextPage),
                    loadingMore = false,
                )
            }
            return
        }

        _home.value = state.copy(loadingMore = true)
        homeJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(client.browse(HOME_BROWSE_ID, continuation = token))
                _home.value = _home.value.copy(
                    items = (_home.value.items + page.videos).distinctBy { it.videoId },
                    continuation = page.continuation,
                    loadingMore = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _home.value = _home.value.copy(loadingMore = false, error = FeedError(
                    title = "Не удалось загрузить продолжение",
                    detail = friendly(t),
                ))
            }
        }
    }

    // -------------------------------------------------------------------- поиск

    fun search(query: String) {
        val value = query.trim()
        if (value.isBlank()) return
        lastQuery = value
        settings.addSearchQuery(value)
        searchJob?.cancel()

        if (demoMode()) {
            _search.value = FeedState(loading = true, demo = true, loaded = true)
            searchJob = scope.launch {
                delay(220)
                _search.value = FeedState(
                    items = DemoData.searchPage(value, 1),
                    continuation = DemoData.searchContinuation(1),
                    demo = true,
                    loaded = true,
                )
            }
            return
        }

        _search.value = FeedState(loading = true)
        searchJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(client.search(value))
                _search.value = FeedState(
                    items = page.videos,
                    continuation = page.continuation,
                    loaded = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _search.value = FeedState(error = toError(t), loaded = true)
            }
        }
    }

    fun loadMoreSearch() {
        val state = _search.value
        val token = state.continuation ?: return
        if (state.loading || state.loadingMore) return

        if (state.demo) {
            val nextPage = demoPage(token) ?: return
            _search.value = state.copy(loadingMore = true)
            searchJob = scope.launch {
                delay(220)
                val merged = (state.items + DemoData.searchPage(lastQuery, nextPage))
                    .distinctBy { it.videoId }
                _search.value = state.copy(
                    items = merged,
                    continuation = DemoData.searchContinuation(nextPage),
                    loadingMore = false,
                )
            }
            return
        }

        _search.value = state.copy(loadingMore = true)
        searchJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(client.search(lastQuery, continuation = token))
                _search.value = _search.value.copy(
                    items = (_search.value.items + page.videos).distinctBy { it.videoId },
                    continuation = page.continuation,
                    loadingMore = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _search.value = _search.value.copy(loadingMore = false, error = FeedError(
                    title = "Не удалось загрузить продолжение",
                    detail = friendly(t),
                ))
            }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        lastQuery = ""
        _search.value = FeedState()
    }

    // ------------------------------------------------------------------- канал

    fun openChannel(channelId: String, titleHint: String? = null) {
        if (channelId.isBlank()) return
        channelJob?.cancel()
        subscriptionJob?.cancel()

        val hint = titleHint?.takeIf { it.isNotBlank() }

        if (demoMode()) {
            val demoChannel = DemoData.channel(channelId).copy(
                title = hint ?: DemoData.channel(channelId).title,
                subscribed = false,
            )
            _channel.value = FeedState(
                loading = true,
                demo = true,
                loaded = true,
                channel = demoChannel,
            )
            channelJob = scope.launch {
                delay(220)
                _channel.value = FeedState(
                    items = DemoData.channelPage(channelId, 1),
                    continuation = DemoData.channelContinuation(channelId, 1),
                    channel = demoChannel,
                    demo = true,
                    loaded = true,
                )
            }
            return
        }

        _channel.value = FeedState(
            loading = true,
            channel = hint?.let { YtChannel(id = channelId, title = it) },
        )
        channelJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(
                    client.browse(channelId, params = CHANNEL_VIDEOS_PARAMS),
                )
                val parsedChannel = page.channel ?: YtChannel(channelId, hint ?: "Канал")
                _channel.value = FeedState(
                    items = page.videos,
                    continuation = page.continuation,
                    channel = parsedChannel.copy(
                        id = channelId,
                        subscribed = page.subscribed,
                        canSubscribe = page.canSubscribe,
                    ),
                    loaded = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _channel.value = FeedState(
                    error = toError(t),
                    channel = YtChannel(channelId, hint ?: "Канал"),
                    loaded = true,
                )
            }
        }
    }

    /** Подписка/отписка на открытый канал. Оптимистично, с откатом при ошибке. */
    fun toggleSubscription() {
        val state = _channel.value
        val channel = state.channel ?: return
        if (channel.id.isBlank() || state.subscribing) return

        val target = !(channel.subscribed ?: false)
        if (!demoMode() && !signedIn()) {
            notify(AuthText.REQUIRED)
            return
        }
        if (!channel.canSubscribe && !demoMode()) {
            notify("YouTube не предлагает подписку на этот канал")
            return
        }

        _channel.value = state.copy(subscribing = true)
        subscriptionJob?.cancel()
        subscriptionJob = scope.launch {
            if (demoMode()) {
                delay(200)
                _channel.value = _channel.value.copy(
                    subscribing = false,
                    channel = _channel.value.channel?.copy(subscribed = target),
                )
                notify(if (target) "Вы подписаны" else "Подписка отменена")
                return@launch
            }
            try {
                val response = client.setSubscription(channel.id, target)
                val actual = findSubscribed(response) ?: target
                _channel.value = _channel.value.copy(
                    subscribing = false,
                    channel = _channel.value.channel?.copy(subscribed = actual),
                )
                // Список подписок теперь устарел.
                client.clearCache()
                notify(if (actual) "Вы подписаны" else "Подписка отменена")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Откат: состояние подписки остаётся прежним.
                _channel.value = _channel.value.copy(subscribing = false)
                notify(subscriptionError(t))
            }
        }
    }

    fun loadMoreChannel() {
        val state = _channel.value
        val token = state.continuation ?: return
        if (state.loading || state.loadingMore) return
        val channelId = state.channel?.id.orEmpty()

        if (state.demo) {
            val nextPage = demoPage(token) ?: return
            _channel.value = state.copy(loadingMore = true)
            channelJob = scope.launch {
                delay(220)
                val merged = (state.items + DemoData.channelPage(channelId, nextPage))
                    .distinctBy { it.videoId }
                _channel.value = state.copy(
                    items = merged,
                    continuation = DemoData.channelContinuation(channelId, nextPage),
                    loadingMore = false,
                )
            }
            return
        }

        _channel.value = state.copy(loadingMore = true)
        channelJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(
                    client.browse(channelId, continuation = token),
                )
                _channel.value = _channel.value.copy(
                    items = (_channel.value.items + page.videos).distinctBy { it.videoId },
                    continuation = page.continuation,
                    loadingMore = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _channel.value = _channel.value.copy(loadingMore = false, error = FeedError(
                    title = "Не удалось загрузить продолжение",
                    detail = friendly(t),
                ))
            }
        }
    }

    // --------------------------------------------------------------- библиотека

    fun ensureLibrary(kind: LibraryFeed) {
        val state = _library.value[kind] ?: FeedState()
        if (state.loaded || state.loading || state.error != null) return
        loadLibrary(kind)
    }

    fun loadLibrary(kind: LibraryFeed) {
        if (kind == LibraryFeed.PLAYLISTS) {
            loadPlaylists()
            return
        }
        libraryJob?.cancel()
        val demo = demoMode()
        if (!demo && !signedIn()) {
            setLibrary(kind, FeedState(loaded = true, needsAuth = true))
            return
        }
        if (demo) {
            setLibrary(kind, FeedState(loading = true, demo = true, loaded = true))
            libraryJob = scope.launch {
                delay(220)
                setLibrary(
                    kind,
                    FeedState(
                        items = DemoData.libraryPage(kind.name.lowercase(), 1),
                        continuation = DemoData.libraryContinuation(kind.name.lowercase(), 1),
                        demo = true,
                        loaded = true,
                    ),
                )
            }
            return
        }

        setLibrary(kind, FeedState(loading = true))
        libraryJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(client.browse(kind.browseId, authenticated = true))
                setLibrary(
                    kind,
                    FeedState(
                        items = page.videos,
                        continuation = page.continuation,
                        loaded = true,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (AuthText.isAuthError(t)) {
                    setLibrary(kind, FeedState(loaded = true, needsAuth = true))
                } else {
                    setLibrary(kind, FeedState(error = toError(t), loaded = true))
                }
            }
        }
    }

    fun loadMoreLibrary(kind: LibraryFeed) {
        val state = _library.value[kind] ?: return
        val token = state.continuation ?: return
        if (state.loading || state.loadingMore) return
        if (state.demo) {
            val nextPage = demoPage(token) ?: return
            setLibrary(kind, state.copy(loadingMore = true))
            libraryJob = scope.launch {
                delay(220)
                val current = _library.value[kind] ?: state
                val merged = (current.items + DemoData.libraryPage(kind.name.lowercase(), nextPage))
                    .distinctBy { it.videoId }
                setLibrary(
                    kind,
                    current.copy(
                        items = merged,
                        continuation = DemoData.libraryContinuation(kind.name.lowercase(), nextPage),
                        loadingMore = false,
                    ),
                )
            }
            return
        }
        setLibrary(kind, state.copy(loadingMore = true))
        libraryJob = scope.launch {
            try {
                val page = YouTubeParser.parseFeed(
                    client.browse(kind.browseId, continuation = token, authenticated = true),
                )
                val current = _library.value[kind] ?: state
                setLibrary(
                    kind,
                    current.copy(
                        items = (current.items + page.videos).distinctBy { it.videoId },
                        continuation = page.continuation,
                        loadingMore = false,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val current = _library.value[kind] ?: state
                setLibrary(
                    kind,
                    current.copy(
                        loadingMore = false,
                        error = FeedError("Не удалось загрузить продолжение", friendly(t)),
                    ),
                )
            }
        }
    }

    private fun setLibrary(kind: LibraryFeed, state: FeedState) {
        _library.value = _library.value.toMutableMap().apply { put(kind, state) }
    }

    fun ensurePlaylists() {
        val state = _playlists.value
        if (state.loaded || state.loading || state.error != null) return
        loadPlaylists()
    }

    fun loadPlaylists() {
        playlistsJob?.cancel()
        val demo = demoMode()
        if (!demo && !signedIn()) {
            _playlists.value = PlaylistFeedState(loaded = true, needsAuth = true)
            return
        }
        if (demo) {
            _playlists.value = PlaylistFeedState(loading = true, demo = true, loaded = true)
            playlistsJob = scope.launch {
                delay(220)
                _playlists.value = PlaylistFeedState(
                    items = DemoData.playlists(),
                    demo = true,
                    loaded = true,
                )
            }
            return
        }
        _playlists.value = PlaylistFeedState(loading = true)
        playlistsJob = scope.launch {
            try {
                val page = YouTubeParser.parsePlaylists(
                    client.browse(LibraryFeed.PLAYLISTS.browseId, authenticated = true),
                )
                _playlists.value = PlaylistFeedState(
                    items = page.playlists,
                    continuation = page.continuation,
                    loaded = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (AuthText.isAuthError(t)) {
                    _playlists.value = PlaylistFeedState(loaded = true, needsAuth = true)
                } else {
                    _playlists.value = PlaylistFeedState(error = toError(t), loaded = true)
                }
            }
        }
    }

    fun loadMorePlaylists() {
        val state = _playlists.value
        val token = state.continuation ?: return
        if (state.loading || state.loadingMore) return
        if (state.demo) return
        _playlists.value = state.copy(loadingMore = true)
        playlistsJob = scope.launch {
            try {
                val page = YouTubeParser.parsePlaylists(
                    client.browse(
                        LibraryFeed.PLAYLISTS.browseId,
                        continuation = token,
                        authenticated = true,
                    ),
                )
                val current = _playlists.value
                _playlists.value = current.copy(
                    items = (current.items + page.playlists).distinctBy { it.id },
                    continuation = page.continuation,
                    loadingMore = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _playlists.value = _playlists.value.copy(
                    loadingMore = false,
                    error = FeedError("Не удалось загрузить продолжение", friendly(t)),
                )
            }
        }
    }

    /** Сброс после смены cookies, демо-режима или выхода из аккаунта. */
    fun reset() {
        homeJob?.cancel()
        searchJob?.cancel()
        channelJob?.cancel()
        subscriptionJob?.cancel()
        libraryJob?.cancel()
        playlistsJob?.cancel()
        client.clearCache()
        _home.value = FeedState()
        _search.value = FeedState()
        _channel.value = FeedState()
        _library.value = LibraryFeed.entries.associateWith { FeedState() }
        _playlists.value = PlaylistFeedState()
        lastQuery = ""
    }

    // ------------------------------------------------------------------ helper

    private fun demoPage(token: String): Int? =
        token.substringAfterLast(':').toIntOrNull()?.takeIf { token.startsWith("demo:") }

    private fun toError(t: Throwable): FeedError = if (AuthText.isAuthError(t)) {
        FeedError(AuthText.REQUIRED, AuthText.DETAIL)
    } else {
        FeedError("Нет связи с YouTube", friendly(t))
    }

    private fun friendly(t: Throwable): String {
        val message = t.message?.takeIf { it.isNotBlank() } ?: "Неизвестная ошибка"
        return "$message. Проверьте интернет или включите обход."
    }

    private fun subscriptionError(t: Throwable): String = if (AuthText.isAuthError(t)) {
        AuthText.REQUIRED
    } else {
        "Не удалось изменить подписку: ${t.message ?: "ошибка сети"}"
    }

    /** Ищет `subscribed` в ответе `subscription/...`: ответ бывает и пустым. */
    private fun findSubscribed(root: JSONObject): Boolean? {
        val stack = ArrayDeque<Any>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val node = stack.removeLast()) {
                is JSONObject -> {
                    if (node.has("subscribed")) return node.optBoolean("subscribed")
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        when (val value = node.opt(keys.next())) {
                            is JSONObject -> stack.addLast(value)
                            is JSONArray -> stack.addLast(value)
                        }
                    }
                }

                is JSONArray -> {
                    for (i in node.length() - 1 downTo 0) node.opt(i)?.let { stack.addLast(it) }
                }
            }
        }
        return null
    }

    private companion object {
        const val HOME_BROWSE_ID = "FEwhat_to_watch"

        /** Параметр вкладки «Видео» на странице канала. */
        const val CHANNEL_VIDEOS_PARAMS = "EgZ2aWRlb3PyBgQKAjoA"
    }
}
