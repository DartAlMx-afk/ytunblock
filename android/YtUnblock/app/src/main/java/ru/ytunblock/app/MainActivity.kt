package ru.ytunblock.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import ru.ytunblock.app.ui.YtUnblockApp
import ru.ytunblock.app.ui.theme.YtTheme
import ru.ytunblock.app.ui.web.WebShellActivity
import ru.ytunblock.app.vpn.VpnPrefs
import ru.ytunblock.app.vpn.VpnState
import ru.ytunblock.app.vpn.YtVpnService

class MainActivity : ComponentActivity() {

    private var pendingStrategy: String? = null

    private val vpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                startVpn(pendingStrategy ?: VpnState.strategy.value)
            } else {
                VpnState.log("ui", "Разрешение VPN отклонено")
                VpnState.statusText.value = "Нет разрешения VPN"
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Web-сборка: нативного Compose-UI и VPN нет — сразу в WebShellActivity.
        if (BuildConfig.WEB_SHELL) {
            super.onCreate(savedInstanceState)
            redirectToWebShell()
            return
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        val app = application as YtApp
        app.state.handleIntent(intent)
        applyExtras(app, intent)

        // Туннель мог остаться включённым после убийства процесса.
        if (VpnPrefs.isEnabled(this) && !VpnState.running.value) {
            VpnState.log("ui", "Туннель был включён — восстанавливаю")
            startVpn(VpnPrefs.strategy(this))
        }

        setContent {
            YtTheme {
                YtUnblockApp(
                    app = app,
                    onToggleVpn = ::toggleVpn,
                    onSelectVpnStrategy = ::selectStrategy,
                    onVpnAutostart = ::setAutostart,
                )
            }
        }

        // Автозапуск после перезагрузки: системе нужно согласие VPN, поэтому
        // сервис не мог стартовать сам — предлагаем включить сразу после открытия.
        if (VpnPrefs.consumePendingStart(this) && !VpnState.running.value) {
            window.decorView.post { toggleVpn() }
        }

        askNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.WEB_SHELL) {
            redirectToWebShell()
            return
        }
        val app = application as YtApp
        app.state.handleIntent(intent)
        applyExtras(app, intent)
        if (VpnPrefs.consumePendingStart(this) && !VpnState.running.value) {
            window.decorView.post { toggleVpn() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.WEB_SHELL) return
        (application as YtApp).state.onReturnToApp()
    }

    /** Web-сборка: открывает WebShellActivity с тем же intent.data и закрывает MainActivity. */
    private fun redirectToWebShell() {
        val data = intent?.data
        val target = Intent(this, WebShellActivity::class.java).apply {
            if (data != null) this.data = data
        }
        runCatching { startActivity(target) }
            .onFailure { finish() }
        finish()
    }

    private fun toggleVpn() {
        if (VpnState.running.value) {
            startService(Intent(this, YtVpnService::class.java).setAction(YtVpnService.ACTION_STOP))
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            pendingStrategy = VpnState.strategy.value
            vpnPermission.launch(prepare)
        } else {
            startVpn(VpnState.strategy.value)
        }
    }

    private fun startVpn(strategyId: String) {
        val intent = Intent(this, YtVpnService::class.java)
            .setAction(YtVpnService.ACTION_START)
            .putExtra(YtVpnService.EXTRA_STRATEGY, strategyId)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun selectStrategy(id: String) {
        VpnState.strategy.value = id
        VpnPrefs.setStrategy(this, id)
    }

    private fun setAutostart(value: Boolean) {
        VpnPrefs.setAutostart(this, value)
        VpnState.autostart.value = value
    }

    /** Служебные extras для отладки: --es open_tab search, --ez demo true. */
    private fun applyExtras(app: YtApp, intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_OPEN_TAB)?.let { app.state.requestedTab.value = it }
        intent.getStringExtra(EXTRA_LOGIN_TEST)?.let { app.state.loginTestUrl.value = it }
        intent.getStringExtra(EXTRA_COMMENTS_VIDEO)?.let { app.state.debugCommentsVideo.value = it }
        if (intent.getBooleanExtra(EXTRA_DEMO, false) && !app.settings.settings.value.demoMode) {
            app.settings.setDemoMode(true)
            app.feeds.reset()
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val app = application as YtApp
        // На первом запуске разрешение спрашивает онбординг своим шагом.
        if (!app.settings.onboardingDone) return
        if (app.settings.notificationAsked) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        app.settings.notificationAsked = true
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_DEMO = "demo"

        /** Внешний запуск из web-оболочки: settings или diagnostics. */
        const val EXTRA_OPEN_SCREEN = "open_screen"

        /** Отладочный URL для проверки извлечения cookies (например, https://example.com). */
        const val EXTRA_LOGIN_TEST = "login_test"

        /** Отладочный videoId: открыть комментарии без плеера. */
        const val EXTRA_COMMENTS_VIDEO = "comments_video"
    }
}
