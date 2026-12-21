package ru.ytunblock.app.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.SettingsRepository

/** Отметка «нравится / не нравится» для одного видео. */
data class ReactionState(
    val liked: Boolean = false,
    val disliked: Boolean = false,
    val pending: Boolean = false,
)

/**
 * Лайки и дизлайки. Состояние оптимистичное: кнопка меняется сразу, а при
 * ошибке сети или отказе YouTube возвращается прежнее значение.
 *
 * Счётчики не запрашиваем — задача кнопок в том, чтобы отметить видео,
 * а не показать точное число.
 */
class ReactionsController(
    private val client: InnerTubeClient,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit,
) {

    private val _states = MutableStateFlow<Map<String, ReactionState>>(emptyMap())
    val states: StateFlow<Map<String, ReactionState>> = _states.asStateFlow()

    fun stateFor(videoId: String): ReactionState = _states.value[videoId] ?: ReactionState()

    fun toggleLike(videoId: String) = toggle(videoId, like = true)

    fun toggleDislike(videoId: String) = toggle(videoId, like = false)

    private fun toggle(videoId: String, like: Boolean) {
        if (videoId.isBlank()) return
        val current = stateFor(videoId)
        if (current.pending) return

        val demo = settings.settings.value.demoMode
        if (!demo && !Cookies.isSignedIn(settings.settings.value.cookiesRaw)) {
            notify(AuthText.REQUIRED)
            return
        }

        val wasActive = if (like) current.liked else current.disliked
        val next = if (wasActive) {
            // Повторное нажатие снимает отметку.
            current.copy(liked = false, disliked = false, pending = true)
        } else {
            ReactionState(liked = like, disliked = !like, pending = true)
        }
        put(videoId, next)

        val action = when {
            like && wasActive -> "removelike"
            like -> "like"
            wasActive -> "removedislike"
            else -> "dislike"
        }

        scope.launch {
            if (demo) {
                delay(180)
                put(videoId, next.copy(pending = false))
                return@launch
            }
            try {
                client.react(videoId, action)
                put(videoId, next.copy(pending = false))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Откат к состоянию до нажатия.
                put(videoId, current)
                notify(
                    if (AuthText.isAuthError(t)) AuthText.REQUIRED
                    else "Не удалось поставить отметку: ${t.message ?: "ошибка сети"}",
                )
            }
        }
    }

    private fun put(videoId: String, state: ReactionState) {
        _states.value = _states.value.toMutableMap().apply { put(videoId, state) }
    }

    fun reset() {
        _states.value = emptyMap()
    }
}
