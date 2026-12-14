package dev.steamshelf.media

import kotlinx.serialization.json.*

/** Resolve the exact Wikipedia page instead of guessing the adaptation from a title. */
internal suspend fun Sources.filmFacts(work: Work): Results {
    val facts = facts(work.key) { loadFilmFacts(work.key.substringAfter('-'), if (work.key.startsWith("wikien-")) "en" else "es") }
    val enriched = work.copy(imdb = facts.imdb ?: work.imdb, minutes = facts.minutes ?: work.minutes,
        score = facts.scores.firstOrNull { !it.critic } ?: work.score)
    return Results(matches = listOf(enriched), scores = facts.scores)
}

private suspend fun Sources.loadFilmFacts(pageId: String, language: String): CatalogFacts {
    val page = request("https://$language.wikipedia.org/w/api.php", "action" to "query", "pageids" to pageId,
        "prop" to "pageprops", "ppprop" to "wikibase_item", "format" to "json")
    val entity = page.obj().obj("query").obj("pages").obj(pageId).obj("pageprops").str("wikibase_item")
        ?.takeIf { it.matches(Regex("Q[0-9]+")) } ?: return CatalogFacts()
    val claims = request("https://www.wikidata.org/wiki/Special:EntityData/$entity.json")
        .obj().obj("entities").obj(entity).obj("claims")
    fun JsonObject.data() = obj("datavalue")["value"]
    fun value(key: String) = claims.rows(key).firstOrNull { it.str("rank") != "deprecated" }?.obj("mainsnak")?.data()
    val imdb = (value("P345") as? JsonPrimitive)?.contentOrNull?.takeIf { it.matches(Regex("tt[0-9]{5,12}")) }
    val duration = value("P2047")?.obj()
    val minutes = duration?.num("amount")?.takeIf { it > 0 && duration.str("unit")?.endsWith("/Q7727") == true }

    // Only classify explicitly identified metrics. In particular, a mean critic grade and a
    // Tomatometer percentage can be different claims by the very same publisher.
    val dated = claims.rows("P444").filterNot { it.str("rank") == "deprecated" }.mapNotNull { claim ->
        val qualifiers = claim.obj("qualifiers")
        fun qualifier(property: String) = qualifiers.rows(property).firstOrNull()?.data()?.obj()
        val date = qualifier("P585")?.str("time")?.removePrefix("+")?.take(10)
            ?.takeIf { it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) } ?: return@mapNotNull null
        val publisher = qualifier("P447")?.str("id")
        val metric = qualifier("P459")?.str("id")
        val name = when {
            publisher == "Q37312" -> "IMDb"
            publisher == "Q105584" && metric == "Q108403393" -> "Rotten Tomatoes"
            publisher == "Q150248" && metric == "Q106515043" -> "Metacritic"
            else -> return@mapNotNull null
        }
        val raw = (claim.obj("mainsnak").data() as? JsonPrimitive)?.content ?: return@mapNotNull null
        val percent = raw.endsWith('%')
        val scale = if (percent) 100 else raw.substringAfter('/').toIntOrNull() ?: return@mapNotNull null
        val score = raw.removeSuffix("%").substringBefore('/').toDoubleOrNull()
            ?.takeIf { it in 0.0..scale.toDouble() && scale in 1..100 } ?: return@mapNotNull null
        date to Score(name, score, scale, qualifier("P7887")?.num("amount"), name != "IMDb", percent)
    }
    val scores = dated.sortedByDescending { it.first }.distinctBy { it.second.source }.map { (date, score) ->
        score.copy(source = "${score.source} · Wikidata · $date")
    }
    return CatalogFacts(scores, imdb, minutes)
}
