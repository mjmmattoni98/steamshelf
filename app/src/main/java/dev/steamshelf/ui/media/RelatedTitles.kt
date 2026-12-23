package dev.steamshelf.ui.media

import java.time.LocalDate
import dev.steamshelf.media.upNext
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Group
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.View

/** The open title's saga in order, more by the same creator and titles like it. */
internal fun LazyListScope.related(view: View, entries: Map<String, Entry>, locale: MediaLocale, onOpen: (String) -> Unit) {
    view.groups.forEachIndexed { index, group ->
        item(key = "related-heading-$index") { Heading(group.title) }
        group.upNext(LocalDate.now().year) { entries[it.key]?.stage }?.let { next ->
            item(key = "related-next-$index") { Caption(stringResource(R.string.saga_next, next.done, next.total, next.work.title)) }
        }
        item(key = "related-row-$index") { WorkRow(group, view, entries, locale, onOpen) }
    }
    if (view.groups.isEmpty() && view.results.warnings.isNotEmpty()) {
        item(key = "related-unavailable") { Caption(stringResource(R.string.media_related_unavailable)) }
    }
}

/** One scrolling row of titles. A saga shows its numbers and marks the title that is already open. */
@Composable
internal fun WorkRow(group: Group, view: View, entries: Map<String, Entry>, locale: MediaLocale, onOpen: (String) -> Unit) {
    val openKey = view.detail?.work?.key
    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(group.picks, key = { it.work.key }) { pick ->
            val open = pick.work.key == openKey
            Card(
                onClick = { onOpen(view.openKey(pick.work, group)) },
                enabled = !open,
                border = if (open) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                modifier = Modifier.width(154.dp),
            ) {
                Cover(pick.work, Modifier.fillMaxWidth())
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (open) {
                        Text(
                            stringResource(R.string.media_related_current),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    WorkLabel(pick, entries[pick.work.key], locale, group.positions[pick.work.key])
                }
            }
        }
    }
}
