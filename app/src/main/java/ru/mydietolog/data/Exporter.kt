package ru.mydietolog.data

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DaySummary(
    val date: LocalDate,
    val meals: List<Meal>,
    val workouts: List<WorkoutLog> = emptyList(),
    val marks: DayMarks? = null,
    val body: BodyLog? = null,
) {
    val photoCount get() = meals.sumOf { it.photoCount }
    val missingMain: List<MealType>
        get() = MealType.main.filter { t -> meals.none { it.type == t } }
    val hasMarks: Boolean get() = marks?.isEmpty == false
    val hasBody: Boolean get() = body?.isEmpty == false
    val hasContent: Boolean get() = meals.isNotEmpty() || workouts.isNotEmpty() || hasMarks || hasBody
}

data class PeriodSummary(val start: LocalDate, val end: LocalDate, val days: List<DaySummary>) {
    val mealCount get() = days.sumOf { it.meals.size }
    val photoCount get() = days.sumOf { it.photoCount }
    val workoutCount get() = days.sumOf { it.workouts.size }

    val hungerAverage: Average? get() = days.map { it.marks?.hunger }.averageOrNull()
    val stressAverage: Average? get() = days.map { it.marks?.stress }.averageOrNull()
    val menstruationDays: Int get() = days.count { it.marks?.menstruation == true }

    /** Непрерывные участки с отметками внутри выбранных дат. */
    fun menstruationPeriods(): List<ClosedRange<LocalDate>> = buildList<ClosedRange<LocalDate>> {
        for (day in days) {
            if (day.marks?.menstruation != true) continue
            val previous = lastOrNull()
            if (previous != null && previous.endInclusive.plusDays(1) == day.date) {
                removeAt(lastIndex)
                add(previous.start..day.date)
            } else {
                add(day.date..day.date)
            }
        }
    }

    /** Дни, которые уже наступили (или сегодня) и в которых нет завтрака, обеда или ужина. */
    fun incompleteDays(today: LocalDate): List<DaySummary> =
        days.filter { !it.date.isAfter(today) && it.missingMain.isNotEmpty() }

    companion object {
        fun build(
            start: LocalDate,
            end: LocalDate,
            meals: List<Meal>,
            workouts: List<WorkoutLog>,
            marks: List<DayMarks>,
            bodyLogs: List<BodyLog>,
        ): PeriodSummary {
            require(!end.isBefore(start))
            val mealsByDate = meals.groupBy { it.date }
            val workoutsByDate = workouts.groupBy { it.date }
            val marksByDate = marks.groupBy { it.date }
            val bodyByDate = bodyLogs.groupBy { it.date }

            val days = generateSequence(start) { day -> if (day < end) day.plusDays(1) else null }
                .map { day ->
                    DaySummary(
                        date = day,
                        meals = mealsByDate[day].orEmpty().sortedWith(Repository.mealOrder),
                        workouts = workoutsByDate[day].orEmpty().sortedBy { it.createdAt },
                        marks = marksByDate[day]?.firstOrNull(),
                        body = bodyByDate[day]?.firstOrNull(),
                    )
                }.toList()
            return PeriodSummary(start, end, days)
        }
    }
}

/**
 * Собирает ZIP за выбранный период:
 *  diary.md   — питание, тренировки, отметки и записи о здоровье по дням;
 *  diary.json — те же данные в структурированном виде;
 *  photos/    — фото, имена вида 2026-11-15_lunch_d1_p1.jpg.
 */
class Exporter(private val context: Context, private val repo: Repository) {

    fun fileName(period: PeriodSummary) = "MyFitness_${period.start}_${period.end}.zip"

    suspend fun buildZip(period: PeriodSummary, today: LocalDate): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val zip = File(dir, fileName(period))

        val photoNames = mutableMapOf<String, String>()
        period.days.forEach { day ->
            val typeCounters = mutableMapOf<MealType, Int>()
            day.meals.forEach { meal ->
                val n = (typeCounters[meal.type] ?: 0) + 1
                typeCounters[meal.type] = n
                val mealTag = if (meal.type == MealType.SNACK) "${meal.type.code}$n" else meal.type.code
                meal.dishes.forEachIndexed { di, dish ->
                    dish.photos.forEachIndexed { pi, p ->
                        photoNames[p] = "photos/${day.date}_${mealTag}_d${di + 1}_p${pi + 1}.jpg"
                    }
                }
            }
        }

        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("diary.md"))
            zos.write(markdown(period, today, photoNames).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("diary.json"))
            zos.write(json(period, today, photoNames).toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            photoNames.forEach { (file, entry) ->
                val src = repo.photoFile(file)
                if (src.exists()) {
                    zos.putNextEntry(ZipEntry(entry))
                    src.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        zip
    }

    /** Копирует архив в «Загрузки». Возвращает true при успехе. */
    suspend fun saveToDownloads(zip: File): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, zip.name)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MyFitness")
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
            try {
                val out = resolver.openOutputStream(uri) ?: error("Не удалось открыть файл архива")
                out.use { zip.inputStream().use { input -> input.copyTo(it) } }
                true
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }.getOrDefault(false)
    }

    private fun markdown(period: PeriodSummary, today: LocalDate, photoNames: Map<String, String>): String = buildString {
        appendLine("# Дневник: ${period.start} — ${period.end}")
        appendLine()
        appendLine(
            "Приёмов пищи: ${period.mealCount}, фото: ${period.photoCount}, " +
                "тренировок: ${period.workoutCount}.",
        )
        periodMarksSummary(period)?.let { appendLine(it) }
        val menstruationPeriods = period.menstruationPeriods()
        if (menstruationPeriods.isNotEmpty()) {
            appendLine("Периоды месячных в выбранных датах:")
            menstruationPeriods.forEach { span ->
                val label = if (span.start == span.endInclusive) "${span.start}" else "${span.start} — ${span.endInclusive}"
                appendLine("- $label")
            }
        }
        appendLine("Калории в этом файле — оценка пользователя, не измерение.")
        appendLine()
        period.days.forEach { day ->
            appendLine("## ${Ru.weekdayDayMonth(day.date)} (${day.date})")
            when {
                day.date.isAfter(today) -> appendLine("_День ещё не наступил._")
                !day.hasContent -> appendLine("_Нет записей._")
                day.missingMain.isNotEmpty() && day.meals.isNotEmpty() ->
                    appendLine("_Неполный день питания: нет ${day.missingMain.joinToString(", ") { it.genitive }}._")
                day.missingMain.isNotEmpty() && day.meals.isEmpty() && day.workouts.isNotEmpty() ->
                    appendLine("_Питание не заполнено; есть факт тренировки._")
            }
            val dayKcal = day.meals.mapNotNull { it.totalKcal }
            if (dayKcal.isNotEmpty()) appendLine("Оценка за день (сумма указанного): ${dayKcal.sum()} ккал")
            day.marks?.takeIf { !it.isEmpty }?.let { appendLine("Отметки: ${marksLine(it)}") }
            day.body?.takeIf { !it.isEmpty }?.let { appendLine("Вес и здоровье: ${bodyLine(it)}") }
            appendLine()

            if (day.meals.isNotEmpty()) {
                appendLine("### Питание")
                day.meals.forEach { meal ->
                    val head = buildList {
                        add(meal.type.title)
                        meal.time?.let { add(it) }
                        meal.totalKcal?.let { add("моя оценка: $it ккал") }
                    }.joinToString(" · ")
                    appendLine("#### $head")
                    meal.dishes.forEachIndexed { i, dish ->
                        val parts = buildList {
                            add(dish.description.ifBlank { "(без описания)" })
                            dish.weightG?.let { add("$it г") }
                            dish.kcal?.let { add("$it ккал") }
                        }
                        appendLine("${i + 1}. ${parts.joinToString(" — ")}")
                        dish.photos.forEach { p -> photoNames[p]?.let { appendLine("   - фото: $it") } }
                    }
                    appendLine()
                }
            }

            if (day.workouts.isNotEmpty()) {
                appendLine("### Тренировки")
                day.workouts.forEach { workout ->
                    appendWorkoutMarkdown(workout)
                }
            }
        }
    }

    private fun periodMarksSummary(period: PeriodSummary): String? {
        val parts = buildList {
            period.hungerAverage?.let { add("голод — среднее ${formatAverage(it)} из ${DayMarks.SCALE_MAX} (дней: ${it.days})") }
            period.stressAverage?.let { add("стресс — среднее ${formatAverage(it)} из ${DayMarks.SCALE_MAX} (дней: ${it.days})") }
            if (period.menstruationDays > 0) add("месячные — ${period.menstruationDays} ${Ru.plural(period.menstruationDays, "день", "дня", "дней")}")
        }
        return if (parts.isEmpty()) null else "Отметки за период: ${parts.joinToString("; ")}."
    }

    private fun bodyLine(body: BodyLog): String = buildList {
        body.weightKg?.let { add("вес $it кг") }
        body.waistCm?.let { add("талия $it см") }
        body.hipsCm?.let { add("бёдра $it см") }
        body.chestCm?.let { add("грудь $it см") }
        body.thighCm?.let { add("бедро $it см") }
        body.armCm?.let { add("рука $it см") }
        if (body.hasSemavik()) {
            val dose = body.semavikMg?.let { "$it мг" }
            val frequency = body.semavikFrequency?.takeIf { it.isNotBlank() }
            add("Семавик — " + listOfNotNull(dose, frequency).joinToString(", "))
        }
    }.joinToString(" · ")

    private fun marksLine(marks: DayMarks): String = buildList {
        marks.menstruation?.let { add("месячные — ${if (it) "да" else "нет"}") }
        marks.hunger?.let { add("голод $it/${DayMarks.SCALE_MAX}") }
        marks.stress?.let { add("стресс $it/${DayMarks.SCALE_MAX}") }
    }.joinToString(" · ")

    private fun formatAverage(a: Average): String = String.format(Locale.forLanguageTag("ru"), "%.1f", a.value)

    private fun roundOne(value: Double): Double = Math.round(value * 10) / 10.0

    private fun StringBuilder.appendWorkoutMarkdown(workout: WorkoutLog) {
        val head = buildList {
            add(workout.sessionName)
            add(workout.markLabel())
            if (workout.sessionId == null) add("вне плана")
        }.joinToString(" · ")
        appendLine("#### $head")
        if (workout.exercises.isEmpty()) {
            appendLine("_Нет упражнений._")
            appendLine()
            return
        }
        workout.exercises.forEachIndexed { i, ex ->
            val status = if (ex.done) "✓" else "○"
            val tags = buildList {
                if (ex.isCustom) add("вне плана")
                val goal = prescriptionLine(ex.goalSets, ex.goalReps, ex.goalWeight, ex.goalMinutes)
                if (goal.isNotBlank()) add(goal)
            }.joinToString(" · ")
            appendLine("${i + 1}. $status **${ex.name}**" + if (tags.isNotBlank()) " ($tags)" else "")
            if (ex.note.isNotBlank()) appendLine("   - заметка: ${ex.note}")
            when (ex.kind) {
                ExerciseKind.CARDIO -> {
                    ex.minutes?.let { appendLine("   - минуты: $it") }
                }
                ExerciseKind.STRENGTH -> {
                    val sets = ex.sets.filter { it.done || it.reps != null || it.weightKg != null }
                    if (sets.isNotEmpty()) {
                        val lines = sets.mapIndexed { si, s ->
                            val parts = buildList {
                                s.weightKg?.let { add("вес ${formatWeight(it)} кг") }
                                s.reps?.let { add("повторы $it") }
                            }
                            val mark = if (s.done) "✓" else "○"
                            "${si + 1}) ${parts.joinToString(", ").ifBlank { "—" }} $mark"
                        }
                        appendLine("   - подходы: ${lines.joinToString("; ")}")
                    }
                }
            }
        }
        appendLine()
    }

    private fun json(period: PeriodSummary, today: LocalDate, photoNames: Map<String, String>): JSONObject =
        JSONObject().apply {
            put("app", "MyFitness")
            put("format_version", 4)
            put("period_start", period.start.toString())
            put("period_end", period.end.toString())
            if (period.start == period.start.weekStart() && period.end == period.start.plusDays(6)) {
                put("week_start", period.start.toString())
                put("week_end", period.end.toString())
            }
            put("menstruation_periods", JSONArray(period.menstruationPeriods().map { span ->
                JSONObject().apply {
                    put("start", span.start.toString())
                    put("end", span.endInclusive.toString())
                }
            }))
            put("note", "kcal — оценка пользователя; workouts — факты тренировок; marks — отметки дня (шкала 0–10)")
            put("marks_summary", JSONObject().apply {
                put("hunger_average", period.hungerAverage?.let { roundOne(it.value) } ?: JSONObject.NULL)
                put("hunger_days", period.hungerAverage?.days ?: 0)
                put("stress_average", period.stressAverage?.let { roundOne(it.value) } ?: JSONObject.NULL)
                put("stress_days", period.stressAverage?.days ?: 0)
                put("menstruation_days", period.menstruationDays)
            })
            put("days", JSONArray(period.days.map { day ->
                JSONObject().apply {
                    put("date", day.date.toString())
                    put("future", day.date.isAfter(today))
                    put("incomplete", !day.date.isAfter(today) && day.missingMain.isNotEmpty())
                    put("missing", JSONArray(day.missingMain.map { it.code }))
                    put("marks", day.marks?.takeIf { !it.isEmpty }?.let { m ->
                        JSONObject().apply {
                            put("menstruation", m.menstruation ?: JSONObject.NULL)
                            put("hunger", m.hunger ?: JSONObject.NULL)
                            put("stress", m.stress ?: JSONObject.NULL)
                        }
                    } ?: JSONObject.NULL)
                    put("body_log", day.body?.takeIf { !it.isEmpty }?.toJson() ?: JSONObject.NULL)
                    put("meals", JSONArray(day.meals.map { meal ->
                        JSONObject().apply {
                            put("type", meal.type.code)
                            put("type_ru", meal.type.title)
                            put("time", meal.time ?: JSONObject.NULL)
                            put("total_kcal_user", meal.totalKcal ?: JSONObject.NULL)
                            put("dishes", JSONArray(meal.dishes.map { d ->
                                JSONObject().apply {
                                    put("description", d.description)
                                    put("weight_g", d.weightG ?: JSONObject.NULL)
                                    put("kcal_user", d.kcal ?: JSONObject.NULL)
                                    put("photos", JSONArray(d.photos.mapNotNull { photoNames[it] }))
                                }
                            }))
                        }
                    }))
                    put("workouts", JSONArray(day.workouts.map { it.toExportJson() }))
                }
            }))
        }
}
