package dev.steamshelf.media

import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.ZoneOffset

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

/** Shows that number their seasons by year would need thousands of empty ones. */
private const val MAX_SEASONS = 200

/**
 * When to ask the catalog again about a saved title: once for anything new, daily while a followed show has more
 * episodes coming, now and then for what it couldn't say. Null when there is nothing to ask.
 */
internal fun Entry.lengthDueAt(): Long? {
    if (work.key.startsWith("manual-") || work.kind == Kind.GAME) return null
    val episodic = work.kind == Kind.SERIES || work.kind == Kind.ANIME
    val complete = if (work.kind == Kind.BOOK) work.total != null else work.minutes != null
    return when {
        // A typed length stays, but a show's next episode still has to be asked for.
        !episodic && (complete || work.ownLength) -> null
        work.checked == 0L -> 0L
        !episodic -> work.checked + 30 * DAY
        stage == Stage.DROPPED -> null
        // The next episode is out: what is available has changed.
        work.next != null && work.next.airs > work.checked -> minOf(work.next.airs + HOUR, work.checked + DAY)
        work.ongoing -> work.checked + DAY
        else -> work.checked + 60 * DAY
    }
}

/** [work] with its length and episodes as its catalog has them now. Null when that catalog isn't available here. */
internal suspend fun Sources.lengthOf(work: Work): Work? {
    val id = work.key.substringAfter('-')
    val found = when (work.key.substringBefore('-')) {
        "maze" -> mazeLength(work, request("https://api.tvmaze.com/shows/$id", "embed" to "episodes").obj())
        "tmdbtv" -> if (config.tmdb.isBlank()) return null else tmdbLength(work, tmdbGet("tv/$id"))
        "tmdbmovie" -> if (config.tmdb.isBlank()) return null
            else work.copy(minutes = tmdbGet("movie/$id").num("runtime")?.takeIf { it > 0 } ?: work.minutes)
        "wiki", "wikien" -> work.copy(minutes = filmFacts(work).matches.first().minutes)
        "kitsu" -> animeLength(work, id)
        "ol" -> work.copy(total = work.total ?: openLibrary("works/$id/editions.json", "limit" to 50).rows("entries")
            .mapNotNull { it.num("number_of_pages") }.filter { it in 20..5000 }.sorted().let { it.getOrNull(it.size / 2) })
        else -> return null
    }
    return found.copy(checked = clock())
}

private fun Sources.mazeLength(work: Work, show: JsonObject): Work {
    val now = clock()
    val ended = show.str("status") == "Ended"
    class Episode(val season: Int, val number: Int, val airs: Long?)
    val episodes = show.obj("_embedded").rows("episodes").mapNotNull {
        Episode(it.num("season") ?: return@mapNotNull null, it.num("number") ?: return@mapNotNull null,
            (it.str("airstamp") ?: it.str("airdate"))?.epochMillis())
    }
    // Old shows are missing the odd date; a finished one has aired them all.
    val (out, coming) = episodes.partition { it.airs?.let { airs -> airs <= now } ?: ended }
    return work.withEpisodes(out.groupingBy { it.season }.eachCount(), !ended,
        coming.filter { it.airs != null }.minByOrNull { it.airs!! }?.let { NextEpisode(it.season, it.number, it.airs!!) })
        .copy(minutes = show.num("averageRuntime")?.takeIf { it > 0 } ?: work.minutes)
}

private fun Sources.tmdbLength(work: Work, show: JsonObject): Work {
    val last = show.obj("last_episode_to_air")
    val lastSeason = last.num("season_number") ?: 0
    val seasons = show.rows("seasons").mapNotNull { season ->
        val number = season.num("season_number")?.takeIf { it in 1..lastSeason } ?: return@mapNotNull null
        // The season on air lists the episodes still to come too.
        number to if (number == lastSeason) last.num("episode_number") ?: 0 else season.num("episode_count") ?: 0
    }.toMap()
    val next = show.obj("next_episode_to_air")
    return work.withEpisodes(seasons, show.str("status") !in setOf("Ended", "Canceled"),
        next.str("air_date")?.epochMillis()?.let { NextEpisode(next.num("season_number") ?: return@let null, next.num("episode_number") ?: 1, it) })
        .copy(minutes = show.strings("episode_run_time").firstNotNullOfOrNull { it.toIntOrNull()?.takeIf { n -> n > 0 } }
            ?: last.num("runtime")?.takeIf { it > 0 } ?: work.minutes)
}

private fun Work.withEpisodes(bySeason: Map<Int, Int>, ongoing: Boolean, next: NextEpisode?): Work {
    val numbered = bySeason.filterKeys { it >= 1 }
    val last = numbered.keys.maxOrNull() ?: 0
    return copy(total = numbered.values.sum().takeIf { it > 0 } ?: total.takeIf { ongoing.not() },
        seasons = if (last in 1..MAX_SEASONS) (1..last).map { numbered[it] ?: 0 } else emptyList(),
        ongoing = ongoing, next = next?.takeIf { it.season in 1..MAX_SEASONS })
}

/** Kitsu has the length; when the next episode airs comes from AniList, which knows titles by their MyAnimeList id. */
private suspend fun Sources.animeLength(work: Work, id: String): Work {
    val page = request("https://kitsu.app/api/edge/anime/$id", "include" to "mappings").obj()
    val about = page.obj("data").obj("attributes")
    val ongoing = about.str("status") in setOf("current", "upcoming", "unreleased", "tba")
    val mal = page.rows("included").map { it.obj("attributes") }.firstOrNull { it.str("externalSite") == "myanimelist/anime" }?.num("externalId")
    // A failed question isn't "no more episodes": what was known stays.
    val answer = if (!ongoing || mal == null) emptyList() else optionalTranslation {
        val body = buildJsonObject {
            put("query", "query(\$id:Int){Media(idMal:\$id,type:ANIME){nextAiringEpisode{episode airingAt}}}")
            putJsonObject("variables") { put("id", mal) }
        }
        val airing = request("https://graphql.anilist.co", body = body.toString()).obj().obj("data").obj("Media").obj("nextAiringEpisode")
        listOfNotNull(airing.num("episode")?.let { NextEpisode(1, it, (airing.str("airingAt")?.toLongOrNull() ?: return@let null) * 1000) })
    }
    val next = if (answer == null) work.next else answer.firstOrNull()
    return work.copy(minutes = about.num("episodeLength")?.takeIf { it > 0 } ?: work.minutes,
        total = about.num("episodeCount")?.takeIf { it > 0 } ?: work.total, ongoing = ongoing, next = next)
}

/** An instant, or a bare date, taken as midday UTC so that it is the same day almost everywhere. */
private fun String.epochMillis(): Long? = runCatching {
    if ('T' in this) java.time.OffsetDateTime.parse(this).toInstant().toEpochMilli()
    else LocalDate.parse(this).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
}.getOrNull()

/** The saga [work] belongs to, in order, or null. Only that: a title's page also asks for the rest, see [related]. */
internal suspend fun Sources.sagaOf(work: Work): Related? {
    if (!work.canHaveRelated) return null
    val language = work.language.ifEmpty { "es" }
    return closestSaga(work, language)?.takeIf { saga -> saga.works.any { it.key == work.key } }
}
