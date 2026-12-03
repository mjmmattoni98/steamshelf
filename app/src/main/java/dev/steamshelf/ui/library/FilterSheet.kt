package dev.steamshelf.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.TagOption
import dev.steamshelf.model.UserRatingFilter
import dev.steamshelf.ui.common.labelRes
import dev.steamshelf.ui.common.toggle

private const val COLLAPSED_TAG_COUNT = 24

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FilterSheet(
    filter: LibraryFilter,
    lists: List<GameList>,
    tags: List<TagOption>,
    resultCount: Int,
    onUpdate: ((LibraryFilter) -> LibraryFilter) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showAllTags by rememberSaveable { mutableStateOf(false) }
    var tagQuery by rememberSaveable { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.filters), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onClear, enabled = filter.activeCount > 0) { Text(stringResource(R.string.filters_reset_all)) }
            }

            if (lists.isNotEmpty()) {
                ChipSection(stringResource(R.string.filter_section_lists)) {
                    Chip(stringResource(R.string.filter_lists_all), filter.listId == null) {
                        onUpdate { it.copy(listId = null) }
                    }
                    lists.forEach { list ->
                        Chip(list.name, filter.listId == list.id) {
                            onUpdate { it.copy(listId = if (it.listId == list.id) null else list.id) }
                        }
                    }
                }
            }

            ChipSection(stringResource(R.string.filter_section_play_status)) {
                PlayStateFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in filter.playStates) {
                        onUpdate { it.copy(playStates = it.playStates.toggle(option)) }
                    }
                }
                Chip(stringResource(R.string.filter_show_hidden), filter.showHidden) {
                    onUpdate { it.copy(showHidden = !it.showHidden) }
                }
            }

            ChipSection(stringResource(R.string.filter_library_source)) {
                LibrarySource.entries.forEach { source ->
                    Chip(source.label, source in filter.sources) {
                        onUpdate { it.copy(sources = it.sources.toggle(source)) }
                    }
                }
            }

            ChipSection(stringResource(R.string.filter_section_proton), stringResource(R.string.filter_section_proton_hint)) {
                ProtonFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in filter.proton) {
                        onUpdate { it.copy(proton = it.proton.toggle(option)) }
                    }
                }
            }

            ChipSection(stringResource(R.string.filter_section_deck)) {
                DeckFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in filter.deck) {
                        onUpdate { it.copy(deck = it.deck.toggle(option)) }
                    }
                }
            }

            ChipSection(stringResource(R.string.filter_section_length), stringResource(R.string.filter_section_length_hint)) {
                LengthFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in filter.length) {
                        onUpdate { it.copy(length = it.length.toggle(option)) }
                    }
                }
                Chip(stringResource(R.string.filter_hltb_needs_review), filter.hltbNeedsReview) {
                    onUpdate { it.copy(hltbNeedsReview = !it.hltbNeedsReview) }
                }
            }

            ChipSection(stringResource(R.string.filter_section_players)) {
                PlayerModeFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in filter.playerModes) {
                        onUpdate { it.copy(playerModes = it.playerModes.toggle(option)) }
                    }
                }
                Chip(stringResource(R.string.filter_full_controller), filter.fullControllerSupport) {
                    onUpdate { it.copy(fullControllerSupport = !it.fullControllerSupport) }
                }
            }

            ChipSection(stringResource(R.string.filter_section_user_rating)) {
                Chip(stringResource(R.string.filter_rating_any), filter.userRating == null) {
                    onUpdate { it.copy(userRating = null) }
                }
                UserRatingFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), filter.userRating == option) {
                        onUpdate { it.copy(userRating = if (it.userRating == option) null else option) }
                    }
                }
            }

            ChipSection(stringResource(R.string.filter_section_reviews)) {
                listOf(
                    0 to R.string.filter_reviews_any,
                    70 to R.string.filter_reviews_70,
                    80 to R.string.filter_reviews_80,
                    90 to R.string.filter_reviews_90,
                ).forEach { (value, label) ->
                    Chip(stringResource(label), filter.minReviewPercent == value) {
                        onUpdate { it.copy(minReviewPercent = value) }
                    }
                }
            }

            if (tags.isNotEmpty()) {
                val needle = tagQuery.trim()
                val visible = remember(tags, filter.tags, needle, showAllTags) {
                    val matching = if (needle.isEmpty()) tags else tags.filter { it.name.contains(needle, ignoreCase = true) }
                    val selected = matching.filter { it.id in filter.tags }
                    val rest = matching.filterNot { it.id in filter.tags }
                    selected + if (showAllTags || needle.isNotEmpty()) rest else rest.take(COLLAPSED_TAG_COUNT)
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.filter_section_tags), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(R.string.filter_section_tags_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (tags.size > COLLAPSED_TAG_COUNT) {
                        OutlinedTextField(
                            value = tagQuery,
                            onValueChange = { tagQuery = it },
                            placeholder = { Text(stringResource(R.string.filter_search_tags)) },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            trailingIcon = {
                                if (tagQuery.isNotEmpty()) {
                                    IconButton(onClick = { tagQuery = "" }) {
                                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.search_clear))
                                    }
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (visible.isEmpty()) {
                        Text(
                            stringResource(R.string.filter_tags_no_match),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            visible.forEach { tag ->
                                Chip(stringResource(R.string.filter_tag_with_count, tag.name, tag.count), tag.id in filter.tags) {
                                    onUpdate { it.copy(tags = it.tags.toggle(tag.id)) }
                                }
                            }
                        }
                    }
                    if (tags.size > COLLAPSED_TAG_COUNT && needle.isEmpty()) {
                        TextButton(onClick = { showAllTags = !showAllTags }) {
                            Text(
                                if (showAllTags) stringResource(R.string.filter_show_fewer_tags)
                                else pluralStringResource(R.plurals.filter_show_all_tags, tags.size, tags.size),
                            )
                        }
                    }
                }
            }

            Button(onClick = onDismiss, modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)) {
                Text(pluralStringResource(R.plurals.filter_show_results, resultCount, resultCount))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipSection(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (subtitle != null) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.height(FilterChipDefaults.IconSize)) }
        } else {
            null
        },
    )
}
