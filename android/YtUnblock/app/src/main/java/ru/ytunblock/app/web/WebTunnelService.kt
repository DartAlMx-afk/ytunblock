package ru.ytunblock.app.web

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.R
import ru.ytunblock.app.net.LocalHttpProxy
import ru.ytunblock.app.ui.web.WebShellActivity
import ru.ytunblock.app.util.Notifications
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

        /**
         * Очистка ресурсов после остановки не должна отменяться вместе с
         * сервисом: onDestroy мог бы прервать её до убийства ciadpi.
         */
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var startJob: Job? = null
    private var watchdogJob: Job? = null

    @Volatile
    private var ciadpi: Process? = null

    @Volatile
    private var proxy: LocalHttpProxy? = null

    @Volatile
    private var socksPort = 0

    @Volatile
    private var httpPort = 0

    @Volatile
    private var starting = false

    @Volatile
    private var stopping = false

    @Volatile
    private var pendingStart = false

    @Volatile
    private var destroyed = false

    @Volatile
    private var lastStartId = 0

    /** startId последнего ACTION_STOP/системной остановки для stopSelf(startId). */
    private var stopStartId: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                TunnelLog.add("tunnel", "ACTION_STOP (startId=$startId)")
                // Если сервис поднят через startForegroundService(), система
                // ждёт startForeground() даже при немедленной остановке.
                startForegroundCompat()
                stopTunnel("пользователь", "Выключено", startId)
                return START_NOT_STICKY
            }

            ACTION_START -> {
                TunnelLog.add(
                    "tunnel",
                    "ACTION_START (startId=$startId): socks=$socksPort " +
                        "starting=$starting stopping=$stopping",
                )
                startForegroundCompat()
                requestStart()
                return START_NOT_STICKY
            }
        }

        // null intent — сервис перезапущен системой. Бесконечные рестарты не нужны.
        TunnelLog.add("tunnel", "onStartCommand без action — остановка (startId=$startId)")
        startForegroundCompat()
        stopTunnel("перезапуск системы", "Выключено", startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        TunnelLog.add("tunnel", "onDestroy")
        val needCleanup = synchronized(this@WebTunnelService) {
            starting || stopping || startJob?.isActive == true || socksPort > 0 ||
                proxy != null || ciadpi != null
        }
        if (needCleanup) stopTunnel("сервис уничтожен")
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- старт ---

    /** Обрабатывает ACTION_START, в том числе пришедший во время остановки. */
    private fun requestStart() {
        var launch = false
        var resync: Pair<Int, Int>? = null
        synchronized(this@WebTunnelService) {
            when {
                stopping -> {
                    pendingStart = true
                    TunnelLog.add("tunnel", "ACTION_START во время остановки — запуск после очистки")
                }

                startJob?.isActive == true || starting -> {
                    // уже запускаемся — дождимся результата текущего старта
                }

                socksPort > 0 -> {
                    // уже работает: восстановим состояние контроллера, если оно потерялось
                    if (httpPort > 0) resync = httpPort to socksPort
                }

                else -> {
                    stopping = false
                    launch = true
                }
            }
        }
        resync?.let { (http, socks) ->
            if (!WebTunnelController.isRunning()) WebTunnelController.onStarted(http, socks)
        }
        if (launch) startTunnel()
    }

    private fun startTunnel() {
        synchronized(this@WebTunnelService) {
            if (startJob?.isActive == true) return
            if (stopping) {
                pendingStart = true
                return
            }
            starting = true
            stopping = false
            startJob = scope.launch { runStart() }
        }
    }

    private suspend fun runStart() {
        val ctx = currentCoroutineContext()
        val myJob = ctx[Job]
        try {
            if (stopping) return
            TunnelLog.add("tunnel", "запуск туннеля")
            progressIfActive("Запуск…")
            val strategy = resolveStrategy()
            ctx.ensureActive()
            if (stopping) {
                TunnelLog.add("tunnel", "stop во время подбора стратегии — откат")
                return
            }
            progressIfActive("Запуск туннеля…")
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

            // Присваиваем процесс атомарно: если stop пришёл, пока шёл start(),
            // процесс сразу убиваем, иначе libciadpi остался бы висеть.
            val accepted = synchronized(this@WebTunnelService) {
                if (stopping || !ctx.isActive) {
                    false
                } else {
                    ciadpi = process
                    true
                }
            }
            if (!accepted) {
                TunnelLog.add("tunnel", "stop во время запуска ciadpi — процесс убит")
                killProcess(process)
                return
            }
            TunnelLog.add("tunnel", "ciadpi запущен")
            startCiadpiReader(process)

            if (!waitForPort(process, port, 6_000)) {
                ctx.ensureActive()
                if (stopping) {
                    TunnelLog.add("tunnel", "stop во время ожидания порта — откат")
                    return
                }
                throw IllegalStateException("ciadpi не открыл порт $port")
            }
            ctx.ensureActive()
            if (stopping) return

            val local = LocalHttpProxy { socksPort }
            val localHttpPort = local.start()
            TunnelLog.add("tunnel", "HTTP-прокси 127.0.0.1:$localHttpPort")

            // Останавливаться и публиковать порты нужно атомарно: stop мог
            // прийти, пока прокси только открывал ServerSocket.
            synchronized(this@WebTunnelService) {
                if (stopping || !ctx.isActive) {
                    TunnelLog.add("tunnel", "stop во время старта — откат")
                    runCatching { local.stop() }
                    return
                }
                proxy = local
                socksPort = port
                httpPort = localHttpPort
                WebTunnelController.onStarted(localHttpPort, port)
            }
            TunnelLog.add("tunnel", "порты опубликованы: socks=$port http=$localHttpPort")

            // Пока поднимались, мог прийти stop: не плодим watchdog.
            if (!ctx.isActive || stopping) return

            Log.d(TAG, "обход готов: socks=$port http=$localHttpPort")
            updateNotification()
            startWatchdog(process)
            TunnelLog.add("tunnel", "watchdog запущен")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "старт не удался: ${t.message}")
            TunnelLog.add("tunnel", "старт не удался: ${t.message ?: t.javaClass.simpleName}")
            if (!stopping) stopTunnel("ошибка старта", "Ошибка")
        } finally {
            synchronized(this@WebTunnelService) {
                if (startJob === myJob) {
                    startJob = null
                    starting = false
                }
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

        progressIfActive("Подбираем стратегию…")
        val found = try {
            WebStrategyProbe(this).probe { number, total, _ ->
                progressIfActive("Подбираем стратегию $number/$total…")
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

    /** Статус в UI обновляем только пока остановка не началась. */
    private fun progressIfActive(status: String) {
        synchronized(this@WebTunnelService) {
            if (!stopping) WebTunnelController.onProgress(status)
        }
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

    private suspend fun waitForPort(process: Process, port: Int, timeoutMs: Long): Boolean {
        val ctx = currentCoroutineContext()
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ctx.ensureActive()
            if (stopping) return false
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
                delay(150)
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
        synchronized(this@WebTunnelService) {
            if (stopping) return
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
    }

    // ---------------------------------------------------------------- стоп ---

    private fun stopTunnel(
        reason: String,
        finalStatus: String = "Выключено",
        startId: Int? = null,
    ) {
        val jobToCancel: Job?
        val watchdog: Job?
        val localProxy: LocalHttpProxy?
        val process: Process?
        synchronized(this@WebTunnelService) {
            if (startId != null) {
                pendingStart = false
                stopStartId = startId
            }
            if (stopping) {
                // Очистка уже идёт; повторный стоп лишь подтверждаем контроллеру
                // и запоминаем его startId, чтобы finishStop остановил сервис.
                WebTunnelController.onStopped(finalStatus)
                return
            }
            stopping = true
            Log.d(TAG, "остановка: $reason")
            TunnelLog.add("tunnel", "остановка: $reason → $finalStatus")
            jobToCancel = startJob
            startJob = null
            watchdog = watchdogJob
            watchdogJob = null
            localProxy = proxy
            proxy = null
            process = ciadpi
            ciadpi = null
            socksPort = 0
            httpPort = 0
            starting = false
            if (stopStartId == null) {
                stopStartId = startId ?: lastStartId.takeIf { it > 0 }
            }
        }
        jobToCancel?.cancel()
        watchdog?.cancel()
        // Порты снимаем сразу, чтобы UI/VpnProxy не держались за умирающий туннель.
        WebTunnelController.onStopped(finalStatus)
        // Блокирующую очистку (waitFor процесса) делаем только в IO-потоке.
        cleanupScope.launch {
            cleanup(localProxy, process)
            mainHandler.post { finishStop() }
        }
    }

    private fun finishStop() {
        val restart: Boolean
        val idToStop: Int?
        synchronized(this@WebTunnelService) {
            stopping = false
            restart = pendingStart && !destroyed
            pendingStart = false
            idToStop = stopStartId ?: lastStartId.takeIf { it > 0 }
            stopStartId = null
        }
        if (restart) {
            TunnelLog.add("tunnel", "очистка завершена — отложенный запуск")
            startTunnel()
            return
        }
        if (!destroyed) {
            stopForegroundCompat()
            if (idToStop != null) stopSelf(idToStop) else stopSelf()
        }
    }

    private fun cleanup(local: LocalHttpProxy?, process: Process?) {
        local?.let { p ->
            runCatching { p.stop() }
                .onFailure {
                    Log.w(TAG, "прокси: ${it.message}")
                    TunnelLog.add("tunnel", "прокси не остановился: ${it.message}")
                }
        }
        process?.let { proc ->
            runCatching { proc.destroy() }
            val exited = runCatching { proc.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true)
            if (!exited) runCatching { proc.destroyForcibly() }
            runCatching { proc.inputStream.close() }
            Log.d(TAG, "ciadpi остановлен")
            TunnelLog.add("tunnel", if (exited) "ciadpi остановлен" else "ciadpi убит принудительно")
        }
    }

    private fun killProcess(process: Process) {
        runCatching { process.destroy() }
        val exited = runCatching { process.waitFor(1, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!exited) runCatching { process.destroyForcibly() }
        runCatching { process.inputStream.close() }
    }

    // ---------------------------------------------------------- уведомление ---

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Обход сайта", NotificationManager.IMPORTANCE_LOW),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                Notifications.TUNNEL_FOREGROUND_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(Notifications.TUNNEL_FOREGROUND_ID, buildNotification())
        }
    }

    private fun updateNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(Notifications.TUNNEL_FOREGROUND_ID, buildNotification())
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
