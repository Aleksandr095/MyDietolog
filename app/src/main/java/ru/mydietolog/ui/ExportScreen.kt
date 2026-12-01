package ru.mydietolog.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import ru.mydietolog.data.DaySummary
import ru.mydietolog.data.PeriodSummary
import ru.mydietolog.data.Ru
import ru.mydietolog.data.weekStart
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private enum class ExportDate { START, END }

@Composable
fun ExportScreen(vm: AppViewModel, initialDate: LocalDate) {
    val meals by vm.meals.collectAsState()
    val workouts by vm.workouts.logs.collectAsState()
    val marks by vm.marks.collectAsState()
    val bodyLog by vm.bodyLog.collectAsState()
    val initialStart = initialDate.weekStart()
    var startDay by rememberSaveable(initialDate) { mutableStateOf(initialStart.toEpochDay()) }
    var endDay by rememberSaveable(initialDate) { mutableStateOf(initialStart.plusDays(6).toEpochDay()) }
    var editing by rememberSaveable(initialDate) { mutableStateOf<ExportDate?>(null) }
    val start = LocalDate.ofEpochDay(startDay)
    val end = LocalDate.ofEpochDay(endDay)
    val context = LocalContext.current
    val today = vm.today()
    val period = remember(start, end, meals, workouts, marks, bodyLog) {
        if (end.isBefore(start)) null else PeriodSummary.build(start, end, meals, workouts, marks, bodyLog)
    }
    val canExport = !vm.busy && period?.days?.any { it.hasContent } == true

    Column(Modifier.fillMaxSize().background(Palette.bg)) {
        ScreenHeader(title = "Выгрузка", onBack = { vm.back() })

        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SecondaryButton(
                "С ${start.format(exportDateFormat)}",
                onClick = { editing = ExportDate.START },
                enabled = !vm.busy,
            )
            SecondaryButton(
                "По ${end.format(exportDateFormat)}",
                onClick = { editing = ExportDate.END },
                enabled = !vm.busy,
            )
        }

        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (period == null) {
                item { InfoBanner("Дата окончания должна быть не раньше даты начала.", warning = true) }
            } else {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val days = period.days.size
                        Stat(days.toString(), Ru.plural(days, "день", "дня", "дней"), Modifier.weight(1f))
                        Stat(period.mealCount.toString(), Ru.plural(period.mealCount, "приём", "приёма", "приёмов"), Modifier.weight(1f))
                        Stat(period.workoutCount.toString(), Ru.plural(period.workoutCount, "тренировка", "тренировки", "тренировок"), Modifier.weight(1f))
                    }
                }
                if (period.days.none { it.hasContent }) {
                    item { InfoBanner("За выбранные даты нет записей.") }
                }
                val incomplete = period.incompleteDays(today).size
                if (incomplete > 0) {
                    item { InfoBanner("Дней с неполным дневником питания: $incomplete. Они будут отмечены в архиве.") }
                }
                item {
                    Text(
                        "${vm.exportFileName(period)}\ndiary.md · diary.json · photos/\nТренировки, питание, отметки дня, месячные, вес, замеры и Семавик",
                        fontSize = 13.sp,
                        color = Palette.muted,
                    )
                }
                itemsIndexed(period.days, key = { _, day -> day.date.toEpochDay() }) { i, day ->
                    Column {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 38.dp).padding(vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                day.date.format(exportDateFormat),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = Palette.ink,
                            )
                            Text(dayLineSummary(day), fontSize = 14.sp, color = Palette.muted)
                        }
                        if (i < period.days.lastIndex) HorizontalDivider(color = Palette.line)
                    }
                }
            }
        }

        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PrimaryButton(
                if (vm.busy) "Собираю архив…" else "Создать архив и поделиться",
                onClick = { period?.let { vm.export(it) { zip -> share(context, zip) } } },
                icon = AppIcons.share,
                enabled = canExport,
            )
            SecondaryButton(
                "Только сохранить в «Загрузки»",
                onClick = {
                    period?.let { summary ->
                        vm.exportToDownloads(summary) { ok ->
                            Toast.makeText(
                                context,
                                if (ok) "Сохранено в «Загрузки/MyFitness»" else "Не удалось сохранить архив",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                },
                enabled = canExport,
            )
        }
    }

    editing?.let { field ->
        DateSelectionDialog(
            initial = if (field == ExportDate.START) start else end,
            onDismiss = { editing = null },
            onPick = { date ->
                if (field == ExportDate.START) startDay = date.toEpochDay() else endDay = date.toEpochDay()
                editing = null
            },
            showModeToggle = true,
        )
    }
}

private val exportDateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy")

private fun dayLineSummary(day: DaySummary): String {
    if (!day.hasContent) return "нет записей"
    val parts = mutableListOf<String>()
    if (day.meals.isNotEmpty()) {
        parts += Ru.meals(day.meals.size)
        if (day.photoCount > 0) parts += Ru.photos(day.photoCount)
    }
    if (day.workouts.isNotEmpty()) {
        parts += "${day.workouts.size} трен."
    }
    if (day.hasMarks) parts += "отметки"
    if (day.hasBody) parts += "вес и здоровье"
    return parts.joinToString(" · ")
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .clip(shape)
            .background(Palette.surface)
            .border(1.dp, Palette.line, shape)
            .padding(12.dp),
    ) {
        Text(value, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = Palette.ink)
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Palette.muted)
    }
}

private fun share(context: Context, zip: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", zip)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, zip.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Отправить архив"))
}
