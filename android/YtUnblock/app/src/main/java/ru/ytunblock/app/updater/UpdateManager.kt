package ru.ytunblock.app.updater

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.data.Storage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Апдейтер web-сборки: проверяет update.json на локальном сайте в домашней
 * сети, скачивает APK в filesDir/updates и отдаёт его системному установщику
 * через FileProvider.
 *
 * Сеть — обычный OkHttp напрямую (Proxy.NO_PROXY, системный DNS, без DoH и
 * SOCKS-фабрик): сервер обновлений живёт в LAN и не должен зависеть от обхода.
 *
 * Безопасность: sha256 в update.json обязателен, после скачивания APK
 * проверяется через PackageManager (пакет, versionCode, подпись) до запуска
 * установщика. Файловые операции идут в фоне, диалоги — только на main.
 */
object UpdateManager {

    private const val TAG = "YtuUpdate"
    private const val UPDATES_DIR = "updates"
    private const val APK_NAME = "ytunblock-update.apk"
    private const val PENDING_MARKER = "pending-install.json"
    private const val MIME_APK = "application/vnd.android.package-archive"
    private const val AUTO_CHECK_DELAY_MS = 1_500L
    private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")

    private val main = Handler(Looper.getMainLooper())
    private val autoChecked = AtomicBoolean(false)
    private val checkInFlight = AtomicBoolean(false)

    /** Один фоновый поток для файловых проверок pending/очистки (без I/O на main). */
    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "YtuUpdateIO").apply { isDaemon = true }
    }

    /** Короткие таймауты: при выключенном сайте проверка не должна висеть. */
    private val checkClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    // Флаги живут на главном потоке (checkAndPrompt всегда приводит туда вызов).
    private var dialogShowing = false
    private var dialogActivity: WeakReference<Activity>? = null
    private var downloading = false
    private var awaitingPermission = false
    private var activeProgress: DownloadProgressDialog? = null

    // ------------------------------------------------------------ публичное API

    /**
     * Регистрирует lifecycle-callback: при уничтожении Activity закрываем
     * её ProgressDialog и сбрасываем флаги диалогов, чтобы не держать утечку.
     */
    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) = handleActivityDestroyed(activity)
        })
    }

    /**
     * Автопроверка при старте оболочки: один раз за процесс, в фоне и только
     * если activity на переднем плане. Ошибки — молча в лог.
     */
    fun autoCheck(activity: Activity) {
        if (BuildConfig.UPDATE_URL.isBlank()) return
        if (!autoChecked.compareAndSet(false, true)) return
        main.postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            checkAndPrompt(activity, manual = false)
        }, AUTO_CHECK_DELAY_MS)
    }

    /**
     * Проверить обновление и показать диалог, если оно есть.
     *
     * @param manual true — ручная проверка («Проверить обновления» в меню):
     *        сообщаем тостами об ошибке и об отсутствии обновлений.
     *        false — авто-проверка: ошибки только в лог, без диалогов.
     */
    fun checkAndPrompt(activity: Activity, manual: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { checkAndPrompt(activity, manual) }
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        if (downloading) {
            if (manual) toast(activity, "Обновление уже скачивается…")
            return
        }
        if (dialogShowing) return
        // Авто-диалог не показываем, если окно не в фокусе (поверх идут
        // системные установщики, настройки разрешений и т.п.).
        if (!manual && !activity.hasWindowFocus()) return
        // Повторные нажатия не плодят потоки/диалоги.
        if (!checkInFlight.compareAndSet(false, true)) {
            if (manual) toast(activity, "Проверка обновлений уже идёт…")
            return
        }

        val appContext = activity.applicationContext
        val activityRef = WeakReference(activity)
        val url = BuildConfig.UPDATE_URL
        Thread({
            try {
                // 1. Уже скачанный APK: проверяем целостность/подпись в фоне
                //    и предлагаем установить без повторного скачивания.
                val pending = readPending(appContext)
                val apk = updateFile(appContext)
                var readyPending: UpdateInfo? = null
                if (pending != null) {
                    if (pending.versionCode <= BuildConfig.VERSION_CODE) {
                        clearPending(appContext)
                    } else if (apk.exists() && apk.length() > 0) {
                        val check = runCatching {
                            val actual = sha256(apk)
                            if (!actual.equals(pending.sha256, ignoreCase = true)) {
                                throw ChecksumException("SHA-256 не совпала: $actual")
                            }
                            verifyApk(appContext, apk, pending)
                        }
                        if (check.isSuccess) {
                            readyPending = pending
                        } else {
                            Log.w(
                                TAG,
                                "сохранённое обновление не прошло проверку: " +
                                    (check.exceptionOrNull()?.message ?: "ошибка"),
                            )
                            clearPending(appContext)
                        }
                    } else {
                        clearPending(appContext)
                    }
                }
                if (readyPending != null) {
                    val info = readyPending
                    main.post {
                        checkInFlight.set(false)
                        val act = activityRef.get()
                        if (act == null || act.isFinishing || act.isDestroyed) return@post
                        if (canInstall(act)) {
                            promptInstall(act, info, apk)
                        } else if (manual) {
                            awaitingPermission = true
                            requestInstallPermission(act)
                        }
                    }
                    return@Thread
                }

                // 2. Сетевая проверка update.json.
                if (url.isBlank()) {
                    main.post {
                        checkInFlight.set(false)
                        val act = activityRef.get()
                        if (act != null && !act.isFinishing && !act.isDestroyed && manual) {
                            toast(act, "Проверка обновлений недоступна в этой сборке")
                        }
                    }
                    return@Thread
                }
                val result = runCatching { fetchUpdate(url) }
                main.post {
                    checkInFlight.set(false)
                    val act = activityRef.get()
                    if (act == null || act.isFinishing || act.isDestroyed) return@post
                    result.onSuccess { info ->
                        if (info == null) {
                            if (manual) {
                                toast(act, "У вас последняя версия ${BuildConfig.VERSION_NAME}")
                            }
                        } else if (manual || act.hasWindowFocus()) {
                            // Авто-диалог не показываем, если пользователь уже ушёл
                            // из оболочки (Home, другой экран поверх).
                            showUpdateDialog(act, info)
                        }
                    }.onFailure { error ->
                        Log.w(
                            TAG,
                            "проверка обновлений не удалась: " +
                                (error.message ?: error.javaClass.simpleName),
                        )
                        if (manual) {
                            toast(
                                act,
                                "Не удалось проверить обновления. Проверьте, что сайт обновлений " +
                                    "запущен в локальной сети.",
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                checkInFlight.set(false)
                Log.w(TAG, "проверка обновлений: ${t.message ?: t.javaClass.simpleName}")
                main.post {
                    val act = activityRef.get()
                    if (act != null && !act.isFinishing && !act.isDestroyed && manual) {
                        toast(
                            act,
                            "Не удалось проверить обновления. Проверьте, что сайт обновлений " +
                                "запущен в локальной сети.",
                        )
                    }
                }
            }
        }, "YtuUpdateCheck").start()
    }

    /**
     * Вызывается из WebShellActivity.onResume: если пользователь вернулся из
     * настроек разрешения на установку и разрешение появилось — запускаем
     * установщик уже скачанного APK. Повторно (без разрешения) не открываем
     * установщик и не зацикливаемся. Файловые проверки — в фоне.
     */
    fun onActivityResumed(activity: Activity) {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        if (activity.isFinishing || activity.isDestroyed) return
        val appContext = activity.applicationContext
        val activityRef = WeakReference(activity)
        val checkPermission = awaitingPermission && !downloading && !dialogShowing
        io.execute {
            cleanupIfInstalled(appContext)
            if (!checkPermission) return@execute
            val pending = readPending(appContext)
            val apk = updateFile(appContext)
            if (pending == null || pending.versionCode <= BuildConfig.VERSION_CODE) {
                if (pending != null) clearPending(appContext)
                main.post { awaitingPermission = false }
                return@execute
            }
            if (!apk.exists() || apk.length() <= 0) {
                clearPending(appContext)
                main.post { awaitingPermission = false }
                return@execute
            }
            val check = runCatching {
                val actual = sha256(apk)
                if (!actual.equals(pending.sha256, ignoreCase = true)) {
                    throw ChecksumException("SHA-256 не совпала: $actual")
                }
                verifyApk(appContext, apk, pending)
            }
            if (check.isFailure) {
                Log.w(
                    TAG,
                    "сохранённый APK не прошёл проверку: " +
                        (check.exceptionOrNull()?.message ?: "ошибка"),
                )
                clearPending(appContext)
                main.post { awaitingPermission = false }
                return@execute
            }
            main.post {
                val act = activityRef.get()
                if (act == null || act.isFinishing || act.isDestroyed) return@post
                if (!awaitingPermission || downloading || dialogShowing) return@post
                if (!canInstall(act)) return@post
                awaitingPermission = false
                launchInstaller(act, apk)
            }
        }
    }

    /**
     * Сетевая проверка update.json в фоне. [callback] вызывается на главном
     * потоке: Result.success(UpdateInfo) — есть более новая версия;
     * Result.success(null) — версия последняя; Result.failure — сеть/сервер/JSON.
     */
    fun check(url: String, callback: (Result<UpdateInfo?>) -> Unit) {
        Thread({
            val result = runCatching { fetchUpdate(url) }
            main.post { callback(result) }
        }, "YtuUpdateCheck").start()
    }

    // -------------------------------------------------------------- проверка

    private fun fetchUpdate(url: String): UpdateInfo? {
        val uri = try {
            URI(url)
        } catch (t: Throwable) {
            throw IOException("некорректный адрес обновлений")
        }
        val scheme = uri.scheme?.lowercase(Locale.US)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            throw IOException("некорректный адрес обновлений")
        }
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "YtUnblock/${BuildConfig.VERSION_NAME}")
            .get()
            .build()
        checkClient.newCall(request).execute().use { response ->
            if (response.code != 200) throw IOException("HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            val json = JSONObject(body)
            val versionCode = json.optInt("versionCode", 0)
            val versionName = cleanString(json, "versionName")
            val rawApk = cleanString(json, "apkUrl")
            if (versionCode <= 0 || rawApk.isEmpty()) {
                throw IOException("в update.json нет versionCode/apkUrl")
            }
            val sha = cleanString(json, "sha256").lowercase(Locale.US)
            if (!SHA256_PATTERN.matches(sha)) {
                throw IOException("в update.json нет корректного sha256")
            }
            val info = UpdateInfo(
                versionName = versionName.ifBlank { versionCode.toString() },
                versionCode = versionCode,
                apkUrl = resolveUrl(url, rawApk),
                sha256 = sha,
                size = json.optLong("size", 0L).coerceAtLeast(0L),
                notes = notesOf(json),
            )
            return if (info.versionCode > BuildConfig.VERSION_CODE) info else null
        }
    }

    private fun cleanString(json: JSONObject, key: String): String {
        val value = json.optString(key, "").trim()
        return if (value == "null") "" else value
    }

    /**
     * apkUrl может быть относительным — разрешаем от URL update.json, но
     * только http/https; относительный путь обязан остаться на том же
     * хосте/порту/схеме, что и update.json (никаких file:// и чужих схем).
     */
    private fun resolveUrl(base: String, ref: String): String {
        val baseUri = try {
            URI(base)
        } catch (t: Throwable) {
            throw IOException("некорректный адрес обновлений")
        }
        val baseScheme = baseUri.scheme?.lowercase(Locale.US)
        if ((baseScheme != "http" && baseScheme != "https") || baseUri.host.isNullOrBlank()) {
            throw IOException("некорректный адрес обновлений")
        }
        val refUri = try {
            URI(ref.replace(" ", "%20"))
        } catch (t: Throwable) {
            throw IOException("некорректный apkUrl: ${t.message}")
        }
        val resolved = try {
            if (refUri.isAbsolute) refUri else baseUri.resolve(refUri)
        } catch (t: Throwable) {
            throw IOException("некорректный apkUrl: ${t.message}")
        }
        val scheme = resolved.scheme?.lowercase(Locale.US)
        if ((scheme != "http" && scheme != "https") || resolved.host.isNullOrBlank()) {
            throw IOException("некорректный apkUrl")
        }
        if (!refUri.isAbsolute) {
            if (scheme != baseScheme ||
                !resolved.host.equals(baseUri.host, ignoreCase = true) ||
                effectivePort(resolved) != effectivePort(baseUri)
            ) {
                throw IOException("apkUrl должен быть с того же сервера, что update.json")
            }
        }
        return resolved.toString()
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    /** notes — строка или массив строк. */
    private fun notesOf(json: JSONObject): String? {
        val raw = json.opt("notes") ?: return null
        val text = when (raw) {
            is JSONArray -> (0 until raw.length())
                .mapNotNull { index ->
                    raw.optString(index, "").trim().takeIf { it.isNotEmpty() && it != "null" }
                }
                .joinToString("\n")

            is String -> raw
            JSONObject.NULL -> ""
            else -> raw.toString()
        }
        return text.trim().takeIf { it.isNotEmpty() }
    }

    // --------------------------------------------------------------- диалоги

    private fun showUpdateDialog(activity: Activity, info: UpdateInfo) {
        if (activity.isFinishing || activity.isDestroyed || dialogShowing) return
        dialogShowing = true
        dialogActivity = WeakReference(activity)
        val message = buildString {
            info.notes?.takeIf { it.isNotBlank() }?.let { append(it.trim()).append("\n\n") }
            if (info.size > 0) append("Размер: ").append(formatSize(info.size)).append('\n')
            append("Текущая версия: ").append(BuildConfig.VERSION_NAME)
        }
        AlertDialog.Builder(activity)
            .setTitle("Доступно обновление ${info.versionName}")
            .setMessage(message)
            .setPositiveButton("Скачать и установить") { _, _ -> startDownload(activity, info) }
            .setNegativeButton("Позже", null)
            .setOnDismissListener {
                dialogShowing = false
                dialogActivity = null
            }
            .show()
    }

    private fun promptInstall(activity: Activity, info: UpdateInfo, apk: File) {
        if (activity.isFinishing || activity.isDestroyed || dialogShowing) return
        dialogShowing = true
        dialogActivity = WeakReference(activity)
        AlertDialog.Builder(activity)
            .setTitle("Обновление ${info.versionName} скачано")
            .setMessage(
                "Установить обновление сейчас?\nТекущая версия: ${BuildConfig.VERSION_NAME}",
            )
            .setPositiveButton("Установить") { _, _ ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    if (canInstall(activity)) {
                        launchInstaller(activity, apk)
                    } else {
                        awaitingPermission = true
                        requestInstallPermission(activity)
                    }
                }
            }
            .setNegativeButton("Позже", null)
            .setOnDismissListener {
                dialogShowing = false
                dialogActivity = null
            }
            .show()
    }

    // ------------------------------------------------------------- скачивание

    private fun startDownload(activity: Activity, info: UpdateInfo) {
        if (downloading) return
        if (activity.isFinishing || activity.isDestroyed) return
        downloading = true
        val appContext = activity.applicationContext
        val activityRef = WeakReference(activity)
        val dir = File(appContext.filesDir, UPDATES_DIR)
        val target = File(dir, APK_NAME)
        val tmp = File(dir, "$APK_NAME.part")
        val progress = DownloadProgressDialog(activity)
        activeProgress = progress
        progress.show("Скачивание обновления ${info.versionName}…", indeterminate = info.size <= 0)

        Thread({
            var lastPercent = -1
            var lastPostAt = 0L
            try {
                if (!dir.exists() && !dir.mkdirs()) throw IOException("нет папки updates")
                val request = Request.Builder()
                    .url(info.apkUrl)
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", "YtUnblock/${BuildConfig.VERSION_NAME}")
                    .get()
                    .build()
                downloadClient.newCall(request).execute().use { response ->
                    if (response.code != 200) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("пустой ответ")
                    val total = body.contentLength().takeIf { it > 0 } ?: info.size
                    tmp.delete()
                    body.byteStream().use { input ->
                        FileOutputStream(tmp).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            var received = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                received += read
                                if (total > 0) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastPostAt > 120 || received >= total) {
                                        val percent = ((received * 100) / total).toInt().coerceIn(0, 100)
                                        if (percent != lastPercent) {
                                            lastPercent = percent
                                            lastPostAt = now
                                            main.post { progress.update(percent) }
                                        }
                                    }
                                }
                            }
                            out.flush()
                            out.fd.sync()
                        }
                    }
                }
                // Контрольная сумма обязательна и проверяется до любых проверок APK.
                val actual = sha256(tmp)
                if (!actual.equals(info.sha256, ignoreCase = true)) {
                    tmp.delete()
                    throw ChecksumException("SHA-256 не совпала: $actual")
                }
                // Пакет, версия и подпись APK должны совпасть с ожидаемыми.
                verifyApk(appContext, tmp, info)
                if (target.exists() && !target.delete()) throw IOException("не удалось заменить старый APK")
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                writePending(appContext, info)
                Log.i(TAG, "обновление ${info.versionName} скачано и проверено: ${target.length()} байт")
                main.post {
                    progress.dismiss()
                    if (activeProgress === progress) activeProgress = null
                    downloading = false
                    val act = activityRef.get()
                    if (act == null || act.isFinishing || act.isDestroyed) return@post
                    if (canInstall(act)) {
                        launchInstaller(act, target)
                    } else {
                        awaitingPermission = true
                        requestInstallPermission(act)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "скачивание обновления не удалось: ${t.message ?: t.javaClass.simpleName}")
                runCatching { tmp.delete() }
                main.post {
                    progress.dismiss()
                    if (activeProgress === progress) activeProgress = null
                    downloading = false
                    val act = activityRef.get()
                    if (act == null || act.isFinishing || act.isDestroyed) return@post
                    val message = when (t) {
                        is ChecksumException ->
                            "Файл обновления повреждён: контрольная сумма не совпала"

                        is ApkVerificationException ->
                            "Обновление не прошло проверку: ${t.message ?: "неверный APK"}"

                        else ->
                            "Не удалось скачать обновление. Проверьте соединение с сайтом обновлений."
                    }
                    toast(act, message)
                }
            }
        }, "YtuUpdateDownload").start()
    }

    private class ChecksumException(message: String) : IOException(message)

    private class ApkVerificationException(message: String) : IOException(message)

    /**
     * Проверка скачанного APK до установки: тот же пакет, versionCode ровно
     * из update.json (и больше установленного), подпись совпадает с подписью
     * установленного приложения. Бросает [ApkVerificationException].
     */
    private fun verifyApk(context: Context, apk: File, expected: UpdateInfo) {
        val pm = context.packageManager
        val path = apk.absolutePath
        val archive = readArchivePackage(pm, path)
            ?: throw ApkVerificationException("APK повреждён или не является приложением")
        if (archive.packageName != context.packageName) {
            throw ApkVerificationException("чужой пакет ${archive.packageName}")
        }
        val apkCode = PackageInfoCompat.getLongVersionCode(archive)
        if (apkCode <= BuildConfig.VERSION_CODE.toLong()) {
            throw ApkVerificationException("версия APK $apkCode не новее установленной")
        }
        if (apkCode != expected.versionCode.toLong()) {
            throw ApkVerificationException(
                "версия APK $apkCode не совпадает с update.json (${expected.versionCode})",
            )
        }
        val archiveCerts = certDigests(archive)
        if (archiveCerts.isEmpty()) {
            throw ApkVerificationException("не удалось проверить подпись APK")
        }
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull() ?: throw ApkVerificationException("не удалось проверить подпись установленного приложения")
        val installedCerts = certDigests(installed)
        if (installedCerts.isEmpty()) {
            throw ApkVerificationException("не удалось проверить подпись установленного приложения")
        }
        if (archiveCerts != installedCerts) {
            throw ApkVerificationException("подпись APK не совпадает с установленным приложением")
        }
    }

    private fun readArchivePackage(pm: PackageManager, path: String): PackageInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        }
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(path, flags) ?: return null
        // На API 26–27 подписи архива читаются после подстановки sourceDir.
        val appInfo = info.applicationInfo ?: return info
        appInfo.sourceDir = path
        appInfo.publicSourceDir = path
        @Suppress("DEPRECATION")
        return pm.getPackageArchiveInfo(path, flags) ?: info
    }

    /** SHA-256 сертификатов подписи (hex-строки); пусто — подписей нет. */
    private fun certDigests(info: PackageInfo): Set<String> {
        val result = HashSet<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val history = info.signingInfo?.signingCertificateHistory
            if (history != null) {
                for (signature in history) {
                    if (signature != null) {
                        result.add(
                            hex(MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())),
                        )
                    }
                }
            }
        }
        if (result.isEmpty()) {
            @Suppress("DEPRECATION")
            val signatures = info.signatures
            if (signatures != null) {
                for (signature in signatures) {
                    if (signature != null) {
                        result.add(
                            hex(MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())),
                        )
                    }
                }
            }
        }
        return result
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.US, "%02x", it) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    // ---------------------------------------------------------------- установка

    private fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    private fun launchInstaller(activity: Activity, file: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, MIME_APK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "не удалось запустить установщик: ${t.message ?: t.javaClass.simpleName}")
            toast(activity, "Не удалось открыть установщик обновления")
        }
    }

    private fun requestInstallPermission(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        toast(
            activity,
            "Разрешите установку из этого источника и нажмите «Проверить обновления» ещё раз",
        )
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}"),
        )
        try {
            activity.startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "не удалось открыть настройки разрешения: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------ файлы и маркер

    private fun updatesDir(context: Context): File = File(context.filesDir, UPDATES_DIR)

    private fun updateFile(context: Context): File = File(updatesDir(context), APK_NAME)

    private fun markerFile(context: Context): File = File(updatesDir(context), PENDING_MARKER)

    private fun writePending(context: Context, info: UpdateInfo) {
        runCatching {
            val dir = updatesDir(context)
            if (!dir.exists()) dir.mkdirs()
            val json = JSONObject().apply {
                put("versionName", info.versionName)
                put("versionCode", info.versionCode)
                put("apkUrl", info.apkUrl)
                put("sha256", info.sha256)
                put("size", info.size)
                put("notes", info.notes ?: "")
            }
            markerFile(context).writeText(json.toString())
        }.onFailure { Log.w(TAG, "не удалось сохранить маркер обновления: ${it.message}") }
    }

    private fun readPending(context: Context): UpdateInfo? {
        val file = markerFile(context)
        if (!file.exists()) return null
        return runCatching {
            val json = JSONObject(file.readText())
            val code = json.optInt("versionCode", 0)
            val apkUrl = json.optString("apkUrl", "")
            val sha = json.optString("sha256", "").trim().lowercase(Locale.US)
            // Старые маркеры без валидного sha256 больше не принимаем.
            if (code <= 0 || apkUrl.isBlank() || !SHA256_PATTERN.matches(sha)) return null
            UpdateInfo(
                versionName = json.optString("versionName", "").ifBlank { code.toString() },
                versionCode = code,
                apkUrl = apkUrl,
                sha256 = sha,
                size = json.optLong("size", 0L),
                notes = json.optString("notes", "").takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }

    private fun clearPending(context: Context) {
        runCatching { markerFile(context).delete() }
        runCatching { updateFile(context).delete() }
    }

    /** После успешного обновления старый APK и маркер больше не нужны. */
    private fun cleanupIfInstalled(context: Context) {
        val pending = readPending(context)
        if (pending == null) {
            runCatching { updateFile(context).takeIf { it.exists() }?.delete() }
            return
        }
        if (pending.versionCode <= BuildConfig.VERSION_CODE) clearPending(context)
    }

    private fun handleActivityDestroyed(activity: Activity) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { handleActivityDestroyed(activity) }
            return
        }
        if (dialogActivity?.get() === activity) {
            dialogShowing = false
            dialogActivity = null
        }
        val dialog = activeProgress
        if (dialog != null && dialog.owns(activity)) {
            dialog.dismiss()
            activeProgress = null
        }
    }

    // ----------------------------------------------------------------- утилиты

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 Б"
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
        }
        return Storage.formatBytes(bytes)
    }

    private fun toast(activity: Activity, message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }
    }

    /** Немодальный по смыслу прогресс: AlertDialog с горизонтальным ProgressBar. */
    private class DownloadProgressDialog(activity: Activity) {
        private val activityRef = WeakReference(activity)
        private var dialog: AlertDialog? = null
        private var bar: ProgressBar? = null
        private var label: TextView? = null
        private var title = ""

        fun owns(activity: Activity): Boolean = activityRef.get() === activity

        fun show(title: String, indeterminate: Boolean) {
            val activity = activityRef.get() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            this.title = title
            val density = activity.resources.displayMetrics.density
            val pad = (20 * density).toInt()
            val gap = (12 * density).toInt()
            val layout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, gap, pad, 0)
            }
            label = TextView(activity).apply {
                text = title
                textSize = 14f
            }
            bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                isIndeterminate = indeterminate
                progressTintList = android.content.res.ColorStateList.valueOf(0xFFFF0033.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = gap }
            }
            layout.addView(label)
            layout.addView(bar)
            dialog = AlertDialog.Builder(activity)
                .setTitle("Обновление")
                .setView(layout)
                .setCancelable(false)
                .show()
        }

        fun update(percent: Int) {
            val activity = activityRef.get() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            val p = percent.coerceIn(0, 100)
            val b = bar ?: return
            if (b.isIndeterminate) b.isIndeterminate = false
            b.progress = p
            label?.text = "$title $p%"
        }

        fun dismiss() {
            runCatching { dialog?.dismiss() }
            dialog = null
            bar = null
            label = null
        }
    }
}
