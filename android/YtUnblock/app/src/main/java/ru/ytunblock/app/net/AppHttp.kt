package ru.ytunblock.app.net

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Единый сетевой клиент приложения.
 *
 * Все имена резолвит [DohDns] (DoH), а сокет открывает [DohSocketFactory]:
 * через локальный SOCKS5 обхода передаётся уже готовый IP, поэтому ciadpi не
 * обращается к системному резолверу и не попадает на подменённый адрес.
 * TLS при этом идёт с обычным SNI, то есть маскировка обхода продолжает
 * работать.
 */
object AppHttp {

    private const val CONNECT_TIMEOUT_MS = 5_000L
    private const val READ_TIMEOUT_MS = 15_000L
    private const val CALL_TIMEOUT_MS = 30_000L

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(DohDns)
            .socketFactory(DohSocketFactory())
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            // Повтор всей цепочки адресов при подменённой сети только множит
            // таймауты: лучше показать честную ошибку и повторить по кнопке.
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .build()
    }

    private val timeoutClients = ConcurrentHashMap<Int, OkHttpClient>()

    /** Тот же клиент с жёстким пределом на весь запрос (включая DoH и попытки). */
    fun withTimeout(timeoutMs: Int): OkHttpClient {
        val value = timeoutMs.coerceIn(1_000, 60_000)
        return timeoutClients.getOrPut(value) {
            client.newBuilder()
                .connectTimeout(minOf(value.toLong(), CONNECT_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                .readTimeout(value.toLong(), TimeUnit.MILLISECONDS)
                .writeTimeout(value.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout(value.toLong() + 1_500, TimeUnit.MILLISECONDS)
                .connectionPool(client.connectionPool)
                .build()
        }
    }

    /**
     * Прямой клиент без SOCKS-обхода, но с DoH. Нужен диагностике, чтобы
     * отличить блокировку по SNI от проблем самого обхода.
     */
    fun direct(): OkHttpClient = client.newBuilder()
        .socketFactory(SocketFactory.getDefault())
        .build()

    /** Клиент для больших загрузок: длинное чтение и без общего call-таймаута. */
    fun forDownload(): OkHttpClient = client.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .connectionPool(client.connectionPool)
        .build()
}
