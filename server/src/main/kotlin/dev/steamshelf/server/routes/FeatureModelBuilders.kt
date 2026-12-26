package dev.steamshelf.server.routes

import dev.steamshelf.media.Kind
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.SgdbAssetType
import dev.steamshelf.media.SteamGridDbException
import dev.steamshelf.model.GameItem
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.views.GamePersonalModel
import dev.steamshelf.server.views.StatsPersonalModel
import dev.steamshelf.server.views.TranslationViewData
import dev.steamshelf.shelf.AnnualRecap
import dev.steamshelf.shelf.AnnualRecapCalculator
import dev.steamshelf.shelf.RecapOptions
import io.ktor.http.Parameters
import java.time.Instant
import java.time.ZoneId

fun ServerContainer.translationViewData(token: String?): TranslationViewData? =
    peekTranslationFlash(token)?.let { TranslationViewData(it.reviewId, it.sourceLabel, it.text) }

suspend fun buildGamePersonalModel(
    container: ServerContainer,
    fresh: GameItem,
    params: Parameters,
    locale: MediaLocale,
): GamePersonalModel {
    val es = locale == MediaLocale.ES
    val detailsRequested = params["achievements"] == "1"
    val details = if (detailsRequested) {
        container.achievements.ensureDetails(
            fresh.appId, container.achievementGames(), force = params["refreshAchievements"] == "1",
        )
    } else {
        container.achievements.detailsOrNull(fresh.appId)
    }
    val shelf = container.repository.shelf.value
    val tab = params["artworkPicker"]?.takeIf { it in setOf("grid", "hero", "logo") }.orEmpty()
    var sgdbAssets: List<dev.steamshelf.media.SgdbAsset> = emptyList()
    var sgdbError: String? = null
    if (tab.isNotEmpty()) {
        val steamId = fresh.steamAppId
        val key = container.integrations.steamGridDbKey()
        when {
            key.isNullOrBlank() -> sgdbError = if (es)
                "SteamGridDB no está conectado. Guarda tu API key en Ajustes → IA y opiniones (o pega una URL / sube imagen arriba)."
                else "SteamGridDB is not connected. Save an API key in Settings → AI & opinions (or paste a URL / upload an image above)."
            steamId == null -> sgdbError = if (es)
                "SteamGridDB busca por AppID de Steam y este juego no tiene uno vinculado. Puedes usar URL o subida de archivo."
                else "SteamGridDB searches by Steam AppID and this title has no linked AppID. Use URL or file upload instead."
            else -> try {
                val type = when (tab) {
                    "hero" -> SgdbAssetType.HERO; "logo" -> SgdbAssetType.LOGO; else -> SgdbAssetType.GRID
                }
                sgdbAssets = container.steamGridDb.search(key, steamId, type, limit = 36)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SteamGridDbException) {
                sgdbError = e.message?.take(160) ?: if (es) "SteamGridDB no respondió." else "SteamGridDB failed."
            }
        }
    }
    return GamePersonalModel(
        appId = fresh.appId,
        name = fresh.name,
        gameUuid = fresh.game.gameUuid,
        steamOverlayId = fresh.steamAppId,
        summary = container.achievements.summaries.value[fresh.appId],
        details = details,
        detailsRequested = detailsRequested,
        showSpoilers = params["spoilers"] == "1",
        milestones = container.achievements.milestones.value.filter { it.appId == fresh.appId },
        souvenirs = shelf.souvenirs,
        artwork = fresh.artwork ?: container.artworkOverrides.overrideFor(fresh.appId),
        sgdbTab = tab,
        sgdbAssets = sgdbAssets,
        sgdbError = sgdbError,
        nonSteamPlatforms = fresh.game.platforms,
        nonSteamIds = fresh.store?.externalIds.orEmpty(),
        activeSession = shelf.activeSessions.firstOrNull { it.targetKey == "owned-${fresh.appId}" },
        now = container.clock(),
    )
}

fun buildStatsPersonalModel(container: ServerContainer): StatsPersonalModel {
    val shelf = container.repository.shelf.value
    val minutesByKind = shelf.sessionHistory.groupBy { it.kind }
        .mapValues { (_, records) -> records.sumOf { it.durationSeconds } / 60L }
    return StatsPersonalModel(
        achievementStats = container.achievements.stats.value,
        milestones = container.achievements.milestones.value.take(50),
        souvenirs = shelf.souvenirs,
        sessionMinutesByKind = minutesByKind,
        sessionCount = shelf.sessionHistory.size,
    )
}

fun buildRecapOptions(params: Parameters): RecapOptions {
    val currentYear = java.time.Year.now(ZoneId.systemDefault()).value
    val year = params["year"]?.toIntOrNull()?.coerceIn(1900, 3000) ?: currentYear
    val kinds = params.getAll("kind").orEmpty()
        .mapNotNull { raw -> Kind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } }
        .toSet()
        .takeIf { it.isNotEmpty() } ?: Kind.entries.toSet()
    return RecapOptions(year, kinds, includeHidden = params["hidden"] in setOf("1", "true", "on"))
}

suspend fun buildAnnualRecap(container: ServerContainer, options: RecapOptions): AnnualRecap {
    val shelf = container.repository.shelf.value
    val zone = ZoneId.systemDefault()
    val sessionMinutes = dev.steamshelf.shelf.recapSessionMinutes(shelf.sessionHistory, options.year, zone)
    return AnnualRecapCalculator.compute(
        shelf = shelf,
        games = container.repository.currentItems(),
        tagNames = container.repository.tagNames.value,
        options = options,
        pagesPerHour = shelf.pagesPerHour ?: 40,
        extraMinutesByKey = sessionMinutes,
        zone = zone,
    )
}

fun recapYears(container: ServerContainer): List<Int> {
    val zone = ZoneId.systemDefault()
    val years = sortedSetOf(java.time.Year.now(zone).value)
    val shelf = container.repository.shelf.value
    for (entry in shelf.entries.values) {
        entry.finished?.let { years += Instant.ofEpochMilli(it).atZone(zone).year }
        entry.started?.let { years += Instant.ofEpochMilli(it).atZone(zone).year }
        entry.runs.forEach { r -> r.finished?.let { years += Instant.ofEpochMilli(it).atZone(zone).year } }
    }
    shelf.history.forEach { if (it.date > 0) years += Instant.ofEpochMilli(it.date).atZone(zone).year }
    shelf.sessionHistory.forEach { years += Instant.ofEpochMilli(it.endedAt).atZone(zone).year }
    return years.toList()
}
