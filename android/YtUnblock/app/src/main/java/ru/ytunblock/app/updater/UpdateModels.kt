package ru.ytunblock.app.updater

/** Описание обновления из update.json на локальном сайте обновлений. */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val sha256: String?,
    val size: Long,
    val notes: String?,
)
