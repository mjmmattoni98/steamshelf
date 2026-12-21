package dev.steamshelf.ui.shelf

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Surface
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
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.UserRatingFilter
import dev.steamshelf.shelf.GamePack
import dev.steamshelf.shelf.GenreOption
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfList
import dev.steamshelf.shelf.TimeBucket
import dev.steamshelf.ui.common.labelRes
import dev.steamshelf.ui.common.toggle

private const val COLLAPSED_GENRE_COUNT = 24

/** Stage order as the Library shows it. */
internal val STAGE_ORDER = listOf(Stage.ACTIVE, Stage.PENDING, Stage.DONE, Stage.DROPPED)

/**
 * “All filters”: the universal groups, then the Games block. The Games block only narrows games and says so;
 * when games are out of scope it is shown as paused rather than hidden, so nothing is silently lost.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ShelfFilterSheet(
    filter: ShelfFilter,
    lists: List<ShelfList>,
    genres: List<GenreOption>,
    tagNames: Map<Int, String>,
    reviewCount: Int,
    resultCount: Int,
    onUpdate: ((ShelfFilter) -> ShelfFilter) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showAllGenres by rememberSaveable { mutableStateOf(false) }
    var genreQuery by rememberSaveable { mutableStateOf("") }
    fun pack(transform: (GamePack) -> GamePack) = onUpdate { it.copy(games = transform(it.games)) }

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
                Text(stringResource(R.string.shelf_all_filters), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onClear, enabled = filter.activeCount > 0) { Text(stringResource(R.string.filters_reset_all)) }
            }

            ChipSection(stringResource(R.string.shelf_filter_status)) {
                STAGE_ORDER.forEach { stage ->
                    Chip(stringResource(stage.labelRes()), stage in filter.stages) {
                        onUpdate { it.copy(stages = it.stages.toggle(stage)) }
                    }
                }
                Chip(stringResource(R.string.shelf_filter_hidden), filter.showHidden) {
                    onUpdate { it.copy(showHidden = !it.showHidden) }
                }
            }

            ChipSection(stringResource(R.string.shelf_filter_time), stringResource(R.string.shelf_filter_time_hint)) {
                TimeBucket.entries.forEach { bucket ->
                    Chip(stringResource(bucket.labelRes()), bucket in filter.time) {
                        onUpdate { it.copy(time = it.time.toggle(bucket)) }
                    }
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

            ChipSection(stringResource(R.string.shelf_filter_community), stringResource(R.string.shelf_filter_community_hint)) {
                listOf(0, 70, 80, 90).forEach { value ->
                    val label = if (value == 0) stringResource(R.string.filter_reviews_any) else stringResource(R.string.shelf_percent_plus, value)
                    Chip(label, filter.minCommunity == value) { onUpdate { it.copy(minCommunity = value) } }
                }
            }

            ChipSection(stringResource(R.string.shelf_filter_critics)) {
                Chip(stringResource(R.string.shelf_filter_critics_75), filter.wellReviewed) {
                    onUpdate { it.copy(wellReviewed = !it.wellReviewed) }
                }
            }

            if (lists.isNotEmpty()) {
                ChipSection(stringResource(R.string.shelf_filter_lists)) {
                    Chip(stringResource(R.string.shelf_filter_lists_all), filter.listId == null) {
                        onUpdate { it.copy(listId = null) }
                    }
                    lists.forEach { list ->
                        Chip(list.name, filter.listId == list.id) {
                            onUpdate { it.copy(listId = if (it.listId == list.id) null else list.id) }
                        }
                    }
                }
            }

            if (genres.isNotEmpty()) {
                val needle = genreQuery.trim()
                val visible = remember(genres, filter.genres, needle, showAllGenres) {
                    val matching = if (needle.isEmpty()) genres else genres.filter { it.label.contains(needle, ignoreCase = true) }
                    val selected = matching.filter { it.key in filter.genres }
                    val rest = matching.filterNot { it.key in filter.genres }
                    selected + if (showAllGenres || needle.isNotEmpty()) rest else rest.take(COLLAPSED_GENRE_COUNT)
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionTitle(stringResource(R.string.shelf_filter_genres), stringResource(R.string.shelf_filter_genres_hint))
                    if (genres.size > COLLAPSED_GENRE_COUNT) {
                        OutlinedTextField(
                            value = genreQuery,
                            onValueChange = { genreQuery = it },
                            placeholder = { Text(stringResource(R.string.shelf_filter_genres_search)) },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            trailingIcon = {
                                if (genreQuery.isNotEmpty()) {
                                    IconButton(onClick = { genreQuery = "" }) {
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
                            visible.forEach { genre ->
                                Chip(stringResource(R.string.filter_tag_with_count, genre.label, genre.count), genre.key in filter.genres) {
                                    onUpdate { it.copy(genres = it.genres.toggle(genre.key)) }
                                }
                            }
                        }
                    }
                    if (genres.size > COLLAPSED_GENRE_COUNT && needle.isEmpty()) {
                        TextButton(onClick = { showAllGenres = !showAllGenres }) {
                            Text(
                                if (showAllGenres) stringResource(R.string.filter_show_fewer_tags)
                                else pluralStringResource(R.plurals.filter_show_all_tags, genres.size, genres.size),
                            )
                        }
                    }
                }
            }

            GamesBlock(filter, tagNames, reviewCount, ::pack)

            Button(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(pluralStringResource(R.plurals.shelf_show_results, resultCount, resultCount))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GamesBlock(
    filter: ShelfFilter,
    tagNames: Map<Int, String>,
    reviewCount: Int,
    pack: ((GamePack) -> GamePack) -> Unit,
) {
    val g = filter.games
    // Games are out of scope: the block stays editable but doesn't apply until games are back in.
    val paused = filter.kinds.isNotEmpty() && Kind.GAME !in filter.kinds
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionTitle(
                stringResource(R.string.shelf_games_block),
                when {
                    paused -> stringResource(R.string.shelf_games_paused)
                    g.activeCount > 0 -> pluralStringResource(R.plurals.shelf_games_active, g.activeCount, g.activeCount)
                    else -> stringResource(R.string.shelf_games_hint)
                },
                large = true,
                warning = paused && g.isActive,
            )

            ChipSection(stringResource(R.string.shelf_games_will_it_run)) {
                ProtonFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in g.proton) { pack { it.copy(proton = it.proton.toggle(option)) } }
                }
            }
            ChipSection(stringResource(R.string.filter_section_deck)) {
                DeckFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in g.deck) { pack { it.copy(deck = it.deck.toggle(option)) } }
                }
            }
            ChipSection(stringResource(R.string.shelf_games_play)) {
                PlayStateFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in g.playStates) {
                        pack { it.copy(playStates = it.playStates.toggle(option)) }
                    }
                }
            }
            ChipSection(stringResource(R.string.filter_section_players)) {
                PlayerModeFilter.entries.forEach { option ->
                    Chip(stringResource(option.labelRes()), option in g.playerModes) {
                        pack { it.copy(playerModes = it.playerModes.toggle(option)) }
                    }
                }
                Chip(stringResource(R.string.filter_full_controller), g.fullControllerSupport) {
                    pack { it.copy(fullControllerSupport = !it.fullControllerSupport) }
                }
            }
            ChipSection(stringResource(R.string.shelf_games_store)) {
                LibrarySource.entries.forEach { source ->
                    Chip(source.label, source in g.sources) { pack { it.copy(sources = it.sources.toggle(source)) } }
                }
            }
            ChipSection(stringResource(R.string.filter_section_reviews)) {
                listOf(
                    0 to R.string.filter_reviews_any,
                    70 to R.string.filter_reviews_70,
                    80 to R.string.filter_reviews_80,
                    90 to R.string.filter_reviews_90,
                ).forEach { (value, label) ->
                    Chip(stringResource(label), g.minReviewPercent == value) { pack { it.copy(minReviewPercent = value) } }
                }
            }
            ChipSection(stringResource(R.string.shelf_games_data)) {
                Chip(
                    if (reviewCount > 0) stringResource(R.string.quick_check_hltb, reviewCount) else stringResource(R.string.quick_check_hltb_none),
                    g.hltbNeedsReview,
                ) { pack { it.copy(hltbNeedsReview = !it.hltbNeedsReview) } }
            }
            if (g.tags.isNotEmpty()) {
                ChipSection(stringResource(R.string.shelf_games_steam_tags)) {
                    g.tags.forEach { id ->
                        Chip(tagNames[id] ?: "#$id", true) { pack { it.copy(tags = it.tags - id) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String, subtitle: String? = null, large: Boolean = false, warning: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            title,
            style = if (large) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
            fontWeight = if (large) FontWeight.Bold else FontWeight.SemiBold,
        )
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (warning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipSection(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionTitle(title, subtitle)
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
