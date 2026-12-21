package ru.ytunblock.app.net

import ru.ytunblock.app.web.TunnelLog
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Минимальный SOCKS5-клиент для локального ciadpi.
 *
 * Зачем свой, а не java.net.Proxy: WebView-прокси должен передавать уже
 * готовый IP из DoH (ATYP=1/4), а при неудаче — домен (ATYP=3). Штатный
 * SOCKS-клиент Java не даёт выбрать тип адреса и всегда резолвит имя сам.
 */
object Socks5 {

    private const val VERSION = 0x05
    private const val METHOD_NO_AUTH = 0x00
    private const val CMD_CONNECT = 0x01
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04

    /**
     * Открывает TCP до [host]:[port] через SOCKS5 на 127.0.0.1:[socksPort].
     *
     * Сначала пробует каждый адрес из [addresses] (результат DoH) с ATYP=1/4.
     * Если адресов нет или все отказы — отправляет домен с ATYP=3: тогда
     * резолвом занимается сам ciadpi (системный DNS).
     *
     * @throws IOException если прокси недоступен или отклонил соединение.
     */
    fun connect(
        socksPort: Int,
        host: String,
        addresses: List<InetAddress>,
        port: Int,
        timeoutMs: Int,
    ): Socket {
        if (socksPort !in 1..65535) {
            TunnelLog.add("socks", "$host:$port — обход не запущен")
            throw IOException("SOCKS5: обход не запущен")
        }
        val target = "$host:$port"

        var lastError: IOException? = null
        for (address in addresses) {
            val raw = address.address
            if (raw.size != 4 && raw.size != 16) continue
            try {
                return open(
                    socksPort, port, raw,
                    domain = false,
                    timeoutMs = timeoutMs,
                    label = "CONNECT $target через ${address.hostAddress}",
                )
            } catch (e: IOException) {
                lastError = e
            }
        }

        val name = host.trim().trimEnd('.')
        if (name.isNotEmpty() && Doh.numericAddress(name) == null) {
            val domain = runCatching { IDN.toASCII(name).toByteArray(Charsets.US_ASCII) }
                .getOrElse { name.toByteArray(Charsets.UTF_8) }
            if (domain.size in 1..255) {
                try {
                    return open(
                        socksPort, port, domain,
                        domain = true,
                        timeoutMs = timeoutMs,
                        label = "CONNECT $target через домен",
                    )
                } catch (e: IOException) {
                    lastError = e
                }
            }
        }
        TunnelLog.add("socks", "$target: все попытки не удались")
        throw lastError ?: IOException("SOCKS5: не удалось соединиться с $host:$port")
    }

    /** Одно рукопожатие и CONNECT на отдельном сокете до прокси. */
    private fun open(
        socksPort: Int,
        port: Int,
        address: ByteArray,
        domain: Boolean,
        timeoutMs: Int,
        label: String,
    ): Socket {
        TunnelLog.add("socks", "$label → SOCKS5 127.0.0.1:$socksPort")
        val socket = Socket()
        try {
            val proxy = InetSocketAddress(InetAddress.getByName("127.0.0.1"), socksPort)
            socket.connect(proxy, timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true

            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            // Приветствие: версия 5, единственный метод — без аутентификации.
            output.write(byteArrayOf(VERSION.toByte(), 0x01, METHOD_NO_AUTH.toByte()))
            output.flush()
            val greeting = readFully(input, 2)
            if (greeting[0] != VERSION.toByte()) {
                throw IOException("SOCKS5: неверный ответ прокси")
            }
            if (greeting[1] != METHOD_NO_AUTH.toByte()) {
                val method = greeting[1].toInt() and 0xFF
                throw IOException("SOCKS5: прокси требует метод $method (ждали 0)")
            }

            val atyp = when {
                domain -> ATYP_DOMAIN
                address.size == 4 -> ATYP_IPV4
                else -> ATYP_IPV6
            }
            val request = ByteArray(4 + (if (domain) 1 else 0) + address.size + 2)
            request[0] = VERSION.toByte()
            request[1] = CMD_CONNECT.toByte()
            request[2] = 0x00
            request[3] = atyp.toByte()
            var offset = 4
            if (domain) {
                request[offset] = address.size.toByte()
                offset++
            }
            address.copyInto(request, offset)
            offset += address.size
            request[offset] = ((port shr 8) and 0xFF).toByte()
            request[offset + 1] = (port and 0xFF).toByte()
            output.write(request)
            output.flush()

            val head = readFully(input, 4)
            if (head[0] != VERSION.toByte()) throw IOException("SOCKS5: неверный ответ прокси")
            val reply = head[1].toInt() and 0xFF
            if (reply != 0x00) {
                throw IOException("SOCKS5: отказ, код $reply (0x${Integer.toHexString(reply)})")
            }
            val skip = when (head[3].toInt()) {
                ATYP_IPV4 -> 4
                ATYP_IPV6 -> 16
                ATYP_DOMAIN -> readFully(input, 1)[0].toInt() and 0xFF
                else -> throw IOException("SOCKS5: неизвестный тип адреса")
            }
            readFully(input, skip + 2) // BND.ADDR + BND.PORT
            // Дальше обычный поток: таймаут выставит вызывающий.
            socket.soTimeout = 0
            TunnelLog.add("socks", "$label: OK (0x00)")
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            TunnelLog.add("socks", "$label: ${describe(t)}")
            throw if (t is IOException) t else IOException("SOCKS5: ${t.message}", t)
        }
    }

    private fun describe(t: Throwable?): String = when (t) {
        null -> "нет данных"
        is java.net.SocketTimeoutException -> "таймаут"
        is java.net.ConnectException -> "отказано (refused)"
        is java.io.EOFException -> "EOF"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val buffer = ByteArray(size)
        var read = 0
        while (read < size) {
            val count = input.read(buffer, read, size - read)
            if (count <= 0) throw IOException("SOCKS5: прокси закрыл соединение")
            read += count
        }
        return buffer
    }
}
