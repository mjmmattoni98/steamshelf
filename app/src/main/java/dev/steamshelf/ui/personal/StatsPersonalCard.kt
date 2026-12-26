package dev.steamshelf.ui.personal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.steamshelf.R
import dev.steamshelf.SteamShelfApp
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.formatDate
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun StatsPersonalCard(onOpenRecap: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as? SteamShelfApp)?.container ?: return
    val repository = container.repository
    val scope = rememberCoroutineScope()
    val serverConnection by container.settings.serverConnection.collectAsStateWithLifecycle(initialValue = null)
    val linked = serverConnection != null
    val source = remember(linked) { container.achievementSource(linked) }
    val stats by source.stats.collectAsStateWithLifecycle()
    val summaries by source.summaries.collectAsStateWithLifecycle()
    val milestones by source.milestones.collectAsStateWithLifecycle()
    val syncing by source.syncing.collectAsStateWithLifecycle()
    val shelf by repository.shelf.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]

    LaunchedEffect(linked) {
        try {
            source.refresh(false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionCard(stringResource(R.string.pf_achievement_stats)) {
            Text(
                stringResource(R.string.pf_100_games, stats.completed100Games),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                stringResource(R.string.pf_avg_completion, stats.averageCompletionPercent.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
            )
            val totalUnlocked = summaries.values.sumOf { it.unlocked }
            val totalAchievements = summaries.values.sumOf { it.total }
            if (totalAchievements > 0) {
                Text(
                    stringResource(R.string.pf_achievements_summary, totalUnlocked, totalAchievements, (totalUnlocked * 100 / totalAchievements)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                enabled = !syncing,
                onClick = {
                    scope.launch {
                        try { source.refresh(true) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                    }
                },
            ) { Text(stringResource(R.string.pf_refresh_achievements)) }

            if (stats.rarestUnlocks.isNotEmpty()) {
                Text(stringResource(R.string.pf_rarest), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                stats.rarestUnlocks.take(8).forEach { rare ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val iconUrl = rare.iconUrl
                        if (!iconUrl.isNullOrBlank() && iconUrl.startsWith("https://")) {
                            AsyncImage(
                                model = iconUrl,
                                contentDescription = null,
                                modifier = Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)),
                                contentScale = ContentScale.Fit,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(rare.displayName.ifBlank { rare.internalName }, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text(
                                rare.gameName + (rare.globalPercent?.let { " · " + String.format(locale, "%.1f%%", it) }.orEmpty()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        SectionCard(stringResource(R.string.pf_session_stats)) {
            val records = shelf.sessionHistory
            val totalSeconds = records.sumOf { it.durationSeconds }
            val hoursText = String.format(locale, "%.1f h", totalSeconds / 3600.0)
            Text(
                stringResource(R.string.pf_session_stats_summary, records.size, hoursText),
                style = MaterialTheme.typography.bodyMedium,
            )
            records.take(10).forEach { r ->
                val mins = ((r.durationSeconds + 59) / 60).toInt().coerceAtLeast(1)
                Text(
                    "${r.title} · ${mins} min · ${formatDate(r.endedAt / 1000)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(stringResource(R.string.pf_milestone_diary)) {
            val sorted = milestones.sortedByDescending { it.achievedAt }
            if (sorted.isEmpty()) {
                Text(stringResource(R.string.pf_milestones), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            sorted.take(30).forEach { m ->
                Text(
                    "${m.threshold}% · ${m.gameName} · ${formatDate(m.achievedAt / 1000)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        SectionCard(stringResource(R.string.pf_recap)) {
            Text(stringResource(R.string.pf_recap_local), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onOpenRecap, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pf_recap_open))
            }
        }
    }
}
