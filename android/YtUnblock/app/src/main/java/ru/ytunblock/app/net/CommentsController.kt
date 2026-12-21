package ru.ytunblock.app.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.SettingsRepository

/** Состояние экрана комментариев под плеером. */
data class CommentsState(
    val videoId: String = "",
    val items: List<YtComment> = emptyList(),
    val continuation: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null,
    val sendError: String? = null,
    val sending: Boolean = false,
    val needsAuth: Boolean = false,
    val demo: Boolean = false,
) {
    /** Есть ли что показать без входа. */
    val canRead: Boolean get() = loaded && items.isNotEmpty()
}

/**
 * Комментарии: чтение постранично через `next` + `continuation` и отправка
 * через `comment/create_comment`.
 *
 * Чтение работает и без cookies (гостевой режим YouTube). Отправка требует
 * входа: если cookies нет, поле остаётся, а под ним появляется понятное
 * «Нужен вход: вставьте cookies», без падения и без ложного успеха.
 */
class CommentsController(
    private val client: InnerTubeClient,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit = {},
) {

    private val _state = MutableStateFlow(CommentsState())
    val state: StateFlow<CommentsState> = _state.asStateFlow()

    private var job: Job? = null
    private var sendJob: Job? = null
    private var createParams: String? = null

    private fun demoMode(): Boolean = settings.settings.value.demoMode

    private fun signedIn(): Boolean = Cookies.isSignedIn(settings.settings.value.cookiesRaw)

    /** Загружает первую страницу. Повторный вызов для того же видео ничего не делает. */
    fun open(videoId: String) {
        if (videoId.isBlank()) {
            reset()
            return
        }
        val current = _state.value
        if (current.videoId == videoId && (current.loaded || current.loading)) return
        job?.cancel()
        sendJob?.cancel()
        createParams = null
        _state.value = CommentsState(videoId = videoId, demo = demoMode())

        if (demoMode()) {
            _state.value = CommentsState(videoId = videoId, loading = true, demo = true)
            job = scope.launch {
                delay(240)
                _state.value = CommentsState(
                    videoId = videoId,
                    items = DemoData.comments(videoId, 1),
                    continuation = DemoData.commentsContinuation(1),
                    loaded = true,
                    demo = true,
                )
            }
            return
        }

        _state.value = CommentsState(videoId = videoId, loading = true)
        job = scope.launch {
            try {
                val parsed = YouTubeParser.parseComments(client.comments(videoId))
                createParams = parsed.createParams ?: YouTubeParser.createCommentParams(videoId)
                _state.value = CommentsState(
                    videoId = videoId,
                    items = parsed.comments,
                    continuation = parsed.continuation,
                    loaded = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = CommentsState(
                    videoId = videoId,
                    loaded = true,
                    error = "Не удалось загрузить комментарии: ${t.message ?: "ошибка сети"}",
                )
            }
        }
    }

    fun retry() {
        val videoId = _state.value.videoId
        if (videoId.isBlank()) return
        _state.value = CommentsState(videoId = videoId)
        open(videoId)
    }

    fun loadMore() {
        val current = _state.value
        val token = current.continuation ?: return
        if (current.loading || current.loadingMore) return

        if (current.demo) {
            val page = demoPage(token) ?: return
            _state.value = current.copy(loadingMore = true)
            job = scope.launch {
                delay(220)
                val latest = _state.value
                _state.value = latest.copy(
                    items = (latest.items + DemoData.comments(current.videoId, page))
                        .distinctBy { it.id },
                    continuation = DemoData.commentsContinuation(page),
                    loadingMore = false,
                )
            }
            return
        }

        _state.value = current.copy(loadingMore = true)
        job = scope.launch {
            try {
                val parsed = YouTubeParser.parseComments(
                    client.comments(current.videoId, continuation = token),
                )
                if (!parsed.createParams.isNullOrBlank()) createParams = parsed.createParams
                val latest = _state.value
                _state.value = latest.copy(
                    items = (latest.items + parsed.comments).distinctBy { it.id },
                    continuation = parsed.continuation,
                    loadingMore = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    loadingMore = false,
                    error = "Не удалось загрузить ещё: ${t.message ?: "ошибка сети"}",
                )
            }
        }
    }

    /**
     * Отправка. При успехе комментарий появляется первым в списке и вызывается
     * [onSent] — экран очищает поле. При ошибке текст остаётся, а причина
     * показывается в [CommentsState.sendError].
     */
    fun send(text: String, onSent: () -> Unit = {}) {
        val value = text.trim()
        val current = _state.value
        if (value.isEmpty() || current.sending || current.videoId.isBlank()) return

        _state.value = current.copy(sendError = null)
        if (!demoMode() && !signedIn()) {
            _state.value = _state.value.copy(
                sendError = "${AuthText.REQUIRED}. ${AuthText.DETAIL}",
                needsAuth = true,
            )
            return
        }

        if (current.demo) {
            _state.value = current.copy(sending = true)
            sendJob = scope.launch {
                delay(250)
                val latest = _state.value
                _state.value = latest.copy(
                    sending = false,
                    sendError = null,
                    items = listOf(DemoData.demoComment(latest.videoId, value)) + latest.items,
                )
                onSent()
            }
            return
        }

        _state.value = current.copy(sending = true, sendError = null)
        sendJob = scope.launch {
            try {
                client.createComment(current.videoId, value, createParams)
                val latest = _state.value
                _state.value = latest.copy(
                    sending = false,
                    sendError = null,
                    items = listOf(
                        YtComment(
                            id = "local-${System.currentTimeMillis()}",
                            author = "@Вы",
                            text = value,
                            publishedText = "только что",
                        ),
                    ) + latest.items,
                )
                onSent()
                notify("Комментарий отправлен")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    sending = false,
                    sendError = if (AuthText.isAuthError(t)) {
                        "${AuthText.REQUIRED}. ${AuthText.DETAIL}"
                    } else {
                        "Не удалось отправить комментарий: ${t.message ?: "ошибка сети"}. " +
                            "Чтение комментариев продолжает работать."
                    },
                )
            }
        }
    }

    fun reset() {
        job?.cancel()
        sendJob?.cancel()
        createParams = null
        _state.value = CommentsState()
    }

    private fun demoPage(token: String): Int? =
        token.substringAfterLast(':').toIntOrNull()?.takeIf { token.startsWith("demo:") }
}
