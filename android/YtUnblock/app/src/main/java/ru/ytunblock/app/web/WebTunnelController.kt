package ru.ytunblock.app.web

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Точка входа в standalone-туннель для гибридного WebView.
 *
 * Здесь нет VPN: [WebTunnelService] сам поднимает ciadpi как локальный SOCKS5
 * и HTTP-прокси на loopback. WebView настраивается на [httpPort], а
 * приложение, если VPN выключен, использует [socksPort] через VpnProxy.
 *
 * Контроллер сознательно не знает про VpnProxy и VPN-состояние — иначе
 * получилась бы рекурсия при вычислении активного порта.
 */
object WebTunnelController {

    private const val TAG = "YtuWebTunnel"

    /** Если сервис так и не ответил, busy не должен залипать навсегда. */
    private const val BUSY_TIMEOUT_MS = 90_000L

    private val _httpPort = MutableStateFlow(0)

    /** Порт локального HTTP-прокси (0 — выключено). */
    val httpPort: StateFlow<Int> = _httpPort.asStateFlow()

    private val _socksPort = MutableStateFlow(0)

    /** Порт локального SOCKS5 ciadpi (0 — выключено). */
    val socksPort: StateFlow<Int> = _socksPort.asStateFlow()

    private val _status = MutableStateFlow("Выключено")

    /** Человекочитаемое состояние: «Запуск…», «Работает», «остановлен». */
    val status: StateFlow<String> = _status.asStateFlow()

    private val lock = Any()
    private var busy = false
    private var busySince = 0L

    /** Идемпотентный запуск сервиса. */
    fun start(context: Context) {
        synchronized(lock) {
            if (_socksPort.value > 0) return
            val now = SystemClock.elapsedRealtime()
            if (busy) {
                val elapsed = now - busySince
                if (elapsed < BUSY_TIMEOUT_MS) return
                Log.w(TAG, "запуск завис на $elapsed мс — сбрасываем busy")
            }
            busy = true
            busySince = now
        }

        val app = context.applicationContext
        _status.value = "Запуск…"
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, WebTunnelService::class.java).setAction(WebTunnelService.ACTION_START),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "не удалось запустить сервис: ${t.message}")
            synchronized(lock) {
                busy = false
                busySince = 0
            }
            _status.value = "Ошибка"
        }
    }

    /**
     * Останавливает сервис стоп-интентом. Если сервис ещё не поднялся и
     * система запрещает запуск из фона, остаётся прямой stopService().
     */
    fun stop(context: Context) {
        synchronized(lock) {
            busy = false
            busySince = 0
        }
        // Порты гасим сразу: пока идёт фоновая очистка, новый старт не должен
        // принять старый мёртвый порт за рабочий.
        _httpPort.value = 0
        _socksPort.value = 0
        _status.value = "Остановка…"
        val app = context.applicationContext
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, WebTunnelService::class.java).setAction(WebTunnelService.ACTION_STOP),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "стоп-интент не доставлен: ${t.message}")
            runCatching { app.stopService(Intent(app, WebTunnelService::class.java)) }
            onStopped("Выключено")
        }
    }

    /** Туннель готов и SOCKS5 реально слушает. */
    fun isRunning(): Boolean = _socksPort.value > 0

    // ------------------------------------------------------- для сервиса ---

    internal fun onProgress(status: String) {
        _status.value = status
    }

    internal fun onStarted(httpPort: Int, socksPort: Int) {
        synchronized(lock) {
            busy = false
            busySince = 0
        }
        _httpPort.value = httpPort
        _socksPort.value = socksPort
        _status.value = "Работает"
    }

    internal fun onStopped(status: String = "Выключено") {
        synchronized(lock) {
            busy = false
            busySince = 0
        }
        _httpPort.value = 0
        _socksPort.value = 0
        _status.value = status
    }
}
