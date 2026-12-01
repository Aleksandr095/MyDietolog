package ru.mydietolog.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Версионированный JSON-файл со списком записей дневника. */
internal class DailyRecordFile<T : Any>(
    private val file: File,
    private val key: String,
    private val decode: (JSONObject) -> T?,
    private val encode: (T) -> JSONObject,
) {
    fun read(): List<T> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val array = JSONObject(file.readText()).optJSONArray(key) ?: return emptyList()
            (0 until array.length()).mapNotNull { index ->
                runCatching { decode(array.getJSONObject(index)) }.getOrNull()
            }
        }.getOrElse { emptyList() }
    }

    fun write(records: List<T>) {
        val root = JSONObject().apply {
            put("version", 1)
            put(key, JSONArray(records.map(encode)))
        }
        file.writeAtomic(root.toString())
    }
}
