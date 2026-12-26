package dev.steamshelf.ui.personal

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.steamshelf.R
import dev.steamshelf.SteamShelfApp
import dev.steamshelf.media.ArtworkSlot
import dev.steamshelf.media.Browse
import dev.steamshelf.media.Change
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.SessionPhase
import dev.steamshelf.media.SgdbAsset
import dev.steamshelf.media.SgdbAssetType
import dev.steamshelf.media.Souvenir
import dev.steamshelf.data.achievements.GameAchievementDetails
import dev.steamshelf.model.GameItem
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.SteamImage
import dev.steamshelf.ui.common.formatDate
import dev.steamshelf.ui.media.deviceMediaLocale
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val MAX_UPLOAD_BYTES = 4 * 1024 * 1024

/** Reads at most [maxBytes] from a picked content URI; returns null when larger than allowed. */
internal fun readPickedBytes(context: android.content.Context, uri: android.net.Uri, maxBytes: Int = MAX_UPLOAD_BYTES): ByteArray? {
    return context.contentResolver.openInputStream(uri)?.use { input ->
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            buffer.write(chunk, 0, read)
        }
        buffer.toByteArray()
    }
}

private fun fmtDuration(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GamePersonalExtras(
    game: GameItem,
    onOpenRelated: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val container = (context.applicationContext as? SteamShelfApp)?.container ?: return
    val repository = container.repository
    val scope = rememberCoroutineScope()
    val res = LocalResources.current
    val shelf by repository.shelf.collectAsStateWithLifecycle()
    val serverConnection by container.settings.serverConnection.collectAsStateWithLifecycle(initialValue = null)
    val deviceId = remember {
        val raw = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        "android-" + (raw ?: "default").filter { it.isLetterOrDigit() }.take(20)
    }

    // Local feedback for these cards (errors never crash the detail page).
    var feedback by remember { mutableStateOf<String?>(null) }

    fun launchWork(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                feedback = e.message ?: res.getString(R.string.pf_loading)
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. Cross-media session timer for this game.
        SectionCard(stringResource(R.string.pf_session)) {
            val active = shelf.activeSessions.firstOrNull { it.targetKey == "owned-${game.appId}" }
            val otherDeviceActive = shelf.activeSessions.any { it.deviceId == deviceId && it.id != active?.id }
            var manualMinutes by rememberSaveable(game.appId) { mutableStateOf("") }
            val now by produceState(System.currentTimeMillis(), active?.id, active?.runningSince) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay(1_000)
                }
            }
            if (active != null) {
                Text(fmtDuration(active.displaySeconds(now)), style = MaterialTheme.typography.headlineMedium)
                Text(active.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (active.needsConfirmation) {
                    Text(
                        stringResource(R.string.pf_session_cap_warning, (active.capSeconds / 3600L).toInt()),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = manualMinutes,
                    onValueChange = { manualMinutes = it.filter(Char::isDigit).take(4) },
                    label = { Text(stringResource(R.string.pf_session_minutes_hint)) },
                    singleLine = true,
                    modifier = Modifier.width(170.dp),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (active.phase == SessionPhase.RUNNING) {
                        OutlinedButton(onClick = {
                            launchWork {
                                repository.changeShelf(Change(Operation.SESSION_PAUSE, sessionId = active.id, deviceId = deviceId, revision = shelf.revision))
                            }
                        }) { Text(stringResource(R.string.pf_session_pause)) }
                    } else {
                        OutlinedButton(onClick = {
                            launchWork {
                                repository.changeShelf(Change(Operation.SESSION_RESUME, sessionId = active.id, deviceId = deviceId, revision = shelf.revision))
                            }
                        }) { Text(stringResource(R.string.pf_session_resume)) }
                    }
                    OutlinedButton(onClick = {
                        launchWork {
                            repository.changeShelf(Change(Operation.SESSION_EXTEND, sessionId = active.id, value = 1, deviceId = deviceId, revision = shelf.revision))
                        }
                    }) { Text(stringResource(R.string.pf_session_extend)) }
                    Button(onClick = {
                        launchWork {
                            val mins = manualMinutes.toIntOrNull()?.takeIf { it in 1..1_440 }
                            repository.changeShelf(
                                Change(
                                    Operation.SESSION_STOP, sessionId = active.id, deviceId = deviceId,
                                    durationMinutes = mins, revision = repository.shelf.value.revision,
                                ),
                            )
                            manualMinutes = ""
                        }
                    }) { Text(stringResource(R.string.pf_session_stop)) }
                }
            } else {
                OutlinedButton(onClick = {
                    launchWork {
                        repository.changeShelf(
                            Change(
                                Operation.SESSION_START, key = "owned-${game.appId}", name = game.name,
                                sessionKind = Kind.GAME, deviceId = deviceId, revision = repository.shelf.value.revision,
                            ),
                        )
                    }
                }) { Text(stringResource(R.string.pf_session_start)) }
                if (otherDeviceActive) {
                    Text(
                        stringResource(R.string.pf_sessions_active) + ": " + shelf.activeSessions.filter { it.deviceId == deviceId }.joinToString { it.title },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 2. Official Steam achievements.
        val steamAppId = game.steamAppId
        if (steamAppId != null && steamAppId > 0) {
            val source = remember(serverConnection != null) { container.achievementSource(serverConnection != null) }
            val summaries by source.summaries.collectAsStateWithLifecycle()
            val syncing by source.syncing.collectAsStateWithLifecycle()
            var details by remember(game.appId) { mutableStateOf<GameAchievementDetails?>(null) }
            var loadingDetails by remember(game.appId) { mutableStateOf(false) }
            var showHidden by rememberSaveable(game.appId) { mutableStateOf(false) }
            var loadRequested by remember(game.appId) { mutableStateOf(false) }

            LaunchedEffect(game.appId, serverConnection != null) {
                try {
                    source.refresh(false)
                    details = source.details(game.appId, false) ?: details
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep cached summary on error; explicit refresh reports errors.
                }
            }

            SectionCard(stringResource(R.string.pf_achievements)) {
                val summary = summaries[game.appId] ?: summaries.values.firstOrNull { it.steamAppId == steamAppId }
                when {
                    summary != null && summary.total > 0 -> {
                        Text(
                            stringResource(
                                R.string.pf_achievements_summary,
                                summary.unlocked, summary.total, summary.completionPercent.toInt(),
                            ),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (summary.lastUnlockTime > 0L) {
                            Text(
                                stringResource(R.string.pf_last_unlock, formatDate(summary.lastUnlockTime)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    summary?.privateOrUnavailable == true -> Text(stringResource(R.string.pf_achievement_private), style = MaterialTheme.typography.bodySmall)
                    summary != null && summary.total == 0 -> Text(stringResource(R.string.pf_no_achievements), style = MaterialTheme.typography.bodySmall)
                    else -> Text(stringResource(R.string.pf_achievements), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !loadingDetails && !syncing,
                        onClick = {
                            loadingDetails = true
                            loadRequested = true
                            launchWork {
                                try {
                                    details = source.details(game.appId, force = loadRequested) ?: details
                                    source.refresh(true)
                                } finally {
                                    loadingDetails = false
                                }
                            }
                        },
                    ) {
                        if (loadingDetails || syncing) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(stringResource(if (loadRequested) R.string.pf_refresh_achievements else R.string.pf_load_achievements))
                    }
                    OutlinedButton(onClick = { showHidden = !showHidden }) {
                        Text(stringResource(if (showHidden) R.string.pf_hide_hidden_achievements else R.string.pf_show_hidden_achievements))
                    }
                }

                val list = details?.items
                if (list.isNullOrEmpty() && loadRequested && !loadingDetails) {
                    Text(
                        if (summary?.privateOrUnavailable == true) stringResource(R.string.pf_achievement_private)
                        else stringResource(R.string.pf_no_achievements),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                // Unlocked first, then visible locked; spoilers masked by default.
                val sorted = list.orEmpty().sortedWith(
                    compareByDescending<dev.steamshelf.data.achievements.AchievementItem> { it.achieved }
                        .thenBy { it.info.globalPercent ?: 100.0 },
                )
                Column(Modifier.heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    sorted.take(80).forEach { item ->
                        val mask = item.info.hidden && !item.achieved && !showHidden
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val icon = if (item.achieved) item.info.iconUrl else item.info.grayIconUrl ?: item.info.iconUrl
                            if (!icon.isNullOrBlank() && icon.startsWith("https://")) {
                                AsyncImage(
                                    model = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(6.dp)),
                                    contentScale = ContentScale.Fit,
                                )
                            } else {
                                Spacer(Modifier.size(36.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (mask) stringResource(R.string.pf_hidden_achievement) else item.info.displayName.ifBlank { item.info.internalName },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val sub = when {
                                    item.achieved && item.unlockTime > 0 -> stringResource(R.string.pf_unlocked) + " · " + formatDate(item.unlockTime)
                                    item.achieved -> stringResource(R.string.pf_unlocked)
                                    mask || item.info.description.isBlank() -> stringResource(R.string.pf_locked) + item.info.globalPercent?.let { " · ${"%.1f".format(it)}%" }.orEmpty()
                                    else -> item.info.description
                                }
                                Text(
                                    sub,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Milestones diary & private souvenirs.
        run {
            val source = remember(serverConnection != null) { container.achievementSource(serverConnection != null) }
            val allMilestones by source.milestones.collectAsStateWithLifecycle()
            val milestones = allMilestones.filter { it.appId == game.appId || it.appId == game.steamAppId }.sortedBy { it.achievedAt }
            val souvenirs = shelf.souvenirs.filter { it.targetKey == "owned-${game.appId}" || milestones.any { m -> m.id == it.targetKey } }

            SectionCard(stringResource(R.string.pf_milestones)) {
                Text(stringResource(R.string.pf_souvenirs_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (milestones.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        milestones.forEach { m ->
                            Text(
                                "${m.threshold}% · ${m.gameName.ifBlank { game.name }} · ${formatDate(m.achievedAt / 1000L)}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                // Souvenir target chips: the game itself plus its milestones.
                var targetKey by rememberSaveable(game.appId) { mutableStateOf("owned-${game.appId}") }
                if (souvenirs.isNotEmpty() || milestones.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = targetKey == "owned-${game.appId}",
                            onClick = { targetKey = "owned-${game.appId}" },
                            label = { Text(game.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                        milestones.forEach { m ->
                            FilterChip(
                                selected = targetKey == m.id,
                                onClick = { targetKey = m.id },
                                label = { Text("${m.threshold}%") },
                            )
                        }
                    }
                }

                var pickedUri by rememberSaveable(game.appId) { mutableStateOf<android.net.Uri?>(null) }
                var caption by rememberSaveable(game.appId) { mutableStateOf("") }
                var saving by remember { mutableStateOf(false) }
                var pendingImageId by remember { mutableStateOf<String?>(null) }
                val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                    pickedUri = uri
                }
                val dialogUri = pickedUri
                if (dialogUri != null) {
                    AlertDialog(
                        onDismissRequest = { pickedUri = null },
                        title = { Text(stringResource(R.string.pf_attach_souvenir)) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = caption,
                                    onValueChange = { caption = it.take(500) },
                                    label = { Text(stringResource(R.string.pf_souvenir_caption)) },
                                    maxLines = 3,
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(
                                enabled = !saving,
                                onClick = {
                                    saving = true
                                    launchWork {
                                        try {
                                            val bytes = readPickedBytes(context, dialogUri)
                                            require(bytes != null && bytes.isNotEmpty()) { "Image must be up to 4 MiB." }
                                            val nowMs = System.currentTimeMillis()
                                            val item = Souvenir(
                                                id = UUID.randomUUID().toString(),
                                                targetKey = targetKey,
                                                title = game.name.take(200),
                                                caption = caption.trim(),
                                                imageId = UUID.randomUUID().toString(),
                                                createdAt = nowMs,
                                            )
                                            pendingImageId = item.imageId
                                            repository.attachSouvenir(item, bytes)
                                            pickedUri = null
                                            caption = ""
                                        } finally {
                                            saving = false
                                        }
                                    }
                                },
                            ) { Text(stringResource(R.string.pf_save_souvenir)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { pickedUri = null }) { Text(stringResource(R.string.cancel)) }
                        },
                    )
                }

                OutlinedButton(onClick = { picker.launch("image/*") }) { Text(stringResource(R.string.pf_choose_photo)) }

                souvenirs.forEach { s ->
                    val file by produceState<File?>(null, s.imageId, pendingImageId) {
                        value = repository.souvenirImageFile(s.imageId)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val localFile = file
                        if (localFile != null) {
                            AsyncImage(
                                model = localFile,
                                contentDescription = s.caption.ifBlank { s.title },
                                modifier = Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(10.dp)),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            SteamImage(emptyList(), s.title, Modifier.fillMaxWidth().height(160.dp))
                        }
                        Text(
                            (if (s.targetKey != "owned-${game.appId}") milestones.firstOrNull { it.id == s.targetKey }?.let { "${it.threshold}% · " }.orEmpty() else "") +
                                s.caption.ifBlank { s.title.ifBlank { formatDate(s.createdAt / 1000) } },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { launchWork { repository.deleteSouvenir(s.id) } }) {
                            Text(stringResource(R.string.pf_delete_souvenir), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        // 4. Custom artwork overrides: manual URL, upload, clear, reset and SteamGridDB picker.
        SectionCard(stringResource(R.string.pf_artwork)) {
            var slot by rememberSaveable(game.appId) { mutableStateOf(ArtworkSlot.COVER.name) }
            val selectedSlot = ArtworkSlot.valueOf(slot)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    ArtworkSlot.COVER to R.string.pf_artwork_cover,
                    ArtworkSlot.HERO to R.string.pf_artwork_hero,
                    ArtworkSlot.LOGO to R.string.pf_artwork_logo,
                ).forEach { (s, labelRes) ->
                    FilterChip(
                        selected = selectedSlot == s,
                        onClick = { slot = s.name },
                        label = { Text(stringResource(labelRes)) },
                    )
                }
            }

            val override = game.artwork
            val currentSlotUrl = when (selectedSlot) {
                ArtworkSlot.COVER -> override?.coverUrl
                ArtworkSlot.HERO -> override?.heroUrl
                ArtworkSlot.LOGO -> override?.logoUrl
            }
            if (currentSlotUrl != null) {
                SteamImage(listOf(currentSlotUrl), game.name, Modifier.fillMaxWidth().height(130.dp).clip(RoundedCornerShape(8.dp)))
            }

            var urlText by remember(game.appId, selectedSlot, currentSlotUrl) { mutableStateOf(currentSlotUrl.orEmpty()) }
            var sgdbAssets by remember(game.appId, selectedSlot) { mutableStateOf<List<SgdbAsset>>(emptyList()) }
            var sgdbLoading by remember(game.appId, selectedSlot) { mutableStateOf(false) }

            OutlinedTextField(
                value = urlText,
                onValueChange = { urlText = it.take(1024) },
                label = { Text(stringResource(R.string.pf_artwork_url)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            val uploadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri != null) {
                    launchWork {
                        val bytes = readPickedBytes(context, uri)
                        require(bytes != null && bytes.isNotEmpty()) { "Image must be up to 4 MiB." }
                        repository.uploadArtworkSlot(game.appId, selectedSlot, bytes)
                        feedback = res.getString(R.string.pf_souvenir_saved)
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    launchWork {
                        val clean = urlText.trim()
                        repository.setArtworkSlot(game.appId, selectedSlot, clean.ifBlank { null }, game.game.gameUuid)
                        feedback = res.getString(R.string.pf_souvenir_saved)
                    }
                }) { Text(stringResource(R.string.save)) }
                OutlinedButton(onClick = { uploadLauncher.launch("image/*") }) { Text(stringResource(R.string.pf_artwork_upload)) }
                TextButton(onClick = {
                    launchWork { repository.setArtworkSlot(game.appId, selectedSlot, null, game.game.gameUuid) }
                }) { Text(stringResource(R.string.pf_artwork_clear)) }
                TextButton(onClick = {
                    launchWork { repository.clearArtworkOverride(game.appId) }
                }) { Text(stringResource(R.string.pf_artwork_reset)) }
            }

            if (steamAppId != null && steamAppId > 0) {
                val sgdbType = when (selectedSlot) {
                    ArtworkSlot.COVER -> SgdbAssetType.GRID
                    ArtworkSlot.HERO -> SgdbAssetType.HERO
                    ArtworkSlot.LOGO -> SgdbAssetType.LOGO
                }
                OutlinedButton(
                    enabled = !sgdbLoading,
                    onClick = {
                        sgdbLoading = true
                        launchWork {
                            try {
                                sgdbAssets = container.searchSteamGridDbFor(steamAppId, sgdbType)
                                if (sgdbAssets.isEmpty()) feedback = res.getString(R.string.pf_artwork_sgdb_connect)
                            } finally {
                                sgdbLoading = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.pf_artwork_sgdb)) }
                Text(stringResource(R.string.pf_artwork_sgdb_connect), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (sgdbAssets.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        sgdbAssets.filterNot { it.nsfw }.take(12).forEach { asset ->
                            AsyncImage(
                                model = asset.thumb.ifBlank { asset.url },
                                contentDescription = game.name,
                                modifier = Modifier
                                    .size(width = 120.dp, height = if (selectedSlot == ArtworkSlot.LOGO) 64.dp else 120.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        launchWork { repository.setArtworkSlot(game.appId, selectedSlot, asset.url, game.game.gameUuid) }
                                    },
                                contentScale = ContentScale.Fit,
                            )
                        }
                    }
                }
            }
            if (feedback != null) {
                Text(feedback.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // 5. Non-Steam canonical identity info (platforms and external catalog IDs, never ROM paths).
        val platforms = game.game.platforms
        val externalIds = game.game.externalIds.filterKeys { it != "rom_path" && it != "path" && it != "rompath" }
        if (platforms.isNotEmpty() || (externalIds.isNotEmpty() && !game.source.isSteam)) {
            SectionCard(stringResource(R.string.pf_nonsteam_identity)) {
                if (platforms.isNotEmpty()) {
                    Text(stringResource(R.string.pf_nonsteam_platforms, platforms.joinToString(", ")), style = MaterialTheme.typography.bodySmall)
                }
                if (externalIds.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.pf_nonsteam_ids,
                            externalIds.entries.joinToString(", ") { "${it.key}: ${it.value}" },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        // 6. Related titles and sagas (IGDB/Wikidata/etc. through MediaHub's related pipeline).
        var relatedRequested by remember(game.appId) { mutableStateOf(false) }
        SectionCard(stringResource(R.string.pf_related_titles)) {
            val relatedView by produceState<dev.steamshelf.media.View?>(null, relatedRequested, game.appId, serverConnection != null) {
                if (!relatedRequested) return@produceState
                value = runCatching {
                    container.media.related(Browse(key = "owned-${game.appId}"), locale = deviceMediaLocale())
                }.getOrNull()
            }
            OutlinedButton(onClick = { relatedRequested = true }) { Text(stringResource(R.string.pf_load_related)) }
            val view = relatedView
            if (relatedRequested && view == null) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            val picks = view?.groups.orEmpty().flatMap { g -> g.picks.map { p -> p to g } }.distinctBy { it.first.work.key }
            if (relatedRequested && view != null && picks.isEmpty()) {
                Text(stringResource(R.string.pf_related_empty), style = MaterialTheme.typography.bodySmall)
            }
            picks.take(24).forEach { (pick, group) ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        val key = view?.openKey(pick.work, group) ?: pick.work.key
                        onOpenRelated(key)
                    }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(pick.work.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(group.title.takeIf { it.isNotBlank() }, pick.work.year?.toString()).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

