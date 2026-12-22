package ru.ytunblock.app.data

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors

private const val TAG = "JsonStorage"

internal object JsonStorage {
    /**
     * Запись JSON — на одном фоновом потоке. Несколько правок подряд
     * схлопываются в последний снимок (coalescing), поэтому быстрые серии
     * add/update/remove не пишут диск на каждое изменение, а порядок записи
     * сохраняется. Чтение всегда идёт из StateFlow репозитория (синхронно).
     */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "JsonStorage").apply { isDaemon = true }
    }
    private val lock = Any()
    private val pending = HashMap<String, Pair<File, JSONArray>>()

    fun readArray(file: File): JSONArray = try {
        if (file.exists()) JSONArray(file.readText()) else JSONArray()
    } catch (t: Throwable) {
        Log.w(TAG, "Не удалось прочитать ${file.name}", t)
        JSONArray()
    }

    fun writeArray(file: File, array: JSONArray) {
        val key = file.absolutePath
        val snapshot = try {
            JSONArray(array.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось сериализовать ${file.name}", t)
            return
        }
        val startWorker = synchronized(lock) {
            val alreadyQueued = pending.containsKey(key)
            pending[key] = file to snapshot
            !alreadyQueued
        }
        if (startWorker) {
            executor.execute { drain(key) }
        }
    }

    private fun drain(key: String) {
        while (true) {
            val next = synchronized(lock) { pending.remove(key) } ?: return
            writeArraySync(next.first, next.second)
        }
    }

    private fun writeArraySync(file: File, array: JSONArray) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(array.toString())
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось сохранить ${file.name}", t)
        }
    }
}

class DeferredRepository(file: File) {

    private val storage = file
    private val _items = MutableStateFlow<List<DeferredItem>>(emptyList())
    val items: StateFlow<List<DeferredItem>> = _items.asStateFlow()

    init {
        val array = JsonStorage.readArray(storage)
        _items.value = buildList {
            for (i in 0 until array.length()) {
                runCatching { add(DeferredItem.fromJson(array.getJSONObject(i))) }
            }
        }.distinctBy { it.id }.sortedByDescending { it.addedAt }
    }

    @Synchronized
    fun add(item: DeferredItem) {
        val current = _items.value
        if (current.any { it.id == item.id }) return
        _items.value = (listOf(item) + current).sortedByDescending { it.addedAt }
        persist()
    }

    @Synchronized
    fun remove(id: String) {
        val next = _items.value.filterNot { it.id == id }
        if (next.size == _items.value.size) return
        _items.value = next
        persist()
    }

    @Synchronized
    fun clear() {
        _items.value = emptyList()
        persist()
    }

    fun contains(id: String): Boolean = _items.value.any { it.id == id }

    private fun persist() {
        val array = JSONArray()
        _items.value.forEach { array.put(it.toJson()) }
        JsonStorage.writeArray(storage, array)
    }
}

class DownloadsRepository(file: File) {

    private val storage = file
    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    init {
        val array = JsonStorage.readArray(storage)
        _items.value = buildList {
            for (i in 0 until array.length()) {
                runCatching { add(DownloadItem.fromJson(array.getJSONObject(i))) }
            }
        }.distinctBy { it.id }.sortedByDescending { it.createdAt }
            // Процесс мог быть убит во время загрузки — честно помечаем как прерванную.
            .map {
                if (it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED) {
                    it.copy(status = DownloadStatus.ERROR, error = "Загрузка прервана (приложение было закрыто)")
                } else it
            }
        persist()
    }

    @Synchronized
    fun add(item: DownloadItem) {
        _items.value = (listOf(item) + _items.value).sortedByDescending { it.createdAt }
        persist()
    }

    @Synchronized
    fun update(item: DownloadItem) {
        val list = _items.value.toMutableList()
        val index = list.indexOfFirst { it.id == item.id }
        if (index < 0) return
        list[index] = item
        _items.value = list
        persist()
    }

    @Synchronized
    fun updateProgress(id: String, progress: Float) {
        val list = _items.value.toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        list[index] = list[index].copy(progress = progress.coerceIn(0f, 1f))
        _items.value = list
        // Прогресс не пишем на диск на каждый тик — только статусы.
    }

    @Synchronized
    fun updateSilently(id: String, transform: (DownloadItem) -> DownloadItem) {
        val list = _items.value.toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        list[index] = transform(list[index])
        _items.value = list
    }

    @Synchronized
    fun remove(id: String) {
        val next = _items.value.filterNot { it.id == id }
        if (next.size == _items.value.size) return
        _items.value = next
        persist()
    }

    @Synchronized
    fun clearFinished() {
        _items.value = _items.value.filter { it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED }
        persist()
    }

    fun find(id: String): DownloadItem? = _items.value.firstOrNull { it.id == id }

    /**
     * Загрузка этого видео, которая уже в очереди, идёт или завершена.
     * Ошибка/отмена не считаются: их можно повторить. Вызов синхронизирован,
     * чтобы проверка и постановка в очередь не создавали дубль.
     */
    @Synchronized
    fun findBlocking(videoId: String): DownloadItem? {
        if (videoId.isBlank()) return null
        return _items.value.firstOrNull { item ->
            item.videoId == videoId && (
                item.status == DownloadStatus.QUEUED ||
                    item.status == DownloadStatus.RUNNING ||
                    item.status == DownloadStatus.DONE
                )
        }
    }

    /** Последняя запись по videoId (включая ERROR/CANCELED) — для статуса в UI. */
    fun latestForVideo(videoId: String): DownloadItem? {
        if (videoId.isBlank()) return null
        return _items.value.filter { it.videoId == videoId }.maxByOrNull { it.createdAt }
    }

    private fun persist() {
        val array = JSONArray()
        _items.value.forEach { array.put(it.toJson()) }
        JsonStorage.writeArray(storage, array)
    }
}

object Storage {
    fun downloadsDir(context: Context, subfolder: String): File {
        val safe = subfolder.trim()
            .replace('/', '_')
            .replace('\\', '_')
            .replace("..", "_")
        val base = File(context.filesDir, "downloads")
        return if (safe.isBlank()) base else File(base, safe)
    }

    fun totalSize(context: Context): Long {
        val root = File(context.filesDir, "downloads")
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 Б"
        val units = arrayOf("Б", "КБ", "МБ", "ГБ")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${value.toLong()} ${units[unit]}"
        else String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }

    fun humanQuality(q: Int): String = "${q}p"
}

fun Uri.shortName(): String = lastPathSegment ?: toString()
