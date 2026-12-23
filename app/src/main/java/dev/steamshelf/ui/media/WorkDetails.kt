package dev.steamshelf.ui.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.withDetails

/** What the catalog doesn't know or has wrong; titles added by hand can be edited whole. The web has the same form. */
@Composable
internal fun WorkDetailsButton(entry: Entry, busy: Boolean, onSave: (() -> Entry) -> Unit) {
    val work = entry.work
    val byHand = work.key.startsWith("manual-")
    var open by rememberSaveable(work.key) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = !busy) { Text(stringResource(if (byHand) R.string.details_edit else R.string.details_length)) }
    if (!open) return

    var title by rememberSaveable { mutableStateOf(work.title) }
    var by by rememberSaveable { mutableStateOf(work.by) }
    var year by rememberSaveable { mutableStateOf(work.year?.toString().orEmpty()) }
    var genres by rememberSaveable { mutableStateOf(work.genres.joinToString()) }
    var minutes by rememberSaveable { mutableStateOf(work.minutes?.toString().orEmpty()) }
    var total by rememberSaveable { mutableStateOf(if (work.seasons.isNotEmpty()) work.seasons.joinToString() else work.total?.toString().orEmpty()) }
    fun save(reset: Boolean) {
        open = false
        // Built inside the save, so a wrong number shows as its error.
        onSave {
            val edited = work.withDetails { name ->
                when (name) {
                    "reset" -> if (reset) "1" else null
                    "title" -> title
                    "by" -> by
                    "year" -> year
                    "genres" -> genres
                    "minutes" -> minutes
                    "total" -> total
                    "image" -> work.image
                    "description" -> work.description
                    else -> null
                }
            }
            entry.copy(work = edited, progress = if (work.kind == Kind.ANIME) entry.progress.coerceAtMost(edited.total ?: Int.MAX_VALUE) else entry.progress)
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(if (byHand) R.string.details_edit else R.string.details_length)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (byHand) {
                    Input(R.string.media_manual_title, title) { title = it }
                    Input(R.string.details_author, by) { by = it }
                    Input(R.string.media_manual_year, year) { year = it }
                    Input(R.string.media_manual_genres, genres) { genres = it }
                }
                when (work.kind) {
                    Kind.BOOK -> Input(R.string.details_pages, total) { total = it }
                    Kind.MOVIE, Kind.GAME -> Input(R.string.details_minutes, minutes) { minutes = it }
                    Kind.SERIES, Kind.ANIME -> {
                        Input(R.string.details_minutes_episode, minutes) { minutes = it }
                        Input(if (work.kind == Kind.SERIES) R.string.details_episodes_seasons else R.string.details_episodes, total) { total = it }
                    }
                }
                if (!byHand && (work.ownLength || work.ownMinutes)) TextButton(onClick = { save(reset = true) }) { Text(stringResource(R.string.details_catalog)) }
            }
        },
        confirmButton = { TextButton(onClick = { save(reset = false) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Input(label: Int, text: String, onChange: (String) -> Unit) =
    OutlinedTextField(text, { onChange(it.take(300)) }, Modifier.fillMaxWidth(), label = { Text(stringResource(label)) }, singleLine = true)
