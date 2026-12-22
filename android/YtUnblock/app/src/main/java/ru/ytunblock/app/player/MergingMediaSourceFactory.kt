package ru.ytunblock.app.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import okhttp3.OkHttpClient
import ru.ytunblock.app.net.AppHttp
import ru.ytunblock.app.net.InnerTubeClient
import java.util.concurrent.TimeUnit

/**
 * YouTube отдаёт видео и звук раздельными потоками для качества выше 720p.
 * MediaItem несёт только один URI, поэтому ссылка на аудио упаковывается в
 * `mediaId`, а фабрика собирает [MergingMediaSource] уже внутри сервиса.
 *
 * Формат mediaId: `ytAudio|<url>`. Обычные элементы проходят без изменений.
 *
 * Ссылки googlevideo подписаны под User-Agent того InnerTube-клиента, который
 * их выдал (ANDROID_VR, IOS, …). [PlaybackController] кладёт этот UA в
 * `mediaMetadata.extras` под ключом [EXTRA_USER_AGENT]; фабрика поднимает для
 * каждого UA свой источник (видео и аудио — с одним и тем же UA). Без UA в
 * элементе используется [InnerTubeClient.USER_AGENT].
 *
 * Сеть идёт через общий [AppHttp]: DoH для имён googlevideo (системный DNS
 * может быть подменён) и SOCKS5 обхода по готовому IP. Для локальных файлов
 * остаётся обычный файловый источник.
 *
 * Для медиа берётся производный от [AppHttp.client] клиент без общего
 * callTimeout: иначе он покрывает и чтение тела и обрезает длинное видео
 * через 30 с. InnerTube-запросы продолжают ходить через [AppHttp.client].
 */
@UnstableApi
class MergingMediaSourceFactory(context: Context) : MediaSource.Factory {

    private val appContext: Context = context.applicationContext

    /** Базовый делегат: элементы без UA и [getSupportedTypes]. */
    private val delegate: DefaultMediaSourceFactory =
        DefaultMediaSourceFactory(dataSourceFactory(InnerTubeClient.USER_AGENT))

    /** Делегаты под конкретные UA из InnerTube-клиентов (обычно 1–3 записи). */
    private val byUserAgent = HashMap<String, DefaultMediaSourceFactory>()

    private var drmProvider: DrmSessionManagerProvider? = null
    private var loadErrorPolicy: LoadErrorHandlingPolicy? = null

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val userAgent = userAgentOf(mediaItem)
        // Диагностика: какой UA реально выбран для элемента (extras могли не дойти).
        Log.i(
            TAG,
            "источник: host=${mediaItem.localConfiguration?.uri?.host ?: "local"} " +
                "audio=${mediaItem.mediaId.startsWith(AUDIO_PREFIX)} " +
                "ua=${userAgent.replace('\n', ' ').take(96)}",
        )
        val audioUrl = audioUrl(mediaItem) ?: return delegateFor(userAgent).createMediaSource(mediaItem)
        val videoSource = delegateFor(userAgent).createMediaSource(
            mediaItem.buildUpon().setMediaId(mediaItem.mediaId.removePrefix(AUDIO_PREFIX)).build(),
        )
        // Аудио — с тем же UA, что и видео: обе ссылки подписаны одним клиентом.
        val audioSource = delegateFor(userAgent).createMediaSource(
            MediaItem.Builder()
                .setUri(Uri.parse(audioUrl))
                .setMediaId("audio")
                .build(),
        )
        return MergingMediaSource(videoSource, audioSource)
    }

    override fun getSupportedTypes(): IntArray = delegate.supportedTypes

    @Synchronized
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory {
        drmProvider = provider
        delegate.setDrmSessionManagerProvider(provider)
        byUserAgent.values.forEach { it.setDrmSessionManagerProvider(provider) }
        return this
    }

    @Synchronized
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory {
        loadErrorPolicy = policy
        delegate.setLoadErrorHandlingPolicy(policy)
        byUserAgent.values.forEach { it.setLoadErrorHandlingPolicy(policy) }
        return this
    }

    /**
     * Делегат для UA: базовый — для дефолтного UA, иначе отдельный экземпляр
     * [DefaultMediaSourceFactory] с тем же OkHttp-клиентом и своим User-Agent.
     * Настройки DRM и политики ошибок, заданные раньше, переносятся на него.
     */
    @Synchronized
    private fun delegateFor(userAgent: String): DefaultMediaSourceFactory {
        if (userAgent == InnerTubeClient.USER_AGENT) return delegate
        return byUserAgent.getOrPut(userAgent) {
            DefaultMediaSourceFactory(dataSourceFactory(userAgent)).also { factory ->
                drmProvider?.let(factory::setDrmSessionManagerProvider)
                loadErrorPolicy?.let(factory::setLoadErrorHandlingPolicy)
            }
        }
    }

    private fun dataSourceFactory(userAgent: String): DefaultDataSource.Factory =
        DefaultDataSource.Factory(
            appContext,
            OkHttpDataSource.Factory(mediaHttp).setUserAgent(userAgent),
        )

    companion object {
        private const val TAG = "YtMediaSource"
        private const val AUDIO_PREFIX = "ytAudio|"

        /**
         * Клиент для медиапотоков: тот же DoH/SOCKS, но без общего
         * callTimeout и с увеличенными read/write-таймаутами 30 с (у
         * [AppHttp.client] read/write 15 с и callTimeout 30 с — они годятся
         * для коротких API-запросов, но не для длинного потока). Пул
         * соединений общий с [AppHttp.client]; сам [AppHttp.client] не меняется.
         */
        private val mediaHttp: OkHttpClient by lazy {
            // Для медиа нет общего callTimeout, а чтение/запись длиннее, чем
            // у обычных API-запросов: 15-секундный таймаут на живом потоке
            // мог давать ложные обрывы и буферизацию.
            AppHttp.client.newBuilder()
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .connectionPool(AppHttp.client.connectionPool)
                .build()
        }

        /** Ключ extras MediaMetadata с User-Agent InnerTube-клиента. */
        const val EXTRA_USER_AGENT = "ytUa"

        /** mediaId для элемента, которому нужен отдельный аудиопоток. */
        fun mediaIdWithAudio(audioUrl: String?): String =
            if (audioUrl.isNullOrBlank()) "" else AUDIO_PREFIX + audioUrl

        /** UA из extras элемента; пусто/нет — дефолтный UA приложения. */
        fun userAgentOf(mediaItem: MediaItem): String =
            mediaItem.mediaMetadata.extras
                ?.getString(EXTRA_USER_AGENT)
                ?.takeIf { it.isNotBlank() }
                ?: InnerTubeClient.USER_AGENT

        private fun audioUrl(mediaItem: MediaItem): String? {
            val id = mediaItem.mediaId
            if (!id.startsWith(AUDIO_PREFIX)) return null
            return id.removePrefix(AUDIO_PREFIX).takeIf { it.startsWith("http") }
        }
    }
}
