package ru.ytunblock.app.vpn

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import hev.htproxy.TProxyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.MainActivity
import ru.ytunblock.app.R
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * VpnService, который направляет в туннель *только* YouTube.
 * tun читает hev-socks5-tunnel (tun2socks) и передаёт локальному SOCKS5
 * серверу ciadpi, который и делает обход DPI.
 */
class YtVpnService : VpnService() {

    companion object {
        const val ACTION_START = "ru.ytunblock.app.vpn.START"
        const val ACTION_STOP = "ru.ytunblock.app.vpn.STOP"
        const val EXTRA_STRATEGY = "strategy"

        private const val CHANNEL_ID = "vpn_status"
        private const val NOTIF_ID = 1001

        private const val YOUTUBE = "com.google.android.youtube"
        private const val SHELL = "com.android.shell"

        private const val TUN_ADDR4 = "10.0.0.1"
        private const val TUN_ADDR6 = "fc00::1"
        private const val DNS_ADDR = "198.18.0.2"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startJob: Job? = null
    private var tailJob: Job? = null
    private var statsJob: Job? = null

    private var tun: ParcelFileDescriptor? = null
    private var ciadpi: Process? = null
    private var logFile: File? = null
    private var socksPort = 0
    private var stopping = false

    private val prefs by lazy { VpnPrefs.prefs(this) }

    private val watchdogPi by lazy {
        PendingIntent.getBroadcast(
            this, 42,
            Intent(this, WatchdogReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun scheduleWatchdog() {
        val am = getSystemService(AlarmManager::class.java)
        val interval = if (BuildConfig.DEBUG) 60_000L else AlarmManager.INTERVAL_FIFTEEN_MINUTES
        runCatching {
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + interval,
                interval,
                watchdogPi,
            )
            VpnState.log("vpn", "проверка состояния каждые ${interval / 1000} с")
        }
    }

    private fun cancelWatchdog() {
        runCatching { getSystemService(AlarmManager::class.java).cancel(watchdogPi) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel("пользователь")
                return START_NOT_STICKY
            }

            ACTION_START -> {
                startForegroundCompat()
                val strategyId = intent.getStringExtra(EXTRA_STRATEGY)
                    ?: VpnPrefs.strategy(this)
                if (!VpnState.running.value && startJob?.isActive != true) {
                    startTunnel(strategyId)
                }
                return START_STICKY
            }
        }

        // null intent => сервис перезапущен системой после остановки процесса
        startForegroundCompat()
        val wasEnabled = prefs.getBoolean("enabled", false)
        if (wasEnabled && !VpnState.running.value && startJob?.isActive != true) {
            VpnState.log("vpn", "Восстановление после остановки процесса")
            startTunnel(VpnPrefs.strategy(this))
            return START_STICKY
        }
        if (!wasEnabled) {
            stopSelf()
        }
        return START_STICKY
    }

    override fun onRevoke() {
        stopTunnel("VPN отключён системой")
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel("Сервис остановлен")
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- start ---

    private fun startTunnel(strategyId: String) {
        val strategy = Strategies.byId(strategyId)
        startJob?.cancel()
        stopping = false
        startJob = scope.launch {
            try {
                VpnState.running.value = false
                VpnState.statusText.value = "Запуск…"
                VpnState.log("vpn", "Старт, стратегия: ${strategy.title}")

                // 1. tun
                socksPort = pickPort()
                val builder = Builder()
                    .setSession("YtUnblock")
                    .addAddress(TUN_ADDR4, 32)
                    .addAddress(TUN_ADDR6, 128)
                    .addRoute("0.0.0.0", 0)
                    .addRoute("::", 0)
                    .addDnsServer(DNS_ADDR)
                    .setMtu(1500)

                val allowed = mutableListOf<String>()
                try {
                    builder.addAllowedApplication(YOUTUBE)
                    allowed += YOUTUBE
                } catch (e: Exception) {
                    VpnState.log("vpn", "YouTube недоступен для маршрутизации: ${e.message}")
                }
                // Debug-сборка добавляет adb shell, чтобы туннель можно было
                // проверить командой `adb shell nc`. Само приложение в список
                // не попадает: иначе сокеты ciadpi ушли бы обратно в tun.
                if (BuildConfig.DEBUG && prefs.getBoolean(VpnPrefs.KEY_ALLOW_SHELL, true)) {
                    builder.addAllowedApplication(SHELL)
                    allowed += SHELL
                }
                if (allowed.isEmpty()) {
                    throw IllegalStateException("YouTube не установлен")
                }

                val pfd = builder.establish()
                    ?: throw IllegalStateException("нет разрешения VPN")
                tun = pfd
                VpnState.log("vpn", "TUN создан fd=${pfd.fd}, приложения: ${allowed.joinToString()}")

                // 2. ciadpi как локальный SOCKS5
                val bin = File(applicationInfo.nativeLibraryDir, "libciadpi.so")
                if (!bin.canExecute()) {
                    throw IllegalStateException("нет исполняемого ${bin.absolutePath}")
                }
                val pidFile = File(filesDir, "ciadpi.pid").apply { delete() }
                val cmd = mutableListOf(
                    bin.absolutePath,
                    "-i", "127.0.0.1",
                    "-p", socksPort.toString(),
                    "-x", "2",
                    "-w", pidFile.absolutePath,
                ).apply { addAll(strategy.args) }

                VpnState.log("ciadpi", "exec: ${cmd.joinToString(" ")}")
                val proc = ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start()
                ciadpi = proc
                startCiadpiReader(proc)

                if (!waitForPort(socksPort, 6000)) {
                    throw IllegalStateException("ciadpi не открыл порт $socksPort")
                }
                VpnState.socksPort.value = socksPort
                val pid = runCatching { pidFile.readText().trim() }.getOrNull().orEmpty()
                VpnState.log("ciadpi", "SOCKS5 слушает 127.0.0.1:$socksPort${if (pid.isNotEmpty()) " (pid=$pid)" else ""}")

                // 3. hev-socks5-tunnel (tun2socks) поверх этого SOCKS5
                val cfg = writeHevConfig(socksPort)
                VpnState.log("hev", "config: ${cfg.absolutePath}")
                val ok = TProxyService.TProxyStartService(cfg.absolutePath, pfd.fd)
                if (!ok) {
                    throw IllegalStateException("TProxyStartService() == false")
                }
                VpnState.log("hev", "tun2socks запущен на fd=${pfd.fd}")
                startHevLogTail()
                startStats()

                VpnState.running.value = true
                VpnState.statusText.value = "Работает"
                prefs.edit()
                    .putBoolean("enabled", true)
                    .putString("strategy", strategy.id)
                    .apply()
                VpnState.strategy.value = strategy.id
                scheduleWatchdog()
                updateNotification()
            } catch (t: Throwable) {
                VpnState.log("vpn", "ОШИБКА: ${t.message}")
                VpnState.statusText.value = "Ошибка"
                prefs.edit().putBoolean("enabled", false).apply()
                cleanup()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun pickPort(): Int {
        for (candidate in intArrayOf(1080, 1081, 11080, 0)) {
            try {
                ServerSocket().use { s ->
                    s.reuseAddress = true
                    s.bind(InetSocketAddress("127.0.0.1", candidate))
                    return s.localPort
                }
            } catch (_: Exception) {
                // занят, пробуем следующий
            }
        }
        return 1080
    }

    private fun waitForPort(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
                return true
            } catch (_: Exception) {
                if (ciadpi?.isAlive == false) return false
                Thread.sleep(150)
            }
        }
        return false
    }

    private fun startCiadpiReader(proc: Process) {
        Thread({
            try {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) VpnState.log("ciadpi", line)
                    }
                }
            } catch (_: Throwable) {
            }
            VpnState.log("ciadpi", "процесс завершился (exit=${runCatching { proc.exitValue() }.getOrNull()})")
        }, "ciadpi-log").start()
    }

    private fun writeHevConfig(port: Int): File {
        logFile = File(filesDir, "hev.log").apply { writeText("") }
        val yaml = buildString {
            appendLine("tunnel:")
            appendLine("  name: tun0")
            appendLine("  mtu: 1500")
            appendLine("  ipv4: $TUN_ADDR4")
            appendLine("  ipv6: '$TUN_ADDR6'")
            appendLine("  icmp: 'reply'")
            appendLine("socks5:")
            appendLine("  port: $port")
            appendLine("  address: 127.0.0.1")
            appendLine("  udp: 'udp'")
            appendLine("mapdns:")
            appendLine("  address: $DNS_ADDR")
            appendLine("  port: 53")
            appendLine("  network: 100.64.0.0")
            appendLine("  netmask: 255.192.0.0")
            appendLine("  cache-size: 10000")
            appendLine("misc:")
            appendLine("  task-stack-size: 86016")
            appendLine("  log-file: ${logFile!!.absolutePath}")
            appendLine("  log-level: info")
        }
        return File(filesDir, "hev.yml").apply { writeText(yaml) }
    }

    private fun startHevLogTail() {
        val file = logFile ?: return
        tailJob = scope.launch {
            var pos = 0L
            while (isActive) {
                delay(1000)
                try {
                    if (!file.exists()) continue
                    val len = file.length()
                    if (len <= pos) continue
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(pos)
                        val buf = ByteArray((len - pos).toInt().coerceAtMost(64 * 1024))
                        val read = raf.read(buf)
                        if (read > 0) {
                            pos += read
                            buf.decodeToString(0, read).lineSequence()
                                .filter { it.isNotBlank() }
                                .forEach { VpnState.log("hev", it.trim()) }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun startStats() {
        statsJob = scope.launch {
            while (isActive) {
                delay(2000)
                try {
                    val s = TProxyService.TProxyGetStats()
                    val running = TProxyService.TProxyIsRunning()
                    if (s != null && s.size >= 4) {
                        VpnState.stats.value =
                            "tun2socks: ${if (running) "running" else "stopped"} · " +
                                "tx ${s[0]} pkt / ${s[1]} B · rx ${s[2]} pkt / ${s[3]} B"
                    } else {
                        VpnState.stats.value = "tun2socks: ${if (running) "running" else "stopped"}"
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ----------------------------------------------------------------- stop ---

    private fun stopTunnel(reason: String) {
        if (stopping) return
        stopping = true
        VpnState.log("vpn", "Остановка: $reason")
        startJob?.cancel()
        cancelWatchdog()
        cleanup()
        prefs.edit().putBoolean("enabled", false).apply()
        VpnState.statusText.value = "Выключено"
        VpnState.stats.value = ""
        VpnState.socksPort.value = 0
        stopForegroundCompat()
        stopSelf()
    }

    private fun cleanup() {
        statsJob?.cancel(); statsJob = null
        tailJob?.cancel(); tailJob = null

        runCatching { TProxyService.TProxyStopService() }
            .onSuccess { VpnState.log("hev", "tun2socks остановлен") }
            .onFailure { VpnState.log("hev", "stop: ${it.message}") }

        ciadpi?.let { p ->
            runCatching { p.destroy() }
            if (!runCatching { p.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true)) {
                runCatching { p.destroyForcibly() }
            }
            VpnState.log("ciadpi", "процесс остановлен")
        }
        ciadpi = null

        tun?.let { runCatching { it.close() } }
        tun = null
        VpnState.running.value = false
    }

    // ---------------------------------------------------------- notification ---

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Обход YouTube", NotificationManager.IMPORTANCE_LOW)
            )
        }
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
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, YtVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (VpnState.running.value) {
            "Туннель активен · порт $socksPort"
        } else {
            "Подготовка туннеля…"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("YtUnblock")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Выключить", stop).build())
            .build()
    }
}
