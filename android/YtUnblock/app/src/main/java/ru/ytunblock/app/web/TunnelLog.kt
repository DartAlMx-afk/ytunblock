package ru.ytunblock.app.web

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Кольцевой буфер диагностики web-оболочки.
 *
 * Пишут туннель, HTTP-прокси, SOCKS5, DoH и сама Activity; читает оверлей
 * «лог». Потокобезопасен: [add] зовут сетевые потоки, [snapshot] — UI.
 * Каждая строка дублируется в logcat с тегом `YtuDiag`.
 */
object TunnelLog {

    private const val TAG = "YtuDiag"
    private const val CAPACITY = 800
    private const val MAX_TEXT = 500

    private val lock = Any()
    private val buffer = ArrayDeque<String>(CAPACITY)
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val version = AtomicInteger(0)

    private val _revision = MutableStateFlow(0)

    /** Растёт после каждой записи — удобно для подписки из UI. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** Добавляет строку: время, тег, текст. Переводы строк схлопываются. */
    fun add(tag: String, message: String) {
        val text = message
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .let { if (it.length > MAX_TEXT) it.take(MAX_TEXT - 1) + "…" else it }
        val line = synchronized(lock) {
            "${clock.format(Date())} ${tag.take(12)}: $text"
        }
        Log.i(TAG, line)
        synchronized(lock) {
            if (buffer.size >= CAPACITY) buffer.removeFirst()
            buffer.addLast(line)
            // Ревизия растёт в том же порядке, что и записи в буфер.
            _revision.value = version.incrementAndGet()
        }
    }

    /** Снимок буфера от старых к новым. */
    fun snapshot(): List<String> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _revision.value = version.incrementAndGet()
        }
    }
}
