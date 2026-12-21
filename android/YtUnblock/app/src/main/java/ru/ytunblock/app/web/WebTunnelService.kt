package ru.ytunblock.app.web

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.R
import ru.ytunblock.app.net.LocalHttpProxy
import ru.ytunblock.app.ui.web.WebShellActivity
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Standalone-обход для WebView, без VPN.
 *
 * Поднимает:
 * 1. ciadpi отдельным процессом как локальный SOCKS5 на случайном порту;
 * 2. [LocalHttpProxy] на 127.0.0.1: случайный порт, наружу — через этот SOCKS5.
 *
 * Порты публикуются в [WebTunnelController]. VPN при этом не используется,
 * поэтому protect() для сокетов не нужен.
 */
class WebTunnelService : Service() {

    companion object {
        const val ACTION_START = "ru.ytunblock.app.web.START"
        const val ACTION_STOP = "ru.ytunblock.app.web.STOP"

        private const val TAG = "YtuWebTunnel"
        private const val CHANNEL_ID = "web_tunnel"
        private const val NOTIF_ID = 2001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startJob: Job? = null
    private var watchdogJob: Job? = null

    @Volatile
    private var ciadpi: Process? = null

    @Volatile
    private var proxy: LocalHttpProxy? = null

    @Volatile
    private var socksPort = 0

    @Volatile
    private var starting = false

    @Volatile
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                TunnelLog.add("tunnel", "ACTION_STOP (startId=$startId)")
                // Если сервис поднят через startForegroundService(), система
                // ждёт startForeground() даже при немедленной остановке.
                startForegroundCompat()
                stopTunnel("пользователь")
                return START_NOT_STICKY
            }

            ACTION_START -> {
                TunnelLog.add(
                    "tunnel",
                    "ACTION_START (startId=$startId): socks=$socksPort " +
                        "starting=$starting stopping=$stopping",
                )
                startForegroundCompat()
                if (!starting && !stopping && socksPort == 0) startTunnel()
                return START_NOT_STICKY
            }
        }

        // null intent — сервис перезапущен системой. Бесконечные рестарты не нужны.
        TunnelLog.add("tunnel", "onStartCommand без action — остановка (startId=$startId)")
        startForegroundCompat()
        stopTunnel("перезапуск системы")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        TunnelLog.add("tunnel", "onDestroy")
        stopTunnel("сервис уничтожен")
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- старт ---

    private fun startTunnel() {
        if (startJob?.isActive == true) return
        starting = true
        startJob = scope.launch {
            try {
                TunnelLog.add("tunnel", "запуск туннеля")
                WebTunnelController.onProgress("Запуск…")
                val strategy = resolveStrategy()
                ensureActive()
                if (stopping) {
                    TunnelLog.add("tunnel", "stop во время подбора стратегии — откат")
                    return@launch
                }
                WebTunnelController.onProgress("Запуск туннеля…")
                val port = pickPort()
                TunnelLog.add(
                    "tunnel",
                    "стратегия: ${strategy.id} (${strategy.title}), SOCKS5 127.0.0.1:$port",
                )

                val bin = File(applicationInfo.nativeLibraryDir, "libciadpi.so")
                if (!bin.canExecute()) {
                    throw IllegalStateException("нет исполняемого ${bin.absolutePath}")
                }
                val pidFile = File(filesDir, "web-ciadpi.pid").apply { delete() }
                val command = mutableListOf(
                    bin.absolutePath,
                    "-i", "127.0.0.1",
                    "-p", port.toString(),
                    "-x", "2",
                    "-w", pidFile.absolutePath,
                ).apply { addAll(strategy.args) }

                Log.d(TAG, "ciadpi: ${command.joinToString(" ")}")
                TunnelLog.add("tunnel", "ciadpi: ${commandLine(command)}")
                val process = ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start()
                ciadpi = process
                TunnelLog.add("tunnel", "ciadpi запущен")
                startCiadpiReader(process)

                if (!waitForPort(process, port, 6_000)) {
                    throw IllegalStateException("ciadpi не открыл порт $port")
                }
                ensureActive()

                val local = LocalHttpProxy { socksPort }
                val httpPort = local.start()
                TunnelLog.add("tunnel", "HTTP-прокси 127.0.0.1:$httpPort")

                // Останавливаться и публиковать порты нужно атомарно: stop мог
                // прийти, пока прокси только открывал ServerSocket.
                synchronized(this@WebTunnelService) {
                    if (stopping) {
                        TunnelLog.add("tunnel", "stop во время старта — откат")
                        runCatching { local.stop() }
                        return@launch
                    }
                    proxy = local
                    socksPort = port
                    WebTunnelController.onStarted(httpPort, port)
                }
                TunnelLog.add("tunnel", "порты опубликованы: socks=$port http=$httpPort")

                // Пока поднимались, мог прийти stop: не плодим watchdog.
                if (!isActive) return@launch

                Log.d(TAG, "обход готов: socks=$port http=$httpPort")
                updateNotification()
                startWatchdog(process)
                TunnelLog.add("tunnel", "watchdog запущен")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "старт не удался: ${t.message}")
                TunnelLog.add("tunnel", "старт не удался: ${t.message ?: t.javaClass.simpleName}")
                stopTunnel("ошибка старта", "Ошибка")
            } finally {
                starting = false
            }
        }
    }

    /**
     * Стратегия для запуска:
     * 1. сохранённая в [WebPrefs] — без подбора;
     * 2. иначе автоподбор [WebStrategyProbe];
     * 3. если ничего не нашлось — аварийный [WebStrategies.fallback].
     */
    private suspend fun resolveStrategy(): WebStrategy {
        val saved = WebPrefs.strategyId(this)
        if (saved != null) {
            val known = WebStrategies.byId(saved)
            if (known != null) {
                TunnelLog.add("tunnel", "стратегия из настроек: ${known.id} (${known.title})")
                return known
            }
            TunnelLog.add("tunnel", "в настройках неизвестная стратегия «$saved» — подбор заново")
        } else {
            TunnelLog.add("tunnel", "стратегия ещё не подобрана — автоподбор при старте")
        }

        WebTunnelController.onProgress("Подбираем стратегию…")
        val found = try {
            WebStrategyProbe(this).probe { number, total, _ ->
                WebTunnelController.onProgress("Подбираем стратегию $number/$total…")
                Log.d(TAG, "подбор стратегии: $number/$total")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            TunnelLog.add(
                "tunnel",
                "подбор прерван ошибкой: ${t.message ?: t.javaClass.simpleName}",
            )
            null
        }
        if (found != null) return found

        val fallback = WebStrategies.fallback
        TunnelLog.add(
            "tunnel",
            "рабочая стратегия не найдена — аварийный дефолт ${fallback.id} (${fallback.title})",
        )
        return fallback
    }

    /** Командная строка для лога: длинные аргументы (base64) режем. */
    private fun commandLine(command: List<String>): String =
        command.joinToString(" ") { arg ->
            if (arg.length > 120) arg.take(117) + "…" else arg
        }

    private fun pickPort(): Int {
        for (candidate in intArrayOf(1082, 1083, 11081, 0)) {
            try {
                ServerSocket().use { socket ->
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress("127.0.0.1", candidate))
                    return socket.localPort
                }
            } catch (_: Exception) {
                // занят, пробуем следующий
            }
        }
        return 1082
    }

    private fun waitForPort(process: Process, port: Int, timeoutMs: Long): Boolean {
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) {
                val waited = System.currentTimeMillis() - started
                TunnelLog.add(
                    "tunnel",
                    "ciadpi умер до открытия порта $port за $waited мс " +
                        "(exit=${runCatching { process.exitValue() }.getOrNull()})",
                )
                return false
            }
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
                val waited = System.currentTimeMillis() - started
                TunnelLog.add("tunnel", "SOCKS5 $port открыт за $waited мс")
                return true
            } catch (_: Exception) {
                Thread.sleep(150)
            }
        }
        val waited = System.currentTimeMillis() - started
        TunnelLog.add("tunnel", "SOCKS5 $port не открылся за $waited мс")
        return false
    }

    /** stdout/stderr ciadpi в logcat, с ограничением на объём. */
    private fun startCiadpiReader(process: Process) {
        Thread({
            var count = 0
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank() && (count < 200 || count % 25 == 0)) {
                            Log.d(TAG, "ciadpi: ${line.take(300)}")
                        }
                        // В кольцевой буфер — только начало, дальше редкие срезы.
                        if (line.isNotBlank() && (count < 40 || count % 100 == 0)) {
                            TunnelLog.add("ciadpi", line.take(160))
                        }
                        count++
                    }
                }
            } catch (_: Throwable) {
            }
            val exit = runCatching { process.exitValue() }.getOrNull()
            Log.d(TAG, "ciadpi завершился (exit=$exit)")
            TunnelLog.add("ciadpi", "процесс завершился (exit=$exit), строк вывода: $count")
        }, "ytu-ciadpi-log").apply { isDaemon = true }.start()
    }

    /** Если ciadpi умер — гасим всё; рестартов нет. */
    private fun startWatchdog(process: Process) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(5_000)
                if (!process.isAlive) {
                    val exit = runCatching { process.exitValue() }.getOrNull()
                    Log.w(TAG, "ciadpi завершился (exit=$exit)")
                    TunnelLog.add("tunnel", "watchdog: ciadpi умер (exit=$exit)")
                    stopTunnel("ciadpi завершился", "остановлен")
                    return@launch
                }
            }
        }
    }

    // ---------------------------------------------------------------- стоп ---

    @Synchronized
    private fun stopTunnel(reason: String, finalStatus: String = "Выключено") {
        if (stopping) return
        stopping = true
        Log.d(TAG, "остановка: $reason")
        TunnelLog.add("tunnel", "остановка: $reason → $finalStatus")
        startJob?.cancel()
        startJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        cleanup()
        WebTunnelController.onStopped(finalStatus)
        stopForegroundCompat()
        stopSelf()
    }

    private fun cleanup() {
        proxy?.let { local ->
            runCatching { local.stop() }
                .onFailure {
                    Log.w(TAG, "прокси: ${it.message}")
                    TunnelLog.add("tunnel", "прокси не остановился: ${it.message}")
                }
        }
        proxy = null

        ciadpi?.let { process ->
            runCatching { process.destroy() }
            val exited = runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true)
            if (!exited) runCatching { process.destroyForcibly() }
            Log.d(TAG, "ciadpi остановлен")
            TunnelLog.add("tunnel", if (exited) "ciadpi остановлен" else "ciadpi убит принудительно")
        }
        ciadpi = null
        socksPort = 0
    }

    // ---------------------------------------------------------- уведомление ---

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Обход сайта", NotificationManager.IMPORTANCE_LOW),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
    }

    private fun updateNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun buildNotification(): Notification {
        // В web-сборке уведомление ведёт прямо в WebShellActivity, а не в MainActivity.
        val target = if (BuildConfig.WEB_SHELL) WebShellActivity::class.java else MainActivity::class.java
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, target),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, WebTunnelService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("YtUnblock")
            .setContentText("Обход включён")
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Выключить", stop).build())
            .build()
    }
}
