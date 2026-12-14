package dev.steamshelf.media

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.TextNormalizer
import java.time.Instant
import java.time.ZoneId
import java.text.Normalizer
import kotlin.math.roundToInt

enum class Section(val label: String) {
    HOME("Inicio"), SEARCH("Explorar"), SHELF("Biblioteca"), LISTS("Listas"), STATS("Estadísticas"),
}

data class Pick(val work: Work, val fit: Int?, val reason: String)
data class Group(val title: String, val picks: List<Pick>)
data class Metric(val name: String, val value: String)

private val accents = Regex("\\p{M}+")
private fun plain(value: String) = TextNormalizer.normalize(
    Normalizer.normalize(value, Normalizer.Form.NFD).replace(accents, ""),
)

private val themes = mapOf(
    "Ciencia ficción" to "sci fi|science fiction|ciencia ficcion|cyberpunk|space opera|futurist",
    "Cyberpunk" to "cyberpunk|distopia|dystopi|ciberpunk",
    "Fantasía" to "fantasy|fantasia|magic|magia|hechicer",
    "Acción" to "action|accion", "Aventura" to "aventura|adventure", "Drama" to "drama",
    "Terror" to "horror|terror", "Misterio" to "mystery|misterio|detective",
    "Comedia" to "comedy|comedia|humor", "Romance" to "romance|romantic",
    "Suspense" to "thriller|suspense|suspenso", "Animación" to "anime|animation|animacion",
    "Historia" to "history|historical|historico", "Crimen" to "crime|crimen|noir",
    "Supervivencia" to "survival|supervivencia", "Estrategia" to "strategy|estrategia",
    "Espacio" to "space|espacio|interstellar", "Música" to "music|musica",
)

private val patterns = themes.mapValues { Regex("\\b(${it.value})") }
private fun topics(text: String) = patterns.filterValues { it.containsMatchIn(text) }.keys

private fun Work.tags(): Set<String> {
    val result = topics(plain("$title ${genres.joinToString(" ")} ${description.take(450)}")).toMutableSet()
    result.addAll(genres.take(8).map { plain(it) }.filter { it.length in 3..40 && topics(it).isEmpty() })
    return result
}

private fun date(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
fun day(time: Long) = date(time).toString()

/** Reuses the games already in the library. Nothing fetched or copied into the shelf for owned games. */
class Discovery(val shelf: Shelf, games: List<GameItem>, tags: Map<Int, String>) {
    val entries = games.filterNot { it.hidden }.map { it.asEntry(tags) }.associateBy { it.work.key } + shelf.entries
    private val signals = entries.values.filter { it.rating != null || it.stage == Stage.DONE }
    private val favorites = signals.sortedByDescending { it.rating ?: 6.0 }.filter { (it.rating ?: 6.0) >= 6.0 }.take(100)
    private val topicsByKey = mutableMapOf<String, Set<String>>()
    private fun tagsOf(work: Work) = topicsByKey.getOrPut(work.key) { work.tags() }
    val weights by lazy {
        buildMap<String, Double> {
            for (entry in signals) for (tag in tagsOf(entry.work)) {
                put(tag, getOrDefault(tag, 0.0) + ((entry.rating ?: 6.0) - 5.5))
            }
        }
    }
    val interests get() = weights.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(6).map { it.key }
    val suggestions get() = weights.entries.filter { it.key in genres && it.value > 0 }
        .sortedByDescending { it.value }.take(3).map { it.key }

    fun pick(work: Work): Pick {
        val tags = tagsOf(work)
        val match = tags.filter { (weights[it] ?: 0.0) > 0 }.sortedByDescending { weights[it] }
        val link = favorites.firstOrNull { it.work.key != work.key && it.work.kind != work.kind &&
            match.any { tag -> tag in tagsOf(it.work) } }
        val score = work.score?.let { it.value / it.scale } ?: 0.5
        val taste = tags.sumOf { (weights[it] ?: 0.0).coerceIn(-5.0, 5.0) } / kotlin.math.sqrt(tags.size.coerceAtLeast(1).toDouble())
        val fit = if (signals.isEmpty() || tags.none { it in weights }) null
            else (35 + score * 25 + taste * 3 + if (link != null) 7 else 0).roundToInt().coerceIn(1, 99)
        val reason = when {
            link != null -> "Por ${link.work.title} · ${match.first { it in tagsOf(link.work) }}"
            match.isNotEmpty() -> "Te gusta · ${match.take(2).joinToString()}"
            else -> ""
        }
        return Pick(work, fit, reason)
    }

    /** Local free-text constraints work even without a model or network. */
    fun recommend(request: String = "", kind: Kind? = null, candidates: List<Work> = entries.values.map { it.work }): List<Pick> {
        val q = plain(request).replace("dos horas", "2 horas").replace("una hora", "1 hora")
        val duration = Regex("(\\d+)\\s*(min|h)").find(q)?.let {
            it.groupValues[1].toIntOrNull()?.coerceAtMost(10000)?.times(if (it.groupValues[2] == "h") 60 else 1)
        }
        val wanted = topics(q)
        val kinds = when {
            kind != null -> setOf(kind)
            "pelic" in q || "peli" in q.split(' ') || "pelis" in q.split(' ') -> setOf(Kind.MOVIE)
            "serie" in q -> setOf(Kind.SERIES)
            "anime" in q -> setOf(Kind.ANIME)
            "leer" in q || "libro" in q -> setOf(Kind.BOOK)
            "jugar" in q || "juego" in q -> setOf(Kind.GAME)
            "ver" in q -> setOf(Kind.MOVIE, Kind.SERIES, Kind.ANIME)
            else -> Kind.entries.toSet()
        }
        return candidates.asSequence().filter { work ->
            val entry = entries[work.key]
            work.kind in kinds && (entry == null || entry.stage in listOf(Stage.PENDING, Stage.ACTIVE)) &&
                (duration == null || (work.minutes ?: Int.MAX_VALUE) <= duration) &&
                (wanted.isEmpty() || wanted.any { it in tagsOf(work) }) &&
                ("buenas criticas" !in q || work.criticScore?.let { it.value / it.scale >= .75 } == true) &&
                ("bien valorad" !in q || work.score?.let { it.value / it.scale >= .75 } == true)
        }.map(::pick).sortedByDescending { pick ->
            pick.fit?.toDouble() ?: pick.work.score?.let { it.value / it.scale * 50 } ?: 0.0
        }.take(24).toList()
    }

    fun home(request: String, kind: Kind?): List<Group> {
        val ongoing = entries.values.filter { it.stage == Stage.ACTIVE && (kind == null || it.work.kind == kind) }
            .sortedByDescending { it.changed }.take(10)
        val pending = entries.values.filter { it.stage == Stage.PENDING }
        val varied = if (request.isNotBlank()) recommend(request, kind)
        else if (kind != null) recommend(kind = kind, candidates = pending.map { it.work }) else {
            val perKind = pending.groupBy { it.work.kind }.values.map { group ->
                recommend(candidates = group.map { it.work }).take(5)
            }
            (0..4).flatMap { i -> perKind.mapNotNull { it.getOrNull(i) }.sortedByDescending { it.fit } }
        }
        return buildList {
            if (request.isBlank() && ongoing.isNotEmpty()) add(Group("Continuar", ongoing.map { pick(it.work) }))
            add(Group(if (request.isBlank()) "Para ti" else "Tus coincidencias", varied.take(16)))
        }
    }

    fun stats(): List<Metric> {
        val all = entries.values
        val ratings = all.mapNotNull { it.rating }
        val time = all.sumOf { when (it.work.kind) {
            Kind.GAME -> it.progress.toLong()
            Kind.MOVIE -> if (it.stage == Stage.DONE) it.work.minutes?.toLong() ?: 0L else 0L
            Kind.ANIME, Kind.SERIES -> it.progress.toLong() * (it.work.minutes ?: 0)
            else -> 0L
        } }
        return buildList {
            add(Metric("Obras", all.size.toString()))
            add(Metric("Terminadas", all.count { it.stage == Stage.DONE }.toString()))
            add(Metric("Horas de juego y visionado estimadas", (time / 60).toString()))
            if (ratings.isNotEmpty()) add(Metric("Mi nota media", "%.1f".format(ratings.average())))
            for (kind in Kind.entries) add(Metric(kind.label, all.count { it.work.kind == kind }.toString()))
            if (interests.isNotEmpty()) add(Metric("Temas favoritos", interests.joinToString()))
            val monthly = shelf.history.filter { it.rating != null }.groupBy { day(it.date).take(7) }
            for ((month, events) in monthly.entries.take(12)) add(Metric("Nota media · $month", "%.1f".format(events.mapNotNull { it.rating }.average())))
        }
    }
}
