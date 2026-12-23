package dev.steamshelf.ui.stats

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.media.Kind
import dev.steamshelf.model.GameRating
import dev.steamshelf.shelf.Diary
import dev.steamshelf.shelf.DiaryEntry
import dev.steamshelf.shelf.YearReview
import dev.steamshelf.ui.common.formatDay
import dev.steamshelf.ui.shelf.ShelfCover
import dev.steamshelf.ui.shelf.colors
import dev.steamshelf.ui.shelf.formatDuration
import dev.steamshelf.ui.shelf.pluralRes
import dev.steamshelf.ui.shelf.singularRes
import java.time.Year
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

private const val DIARY_PREVIEW = 30

/** What was finished and when, with a review of the chosen year; the web's Diary section in Compose. */
@Composable
internal fun DiarySection(diary: Diary, onOpen: (String) -> Unit) {
    // Kept as a number, which survives a restart of the screen; 0 for every year.
    var chosen by rememberSaveable { mutableStateOf(diary.years.firstOrNull()?.value ?: 0) }
    var all by rememberSaveable(chosen) { mutableStateOf(false) }
    val year = chosen.takeIf { it != 0 }?.let { Year.of(it) }?.takeIf { it in diary.years }
    val entries = remember(diary, year) { diary.of(year) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        BoxTitle(R.string.diary_title)
        if (diary.entries.isEmpty()) Sub(stringResource(R.string.diary_empty)) else {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(year == null, { chosen = 0 }, { Text(stringResource(R.string.diary_all_years)) })
                diary.years.forEach { option -> FilterChip(option == year, { chosen = option.value }, { Text(option.toString()) }) }
            }
        }
        if (year != null) {
            val review = remember(diary, year) { diary.review(year) }
            AdaptiveGrid(minWidth = 360.dp, gap = 20.dp, cells = listOf({ Review(review, onOpen) }, { Months(review) }))
        }
        if (entries.isNotEmpty()) StatsBox {
            (if (all) entries else entries.take(DIARY_PREVIEW)).forEach { DiaryRow(it, onOpen) }
            if (!all && entries.size > DIARY_PREVIEW) TextButton(onClick = { all = true }) { Text(stringResource(R.string.diary_show_all, entries.size)) }
        }
        if (year == null && diary.undated > 0) Sub(pluralStringResource(R.plurals.diary_undated, diary.undated, diary.undated))
    }
}

@Composable
private fun DiaryRow(entry: DiaryEntry, onOpen: (String) -> Unit) {
    val res = LocalResources.current
    val item = entry.item
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(item.key) },
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        ShelfCover(item, Modifier.width(36.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(5.dp)))
        Column(Modifier.weight(1f)) {
            Text(item.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Sub(listOfNotNull(res.getString(item.kind.singularRes()), formatDay(entry.date),
                entry.days?.takeIf { it > 1 }?.let { res.getQuantityString(R.plurals.diary_days, it, it) },
                entry.time.takeIf { entry.again }?.let { res.getString(R.string.diary_again, it) }).joinToString(" · "))
        }
        item.rating?.let { Sub("★ ${GameRating.format(it)}") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Review(review: YearReview, onOpen: (String) -> Unit) = StatsBox {
    val res = LocalResources.current
    Text(stringResource(R.string.diary_year, review.year.value), style = display(20))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Fact(stringResource(R.string.diary_finished), review.finished.toString())
        if (review.minutes > 0) Fact(stringResource(R.string.diary_time), formatDuration(res, review.minutes))
        if (review.pages > 0) Fact(stringResource(R.string.diary_pages), "%,d".format(review.pages))
        review.averageRating?.let { Fact(stringResource(R.string.diary_average), "%.1f".format(it)) }
    }
    Sub(kinds(res, review.byKind))
    review.longest?.let { Sub(stringResource(R.string.diary_longest, it.item.title)) }
    review.best.forEach { best ->
        Text("★ ${GameRating.format(best.item.rating ?: 0.0)}  ${best.item.title}", Modifier.clickable(role = Role.Button) { onOpen(best.item.key) })
    }
}

private fun kinds(res: Resources, counts: Map<Kind, Int>) = counts.entries.joinToString(" · ") { (kind, n) -> "${res.getString(kind.pluralRes())}: $n" }

@Composable
private fun Fact(label: String, value: String) = Column {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = display(28))
}

/** One bar a month, in the colours of the categories. */
@Composable
private fun Months(review: YearReview) = StatsBox {
    val res = LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    val most = review.months.maxOf { it.second.values.sum() }.coerceAtLeast(1)
    BoxTitle(R.string.diary_by_month)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
        review.months.forEach { (month, counts) -> Month(month, counts, most, res, locale, Modifier.weight(1f)) }
    }
    if (review.byKind.isNotEmpty()) Sub(kinds(res, review.byKind))
}

@Composable
private fun Month(month: YearMonth, counts: Map<Kind, Int>, most: Int, res: Resources, locale: Locale, modifier: Modifier) {
    val total = counts.values.sum()
    val name = month.month.getDisplayName(TextStyle.FULL_STANDALONE, locale)
    Column(
        modifier.clearAndSetSemantics { contentDescription = "$name: $total" + if (total == 0) "" else ". ${kinds(res, counts)}" },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(if (total == 0) "" else total.toString(), style = MaterialTheme.typography.labelSmall)
        counts.entries.reversed().forEach { (kind, n) ->
            Box(Modifier.fillMaxWidth(0.7f).height((120f * n / most).dp).padding(bottom = 1.dp).clip(RoundedCornerShape(2.dp)).background(kind.colors().accent))
        }
        Text(month.month.getDisplayName(TextStyle.NARROW_STANDALONE, locale), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
