package ru.ytunblock.app.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONTokener
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.net.Auth
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons

/**
 * Извлечение cookies из WebView.
 *
 * CookieManager — единственный надёжный способ получить HttpOnly-cookies
 * (`SID`, `HSID`, `SAPISID`): из JavaScript они не видны, а именно они нужны
 * для `SAPISIDHASH`. После входа Google кладёт их на `.youtube.com`
 * и `.google.com`, поэтому забираем оба домена и склеиваем.
 */
object WebLogin {

    const val START_URL =
        "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fwww.youtube.com%2F"

    /** Десктопный Chrome без пометки `wv`: Google относится к такому UA терпимее. */
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/157.0.0.0 Safari/537.36"

    private const val TAG = "YtLogin"
    private const val YOUTUBE_URL = "https://www.youtube.com"
    private const val GOOGLE_ACCOUNTS_URL = "https://accounts.google.com"

    /** Аналитика и служебные cookie, которые не нужны запросам YouTube. */
    private val SERVICE_PREFIXES = listOf("_ga", "_gid", "_gat", "_gcl", "__ut", "OTZ", "AEC")

    /**
     * Собирает строку для заголовка `Cookie:`. Домены youtube и accounts
     * объединяются, дубликаты по имени схлопываются (первое значение — youtube).
     */
    fun collect(): String {
        val manager = CookieManager.getInstance()
        val youtube = runCatching { manager.getCookie(YOUTUBE_URL) }.getOrNull().orEmpty()
        val google = runCatching { manager.getCookie(GOOGLE_ACCOUNTS_URL) }.getOrNull().orEmpty()
        return merge(youtube, google)
    }

    /** Только cookies указанного URL — используется для самопроверки на example.com. */
    fun rawCookieFor(url: String): String =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()

    internal fun merge(vararg headers: String): String {
        val result = LinkedHashMap<String, String>()
        headers.forEach { header ->
            header.split(';').forEach { chunk ->
                val item = chunk.trim()
                val index = item.indexOf('=')
                if (index <= 0) return@forEach
                val name = item.substring(0, index).trim()
                val value = item.substring(index + 1).trim()
                if (name.isEmpty() || value.isEmpty()) return@forEach
                if (isServiceCookie(name)) return@forEach
                result.putIfAbsent(name, value)
            }
        }
        return result.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun isServiceCookie(name: String): Boolean =
        SERVICE_PREFIXES.any { name.startsWith(it, ignoreCase = true) }

    /** Есть ли в cookies данные входа: SID / SAPISID / __Secure-3PAPISID. */
    fun hasLoginCookie(header: String): Boolean {
        if (Auth.hasAuth(header)) return true
        return header.split(';').any { chunk ->
            val name = chunk.trim().substringBefore('=').trim()
            name == "SID" || name == "__Secure-3PSID" || name == "__Secure-1PSID"
        }
    }

    fun isYoutube(url: String?): Boolean {
        val host = hostOf(url) ?: return false
        return host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be"
    }

    fun isGoogleAccounts(url: String?): Boolean {
        val host = hostOf(url) ?: return false
        return host == "accounts.google.com" || host.endsWith(".accounts.google.com")
    }

    private fun hostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
    }

    /**
     * Признаки блокировки входа во встроенном браузере. Возвращаем точный текст,
     * который показал Google, чтобы объяснить пользователю причину.
     */
    fun blockReason(pageText: String): String? {
        val lower = pageText.lowercase()
        val markers = listOf(
            "this browser or app may not be secure",
            "этот браузер или приложение может быть небезопасным",
            "couldn't sign you in",
            "не удалось войти",
            "браузер может быть небезопасным",
            "browser may not be secure",
        )
        return markers.firstOrNull { lower.contains(it) }
    }

    fun log(message: String) = Log.i(TAG, message)
}

/**
 * Вход через Google во встроенном WebView.
 *
 * [startUrl] подменяет стартовую страницу — нужен только для проверки
 * извлечения cookies на доступном сайте. В обычном режиме открывается
 * страница входа Google.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginWebViewScreen(
    startUrl: String?,
    onDone: (String) -> Unit,
    onCancel: () -> Unit,
    onManual: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val testMode = startUrl != null && startUrl != WebLogin.START_URL
    val url = startUrl ?: WebLogin.START_URL

    var progress by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    var blocked by remember { mutableStateOf<String?>(null) }
    var probe by remember { mutableStateOf<String?>(null) }
    var extracting by remember { mutableStateOf(false) }
    var autoTried by remember { mutableStateOf(false) }

    val webView = remember {
        WebView(context).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = WebLogin.DESKTOP_UA
                loadWithOverviewMode = true
                useWideViewPort = true
                builtInZoomControls = false
                displayZoomControls = false
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            setBackgroundColor(android.graphics.Color.WHITE)
        }
    }

    /** Забирает cookies и решает, можно ли закрывать экран. */
    fun finishLogin(auto: Boolean) {
        if (extracting) return
        extracting = true
        message = null
        scope.launch {
            delay(if (auto) 700 else 0)
            val header = WebLogin.collect()
            WebLogin.log("cookies собрано: ${header.length} символов, вход=${WebLogin.hasLoginCookie(header)}")
            extracting = false
            if (WebLogin.hasLoginCookie(header)) {
                CookieManager.getInstance().flush()
                onDone(header)
            } else {
                autoTried = true
                message = if (auto) {
                    "Вход ещё не выполнен. Завершите вход и нажмите «Готово»."
                } else {
                    "Вход не выполнен, попробуйте ещё раз: cookies SID/SAPISID не найдены."
                }
            }
        }
    }

    /** Проверка механизма на стороннем сайте: ставим cookie из JS и читаем CookieManager. */
    fun runProbe(target: String) {
        webView.evaluateJavascript("document.cookie='ytunblock_probe=1;path=/;SameSite=Lax';") {
            val raw = WebLogin.rawCookieFor(target)
            WebLogin.log("probe [$target] -> $raw")
            probe = if (raw.contains("ytunblock_probe=1")) {
                "CookieManager вернул cookie: ytunblock_probe=1. Извлечение работает."
            } else if (raw.isNotBlank()) {
                "CookieManager вернул ${raw.split(';').size} cookie, но без тестовой. Извлечение работает."
            } else {
                "CookieManager вернул пустой список — сайт не поставил cookie."
            }
        }
    }

    DisposableEffect(webView) {
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                loading = true
                message = null
                blocked = null
            }

            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                loading = false
                if (view == null || finishedUrl == null) return
                CookieManager.getInstance().flush()

                // Текст страницы: ищем признаки блокировки Google.
                view.evaluateJavascript(
                    "(function(){try{return document.body?document.body.innerText.slice(0,6000):''}catch(e){return ''}})()",
                ) { raw ->
                    val text = decodeJsString(raw)
                    WebLogin.blockReason(text)?.let { reason ->
                        blocked = reason
                        WebLogin.log("похоже на блокировку: $reason")
                    }
                }

                if (testMode) {
                    if (!autoTried) {
                        autoTried = true
                        if (finishedUrl.startsWith("http", ignoreCase = true)) runProbe(finishedUrl)
                    }
                    return
                }
                // После входа Google возвращает на youtube.com — забираем cookies сами.
                if (WebLogin.isYoutube(finishedUrl) && !autoTried) {
                    autoTried = true
                    finishLogin(auto = true)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    loading = false
                    message = "Сеть недоступна: ${error?.description ?: "не удалось открыть страницу"}. " +
                        "Проверьте интернет или включите обход."
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress = newProgress
            }
        }
        webView.loadUrl(url)
        onDispose {
            runCatching { webView.stopLoading() }
            runCatching { webView.destroy() }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopAppBar(
            title = {
                Column {
                    Text("Вход через Google", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (testMode) "Проверка извлечения cookies" else "Аккаунт YouTube",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = onCancel) {
                    Icon(
                        AppIcons.Close,
                        contentDescription = "Закрыть",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                if (loading) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(end = 14.dp)
                            .size(18.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
            ),
        )

        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = Accent,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.White),
        ) {
            AndroidView(
                factory = { webView },
                modifier = Modifier.fillMaxSize(),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            blocked?.let { reason ->
                Text(
                    "Google заблокировал вход из встроенного браузера",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "Признак: «$reason». Это ограничение Google для WebView, а не ошибка приложения. " +
                        "Войдите в обычном браузере на компьютере или телефоне и вставьте cookies вручную.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onManual) {
                    Icon(AppIcons.Lock, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Вставить cookies вручную", color = Accent)
                }
                Spacer(Modifier.height(4.dp))
            }

            message?.let { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(6.dp))
            }

            probe?.let { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF6FD08C),
                )
                Spacer(Modifier.height(6.dp))
            }

            Text(
                if (testMode) {
                    "Тестовый режим: экран только показывает, что CookieManager возвращает cookies."
                } else {
                    "Войдите в аккаунт Google. Пароль вводится на странице Google и приложению не передаётся."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) { Text("Отмена") }
                Button(
                    onClick = { if (testMode) runProbe(url) else finishLogin(auto = false) },
                    enabled = !extracting && !loading,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (extracting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Проверяем…")
                    } else {
                        Text(if (testMode) "Проверить cookies" else "Готово")
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Ручная вставка cookies остаётся в настройках, если вход через Google недоступен.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** evaluateJavascript отдаёт JSON-строку: раскодируем её в обычный текст. */
private fun decodeJsString(raw: String?): String {
    if (raw.isNullOrBlank() || raw == "null") return ""
    return runCatching {
        when (val value = JSONTokener(raw).nextValue()) {
            is String -> value
            else -> value.toString()
        }
    }.getOrDefault("")
}

/** Проверка, что вход в аккаунт действительно сохранён (для настроек/тестов). */
fun cookiesLookSignedIn(raw: String): Boolean = Cookies.isSignedIn(raw) || WebLogin.hasLoginCookie(raw)
