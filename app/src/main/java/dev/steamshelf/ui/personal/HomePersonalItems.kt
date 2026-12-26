package dev.steamshelf.ui.personal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.SteamShelfApp
import dev.steamshelf.media.Change
import dev.steamshelf.media.ConflictChoice
import dev.steamshelf.media.Operation
import dev.steamshelf.media.SessionPhase
import dev.steamshelf.ui.shelf.CompletionPrompt
import dev.steamshelf.ui.shelf.HomeViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun fmtClock(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

private fun shortPreview(value: String): String {
    val singleLine = value.replace('\n', ' ').trim()
    return if (singleLine.isEmpty()) "—" else if (singleLine.length <= 32) singleLine else singleLine.take(30) + "…"
}

/**
 * Home header cards for active timers (with the 4h forgotten-time guard), per-group merge conflicts,
 * stale Steam library notice and the optional post-finish rating/review prompt.
 */
fun LazyListScope.personalHomeItems(
    homeVm: HomeViewModel,
    onOpenTitle: (String) -> Unit,
) {
    item(key = "personal-home-cards") {
        HomePersonalHeader(homeVm = homeVm, onOpenTitle = onOpenTitle)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomePersonalHeader(homeVm: HomeViewModel, onOpenTitle: (String) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as? SteamShelfApp)?.container ?: return
    val repository = container.repository
    val scope = rememberCoroutineScope()
    val shelf by repository.shelf.collectAsStateWithLifecycle()
    val stale by repository.libraryStale.collectAsStateWithLifecycle()
    val prompt by homeVm.completionPrompt.collectAsStateWithLifecycle()

    fun launchWork(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Session/conflict errors surface via the existing Home snackbar or remain visible for retry.
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (stale) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(R.string.pf_library_stale),
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        // Active sessions with 1-second ticker and forgotten-time confirmation cap.
        if (shelf.activeSessions.isNotEmpty()) {
            val now by produceState(System.currentTimeMillis(), shelf.activeSessions.size) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay(1_000)
                }
            }
            val deviceId = remember {
                val raw = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
                "android-" + (raw ?: "default").filter { it.isLetterOrDigit() }.take(20)
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.pf_sessions_active), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    shelf.activeSessions.forEach { session ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(session.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(fmtClock(session.displaySeconds(now)), style = MaterialTheme.typography.headlineSmall)
                            if (session.needsConfirmation) {
                                Text(
                                    stringResource(R.string.pf_session_cap_warning, (session.capSeconds / 3600L).toInt()),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (session.phase == SessionPhase.RUNNING) {
                                    OutlinedButton(onClick = {
                                        launchWork {
                                            repository.changeShelf(Change(Operation.SESSION_PAUSE, sessionId = session.id, deviceId = deviceId, revision = repository.shelf.value.revision))
                                        }
                                    }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                        Text(stringResource(R.string.pf_session_pause))
                                    }
                                } else {
                                    OutlinedButton(onClick = {
                                        launchWork {
                                            repository.changeShelf(Change(Operation.SESSION_RESUME, sessionId = session.id, deviceId = deviceId, revision = repository.shelf.value.revision))
                                        }
                                    }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                        Text(stringResource(R.string.pf_session_resume))
                                    }
                                }
                                OutlinedButton(onClick = {
                                    launchWork {
                                        repository.changeShelf(Change(Operation.SESSION_EXTEND, sessionId = session.id, value = 1, deviceId = deviceId, revision = repository.shelf.value.revision))
                                    }
                                }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                    Text(stringResource(R.string.pf_session_extend))
                                }
                                Button(onClick = {
                                    launchWork {
                                        repository.changeShelf(Change(Operation.SESSION_STOP, sessionId = session.id, deviceId = deviceId, revision = repository.shelf.value.revision))
                                    }
                                }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                    Text(stringResource(R.string.pf_session_stop))
                                }
                            }
                            TextButton(onClick = { onOpenTitle(session.targetKey) }) { Text(session.title) }
                        }
                    }
                }
            }
        }

        // Three-way merge conflicts per atomic group (non-overlapping groups already merged).
        if (shelf.conflicts.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.pf_conflicts), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.pf_conflicts_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    shelf.conflicts.forEach { conflict ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val title = conflict.serverEntry?.work?.title ?: conflict.clientEntry?.work?.title
                                ?: shelf.entries[conflict.targetKey]?.work?.title ?: conflict.targetKey
                            Text("$title · ${conflict.group}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            conflict.diffs.forEach { diff ->
                                Column {
                                    Text(diff.field, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(stringResource(R.string.pf_conflict_server_label, diff.serverText), style = MaterialTheme.typography.bodySmall)
                                    Text(stringResource(R.string.pf_conflict_mine_label, diff.clientText), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val first = conflict.diffs.firstOrNull()
                                OutlinedButton(onClick = {
                                    launchWork { repository.resolveShelfConflict(conflict.id, mapOf(conflict.group to ConflictChoice.SERVER)) }
                                }) {
                                    Text(stringResource(R.string.pf_keep_server, shortPreview(first?.serverText.orEmpty())))
                                }
                                Button(onClick = {
                                    launchWork { repository.resolveShelfConflict(conflict.id, mapOf(conflict.group to ConflictChoice.MINE)) }
                                }) {
                                    Text(stringResource(R.string.pf_keep_mine, shortPreview(first?.clientText.orEmpty())))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Optional closing prompt after marking a title finished.
        if (prompt != null) {
            FinishPromptCard(prompt = prompt!!, homeVm = homeVm)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FinishPromptCard(prompt: CompletionPrompt, homeVm: HomeViewModel) {
    var rating by remember(prompt.id) { mutableFloatStateOf(7.5f) }
    var hasRating by remember(prompt.id) { mutableStateOf(false) }
    var review by remember(prompt.id) { mutableStateOf("") }

    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.pf_completion_prompt), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(prompt.title, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (hasRating) String.format(LocalConfiguration.current.locales[0], "%.1f / 10", rating) else "— / 10",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { hasRating = false }) { Text(stringResource(R.string.pf_finish_prompt_later)) }
            }
            Slider(
                value = rating,
                onValueChange = { raw -> rating = Math.round(raw * 2f) / 2f; hasRating = true },
                valueRange = 1f..10f,
                steps = 17,
            )
            OutlinedTextField(
                value = review,
                onValueChange = { review = it.take(2_000) },
                label = { Text(stringResource(R.string.pf_private_review_hint)) },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    homeVm.saveCompletionPrompt(if (hasRating) rating.toDouble() else null, review)
                }) { Text(stringResource(R.string.save)) }
                TextButton(onClick = { homeVm.dismissCompletionPrompt() }) {
                    Text(stringResource(R.string.pf_finish_prompt_later))
                }
            }
        }
    }
}
