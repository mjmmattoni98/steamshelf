package dev.steamshelf.ui.common

import android.content.res.Resources
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.steamshelf.R
import dev.steamshelf.media.Kind
import dev.steamshelf.media.NextEpisode
import dev.steamshelf.media.Run
import dev.steamshelf.shelf.LogAction
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.ShelfItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

fun localDate(time: Long): LocalDate = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()

fun formatDay(date: LocalDate): String = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))

/** What a tap on [step] says it does, as on the web. */
fun stepLabel(res: Resources, item: ShelfItem, step: LogStep): String = when (step.action) {
    LogAction.EPISODES -> {
        val next = item.entry?.upcoming
        when {
            step.count > 1 || next == null -> res.getQuantityString(R.plurals.log_watched_count, step.count, step.count)
            item.kind == Kind.SERIES -> res.getString(R.string.log_watched_series, next.first, next.second)
            else -> res.getString(R.string.log_watched_ep, next.second)
        }
    }
    LogAction.PAGES -> res.getQuantityString(R.plurals.log_read_pages, step.count, step.count)
    LogAction.PAGE -> res.getString(R.string.log_set_page)
    LogAction.FINISH -> res.getString(
        when (item.kind) {
            Kind.MOVIE -> R.string.log_finished_movie
            Kind.BOOK -> R.string.log_finished_book
            else -> R.string.log_finished
        },
    )
    LogAction.AGAIN -> res.getString(
        when (item.kind) {
            Kind.MOVIE -> R.string.log_again_movie
            Kind.BOOK -> R.string.log_again_book
            Kind.GAME -> R.string.log_again_game
            else -> R.string.log_again_watch
        },
    )
}

/** "S2 · E6 · Fri 25 Dec". */
fun airsText(res: Resources, next: NextEpisode, kind: Kind): String {
    val episode = if (kind == Kind.SERIES) res.getString(R.string.line_series, next.season, next.episode) else res.getString(R.string.line_anime, next.episode)
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEdMMM")
    return res.getString(R.string.joined_with_dot, episode, localDate(next.airs).format(DateTimeFormatter.ofPattern(pattern)))
}

/** When it was started and finished, and how often before; null when nothing is known. */
fun timesText(res: Resources, started: Long?, finished: Long?, runs: List<Run>): String? {
    val now = when {
        finished != null && started != null -> "${formatDay(localDate(started))} – ${formatDay(localDate(finished))}"
        finished != null -> formatDay(localDate(finished))
        started != null -> res.getString(R.string.times_since, formatDay(localDate(started)))
        else -> null
    }
    val before = runs.size.takeIf { it > 0 }?.let { count ->
        val dates = runs.mapNotNull { it.finished }.joinToString { formatDay(localDate(it)) }
        res.getQuantityString(R.plurals.times_before, count, count) + if (dates.isEmpty()) "" else " ($dates)"
    }
    return listOfNotNull(now, before).joinToString(" · ").ifEmpty { null }
}

/** A calendar day behind a button. The picker works in UTC days; midday UTC is that same day almost anywhere. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateField(label: String, time: Long?, onChange: (Long?) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) {
        Text(if (time == null) stringResource(R.string.date_none, label) else stringResource(R.string.date_value, label, formatDay(localDate(time))))
    }
    if (open) {
        val state = rememberDatePickerState(initialSelectedDateMillis = time?.let { localDate(it).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() })
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton(onClick = {
                    open = false
                    val picked = state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                    // The same day keeps its exact time.
                    if (picked != null && (time == null || localDate(time) != picked)) {
                        onChange(picked.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli())
                    }
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    open = false
                    onChange(null)
                }) { Text(stringResource(R.string.date_clear)) }
            },
        ) { DatePicker(state) }
    }
}
