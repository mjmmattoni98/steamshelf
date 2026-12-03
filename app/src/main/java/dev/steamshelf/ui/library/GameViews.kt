package dev.steamshelf.ui.library

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.SortField
import dev.steamshelf.ui.common.DeckPill
import dev.steamshelf.ui.common.HltbPill
import dev.steamshelf.ui.common.LibrarySourcePill
import dev.steamshelf.ui.common.ProtonPill
import dev.steamshelf.ui.common.RatingPill
import dev.steamshelf.ui.common.StatusPill
import dev.steamshelf.ui.common.SteamImage
import dev.steamshelf.ui.common.formatHours
import dev.steamshelf.ui.common.formatMinutes
import dev.steamshelf.ui.common.relativeDate

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameRow(
    item: GameItem,
    sortField: SortField,
    onClick: () -> Unit,
    onToggleHidden: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            Modifier.padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SteamImage(
                urls = item.headerUrls,
                contentDescription = null,
                modifier = Modifier
                    .width(118.dp)
                    .aspectRatio(460f / 215f)
                    .clip(RoundedCornerShape(6.dp)),
            )
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    item.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle(LocalResources.current, item, sortField),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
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
            }
            IconButton(
                onClick = onToggleHidden,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = if (item.hidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                    contentDescription = stringResource(
                        if (item.hidden) R.string.library_unhide_game else R.string.library_hide_game,
                        item.name,
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** What the second line shows depends on the sort, so the number you're sorting by is visible. */
private fun subtitle(res: Resources, item: GameItem, sortField: SortField): String {
    val played = if (item.game.playtimeKnown) formatMinutes(res, item.game.playtimeForever)
    else res.getString(R.string.playtime_unavailable)
    return when (sortField) {
        SortField.LAST_PLAYED ->
            if (item.game.lastPlayed > 0) res.getString(R.string.subtitle_last_played, relativeDate(res, item.game.lastPlayed))
            else played
        SortField.TIME_LEFT -> item.remainingHours?.let { res.getString(R.string.subtitle_left, played, formatHours(res, it)) } ?: played
        SortField.REVIEWS -> item.store?.reviewPercent?.let { res.getString(R.string.subtitle_reviews, played, it) } ?: played
        SortField.USER_RATING -> item.rating?.let { res.getString(R.string.subtitle_user_rating, played, GameRating.format(it)) } ?: played
        SortField.RELEASE -> item.releaseYear?.let { res.getString(R.string.joined_with_dot, played, it.toString()) } ?: played
        else ->
            if (item.game.playtime2Weeks > 0) {
                res.getString(R.string.subtitle_recent, played, formatHours(res, item.game.playtime2Weeks / 60.0))
            } else {
                played
            }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameGridCell(
    item: GameItem,
    onClick: () -> Unit,
    onToggleHidden: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hideLabel = stringResource(
        if (item.hidden) R.string.library_unhide_game else R.string.library_hide_game,
        item.name,
    )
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
            SteamImage(urls = item.capsuleUrls, contentDescription = item.name, modifier = Modifier.matchParentSize())
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(36.dp)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = hideLabel,
                        onClick = onToggleHidden,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(0x99000000)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (item.hidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                        contentDescription = hideLabel,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                    .padding(6.dp),
            ) {
                // Cells can be narrow, so let the badges wrap instead of clipping.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LibrarySourcePill(item.source, item.familyShared)
                    StatusPill(item.status)
                    RatingPill(item.rating)
                    ProtonPill(item.protonTier, item.linuxNative)
                    HltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
                    DeckPill(item.deck, showLabelPrefix = false)
                }
            }
        }
        item.progress?.takeIf { item.game.playtimeForever > 0 }?.let { progress ->
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                drawStopIndicator = {},
                gapSize = 0.dp,
            )
        }
        Text(
            item.name,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
}
