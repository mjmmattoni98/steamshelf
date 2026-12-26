package dev.steamshelf.media

import dev.steamshelf.model.GameIdentity
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.StoreInfo

/**
 * Fetches IGDB/Wikidata metadata for an imported game that has no Steam store match, as a [StoreInfo]
 * marked [StoreInfo.fromNonSteamCatalog] so existing game cards/pages show cover, summary, developer and year.
 */
suspend fun NonSteamCatalog.storeInfoFor(
    game: OwnedGame,
    language: String,
    titleOverride: String? = null,
    nowMs: Long = System.currentTimeMillis(),
): StoreInfo? {
    val title = titleOverride?.takeIf { it.isNotBlank() } ?: game.name
    val platform = game.platforms.firstOrNull().orEmpty()
    val wanted = GameIdentity.normalizePart(title)
    if (hasCredentials()) {
        val hits = try {
            search(title, platform, limit = 4)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val best = hits.firstOrNull { GameIdentity.normalizePart(it.name) == wanted }
            ?: hits.firstOrNull { it.name.titleWords() == title.titleWords() }
        if (best != null) {
            return StoreInfo(
                appId = game.appId,
                fetchedAt = nowMs,
                found = true,
                shortDescription = best.summary.ifBlank { null }?.take(1500),
                developers = listOfNotNull(best.developer.takeIf { it.isNotBlank() }),
                releaseDate = best.firstReleaseSeconds,
                headerImage = best.coverUrl,
                capsuleImage = best.coverUrl,
                heroImage = best.coverUrl,
                language = language,
                steamAppId = null,
                fromNonSteamCatalog = true,
                externalIds = mapOf("igdb" to best.igdbId.toString()),
            )
        }
    }
    val wiki = try {
        wikiGameWorks(title, platform, limit = 1).firstOrNull()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return null
    return StoreInfo(
        appId = game.appId,
        fetchedAt = nowMs,
        found = true,
        shortDescription = wiki.description.ifBlank { null }?.take(1500),
        developers = listOfNotNull(wiki.by.takeIf { it.isNotBlank() }),
        headerImage = wiki.image,
        capsuleImage = wiki.image,
        heroImage = wiki.image,
        language = language,
        steamAppId = null,
        fromNonSteamCatalog = true,
        externalIds = wiki.externalIds.filterKeys { it in setOf("wikidata", "igdb") },
    )
}
