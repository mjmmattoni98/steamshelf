package dev.steamshelf.ui.shelf

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.data.PendingEdit
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.media.UpNext
import dev.steamshelf.shelf.LogAction
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.Upcoming
import dev.steamshelf.shelf.nextStep
import dev.steamshelf.ui.common.airsText
import dev.steamshelf.ui.common.format
import dev.steamshelf.ui.common.localDate
import dev.steamshelf.ui.common.stepLabel
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** The button that logs [step], under a card. */
@Composable
fun LogButton(item: ShelfItem, step: LogStep, onLog: (ShelfItem, LogStep) -> Unit, modifier: Modifier = Modifier) {
    FilledTonalButton(onClick = { onLog(item, step) }, modifier = modifier, contentPadding = PaddingValues(horizontal = 12.dp)) {
        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.padding(end = 4.dp).size(16.dp))
        Text(stepLabel(LocalResources.current, item, step), maxLines = 1)
    }
}

/** What fits [item] now: its next episode, finishing it, or the page you are on. */
@Composable
fun QuickLog(item: ShelfItem, onLog: (ShelfItem, LogStep) -> Unit) {
    val res = LocalResources.current
    val step = item.nextStep
    val entry = item.entry
    var asking by rememberSaveable(item.key) { mutableStateOf(false) }
    when {
        step != null -> LogButton(item, step, onLog)
        item.kind == Kind.BOOK && entry != null && item.stage == Stage.ACTIVE ->
            FilledTonalButton(onClick = { asking = true }) { Text(stringResource(R.string.log_set_page)) }
        entry?.caughtUp == true -> Text(
            entry.work.next?.let { stringResource(R.string.episode_next, airsText(res, it, item.kind)) } ?: stringResource(R.string.episode_up_to_date),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (asking && entry != null) {
        PageDialog(entry, onDismiss = { asking = false }) {
            asking = false
            onLog(item, LogStep(LogAction.PAGE, it))
        }
    }
}

@Composable
private fun PageDialog(entry: Entry, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var text by rememberSaveable { mutableStateOf(entry.progress.toString()) }
    val value = text.trim().toIntOrNull()?.takeIf { it >= 0 && it <= if (entry.percent) 100 else 100_000 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.log_page_title, entry.work.title)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter(Char::isDigit).take(6) },
                label = { Text(stringResource(if (entry.percent) R.string.log_percent_label else R.string.log_page_label)) },
                singleLine = true,
                isError = value == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { value?.let(onSave) }),
            )
        },
        confirmButton = { TextButton(onClick = { value?.let(onSave) }, enabled = value != null) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Edits the server doesn't have yet, above everything else on Home. */
fun LazyListScope.pendingSection(pending: List<PendingEdit>, onSend: () -> Unit, onResolve: (PendingEdit, Boolean) -> Unit) {
    val waiting = pending.count { it.conflict == null }
    if (waiting > 0) item(key = "pending") {
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(pluralStringResource(R.plurals.pending_edits, waiting, waiting), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = onSend) { Text(stringResource(R.string.pending_send_now)) }
            }
        }
    }
    items(pending.filter { it.conflict != null }, key = { "conflict-${it.id}" }) { edit ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp)) {
                Text(stringResource(R.string.pending_conflict, edit.title), style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.align(Alignment.End)) {
                    TextButton(onClick = { onResolve(edit, false) }) { Text(stringResource(R.string.pending_keep_server)) }
                    TextButton(onClick = { onResolve(edit, true) }) { Text(stringResource(R.string.pending_use_mine)) }
                }
            }
        }
    }
}

@Composable
private fun LaneTitle(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

/** The rows under “Pick up where you left off”, in the web's order: coming up, sagas, for you. */
fun LazyListScope.homeSections(
    state: HomeState,
    onOpenTitle: (String) -> Unit,
    onFind: (UpNext) -> Unit,
    onSaveNext: (UpNext) -> Unit,
    onDismissNext: (UpNext) -> Unit,
    onMoreGames: () -> Unit,
) {
    if (state.upcoming.isNotEmpty()) {
        item(key = "upcoming-head") { LaneTitle(stringResource(R.string.home_coming_up)) }
        items(state.upcoming, key = { "upcoming-${it.item.key}" }) { up -> UpcomingRow(up) { onOpenTitle(up.item.key) } }
    }
    if (state.upNext.isNotEmpty()) {
        item(key = "sagas-head") { LaneTitle(stringResource(R.string.home_sagas)) }
        item(key = "sagas") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.upNext, key = { it.work.key }) { next ->
                    val saved = state.index[next.work.key]
                    UpNextCard(next, saved ?: ShelfItem.of(Entry(next.work)), saved != null,
                        onOpen = { if (saved != null) onOpenTitle(saved.key) else onFind(next) },
                        onSave = { onSaveNext(next) }, onDismiss = { onDismissNext(next) })
                }
            }
        }
    }
    if (state.forYou.isNotEmpty()) {
        item(key = "for-you-head") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { LaneTitle(stringResource(R.string.home_for_you)) }
                TextButton(onClick = onMoreGames) { Text(stringResource(R.string.home_more_games)) }
            }
        }
        item(key = "for-you") {
            val res = LocalResources.current
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.forYou, key = { it.item.key }) { pick ->
                    ShelfCard(pick.item, onClick = { onOpenTitle(pick.item.key) }, modifier = Modifier.width(132.dp),
                        subtitle = pick.game?.reasons?.firstOrNull()?.format(res) ?: pick.reason.ifBlank { null })
                }
            }
        }
    }
}

@Composable
private fun UpcomingRow(up: Upcoming, onClick: () -> Unit) {
    val res = LocalResources.current
    val next = up.next
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            ShelfCover(up.item, Modifier.width(40.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)))
            Column(Modifier.weight(1f)) {
                Text(up.item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    listOfNotNull(next?.let { airsText(res, it, up.item.kind) },
                        up.unseen.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.home_unseen, it, it) }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val days = next?.let { ChronoUnit.DAYS.between(LocalDate.now(), localDate(it.airs)).toInt() }
            Text(
                when (days) {
                    null -> stringResource(R.string.home_new_episodes)
                    0 -> stringResource(R.string.home_today)
                    1 -> stringResource(R.string.home_tomorrow)
                    else -> pluralStringResource(R.plurals.home_in_days, days, days)
                },
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun UpNextCard(next: UpNext, item: ShelfItem, saved: Boolean, onOpen: () -> Unit, onSave: () -> Unit, onDismiss: () -> Unit) {
    Column(Modifier.width(150.dp)) {
        ShelfCard(item, onClick = onOpen, subtitle = listOf(
            stringResource(R.string.home_saga_progress, next.done, next.total),
            next.saga.ifEmpty { stringResource(R.string.home_saga_after, next.after) },
        ).joinToString(" · "))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!saved) TextButton(onClick = onSave) { Text(stringResource(R.string.save)) }
            IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.home_saga_dismiss, item.title)) }
        }
    }
}
