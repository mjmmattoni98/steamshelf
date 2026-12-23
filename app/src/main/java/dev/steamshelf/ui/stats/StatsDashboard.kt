package dev.steamshelf.ui.stats

import dev.steamshelf.shelf.Diary
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.steamshelf.R
import dev.steamshelf.media.Activity
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.KindStats
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.MonthRating
import dev.steamshelf.media.Stage
import dev.steamshelf.media.StatsSummary
import dev.steamshelf.media.View
import dev.steamshelf.media.Work
import dev.steamshelf.media.themeLabel
import dev.steamshelf.model.GameRating
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfStats
import dev.steamshelf.ui.common.shortRelativeDate
import dev.steamshelf.ui.shelf.labelRes
import dev.steamshelf.ui.shelf.pluralRes
import dev.steamshelf.ui.shelf.singularRes
import dev.steamshelf.ui.theme.Coral
import dev.steamshelf.ui.theme.DisplayFont
import dev.steamshelf.ui.theme.LocalDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.YearMonth
import java.time.format.TextStyle as MonthStyle
import java.util.Locale
import kotlin.math.roundToInt

private val STAGE_ORDER = listOf(Stage.DONE, Stage.ACTIVE, Stage.PENDING, Stage.DROPPED)
private const val HISTORY_PREVIEW = 12
private const val HISTORY_MAX = 100

/**
 * The web's Stats page (server: StatsViews.kt) in Compose: same figures, sections, order and colours.
 * [index] gives the estimated hours, which count hidden titles out as the web does.
 */
@Composable
fun StatsDashboard(
    view: View,
    index: ShelfIndex?,
    locale: MediaLocale,
    onOpenTitle: (Work) -> Unit,
    onOpenKind: (Kind) -> Unit,
    onOpenTheme: (String) -> Unit,
    onOpenKey: (String) -> Unit = {},
) {
    val diary by produceState<Diary?>(null, index) {
        if (index != null) value = withContext(Dispatchers.Default) { Diary.of(index) }
    }
    val summary by produceState<StatsSummary?>(null, view.library) {
        value = withContext(Dispatchers.Default) { view.library.summary() }
    }
    val minutesSpent by produceState<Long?>(null, index) {
        if (index != null) {
            value = withContext(Dispatchers.Default) { ShelfStats.of(index.items.filterNot { it.hidden }).minutesSpent }
        }
    }
    val stats = summary
    val minutes = minutesSpent
    if (stats == null || minutes == null) {
        Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(28.dp)) {
        Text(
            stringResource(R.string.stats_heading),
            style = display(36, FontWeight.Bold),
            modifier = Modifier.semantics { heading() },
        )
        if (stats.total == 0) {
            StatsBox {
                BoxTitle(R.string.stats_empty_title)
                Sub(stringResource(R.string.stats_empty_message))
            }
            return@Column
        }
        Kpis(stats, minutes)
        AdaptiveGrid(
            minWidth = 360.dp,
            gap = 20.dp,
            cells = listOf(
                { ByCategory(stats.kinds, onOpenKind) },
                { RatingByMonth(stats.monthly) },
            ),
        )
        diary?.let { DiarySection(it, onOpenKey) }
        AdaptiveGrid(
            minWidth = 360.dp,
            gap = 20.dp,
            cells = listOf(
                { Themes(stats.themes, locale, onOpenTheme) },
                { TopRated(stats.topRated, onOpenTitle) },
                { History(view.shelf.history, locale, index, onOpenKey) },
            ),
        )
    }
}

// ---- Sections ----

@Composable
private fun Kpis(stats: StatsSummary, minutes: Long) {
    val done = stats.count(Stage.DONE)
    val hours = minutes / 60
    AdaptiveGrid(
        minWidth = 220.dp,
        gap = 16.dp,
        equalHeight = true,
        cells = listOf(
            {
                Kpi(
                    R.string.stats_completed,
                    number(done),
                    stringResource(R.string.stats_completed_note, (done * 100.0 / stats.total).roundToInt(), number(stats.count(Stage.ACTIVE))),
                )
            },
            {
                Kpi(
                    R.string.stats_hours,
                    number(hours),
                    if (hours >= 48) stringResource(R.string.stats_hours_days, number(hours / 24)) else stringResource(R.string.stats_hours_note),
                )
            },
            {
                Kpi(
                    R.string.stats_average,
                    stats.averageRating?.let(::oneDecimal) ?: "—",
                    if (stats.rated == 0) stringResource(R.string.stats_no_ratings)
                    else pluralStringResource(R.plurals.stats_ratings, stats.rated, number(stats.rated)),
                )
            },
            {
                Kpi(
                    R.string.stats_in_library,
                    number(stats.total),
                    stringResource(
                        R.string.stats_in_library_note,
                        pluralStringResource(R.plurals.stats_titles, stats.saved, number(stats.saved)),
                        pluralStringResource(R.plurals.stats_games, stats.ownedGames, number(stats.ownedGames)),
                    ),
                )
            },
        ),
    )
}

@Composable
private fun Kpi(@StringRes label: Int, value: String, note: String) {
    StatsBox(Modifier.fillMaxHeight().semantics(mergeDescendants = true) {}, spacing = 8.dp) {
        Text(
            stringResource(label).uppercase(LocalConfiguration.current.locales[0]),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.08.em),
        )
        Text(value, style = display(40))
        Sub(note)
    }
}

@Composable
private fun ByCategory(kinds: List<KindStats>, onOpenKind: (Kind) -> Unit) = StatsBox {
    BoxTitle(R.string.stats_by_category)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        STAGE_ORDER.forEach { stage ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).stageFill(stage))
                Sub(stringResource(stage.labelRes()))
            }
        }
    }
    val uiLocale = LocalConfiguration.current.locales[0]
    kinds.forEach { kind ->
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button) { onOpenKind(kind.kind) },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(kind.kind.pluralRes()),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    textDecoration = TextDecoration.Underline,
                    modifier = Modifier.weight(1f),
                )
                Sub(number(kind.total))
            }
            StageBar(kind)
            val counts = STAGE_ORDER.map { "${number(kind.stages[it] ?: 0)} ${stringResource(it.labelRes()).lowercase(uiLocale)}" }
            Sub(counts.joinToString(" · "))
        }
    }
}

/** Shares of each status; the line under it says the same in words. */
@Composable
private fun StageBar(kind: KindStats) {
    Row(
        Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(4.dp)),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        STAGE_ORDER.forEach { stage ->
            val share = (kind.stages[stage] ?: 0).toFloat() / kind.total
            // A single title in a big library still gets a visible sliver.
            if (share > 0f) Box(Modifier.weight(share.coerceAtLeast(0.008f)).fillMaxHeight().stageFill(stage))
        }
    }
}

@Composable
private fun RatingByMonth(monthly: List<MonthRating>) = StatsBox {
    BoxTitle(R.string.stats_by_month)
    if (monthly.isEmpty()) {
        Sub(stringResource(R.string.stats_by_month_empty))
        return@StatsBox
    }
    val best = monthly.maxBy { it.average }
    Sub(stringResource(R.string.stats_by_month_best, monthLabel(best.month), oneDecimal(best.average)))
    // Value, bar and month share a column, so a label can't drift away from its bar.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        monthly.forEach { month ->
            val description = "${monthLabel(month.month)} · ${oneDecimal(month.average)}"
            val line = MaterialTheme.colorScheme.outlineVariant
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .width(64.dp)
                    .clearAndSetSemantics { contentDescription = description },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ColumnLabel(oneDecimal(month.average), MaterialTheme.colorScheme.onSurface, FontWeight.SemiBold)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        // The baseline runs through the gaps between columns.
                        .drawBehind {
                            val gap = 2.dp.toPx()
                            drawLine(line, Offset(-gap, size.height), Offset(size.width + gap, size.height), 1.dp.toPx())
                        },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        Modifier
                            .width(24.dp)
                            .fillMaxWidth(0.7f)
                            .fillMaxHeight((month.average / 10).toFloat().coerceIn(0.02f, 1f))
                            .background(Coral, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)),
                    )
                }
                ColumnLabel(monthLabel(month.month, year = false), MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ColumnLabel(text: String, color: Color, weight: FontWeight = FontWeight.Normal) = Text(
    text,
    color = color,
    style = MaterialTheme.typography.bodySmall.copy(fontWeight = weight, letterSpacing = 0.sp),
    maxLines = 1,
    softWrap = false,
    overflow = TextOverflow.Visible,
)

@Composable
private fun Themes(themes: List<String>, locale: MediaLocale, onOpenTheme: (String) -> Unit) = StatsBox {
    BoxTitle(R.string.stats_themes)
    Sub(stringResource(R.string.stats_themes_note))
    if (themes.isEmpty()) return@StatsBox
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        themes.forEach { theme ->
            Surface(
                onClick = { onOpenTheme(theme) },
                shape = CircleShape,
                color = if (LocalDarkTheme.current) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Box(Modifier.heightIn(min = 40.dp).padding(horizontal = 13.dp), contentAlignment = Alignment.Center) {
                    Text(themeLabel(theme, locale), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun TopRated(entries: List<Entry>, onOpenTitle: (Work) -> Unit) = StatsBox {
    BoxTitle(R.string.stats_top_rated)
    if (entries.isEmpty()) {
        Sub(stringResource(R.string.stats_top_rated_empty))
        return@StatsBox
    }
    Column {
        entries.forEach { entry ->
            val muted = subSpan()
            val link = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline)
            val kind = stringResource(entry.work.kind.singularRes())
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { onOpenTitle(entry.work) }
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    buildAnnotatedString {
                        entry.rating?.let { withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(GameRating.format(it)) } }
                        append(" ")
                        withStyle(link) { append(entry.work.title) }
                        withStyle(muted) { append(" · $kind") }
                    },
                )
            }
        }
    }
}

@Composable
private fun History(history: List<Activity>, locale: MediaLocale, index: ShelfIndex?, onOpenKey: (String) -> Unit) = StatsBox {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val res = LocalResources.current
    BoxTitle(R.string.stats_history)
    if (history.isEmpty()) {
        Sub(stringResource(R.string.stats_history_empty))
        return@StatsBox
    }
    history.take(if (expanded) HISTORY_MAX else HISTORY_PREVIEW).forEach { event ->
        val muted = subSpan()
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(event.title) }
                withStyle(muted) { append(" · ${event.describe(locale)} · ${shortRelativeDate(res, event.date / 1000)}") }
            },
            modifier = if (index?.get(event.key) != null) Modifier.clickable(role = Role.Button) { onOpenKey(event.key) } else Modifier,
        )
    }
    if (expanded && history.size > HISTORY_MAX) {
        Sub(stringResource(R.string.media_history_capped, HISTORY_MAX, history.size))
    }
    if (history.size > HISTORY_PREVIEW) {
        TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
            Text(stringResource(if (expanded) R.string.media_show_less else R.string.stats_history_more))
        }
    }
}

// ---- Building blocks ----

/** The web's bordered box (`.s-box`). */
@Composable
internal fun StatsBox(modifier: Modifier = Modifier, spacing: Dp = 14.dp, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = if (LocalDarkTheme.current) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

/** As many equal columns of at least [minWidth] as fit, like CSS `repeat(auto-fit, minmax(…, 1fr))`. */
@Composable
internal fun AdaptiveGrid(minWidth: Dp, gap: Dp, cells: List<@Composable () -> Unit>, equalHeight: Boolean = false) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = ((maxWidth + gap) / (minWidth + gap)).toInt().coerceIn(1, cells.size)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            if (columns == 1) {
                cells.forEach { it() }
            } else {
                cells.chunked(columns).forEach { row ->
                    Row(
                        if (equalHeight) Modifier.height(IntrinsicSize.Min) else Modifier,
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        row.forEach { cell -> Box(Modifier.weight(1f)) { cell() } }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BoxTitle(@StringRes label: Int) =
    Text(stringResource(label), style = display(20), modifier = Modifier.semantics { heading() })

@Composable
internal fun Sub(text: String) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun subSpan() = SpanStyle(
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontSize = MaterialTheme.typography.bodyMedium.fontSize,
)

internal fun display(size: Int, weight: FontWeight = FontWeight.SemiBold) =
    TextStyle(fontFamily = DisplayFont, fontSize = size.sp, lineHeight = 1.1.em, fontWeight = weight, letterSpacing = (-0.02).em)

/** Progress, not identity: ink, accent and greys, so no status looks like a category's colour. Dropped is hatched. */
@Composable
private fun Modifier.stageFill(stage: Stage): Modifier {
    val outline = MaterialTheme.colorScheme.outline
    return when (stage) {
        Stage.DONE -> background(MaterialTheme.colorScheme.onSurface)
        Stage.ACTIVE -> background(Coral)
        Stage.PENDING -> background(outline)
        Stage.DROPPED -> drawBehind {
            val stroke = 1.dp.toPx()
            clipRect {
                var x = 0f
                while (x < size.width + size.height) {
                    drawLine(outline, Offset(x, 0f), Offset(x - size.height, size.height), 2 * stroke)
                    x += 7 * stroke
                }
            }
            drawRect(
                outline,
                topLeft = Offset(stroke / 2, stroke / 2),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(stroke),
            )
        }
    }
}

private fun number(value: Number): String = NumberFormat.getIntegerInstance().format(value.toLong())

private fun oneDecimal(value: Double): String = String.format(Locale.getDefault(), "%.1f", value)

/** "2026-08" as "Aug 2026", or "Aug" without the [year]. */
private fun monthLabel(key: String, year: Boolean = true): String {
    val month = runCatching { YearMonth.parse(key) }.getOrNull() ?: return key
    val name = month.month.getDisplayName(MonthStyle.SHORT_STANDALONE, Locale.getDefault())
    return if (year) "$name ${month.year}" else name
}
