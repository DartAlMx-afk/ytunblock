package ru.ytunblock.app.updater

/** Описание обновления из update.json на локальном сайте обновлений. */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    /** Обязательный SHA-256 APK (64 hex-символа). */
    val sha256: String,
    val size: Long,
    val notes: String?,
)
