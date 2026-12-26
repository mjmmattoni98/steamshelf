package dev.steamshelf.ui.shelf

import androidx.compose.ui.text.font.FontStyle
import dev.steamshelf.shelf.done
import dev.steamshelf.shelf.LogStep
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.GameRating
import dev.steamshelf.shelf.PlanAction
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.TimeBucket
import dev.steamshelf.shelf.TonightPlan
import dev.steamshelf.ui.common.ArtworkImage
import dev.steamshelf.ui.common.DeckPill
import dev.steamshelf.ui.common.HltbPill
import dev.steamshelf.ui.common.LibrarySourcePill
import dev.steamshelf.ui.common.ProtonPill
import dev.steamshelf.ui.common.RatingPill
import dev.steamshelf.ui.common.StatusPill
import java.text.NumberFormat
import kotlin.math.roundToInt

// ---- Category colours: one per kind, always paired with the kind as text ----

data class KindColors(val accent: Color, val cover: Color)

fun Kind.colors(): KindColors = when (this) {
    Kind.GAME -> KindColors(Color(0xFF7CC6F2), Color(0xFF123049))
    Kind.MOVIE -> KindColors(Color(0xFFF5B46A), Color(0xFF3A2610))
    Kind.SERIES -> KindColors(Color(0xFFC3A3F5), Color(0xFF2A1F43))
    Kind.ANIME -> KindColors(Color(0xFFF592B8), Color(0xFF3B1829))
    Kind.BOOK -> KindColors(Color(0xFF8FD79A), Color(0xFF163420))
}

// ---- Labels ----

/** "Game", "Movie": one title's category. */
@StringRes
fun Kind.singularRes(): Int = when (this) {
    Kind.GAME -> R.string.kind_game
    Kind.MOVIE -> R.string.kind_movie
    Kind.SERIES -> R.string.kind_series
    Kind.ANIME -> R.string.kind_anime
    Kind.BOOK -> R.string.kind_book
}

/** "Games", "Movies": a category of the library. */
@StringRes
fun Kind.pluralRes(): Int = when (this) {
    Kind.GAME -> R.string.kinds_game
    Kind.MOVIE -> R.string.kinds_movie
    Kind.SERIES -> R.string.kinds_series
    Kind.ANIME -> R.string.kinds_anime
    Kind.BOOK -> R.string.kinds_book
}

@StringRes
fun Stage.labelRes(): Int = when (this) {
    Stage.PENDING -> R.string.stage_pending
    Stage.ACTIVE -> R.string.stage_active
    Stage.DONE -> R.string.stage_done
    Stage.DROPPED -> R.string.stage_dropped
}

@StringRes
fun TimeBucket.labelRes(): Int = when (this) {
    TimeBucket.UNDER_2H -> R.string.time_under_2h
    TimeBucket.SHORT -> R.string.time_short
    TimeBucket.MEDIUM -> R.string.time_medium
    TimeBucket.LONG -> R.string.time_long
    TimeBucket.VERY_LONG -> R.string.time_very_long
    TimeBucket.UNKNOWN -> R.string.time_unknown
}

@StringRes
fun ShelfSortField.labelRes(): Int = when (this) {
    ShelfSortField.LAST_ACTIVITY -> R.string.shelf_sort_last_activity
    ShelfSortField.NAME -> R.string.sort_name
    ShelfSortField.TIME_TO_FINISH -> R.string.shelf_sort_time_to_finish
    ShelfSortField.TIME_LEFT -> R.string.shelf_sort_time_left
    ShelfSortField.USER_RATING -> R.string.sort_user_rating
    ShelfSortField.COMMUNITY -> R.string.shelf_sort_community
    ShelfSortField.RELEASE -> R.string.sort_release
    ShelfSortField.PLAYTIME -> R.string.shelf_sort_playtime
    ShelfSortField.PROTONDB -> R.string.shelf_sort_protondb
    ShelfSortField.STEAM_REVIEWS -> R.string.shelf_sort_steam_reviews
}

/** "45 min", "3 h 20 min", "1,234 h". */
fun formatDuration(res: Resources, minutes: Long): String = when {
    minutes < 60 -> res.getString(R.string.unit_minutes, minutes.coerceAtLeast(0).toString())
    minutes < 600 -> {
        val h = minutes / 60
        val m = ((minutes % 60) / 5) * 5
        if (m == 0L) res.getString(R.string.unit_hours, h.toString())
        else res.getString(R.string.unit_hours_minutes, h.toInt(), m.toInt())
    }
    else -> res.getString(R.string.unit_hours, NumberFormat.getIntegerInstance().format((minutes / 60.0).roundToInt()))
}

fun formatDuration(res: Resources, minutes: Int): String = formatDuration(res, minutes.toLong())

/** The short line under a title: where it's at, in its own terms. */
fun progressLine(res: Resources, item: ShelfItem): String {
    val entry = item.entry
    val game = item.game
    val line = when {
        game != null -> {
            val known = game.game.playtimeKnown
            val minutes = game.game.playtimeForever
            val played = when {
                !known -> res.getString(R.string.playtime_unavailable)
                minutes == 0 -> res.getString(R.string.never_played)
                else -> formatDuration(res, minutes)
            }
            val length = game.beatHours?.let { formatDuration(res, (it * 60).roundToInt()) }
            val first = when {
                length == null -> played
                known && minutes == 0 -> res.getString(R.string.line_game_length, played, length)
                else -> res.getString(R.string.line_game_of, played, length)
            }
            val left = item.minutesLeft?.takeIf { it > 0 && item.stage == Stage.ACTIVE }
                ?.let { res.getString(R.string.line_left, formatDuration(res, it)) }
            listOfNotNull(first, left).joinToString(" · ")
        }
        entry != null -> {
            val total = entry.work.total
            when (item.kind) {
                Kind.SERIES -> when {
                    entry.progress <= 0 -> ""
                    // The total of a series counts every season, so the line shows the length of this one.
                    else -> entry.work.seasons.getOrNull(entry.season - 1)?.takeIf { it > 0 }
                        ?.let { res.getString(R.string.line_series_total, entry.season, entry.progress, it) }
                        ?: res.getString(R.string.line_series, entry.season, entry.progress)
                }.let { if (entry.caughtUp && it.isNotEmpty()) res.getString(R.string.line_up_to_date, it) else it }
                Kind.ANIME -> when {
                    entry.progress <= 0 -> ""
                    total != null -> res.getString(R.string.line_anime_total, entry.progress, total)
                    else -> res.getString(R.string.line_anime, entry.progress)
                }
                Kind.BOOK -> when {
                    entry.percent && entry.progress > 0 -> res.getString(R.string.line_book_percent, entry.progress)
                    entry.progress > 0 && total != null -> res.getString(R.string.line_book_page_total, entry.progress, total)
                    entry.progress > 0 -> res.getString(R.string.line_book_page, entry.progress)
                    else -> listOfNotNull(
                        item.creator.ifBlank { null },
                        total?.let { res.getQuantityString(R.plurals.line_book_pages, it, it) },
                    ).joinToString(" · ")
                }
                Kind.MOVIE -> listOfNotNull(
                    item.year?.toString(),
                    entry.work.minutes?.let { res.getString(R.string.unit_minutes, it.toString()) },
                ).joinToString(" · ")
                Kind.GAME -> if (entry.progress > 0) formatDuration(res, entry.progress) else ""
            }
        }
        else -> ""
    }
    return line.ifBlank { res.getString(item.stage.labelRes()) }
}

fun planText(res: Resources, plan: TonightPlan): String = when (plan.action) {
    PlanAction.FINISH -> res.getString(R.string.plan_finish, formatDuration(res, plan.minutes))
    PlanAction.EPISODES -> (plan.count ?: 1).let { res.getQuantityString(R.plurals.plan_episodes, it, it, formatDuration(res, plan.minutes)) }
    PlanAction.PAGES -> (plan.count ?: 1).let { res.getQuantityString(R.plurals.plan_pages, it, it, formatDuration(res, plan.minutes)) }
    PlanAction.SESSION -> plan.item.minutesLeft?.takeIf { it > 0 }
        ?.let { res.getString(R.string.plan_session_left, formatDuration(res, plan.minutes), formatDuration(res, it)) }
        ?: res.getString(R.string.plan_session, formatDuration(res, plan.minutes))
}

/** "Game · 3 h of ~12 h": category as text, then progress. */
@Composable
fun kindLine(item: ShelfItem): String {
    val res = LocalResources.current
    return res.getString(R.string.joined_with_dot, res.getString(item.kind.singularRes()), progressLine(res, item))
}

// ---- Covers and cards ----

/**
 * A typeset cover in the category colour, with the stored artwork on top when there is one. Falls through
 * the item's image list (Steam's newer games use hashed asset paths), then shows the title alone.
 */
@Composable
fun ShelfCover(item: ShelfItem, modifier: Modifier = Modifier, images: List<String> = item.images) {
    val colors = item.kind.colors()
    var index by remember(images) { mutableIntStateOf(0) }
    Box(modifier.background(colors.cover), contentAlignment = Alignment.Center) {
        Text(
            item.title,
            color = colors.accent,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(8.dp),
        )
        images.getOrNull(index)?.let { url ->
            ArtworkImage(url, contentDescription = null, modifier = Modifier.matchParentSize(), onError = { index++ })
        }
    }
}

@Composable
private fun ProgressStrip(item: ShelfItem, color: Color, modifier: Modifier = Modifier) {
    val progress = item.progress?.takeIf { it > 0f && item.stage != Stage.DONE } ?: return
    LinearProgressIndicator(
        progress = { progress },
        color = color,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        drawStopIndicator = {},
        gapSize = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .height(3.dp),
    )
}

@Composable
private fun hideLabel(item: ShelfItem): String =
    stringResource(if (item.hidden) R.string.library_unhide_game else R.string.library_hide_game, item.title)

/** A poster card for grids and lanes. */
@Composable
fun ShelfCard(
    item: ShelfItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onToggleHidden: (() -> Unit)? = null,
    subtitle: String? = null,
) {
    val colors = item.kind.colors()
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f),
        ) {
            ShelfCover(item, Modifier.matchParentSize())
            item.game?.logoUrl?.let { logo ->
                ArtworkImage(
                    logo,
                    contentDescription = null,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(8.dp)
                        .fillMaxWidth()
                        .height(36.dp),
                )
            }
            val badge = when {
                item.hidden -> stringResource(R.string.status_hidden)
                item.rating != null -> "★ ${GameRating.format(item.rating!!)}"
                else -> null
            }
            if (badge != null) {
                Text(
                    badge,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xB3000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            if (onToggleHidden != null) {
                val label = hideLabel(item)
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(48.dp)
                        .clickable(role = Role.Button, onClickLabel = label, onClick = onToggleHidden),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color(0x99000000)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (item.hidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                            contentDescription = label,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        ProgressStrip(item, colors.accent)
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(item.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle ?: kindLine(item),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A list row: thumbnail, title, category and progress, game badges, hide button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShelfRow(
    item: ShelfItem,
    onClick: () -> Unit,
    onToggleHidden: () -> Unit,
    modifier: Modifier = Modifier,
    /** The search that found it, to show the piece of the notes that matched. */
    query: String = "",
) {
    val colors = item.kind.colors()
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(Modifier.padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .width(4.dp)
                    .height(64.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.accent),
            )
            ShelfCover(
                item,
                Modifier
                    .padding(start = 6.dp)
                    .width(48.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(6.dp)),
            )
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    kindLine(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                item.noteExcerpt(query)?.let {
                    Text(stringResource(R.string.found_in_notes, it), style = MaterialTheme.typography.bodySmall, fontStyle = FontStyle.Italic)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val game = item.game
                    if (game != null) {
                        LibrarySourcePill(game.source, game.familyShared)
                        StatusPill(game.status)
                        RatingPill(game.rating)
                        ProtonPill(game.protonTier, game.linuxNative)
                        DeckPill(game.deck, showLabelPrefix = false)
                        HltbPill(game.beatHours, uncertain = game.hltbNeedsReview)
                    } else {
                        RatingPill(item.rating)
                    }
                }
                ProgressStrip(item, colors.accent, Modifier.clip(RoundedCornerShape(2.dp)))
            }
            IconButton(onClick = onToggleHidden, modifier = Modifier.size(48.dp)) {
                Icon(
                    if (item.hidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                    contentDescription = hideLabel(item),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** A Tonight plan: category and time, title, what to do, progress. */
@Composable
fun PlanCard(plan: TonightPlan, budget: Int, onClick: () -> Unit, modifier: Modifier = Modifier, onLog: ((ShelfItem, LogStep) -> Unit)? = null) {
    val res = LocalResources.current
    val item = plan.item
    val colors = item.kind.colors()
    Card(
        onClick = onClick,
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ShelfCover(
                item,
                Modifier
                    .width(56.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp)),
            )
            Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    res.getString(R.string.joined_with_dot, res.getString(item.kind.singularRes()), formatDuration(res, plan.minutes)),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.accent,
                )
                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(planText(res, plan), style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(
                    progress = { (plan.minutes.toFloat() / budget.coerceAtLeast(1)).coerceIn(0.02f, 1f) },
                    color = colors.accent,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                )
                Text(
                    progressLine(res, item),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val step = plan.done
                if (onLog != null && step != null) LogButton(item, step, onLog)
            }
        }
    }
}
