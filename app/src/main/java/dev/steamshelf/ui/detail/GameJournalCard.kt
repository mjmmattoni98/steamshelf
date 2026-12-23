package dev.steamshelf.ui.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.media.GameLog
import dev.steamshelf.media.MAX_NOTES
import dev.steamshelf.ui.common.DateField
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.timesText

/** Private notes and dates of an owned game. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GameJournalCard(log: GameLog, finished: Boolean, onSave: (GameLog) -> Unit, onPlayAgain: () -> Unit) {
    var notes by rememberSaveable(log) { mutableStateOf(log.notes) }
    var started by rememberSaveable(log) { mutableStateOf(log.started) }
    var ended by rememberSaveable(log) { mutableStateOf(log.finished) }
    val edited = log.copy(notes = notes.trim(), started = started, finished = ended)
    SectionCard(stringResource(R.string.game_journal)) {
        timesText(LocalResources.current, log.started, log.finished, log.runs)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DateField(stringResource(R.string.date_started), started) { started = it }
            DateField(stringResource(R.string.date_finished), ended) { ended = it }
        }
        OutlinedTextField(
            value = notes,
            onValueChange = { notes = it.take(MAX_NOTES) },
            label = { Text(stringResource(R.string.media_private_notes)) },
            supportingText = { Text(stringResource(R.string.game_journal_hint)) },
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSave(edited) }, enabled = edited != log) { Text(stringResource(R.string.save)) }
            if (finished) OutlinedButton(onClick = onPlayAgain) { Text(stringResource(R.string.log_again_game)) }
        }
    }
}
