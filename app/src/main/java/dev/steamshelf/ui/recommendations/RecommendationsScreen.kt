package dev.steamshelf.ui.recommendations

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.GameRecommendation
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.RecommendationMode
import dev.steamshelf.model.RecommendationOptions
import dev.steamshelf.model.TasteProfile
import dev.steamshelf.ui.common.DeckPill
import dev.steamshelf.ui.common.HltbPill
import dev.steamshelf.ui.common.LibrarySourcePill
import dev.steamshelf.ui.common.Palette
import dev.steamshelf.ui.common.Pill
import dev.steamshelf.ui.common.ProtonPill
import dev.steamshelf.ui.common.RatingPill
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.StatusPill
import dev.steamshelf.ui.common.SteamImage
import dev.steamshelf.ui.common.format
import dev.steamshelf.ui.common.formatHours
import dev.steamshelf.ui.common.labelRes
import dev.steamshelf.ui.theme.LocalDarkTheme
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecommendationsScreen(
    viewModel: RecommendationsViewModel,
    onBack: () -> Unit,
    onOpenGame: (Int) -> Unit,
    onOpenTag: (Int) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val res = LocalResources.current
    val number = remember { NumberFormat.getIntegerInstance() }
    var ratingTarget by remember { mutableStateOf<GameItem?>(null) }

    LaunchedEffect(error) {
        error?.let {
            snackbar.showSnackbar(it.resolve(res))
            viewModel.errorShown()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.recommendations_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        val result = state.result
        if (!state.loaded || result == null) {
            Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "profile") {
                TasteProfileCard(result.profile, onOpenTag = onOpenTag)
            }

            if (result.quickRateCandidates.isNotEmpty()) {
                item(key = "quick-rate") {
                    QuickRateCard(
                        candidates = result.quickRateCandidates,
                        initiallyExpanded = result.profile.ratedCount < 5,
                        onOpenGame = onOpenGame,
                        onRateClick = { ratingTarget = it },
                    )
                }
            }

            item(key = "filters") {
                RecommendationFiltersCard(
                    options = state.options,
                    availableSources = state.availableSources,
                    hasFamilyGames = state.hasFamilyGames,
                    onMode = viewModel::setMode,
                    onLength = viewModel::setLength,
                    onSource = viewModel::setSource,
                    onToggleCompat = viewModel::toggleCompat,
                    onToggleFamily = viewModel::toggleFamily,
                )
            }

            if (result.recommendations.isEmpty()) {
                item(key = "empty") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp, horizontal = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.rec_empty_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            stringResource(R.string.rec_empty_message),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        OutlinedButton(onClick = viewModel::resetFilters, modifier = Modifier.padding(top = 4.dp)) {
                            Text(stringResource(R.string.rec_empty_reset))
                        }
                    }
                }
            } else {
                item(key = "summary") {
                    val recs = result.recommendations
                    val summary = if (recs.size < result.totalEligible) {
                        pluralStringResource(
                            R.plurals.rec_showing_of,
                            result.totalEligible,
                            number.format(recs.size),
                            number.format(result.totalEligible),
                        )
                    } else {
                        pluralStringResource(R.plurals.rec_showing_count, recs.size, number.format(recs.size))
                    }
                    Text(
                        summary,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                itemsIndexed(result.recommendations, key = { _, rec -> rec.item.appId }) { index, rec ->
                    RecommendationCard(
                        rank = index + 1,
                        recommendation = rec,
                        onClick = { onOpenGame(rec.item.appId) },
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    ratingTarget?.let { target ->
        QuickRateDialog(
            game = target,
            onConfirm = { score ->
                viewModel.rateGame(target.appId, score)
                ratingTarget = null
            },
            onDismiss = { ratingTarget = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TasteProfileCard(profile: TasteProfile, onOpenTag: (Int) -> Unit) {
    val res = LocalResources.current
    SectionCard(stringResource(R.string.rec_profile_title)) {
        val badgeText = when {
            profile.ratedCount > 0 && profile.averageRating != null -> pluralStringResource(
                R.plurals.rec_profile_rated_avg,
                profile.ratedCount,
                profile.ratedCount,
                String.format(Locale.US, "%.1f", profile.averageRating).removeSuffix(".0"),
            )
            profile.ratedCount > 0 -> pluralStringResource(R.plurals.rec_profile_rated, profile.ratedCount, profile.ratedCount)
            profile.usesPlaytimeFallback -> stringResource(R.string.rec_profile_playtime)
            else -> stringResource(R.string.rec_profile_fallback)
        }
        Pill(
            badgeText,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        if (profile.ratedCount < 3) {
            Text(
                stringResource(if (profile.ratedCount == 0) R.string.rec_profile_hint_none else R.string.rec_profile_hint_more),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (profile.topTags.isNotEmpty()) {
            Text(stringResource(R.string.rec_favorite_tags), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                profile.topTags.take(6).forEach { tag ->
                    Pill(
                        text = tag.name,
                        container = MaterialTheme.colorScheme.surfaceContainerHighest,
                        content = MaterialTheme.colorScheme.onSurface,
                        onClick = { onOpenTag(tag.tagId) },
                    )
                }
            }
        }
        if (profile.topDevelopers.isNotEmpty()) {
            Text(stringResource(R.string.rec_favorite_studios), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                profile.topDevelopers.take(4).forEach { studio ->
                    val label = studio.averageRating?.let {
                        "${studio.name} · ${String.format(Locale.US, "%.1f", it).removeSuffix(".0")}"
                    } ?: studio.name
                    Pill(label, MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        if (profile.preferredLengthHours != null || profile.playsOnDeck || profile.playsOnLinux) {
            Text(stringResource(R.string.rec_preferences), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                profile.preferredLengthHours?.let { hours ->
                    Pill(
                        stringResource(R.string.rec_usually_length, formatHours(res, hours)),
                        MaterialTheme.colorScheme.surfaceContainerHighest,
                        MaterialTheme.colorScheme.onSurface,
                        icon = Icons.Default.Schedule,
                    )
                }
                if (profile.playsOnDeck) {
                    Pill(
                        stringResource(R.string.rec_deck_player),
                        Palette.finished.first,
                        Palette.finished.second,
                        icon = Icons.Default.CheckCircle,
                    )
                }
                if (profile.playsOnLinux) {
                    Pill(
                        stringResource(R.string.rec_linux_player),
                        Palette.nativeLinux.first,
                        Palette.nativeLinux.second,
                        icon = Icons.Default.Terminal,
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickRateCard(
    candidates: List<GameItem>,
    initiallyExpanded: Boolean,
    onOpenGame: (Int) -> Unit,
    onRateClick: (GameItem) -> Unit,
) {
    val res = LocalResources.current
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val shown = candidates.take(5)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { expanded = !expanded },
            ) {
                Text(
                    if (initiallyExpanded) stringResource(R.string.rec_quick_rate_title)
                    else stringResource(R.string.rec_quick_rate_more, shown.size),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(if (expanded) R.string.collapse else R.string.expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(R.string.rec_quick_rate_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    shown.forEach { item ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onOpenGame(item.appId) },
                            ) {
                                SteamImage(
                                    urls = item.headerUrls,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .width(76.dp)
                                        .aspectRatio(460f / 215f)
                                        .clip(RoundedCornerShape(6.dp)),
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        item.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val subtitle = buildList {
                                        if (item.status == PlayStatus.FINISHED) add(res.getString(R.string.status_finished))
                                        else if (item.status == PlayStatus.DROPPED) add(res.getString(R.string.status_dropped))
                                        else if (item.status == PlayStatus.PLAYING) add(res.getString(R.string.status_playing))
                                        else if (item.beaten) add(res.getString(R.string.play_state_beaten))
                                        if (item.game.playtimeKnown && item.game.playtimeForever > 0) {
                                            add(formatHours(res, item.playtimeHours))
                                        }
                                    }.joinToString(" · ").ifEmpty { item.source.label }
                                    Text(
                                        subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                            OutlinedButton(onClick = { onRateClick(item) }) {
                                Text(stringResource(R.string.rec_quick_rate_action))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecommendationFiltersCard(
    options: RecommendationOptions,
    availableSources: List<LibrarySource>,
    hasFamilyGames: Boolean,
    onMode: (RecommendationMode) -> Unit,
    onLength: (LengthFilter?) -> Unit,
    onSource: (LibrarySource?) -> Unit,
    onToggleCompat: () -> Unit,
    onToggleFamily: () -> Unit,
) {
    SectionCard(stringResource(R.string.rec_filter_focus)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RecommendationMode.entries.forEach { mode ->
                val selected = options.mode == mode
                FilterChip(
                    selected = selected,
                    onClick = { onMode(mode) },
                    label = { Text(stringResource(mode.labelRes())) },
                    leadingIcon = if (selected) {
                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    } else null,
                )
            }
        }
        Text(stringResource(R.string.rec_filter_length), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = options.length == null,
                onClick = { onLength(null) },
                label = { Text(stringResource(R.string.rec_filter_length_any)) },
            )
            listOf(LengthFilter.SHORT, LengthFilter.MEDIUM, LengthFilter.LONG, LengthFilter.VERY_LONG).forEach { len ->
                val selected = options.length == len
                FilterChip(
                    selected = selected,
                    onClick = { onLength(if (selected) null else len) },
                    label = { Text(stringResource(len.labelRes())) },
                )
            }
        }
        if (availableSources.size > 1) {
            Text(stringResource(R.string.rec_filter_platform), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = options.source == null,
                    onClick = { onSource(null) },
                    label = { Text(stringResource(R.string.rec_filter_platform_all)) },
                )
                availableSources.forEach { src ->
                    val selected = options.source == src
                    FilterChip(
                        selected = selected,
                        onClick = { onSource(if (selected) null else src) },
                        label = { Text(src.label) },
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = options.linuxOrDeckFriendly,
                onClick = onToggleCompat,
                label = { Text(stringResource(R.string.rec_filter_compat)) },
            )
            if (hasFamilyGames) {
                FilterChip(
                    selected = !options.includeFamily,
                    onClick = onToggleFamily,
                    label = { Text(stringResource(R.string.rec_filter_exclude_family)) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecommendationCard(
    rank: Int,
    recommendation: GameRecommendation,
    onClick: () -> Unit,
) {
    val item = recommendation.item
    val res = LocalResources.current
    val (scoreBg, scoreFg) = when {
        recommendation.matchPercent >= 85 -> Palette.finished
        recommendation.matchPercent >= 70 -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurface
    }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .width(120.dp)
                        .aspectRatio(460f / 215f)
                        .clip(RoundedCornerShape(8.dp)),
                ) {
                    SteamImage(urls = item.headerUrls, contentDescription = null, modifier = Modifier.matchParentSize())
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (rank <= 3) MaterialTheme.colorScheme.primary else Color(0xCC000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            rank.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (rank <= 3) MaterialTheme.colorScheme.onPrimary else Color.White,
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            item.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Pill(stringResource(R.string.rec_match_percent, recommendation.matchPercent), scoreBg, scoreFg)
                    }
                    val meta = listOfNotNull(
                        item.store?.developers?.firstOrNull(),
                        item.releaseYear?.toString(),
                        when {
                            item.game.playtimeKnown && item.game.playtimeForever > 0 -> formatHours(res, item.playtimeHours)
                            item.game.playtimeKnown -> res.getString(R.string.never_played)
                            else -> null
                        },
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LibrarySourcePill(item.source, item.familyShared)
                StatusPill(item.status)
                RatingPill(item.rating)
                ProtonPill(item.protonTier, item.linuxNative)
                DeckPill(item.deck, showLabelPrefix = false)
                HltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
            }
            item.progress?.takeIf { item.game.playtimeForever > 0 }?.let { progress ->
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                )
            }
            if (recommendation.reasons.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    recommendation.reasons.forEach { reason ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(
                                reason.format(res),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickRateDialog(
    game: GameItem,
    onConfirm: (Double) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by rememberSaveable(game.appId) { mutableDoubleStateOf(game.rating ?: 8.0) }
    val (_, starColor) = Palette.rating(LocalDarkTheme.current)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rec_quick_rate_dialog_title, game.name), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Default.Star, contentDescription = null, tint = starColor, modifier = Modifier.size(24.dp))
                    Text(
                        stringResource(R.string.rating_value_out_of, GameRating.format(draft)),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { draft = (draft - 0.5).coerceAtLeast(GameRating.MIN) },
                        enabled = draft > GameRating.MIN,
                    ) {
                        Icon(Icons.Default.Remove, contentDescription = stringResource(R.string.rating_decrease))
                    }
                    Slider(
                        value = draft.toFloat(),
                        onValueChange = { raw ->
                            draft = ((raw * 2f).roundToInt() / 2.0).coerceIn(GameRating.MIN, GameRating.MAX)
                        },
                        valueRange = GameRating.MIN.toFloat()..GameRating.MAX.toFloat(),
                        steps = 17,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { draft = (draft + 0.5).coerceAtMost(GameRating.MAX) },
                        enabled = draft < GameRating.MAX,
                    ) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.rating_increase))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(draft) }) {
                Text(stringResource(R.string.rating_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
