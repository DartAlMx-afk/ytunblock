package ru.ytunblock.app.net

import android.util.Log
import ru.ytunblock.app.util.VpnProxy
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import javax.net.SocketFactory

/**
 * TCP-соединение до уже известного IP.
 *
 * Зачем это нужно: SOCKS5-сервер обхода (ciadpi) — обычное приложение на
 * телефоне, и имя узла он резолвит системным `getaddrinfo`, то есть получает
 * тот же подменённый адрес из «чёрной дыры». Поэтому имя резолвим сами через
 * DoH, а в SOCKS передаём **IP**: прокси соединяется с настоящим адресом и
 * применяет свою маскировку TLS, не спрашивая системный DNS.
 *
 * Если обход выключен — обычное прямое соединение с этим же IP.
 */
object DohTunnel {

    private const val TAG = "YtuDiag"

    /**
     * Соединение с [address]:[port] напрямую или через локальный SOCKS5.
     * В logcat (тег YtuDiag) пишется ровно одна строка на попытку соединения:
     * `tunnel: <ip>:<port> direct|socks=127.0.0.1:<port> ok|fail=…` — чтобы
     * видеть, идут ли запросы (в т.ч. медиа) через обход или напрямую.
     */
    fun open(address: InetAddress, port: Int, connectTimeoutMs: Int): Socket {
        val timeout = connectTimeoutMs.coerceIn(500, 15_000)
        val target = "${address.hostAddress ?: "?"}:$port"
        val socksPort = VpnProxy.port()
        if (socksPort <= 0) {
            val direct = Socket()
            try {
                direct.connect(InetSocketAddress(address, port), timeout)
            } catch (t: Throwable) {
                runCatching { direct.close() }
                Log.i(TAG, "tunnel: $target direct fail=${t.javaClass.simpleName}")
                throw t
            }
            Log.i(TAG, "tunnel: $target direct ok")
            return direct
        }
        val socket = Socket()
        val proxyAddress = InetSocketAddress(InetAddress.getByAddress(LOOPBACK), socksPort)
        try {
            socket.connect(proxyAddress, timeout)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            Log.i(TAG, "tunnel: $target socks=127.0.0.1:$socksPort fail=${t.javaClass.simpleName}")
            throw t
        }
        try {
            handshake(socket, address, port, timeout)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            Log.i(TAG, "tunnel: $target socks=127.0.0.1:$socksPort fail=${t.javaClass.simpleName}")
            throw t
        }
        Log.i(TAG, "tunnel: $target socks=127.0.0.1:$socksPort ok")
        return socket
    }

    /**
     * SOCKS5 CONNECT с IP-адресом в запросе (ATYP=1/4). Без `CONNECT`
     * по имени — именно это убирает зависимость от системного резолвера.
     */
    private fun handshake(socket: Socket, target: InetAddress, port: Int, timeout: Int) {
        socket.soTimeout = timeout
        val output = socket.getOutputStream()
        val input = socket.getInputStream()

        // Приветствие: версия 5, один метод — «без аутентификации».
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()
        val greeting = readFully(input, 2)
        if (greeting[0] != 0x05.toByte()) throw IOException("SOCKS5: неверный ответ прокси")
        if (greeting[1] != 0x00.toByte()) throw IOException("SOCKS5: прокси требует пароль")

        val raw = target.address
        val type = when (raw.size) {
            4 -> 0x01
            16 -> 0x04
            else -> throw IOException("SOCKS5: неподдерживаемый адрес")
        }
        val request = ByteArray(4 + raw.size + 2)
        request[0] = 0x05
        request[1] = 0x01 // CONNECT
        request[2] = 0x00
        request[3] = type.toByte()
        raw.copyInto(request, 4)
        request[4 + raw.size] = ((port shr 8) and 0xFF).toByte()
        request[5 + raw.size] = (port and 0xFF).toByte()
        output.write(request)
        output.flush()

        val head = readFully(input, 4)
        if (head[0] != 0x05.toByte()) throw IOException("SOCKS5: неверный ответ прокси")
        if (head[1] != 0x00.toByte()) {
            throw IOException("SOCKS5: соединение отклонено (код ${head[1].toInt() and 0xFF})")
        }
        val addressLength = when (head[3].toInt()) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> readFully(input, 1)[0].toInt() and 0xFF
            else -> throw IOException("SOCKS5: неизвестный тип адреса")
        }
        readFully(input, addressLength + 2) // BND.ADDR + BND.PORT
        socket.soTimeout = 0
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val buffer = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buffer, read, size - read)
            if (n <= 0) throw IOException("SOCKS5: прокси закрыл соединение")
            read += n
        }
        return buffer
    }

    private val LOOPBACK = byteArrayOf(127, 0, 0, 1)
}

/**
 * Фабрика сокетов для OkHttp: соединение всегда открывается с IP, который
 * OkHttp уже получил от [DohDns]. Через SOCKS идёт только рукопожатие с IP,
 * TLS (SNI) и HTTP — как обычно, поэтому подмена DNS на соединение не влияет.
 */
class DohSocketFactory : SocketFactory() {

    override fun createSocket(): Socket = TunnelSocket()

    override fun createSocket(host: String?, port: Int): Socket = TunnelSocket()

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        TunnelSocket()

    override fun createSocket(host: InetAddress?, port: Int): Socket = TunnelSocket()

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = TunnelSocket()

    /**
     * Неподключённый сокет, который в момент [connect] уходит в SOCKS5 с
     * готовым IP. OkHttp работает с ним как с обычным сокетом: ставит
     * таймауты, читает и пишет через потоки, оборачивает в TLS.
     */
    private class TunnelSocket : Socket() {

        private var delegate: Socket? = null
        private var target: InetSocketAddress? = null
        private var soTimeoutMs = 0
        private var noDelay = true
        private var keepAlive = false

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val address = endpoint as? InetSocketAddress
                ?: throw SocketException("Нужен InetSocketAddress")
            val ip = address.address ?: InetAddress.getByName(address.hostString)
            val socket = DohTunnel.open(ip, address.port, timeout)
            runCatching { socket.soTimeout = soTimeoutMs }
            runCatching { socket.tcpNoDelay = noDelay }
            runCatching { socket.keepAlive = keepAlive }
            delegate = socket
            target = address
        }

        override fun getInputStream(): InputStream =
            delegate?.getInputStream() ?: throw SocketException("Сокет не подключён")

        override fun getOutputStream(): OutputStream =
            delegate?.getOutputStream() ?: throw SocketException("Сокет не подключён")

        override fun setSoTimeout(timeout: Int) {
            soTimeoutMs = timeout
            runCatching { delegate?.soTimeout = timeout }
        }

        override fun getSoTimeout(): Int = delegate?.soTimeout ?: soTimeoutMs

        override fun setTcpNoDelay(on: Boolean) {
            noDelay = on
            runCatching { delegate?.tcpNoDelay = on }
        }

        override fun getTcpNoDelay(): Boolean = runCatching { delegate?.tcpNoDelay }.getOrNull() ?: noDelay

        override fun setKeepAlive(on: Boolean) {
            keepAlive = on
            runCatching { delegate?.keepAlive = on }
        }

        override fun getKeepAlive(): Boolean = runCatching { delegate?.keepAlive }.getOrNull() ?: keepAlive

        override fun close() {
            val socket = delegate
            delegate = null
            runCatching { socket?.close() }
        }

        override fun shutdownInput() {
            runCatching { delegate?.shutdownInput() }
        }

        override fun shutdownOutput() {
            runCatching { delegate?.shutdownOutput() }
        }

        override fun isConnected(): Boolean = delegate?.isConnected == true

        override fun isClosed(): Boolean = delegate == null

        override fun getInetAddress(): InetAddress? = target?.address

        override fun getPort(): Int = target?.port ?: 0

        override fun getLocalAddress(): InetAddress =
            runCatching { delegate?.localAddress }.getOrNull() ?: InetAddress.getLoopbackAddress()

        override fun getLocalPort(): Int = runCatching { delegate?.localPort }.getOrNull() ?: -1

        override fun toString(): String = "DohTunnelSocket($target)"
    }
}
