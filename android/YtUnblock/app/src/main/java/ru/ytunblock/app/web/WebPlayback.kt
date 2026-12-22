package ru.ytunblock.app.web

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import ru.ytunblock.app.YtApp
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.player.PlayState
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Мост между гибридным WebView и фоновым плеером приложения.
 *
 * Экран WebView живёт в JS-потоке WebView, а [ru.ytunblock.app.player.PlaybackController]
 * и `MediaController` (Media3) обязаны работать на главном потоке: контроллер
 * создан в `YtApp.onCreate()` на main looper. Поэтому все обращения к плееру
 * здесь переключаются на главный поток, а JS-вызовы ждут результат с таймаутом.
 *
 * Воспроизведение идёт через `PlaybackService` (`MediaSession`), поэтому звук
 * продолжается при погашенном экране и в фоне — мост ничего не отключает.
 */
object WebPlayback {

    /** Возврат воспроизведения на странице, когда нативный плеер упал. */
    interface PageControl {
        fun resumePageVideo()
    }

    /** Слабая ссылка: WebPlayback живёт дольше Activity. */
    @Volatile
    private var pageControl: WeakReference<PageControl>? = null

    /** Ошибку показываем странице один раз на попытку «Фон». */
    @Volatile
    private var resumeArmed = false

    @Volatile
    private var reportedError: String? = null

    /**
     * Приложение (WebView-оболочка) ушло в фон: экран погас / Home. Нужно
     * PlaybackService, чтобы отличить AUDIOFOCUS_LOSS от собственного WebView
     * (Chromium в том же процессе на скрытии страницы на мгновение
     * перезапрашивает audio focus и отбирает его у ExoPlayer).
     */
    @Volatile
    private var appInBackground = false

    fun setPageControl(control: PageControl?) {
        pageControl = control?.let { WeakReference(it) }
    }

    fun setAppInBackground(value: Boolean) {
        appInBackground = value
    }

    fun isAppInBackground(): Boolean = appInBackground

    /**
     * Запускает фоновое воспроизведение видео по его id.
     *
     * @param startPositionMs позиция, снятая со страницы перед паузой.
     * @return true, если удалось передать команду плееру (не значит «уже играет»:
     *         поток ещё резолвится в фоне). false — плохой videoId, чужой context
     *         или исключение внутри плеера.
     */
    fun play(
        context: Context,
        videoId: String,
        title: String?,
        channel: String?,
        startPositionMs: Long = 0L,
    ): Boolean {
        val id = videoId.trim()
        if (id.isEmpty()) {
            Log.w(TAG, "play: пустой videoId")
            return false
        }
        val app = context.applicationContext as? YtApp
        if (app == null) {
            Log.w(TAG, "play: applicationContext не YtApp")
            return false
        }
        val video = YtVideo(
            videoId = id,
            title = title?.takeIf { it.isNotBlank() } ?: FALLBACK_TITLE,
            channelTitle = channel.orEmpty(),
        )
        val quality = app.settings.settings.value.quality
        val startAt = startPositionMs.coerceAtLeast(0L)
        TunnelLog.add("web", "фон: $id с позиции $startAt мс")
        resumeArmed = true
        reportedError = null
        val failure = runCatching {
            // openNetwork читает позицию через MediaController — это main thread.
            onMainSync { app.playback.openNetwork(video, listOf(video), quality, startAt) }
        }.exceptionOrNull()
        if (failure != null) {
            resumeArmed = false
            Log.w(TAG, "play($id): не удалось запустить", failure)
            TunnelLog.add(
                "web",
                "фон: ошибка запуска ${failure.message ?: failure.javaClass.simpleName}",
            )
            return false
        }
        return true
    }

    /**
     * Греет ссылку на поток заранее, чтобы «Смотреть здесь» открылось быстрее.
     * Ошибки намеренно глотаются: прогрев — необязательная оптимизация.
     * Повторные вызовы для одного videoId ограничены TTL-кэшем.
     */
    fun warm(videoId: String, quality: Int) {
        val id = videoId.trim()
        if (id.isEmpty()) return
        try {
            val app = YtApp.instance
            val current = app.playback.now.value
            // Уже играет или стоит в очереди — греть нечего.
            if (current != null &&
                (current.videoId == id || current.queue.any { it.videoId == id })
            ) {
                return
            }
            if (!rememberWarm(id)) return
            // prefetchStream сам уводит работу в Dispatchers.IO и не бросает наружу.
            app.playback.prefetchStream(id, quality)
        } catch (t: Throwable) {
            Log.d(TAG, "warm($id): пропущено — ${t.javaClass.simpleName}")
        }
    }

    /** Текущее состояние плеера для JS. Никогда не бросает исключений. */
    fun stateJson(): String = runCatching { buildStateJson() }.getOrDefault(EMPTY_STATE)

    /** То же для периодических событий в JS. */
    fun eventJson(): String = stateJson()

    /**
     * Текущая позиция нативного плеера (мс) — чтобы вернуть звук на страницу
     * с того же места. Читается на главном потоке с таймаутом;
     * 0 — плеер недоступен, ошибка или самое начало видео.
     */
    fun currentPositionMs(): Long = runCatching {
        val app = YtApp.instance
        onMainSync {
            val controller = app.playback.connected.value ?: return@onMainSync 0L
            controller.currentPosition.coerceAtLeast(0L)
        }
    }.getOrElse {
        Log.d(TAG, "currentPositionMs: ${it.javaClass.simpleName}")
        0L
    }

    /**
     * Нативный плеер реально удерживает воспроизведение: состояние не Idle/Error
     * и есть текущее видео. Нужен, чтобы не перехватывать медиа-клавиши, пока
     * звук идёт со страницы, и не запускать авто-фон повторно.
     */
    fun isNativeActive(): Boolean = runCatching {
        val playback = YtApp.instance.playback
        val state = playback.state.value
        state != PlayState.Idle && state !is PlayState.Error && playback.now.value != null
    }.getOrDefault(false)

    // ------------------------------------------------------------ внутреннее

    /** Снимок позиции/длительности, снятый на главном потоке. */
    private class Live(
        val videoId: String,
        val positionMs: Long,
        val durationMs: Long,
        val playing: Boolean,
    )

    /** Последний удачный снимок — запасной вариант, если main занят дольше таймаута. */
    @Volatile
    private var lastLive: Live? = null

    /** Защита от спама резолвера: videoId -> время последнего прогрева (мс). */
    private val warmed = LinkedHashMap<String, Long>()

    private fun buildStateJson(): String {
        val app = YtApp.instance
        val media = app.playback.now.value
        val playState = app.playback.state.value
        val videoId = media?.videoId.orEmpty()

        val errorText = (playState as? PlayState.Error)?.message
        watchError(errorText)

        // Без текущего видео позицию не читаем — у контроллера мог остаться старый трек.
        val live = if (media == null) null else readLive(app, videoId)
        val playing = when {
            media == null -> false
            // Плеер уже подключён — доверяем фактическому isPlaying (пауза = false).
            live != null -> live.playing
            // Контроллер ещё не подключён: считаем «играет», если поток готов.
            else -> playState is PlayState.Ready
        }
        val position = live?.positionMs ?: 0L
        val duration = live?.durationMs ?: 0L

        return buildString(200) {
            append("{\"ok\":true")
            append(",\"playing\":").append(playing)
            append(",\"videoId\":").append(quote(videoId))
            append(",\"title\":").append(quote(media?.title.orEmpty()))
            append(",\"positionMs\":").append(position)
            append(",\"durationMs\":").append(duration)
            append(",\"state\":").append(quote(stateName(playState)))
            append(",\"error\":").append(errorText?.let(::quote) ?: "null")
            append('}')
        }
    }

    private fun stateName(state: PlayState): String = when (state) {
        PlayState.Idle -> "idle"
        is PlayState.Resolving -> "resolving"
        PlayState.Ready -> "ready"
        is PlayState.Error -> "error"
    }

    /**
     * Ошибка нативного плеера: один раз пишем лог и возвращаем видео на
     * странице (снять mute + play), чтобы пользователь не остался с тишиной.
     */
    private fun watchError(errorText: String?) {
        if (errorText == null) {
            reportedError = null
            return
        }
        if (!resumeArmed || errorText == reportedError) return
        reportedError = errorText
        resumeArmed = false
        TunnelLog.add("web", "фон: ошибка $errorText")
        runCatching { pageControl?.get()?.resumePageVideo() }
            .onFailure { Log.d(TAG, "возврат на страницу: ${it.javaClass.simpleName}") }
    }

    /**
     * Читает позицию и длительность с MediaController на главном потоке.
     * null — контроллер недоступен, ошибка или main не ответил вовремя.
     */
    private fun readLive(app: YtApp, videoId: String): Live? {
        val fresh = runCatching {
            onMainSync {
                val controller = app.playback.connected.value
                    ?: return@onMainSync Live(videoId, 0L, 0L, false)
                val duration = controller.duration
                Live(
                    videoId = videoId,
                    positionMs = controller.currentPosition.coerceAtLeast(0L),
                    durationMs = if (duration > 0L) duration else 0L,
                    playing = controller.isPlaying,
                )
            }
        }.getOrNull()
        if (fresh != null) {
            lastLive = fresh
            return fresh
        }
        // Резерв: старый снимок, но только для того же видео.
        return lastLive?.takeIf { it.videoId == videoId }
    }

    /** true — прогрев разрешён и отметка поставлена; false — уже грели недавно. */
    private fun rememberWarm(videoId: String): Boolean {
        val nowMs = System.currentTimeMillis()
        return synchronized(warmed) {
            val iterator = warmed.entries.iterator()
            while (iterator.hasNext()) {
                if (nowMs - iterator.next().value >= WARM_TTL_MS) iterator.remove()
            }
            if (warmed.containsKey(videoId)) return@synchronized false
            while (warmed.size >= WARM_MAX) {
                val eldest = warmed.keys.firstOrNull() ?: break
                warmed.remove(eldest)
            }
            warmed[videoId] = nowMs
            true
        }
    }

    /**
     * Выполняет блок на главном потоке и дожидается результата.
     * Вызывающий поток — JS-поток WebView, поэтому ожидание не блокирует UI.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> onMainSync(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()

        var result: T? = null
        var failure: Throwable? = null
        val done = CountDownLatch(1)
        val posted = MAIN_HANDLER.post {
            try {
                result = block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                done.countDown()
            }
        }
        if (!posted) throw IllegalStateException("Главный поток недоступен")
        try {
            if (!done.await(MAIN_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Главный поток не ответил за $MAIN_CALL_TIMEOUT_MS мс")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Ожидание главного потока прервано", e)
        }
        failure?.let { throw it }
        return result as T
    }

    /** Экранирование строки для ручной сборки JSON (без внешних зависимостей). */
    private fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch < ' ') {
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private val MAIN_HANDLER = Handler(Looper.getMainLooper())

    private const val TAG = "WebPlayback"
    private const val FALLBACK_TITLE = "Видео YouTube"
    private const val WARM_TTL_MS = 30 * 60 * 1000L
    private const val WARM_MAX = 100
    private const val MAIN_CALL_TIMEOUT_MS = 3_000L
    private const val EMPTY_STATE =
        "{\"ok\":false,\"playing\":false,\"videoId\":\"\",\"title\":\"\"," +
            "\"positionMs\":0,\"durationMs\":0,\"state\":\"idle\",\"error\":null}"
}
