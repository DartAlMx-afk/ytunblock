package ru.ytunblock.app.updater

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import ru.ytunblock.app.BuildConfig
import ru.ytunblock.app.data.Storage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Апдейтер web-сборки: проверяет update.json на локальном сайте в домашней
 * сети, скачивает APK в filesDir/updates и отдаёт его системному установщику
 * через FileProvider.
 *
 * Сеть — обычный OkHttp напрямую (Proxy.NO_PROXY, системный DNS, без DoH и
 * SOCKS-фабрик): сервер обновлений живёт в LAN и не должен зависеть от обхода.
 */
object UpdateManager {

    private const val TAG = "YtuUpdate"
    private const val UPDATES_DIR = "updates"
    private const val APK_NAME = "ytunblock-update.apk"
    private const val PENDING_MARKER = "pending-install.json"
    private const val MIME_APK = "application/vnd.android.package-archive"
    private const val AUTO_CHECK_DELAY_MS = 1_500L

    private val main = Handler(Looper.getMainLooper())
    private val autoChecked = AtomicBoolean(false)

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
    private var downloading = false
    private var awaitingPermission = false

    // ------------------------------------------------------------ публичное API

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

        // 1. Уже скачанный APK: предлагаем установить без повторного скачивания.
        val pending = readPending(activity)
        val apk = updateFile(activity)
        if (pending != null && pending.versionCode > BuildConfig.VERSION_CODE) {
            if (apk.exists() && apk.length() > 0) {
                if (canInstall(activity)) {
                    promptInstall(activity, pending, apk)
                } else if (manual) {
                    awaitingPermission = true
                    requestInstallPermission(activity)
                }
                return
            }
            clearPending(activity)
        }

        // 2. Сетевая проверка update.json.
        val url = BuildConfig.UPDATE_URL
        if (url.isBlank()) {
            if (manual) toast(activity, "Проверка обновлений недоступна в этой сборке")
            return
        }
        check(url) { result ->
            if (activity.isFinishing || activity.isDestroyed) return@check
            result.onSuccess { info ->
                if (info == null) {
                    if (manual) toast(activity, "У вас последняя версия ${BuildConfig.VERSION_NAME}")
                } else if (manual || activity.hasWindowFocus()) {
                    // Авто-диалог не показываем, если пользователь уже ушёл
                    // из оболочки (Home, другой экран поверх).
                    showUpdateDialog(activity, info)
                }
            }.onFailure { error ->
                Log.w(TAG, "проверка обновлений не удалась: ${error.message ?: error.javaClass.simpleName}")
                if (manual) {
                    toast(
                        activity,
                        "Не удалось проверить обновления. Проверьте, что сайт обновлений " +
                            "запущен в локальной сети.",
                    )
                }
            }
        }
    }

    /**
     * Вызывается из WebShellActivity.onResume: если пользователь вернулся из
     * настроек разрешения на установку и разрешение появилось — запускаем
     * установщик уже скачанного APK. Повторно (без разрешения) не открываем
     * установщик и не зацикливаемся.
     */
    fun onActivityResumed(activity: Activity) {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        if (activity.isFinishing || activity.isDestroyed) return
        cleanupIfInstalled(activity)
        if (!awaitingPermission) return
        if (downloading || dialogShowing) return
        val pending = readPending(activity) ?: return
        val apk = updateFile(activity)
        if (!apk.exists() || apk.length() <= 0 || pending.versionCode <= BuildConfig.VERSION_CODE) {
            awaitingPermission = false
            clearPending(activity)
            return
        }
        if (!canInstall(activity)) return
        awaitingPermission = false
        launchInstaller(activity, apk)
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
            val info = UpdateInfo(
                versionName = versionName.ifBlank { versionCode.toString() },
                versionCode = versionCode,
                apkUrl = resolveUrl(url, rawApk),
                sha256 = cleanString(json, "sha256").lowercase().takeIf { it.isNotEmpty() },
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

    /** apkUrl может быть относительным — разрешаем от URL update.json. */
    private fun resolveUrl(base: String, ref: String): String {
        val resolved = try {
            URI(base).resolve(ref.replace(" ", "%20"))
        } catch (t: Throwable) {
            throw IOException("некорректный apkUrl: ${t.message}")
        }
        val scheme = resolved?.scheme?.lowercase(Locale.US)
        if (resolved == null || (scheme != "http" && scheme != "https")) {
            throw IOException("некорректный apkUrl")
        }
        return resolved.toString()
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
            .setOnDismissListener { dialogShowing = false }
            .show()
    }

    private fun promptInstall(activity: Activity, info: UpdateInfo, apk: File) {
        if (activity.isFinishing || activity.isDestroyed || dialogShowing) return
        dialogShowing = true
        AlertDialog.Builder(activity)
            .setTitle("Обновление ${info.versionName} скачано")
            .setMessage(
                "Установить обновление сейчас?\nТекущая версия: ${BuildConfig.VERSION_NAME}",
            )
            .setPositiveButton("Установить") { _, _ ->
                if (canInstall(activity)) {
                    launchInstaller(activity, apk)
                } else {
                    awaitingPermission = true
                    requestInstallPermission(activity)
                }
            }
            .setNegativeButton("Позже", null)
            .setOnDismissListener { dialogShowing = false }
            .show()
    }

    // ------------------------------------------------------------- скачивание

    private fun startDownload(activity: Activity, info: UpdateInfo) {
        if (downloading) return
        downloading = true
        val dir = File(activity.filesDir, UPDATES_DIR)
        val target = File(dir, APK_NAME)
        val tmp = File(dir, "$APK_NAME.part")
        val progress = DownloadProgressDialog(activity)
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
                val expected = info.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (expected != null) {
                    val actual = sha256(tmp)
                    if (!actual.equals(expected, ignoreCase = true)) {
                        tmp.delete()
                        throw ChecksumException("SHA-256 не совпала: $actual")
                    }
                }
                if (target.exists() && !target.delete()) throw IOException("не удалось заменить старый APK")
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                writePending(activity, info)
                Log.i(TAG, "обновление ${info.versionName} скачано: ${target.length()} байт")
                main.post {
                    progress.dismiss()
                    downloading = false
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (canInstall(activity)) {
                        launchInstaller(activity, target)
                    } else {
                        awaitingPermission = true
                        requestInstallPermission(activity)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "скачивание обновления не удалось: ${t.message ?: t.javaClass.simpleName}")
                runCatching { tmp.delete() }
                main.post {
                    progress.dismiss()
                    downloading = false
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    val message = if (t is ChecksumException) {
                        "Файл обновления повреждён: контрольная сумма не совпала"
                    } else {
                        "Не удалось скачать обновление. Проверьте соединение с сайтом обновлений."
                    }
                    toast(activity, message)
                }
            }
        }, "YtuUpdateDownload").start()
    }

    private class ChecksumException(message: String) : IOException(message)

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
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    // ---------------------------------------------------------------- установка

    private fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    private fun launchInstaller(activity: Activity, file: File) {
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
                put("sha256", info.sha256 ?: "")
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
            if (code <= 0 || apkUrl.isBlank()) return null
            UpdateInfo(
                versionName = json.optString("versionName", "").ifBlank { code.toString() },
                versionCode = code,
                apkUrl = apkUrl,
                sha256 = json.optString("sha256", "").takeIf { it.isNotBlank() },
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

    // ----------------------------------------------------------------- утилиты

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 Б"
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
        }
        return Storage.formatBytes(bytes)
    }

    private fun toast(activity: Activity, message: String) {
        runCatching { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }
    }

    /** Немодальный по смыслу прогресс: AlertDialog с горизонтальным ProgressBar. */
    private class DownloadProgressDialog(private val activity: Activity) {
        private var dialog: AlertDialog? = null
        private var bar: ProgressBar? = null
        private var label: TextView? = null
        private var title = ""

        fun show(title: String, indeterminate: Boolean) {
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
