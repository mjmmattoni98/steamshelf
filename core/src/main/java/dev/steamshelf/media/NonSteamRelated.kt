package dev.steamshelf.media

import dev.steamshelf.model.GameIdentity
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/**
 * Related titles and sagas for games without a Steam AppID overlay.
 * Uses IGDB when Twitch credentials are configured and falls back to Wikidata/Wikipedia metadata otherwise.
 * Each group is independent: one provider failure drops only its group, never the other groups.
 */
internal suspend fun Sources.nonSteamRelated(work: Work, language: String): Results {
    val en = language == "en"
    if (nonSteam.hasCredentials()) {
        val info = try {
            resolveIgdb(work)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (info != null) {
            val platformFallback = work.platforms.firstOrNull().orEmpty()
            return coroutineScope {
                val parts = listOf(
                    async {
                        attempt("IGDB saga") {
                            val fid = info.franchiseIds.firstOrNull()
                            val fworks = if (fid != null) nonSteam.whereGames(
                                "franchises = ($fid)", sort = "first_release_date asc", limit = 30,
                            ).map { it.toWork(platformFallback) } else emptyList()
                            val fname = fid?.let { nonSteam.franchiseName(it) } ?: info.name
                            buildSagaGroup(fname, fworks, work, info.igdbId)?.let { Results(related = listOf(it)) } ?: Results()
                        }
                    },
                    async {
                        attempt("IGDB creator") {
                            val cid = info.companyIds.firstOrNull()
                            if (cid == null) Results() else {
                                val others = nonSteam.whereGames(
                                    "involved_companies.company = $cid & id != ${info.igdbId}",
                                    sort = "total_rating_count desc", limit = 12,
                                ).map { it.toWork(platformFallback) }.filter { it.key != work.key }
                                if (others.isEmpty()) Results() else Results(
                                    related = listOf(Related(Relation.CREATOR, info.developer.ifBlank { work.by }, others)),
                                )
                            }
                        }
                    },
                    async {
                        attempt("IGDB similar") {
                            val sims = if (info.similarIds.isNotEmpty()) nonSteam.gamesByIds(info.similarIds, platformFallback)
                                else emptyList()
                            val list = sims.filter { it.key != work.key }.distinctBy { it.key }
                            if (list.isEmpty()) Results() else Results(related = listOf(Related(Relation.SIMILAR, works = list.take(12))))
                        }
                    },
                )
                parts.awaitAll().fold(Results(), Results::plus)
            }
        }
        // IGDB failed to find a specific title: still try Wikidata by title before giving up.
    }
    return nonSteamWikidataRelated(work, language, en)
}

private suspend fun Sources.resolveIgdb(work: Work): NonSteamGameInfo? {
    val existing = work.externalIds["igdb"]?.toLongOrNull()?.takeIf { it > 0 }
    if (existing != null) {
        nonSteam.detailedById(existing)?.let { return it }
    }
    val wanted = GameIdentity.normalizePart(work.title)
    val candidates = nonSteam.search(work.title, work.platforms.firstOrNull().orEmpty(), limit = 5)
    val best = candidates.firstOrNull { GameIdentity.normalizePart(it.name) == wanted }
        ?: candidates.firstOrNull { it.name.titleWords() == work.title.titleWords() }
        ?: return null
    return nonSteam.detailedById(best.igdbId) ?: best
}

private fun buildSagaGroup(name: String, items: List<Work>, current: Work, currentIgdb: Long): Related? {
    val mapped = items.distinctBy { it.key }.map { item ->
        val itemIgdb = item.externalIds["igdb"]?.toLongOrNull()
        if (itemIgdb != null && itemIgdb == currentIgdb) current.copy(
            externalIds = (item.externalIds + current.externalIds), platforms = (current.platforms + item.platforms).distinct().take(16),
        ) else item
    }
    val unique = mapped.distinctBy { it.key }.take(40)
    if (unique.size < 2) return null
    val positions = unique.mapIndexedNotNull { index, item ->
        // Prefer an existing IGDB order when all have releases; index order is APICalypse first_release_date asc.
        item.key to (index + 1).toString()
    }.toMap()
    return Related(Relation.SAGA, name, unique, positions)
}

private suspend fun Sources.nonSteamWikidataRelated(work: Work, language: String, en: Boolean): Results = coroutineScope {
    val qid = work.externalIds["wikidata"]?.takeIf { it.matches(Regex("Q[0-9]+")) }
        ?: findWikidataGameEntity(work.title)
    if (qid == null) return@coroutineScope Results()
    val langFilter = if (language == "en") "en" else "es"

    suspend fun relatedQuery(label: String, body: String): List<Related> = try {
        val rows = wikidata(body)
        val works = rows.mapNotNull { row ->
            val q = row.entity("w")?.takeIf { it != qid } ?: return@mapNotNull null
            val labelText = row.cell("label")?.take(300)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val year = row.cell("date")?.take(4)?.toIntOrNull()
            val link = row.cell("article")?.takeIf { it.startsWith("https://") && it.length <= 1024 }
                ?: "https://www.wikidata.org/wiki/$q"
            Work(
                key = "manual-" + UUID.nameUUIDFromBytes("wikidata:$q".toByteArray()).toString(),
                kind = Kind.GAME, title = labelText, year = year?.takeIf { it in 1800..3000 },
                link = link, externalIds = mapOf("wikidata" to q),
                gameUuid = GameIdentity.canonicalUuid("wikidata", labelText, "", mapOf("wikidata" to q)),
            ).takeIf { runCatching { it.validate() }.isSuccess }
        }.distinctBy { it.key }.take(12)
        if (works.isEmpty()) emptyList() else listOf(Related(Relation.SIMILAR, works = works))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    val labelVar = "rdfs:label"
    val similarTask = async {
        relatedQuery("similar", """
            SELECT ?w ?label ?date ?article WHERE {
              wd:$qid wdt:P136 ?genre. ?w wdt:P136 ?genre; wdt:P31/wdt:P279* wd:Q7889.
              OPTIONAL { ?w wdt:P577 ?date. FILTER(!ISBLANK(?date)) }
              OPTIONAL { ?w $labelVar ?label. FILTER(LANG(?label) = "$langFilter") }
              OPTIONAL { ?w $labelVar ?labelEn. FILTER(LANG(?labelEn) = "en") }
              OPTIONAL { ?a schema:about ?w; schema:isPartOf <https://$langFilter.wikipedia.org/>. }
              FILTER(BOUND(?label) || BOUND(?labelEn))
            } LIMIT 20
        """.trimIndent()).map { group -> group.copy(works = group.works.distinctBy { it.key }.take(10)) }
    }
    val creatorTask = async {
        val rows = try {
            wikidata("""
                SELECT ?w ?label ?date (SAMPLE(?devLabel) AS ?dev) WHERE {
                  wd:$qid wdt:P178 ?dev. ?w wdt:P178 ?dev; wdt:P31/wdt:P279* wd:Q7889.
                  OPTIONAL { ?w wdt:P577 ?date. FILTER(!ISBLANK(?date)) }
                  OPTIONAL { ?w rdfs:label ?label. FILTER(LANG(?label) = "$langFilter") }
                  OPTIONAL { ?dev rdfs:label ?devLabel. FILTER(LANG(?devLabel) IN ("es","en")) }
                } GROUP BY ?w ?label ?date LIMIT 16
            """.trimIndent())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val works = rows.mapNotNull { row ->
            val q = row.entity("w")?.takeIf { it != qid } ?: return@mapNotNull null
            val title = row.cell("label")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Work(
                "manual-" + UUID.nameUUIDFromBytes("wikidata:$q".toByteArray()).toString(), Kind.GAME, title.take(300),
                row.cell("date")?.take(4)?.toIntOrNull()?.takeIf { y -> y in 1800..3000 },
                link = "https://www.wikidata.org/wiki/$q", externalIds = mapOf("wikidata" to q),
                gameUuid = GameIdentity.canonicalUuid("wikidata", title, "", mapOf("wikidata" to q)),
            ).takeIf { runCatching { it.validate() }.isSuccess }
        }.distinctBy { it.key }.take(10)
        val devName = rows.firstNotNullOfOrNull { it.cell("dev") }
        if (works.isEmpty()) emptyList() else listOf(Related(Relation.CREATOR, devName.orEmpty(), works))
    }
    val sagaTask = async {
        val groups = try {
            nonSteamWikidataSagaRows(qid, langFilter)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        groups.map { (name, items) ->
            val unique = items.distinctBy { it.key }
            if (unique.size < 2) null else Related(
                Relation.SAGA, name, unique,
                unique.mapIndexed { i, item -> item.key to (i + 1).toString() }.toMap(),
            )
        }.filterNotNull()
    }
    val results = listOf(sagaTask, creatorTask, similarTask).awaitAll().flatten()
    Results(related = results)
}

private suspend fun Sources.nonSteamWikidataSagaRows(qid: String, langFilter: String): List<Pair<String, List<Work>>> {
    val rows: List<JsonObject> = wikidata("""
        SELECT ?s ?sLabel ?w ?label ?date WHERE {
          { wd:$qid wdt:P179 ?s. ?w wdt:P179 ?s. } UNION { wd:$qid wdt:P361 ?s. ?w wdt:P361 ?s. }
          ?w wdt:P31/wdt:P279* wd:Q7889.
          OPTIONAL { ?w wdt:P577 ?date. FILTER(!ISBLANK(?date)) }
          OPTIONAL { ?w rdfs:label ?label. FILTER(LANG(?label) = "$langFilter") }
          OPTIONAL { ?s rdfs:label ?sLabel. FILTER(LANG(?sLabel) IN ("$langFilter","en")) }
        } LIMIT 60
    """.trimIndent())
    val bySeries = rows.filter { it.entity("s") != null }.groupBy { it.entity("s")!! }
    return bySeries.values.mapNotNull { members ->
        val name = members.firstNotNullOfOrNull { it.cell("sLabel") } ?: return@mapNotNull null
        val works = members.sortedBy { it.cell("date") ?: "9999" }.mapNotNull { row ->
            val q = row.entity("w") ?: return@mapNotNull null
            val title = row.cell("label") ?: return@mapNotNull null
            Work(
                "manual-" + UUID.nameUUIDFromBytes("wikidata:$q".toByteArray()).toString(), Kind.GAME, title.take(300),
                row.cell("date")?.take(4)?.toIntOrNull()?.takeIf { y -> y in 1800..3000 },
                link = "https://www.wikidata.org/wiki/$q", externalIds = mapOf("wikidata" to q),
                gameUuid = GameIdentity.canonicalUuid("wikidata", title, "", mapOf("wikidata" to q)),
            ).takeIf { runCatching { it.validate() }.isSuccess }
        }.distinctBy { it.key }
        if (works.size < 2) null else name to works
    }
}

private suspend fun Sources.findWikidataGameEntity(title: String): String? {
    val clean = title.take(120)
    if (clean.isBlank()) return null
    return try {
        val root = request(
            "https://www.wikidata.org/w/api.php",
            "action" to "wbsearchentities", "search" to clean, "language" to "es", "uselang" to "es",
            "type" to "item", "format" to "json", "limit" to 4,
        ) as? JsonObject ?: return null
        val list = (root["search"] as? JsonArray).orEmpty()
        list.filterIsInstance<JsonObject>().firstOrNull { obj ->
            val desc = (obj["description"] as? JsonPrimitive)?.content.orEmpty().lowercase()
            "videojuego" in desc || "video game" in desc || "juego" in desc
        }?.let { (it["id"] as? JsonPrimitive)?.content }
            ?: (list.firstOrNull() as? JsonObject)?.let { obj -> (obj["id"] as? JsonPrimitive)?.content }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
