package ru.mydietolog.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

/** Вес, замеры и Семавик в body_log.json во внутренней памяти приложения. */
class BodyLogRepository(context: Context) {

    private val file = DailyRecordFile(
        file = File(context.filesDir, "body_log.json"),
        key = "entries",
        decode = { BodyLog.fromJson(it).takeUnless { entry -> entry.isEmpty } },
        encode = BodyLog::toJson,
    )

    private val _entries = MutableStateFlow<List<BodyLog>>(emptyList())
    val entries: StateFlow<List<BodyLog>> = _entries.asStateFlow()

    suspend fun load(): Unit = withContext(Dispatchers.IO) {
        _entries.value = file.read()
    }

    suspend fun setWeight(date: LocalDate, weightKg: Double?) {
        update(date) { it.copy(weightKg = weightKg.accepted()) }
    }

    suspend fun setMeasurements(
        date: LocalDate,
        waistCm: Double?,
        hipsCm: Double?,
        chestCm: Double?,
        thighCm: Double?,
        armCm: Double?,
    ) {
        update(date) {
            it.copy(
                waistCm = waistCm.accepted(),
                hipsCm = hipsCm.accepted(),
                chestCm = chestCm.accepted(),
                thighCm = thighCm.accepted(),
                armCm = armCm.accepted(),
            )
        }
    }

    suspend fun setSemavik(date: LocalDate, semavikMg: Double?, frequency: String?) {
        val freq = frequency?.trim()?.takeIf { it.isNotEmpty() }
        update(date) { it.copy(semavikMg = semavikMg.accepted(), semavikFrequency = freq) }
    }

    private suspend fun update(date: LocalDate, change: (BodyLog) -> BodyLog) {
        val current = _entries.value
        val existing = current.firstOrNull { it.date == date } ?: BodyLog(date)
        val changed = change(existing)
        val updated = when {
            changed.isEmpty -> current.filterNot { it.date == date }
            current.any { it.date == date } -> current.map { if (it.date == date) changed else it }
            else -> current + changed
        }
        _entries.value = updated
        persist(updated)
    }

    private suspend fun persist(list: List<BodyLog>) = withContext(Dispatchers.IO) {
        file.write(list.sortedBy { it.date })
    }
}

/** Отрицательные и нечисла в файл не попадают. */
private fun Double?.accepted(): Double? {
    val value = this ?: return null
    if (value.isNaN() || value.isInfinite() || value < 0.0) return null
    return value
}
