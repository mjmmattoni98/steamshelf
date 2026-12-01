package dev.steamshelf.ui.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.steamshelf.R
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.model.DeckCompat
import dev.steamshelf.ui.common.SteamImage
import dev.steamshelf.ui.common.labelRes
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SteamMatchDialog(
    gameName: String,
    state: SteamMatchSearchState,
    onQueryChange: (String) -> Unit,
    onSearch: (String) -> Unit,
    onPick: (SteamStoreMatch) -> Unit,
    onNoMatch: () -> Unit,
    onAutoMatch: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .imePadding()
                    .navigationBarsPadding(),
            ) {
                TopAppBar(
                    title = {
                        Column {
                            Text(stringResource(R.string.steam_match_title))
                            Text(
                                gameName,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close)) }
                    },
                )
                OutlinedTextField(
                    value = state.query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    label = { Text(stringResource(R.string.steam_match_search_label)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (state.query.isNotEmpty()) {
                            IconButton(onClick = { onQueryChange("") }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.search_clear))
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSearch(state.query) }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )
                if (state.searching && state.results.isNotEmpty()) {
                    LinearProgressIndicator(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    )
                }
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    when {
                        state.searching && state.results.isEmpty() ->
                            CircularProgressIndicator(Modifier.align(Alignment.Center))
                        state.error != null -> Text(
                            state.error.resolve(LocalResources.current),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                        )
                        state.query.isBlank() -> Unit
                        state.results.isEmpty() -> Text(
                            stringResource(R.string.match_no_results),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                        )
                        else -> LazyColumn(Modifier.fillMaxSize()) {
                            items(state.results, key = { it.appId }) { result ->
                                SteamResultRow(result, onClick = { onPick(result) })
                                HorizontalDivider()
                            }
                        }
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onNoMatch, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.steam_match_not_on_steam)) }
                    OutlinedButton(onClick = onAutoMatch, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.match_auto)) }
                }
            }
        }
    }
}

@Composable
private fun SteamResultRow(match: SteamStoreMatch, onClick: () -> Unit) {
    val store = match.store
    val res = LocalResources.current
    val artUrls = listOfNotNull(
        store.headerImage,
        "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/${match.appId}/header.jpg",
    ).distinct()
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SteamImage(
            urls = artUrls,
            contentDescription = null,
            modifier = Modifier
                .size(width = 88.dp, height = 41.dp)
                .clip(RoundedCornerShape(4.dp)),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(match.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2)
            val year = store.releaseDate?.takeIf { it > 0 }?.let {
                Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year.toString()
            }
            val meta = listOfNotNull(year, store.developers.firstOrNull()).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val deck = DeckCompat.of(store.deckCompat)
            val summary = listOfNotNull(
                store.reviewPercent?.takeIf { (store.reviewCount ?: 0) > 0 }?.let {
                    res.getString(R.string.steam_match_reviews, it)
                },
                deck.takeIf { it != DeckCompat.UNKNOWN }?.let {
                    res.getString(R.string.steam_match_deck, res.getString(it.labelRes()))
                },
            ).joinToString(" · ")
            Text(
                summary.ifEmpty { stringResource(R.string.steam_match_appid, match.appId) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
