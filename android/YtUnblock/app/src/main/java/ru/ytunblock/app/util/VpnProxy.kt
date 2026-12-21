package ru.ytunblock.app.util

import ru.ytunblock.app.vpn.VpnState
import ru.ytunblock.app.web.WebTunnelController
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Мост между плеером и обходом.
 *
 * VPN-сервис направляет в туннель только `com.google.android.youtube` (иначе
 * исходящие сокеты ciadpi вернулись бы в тот же tun). Поэтому запросы самого
 * приложения идут не в tun, а в локальный SOCKS5 ciadpi — результат тот же,
 * а рекурсии нет.
 *
 * Если VPN выключен, но поднят standalone-туннель для WebView
 * ([WebTunnelController]), используется его SOCKS5. Схема включается только
 * когда обход запущен; при выключении приложение снова ходит напрямую.
 */
object VpnProxy : ProxySelector() {

    /**
     * Порт локального SOCKS5 или 0, если обход выключен.
     *
     * Приоритет у VPN: он уже держит свой ciadpi и маршрутизирует YouTube.
     * Standalone-туннель — независимый запасной путь для hybrid-WebView.
     */
    fun port(): Int =
        if (VpnState.running.value) {
            VpnState.socksPort.value
        } else {
            WebTunnelController.socksPort.value
        }

    /** Адрес для `yt-dlp --proxy` (socks5h — DNS тоже через прокси). */
    fun ytdlpProxy(): String? = port().takeIf { it > 0 }?.let { "socks5h://127.0.0.1:$it" }

    fun install() {
        ProxySelector.setDefault(this)
    }

    /** Системные свойства нужны HttpURLConnection внутри плеера и InnerTube. */
    fun applySystemProperties(port: Int) {
        if (port > 0) {
            System.setProperty("socksProxyHost", "127.0.0.1")
            System.setProperty("socksProxyPort", port.toString())
        } else {
            System.clearProperty("socksProxyHost")
            System.clearProperty("socksProxyPort")
        }
    }

    override fun select(uri: URI?): List<Proxy> {
        val current = port()
        return if (current > 0) {
            listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", current)))
        } else {
            listOf(Proxy.NO_PROXY)
        }
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
}
