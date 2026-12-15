package dev.steamshelf.media

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.TextNormalizer
import java.time.Instant
import java.time.ZoneId
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

enum class Section(val label: String) {
    HOME("Inicio"), SEARCH("Explorar"), SHELF("Biblioteca"), LISTS("Listas"), STATS("Estadísticas");

    fun label(locale: MediaLocale): String = when (locale) {
        MediaLocale.ES -> label
        MediaLocale.EN -> when (this) {
            HOME -> "Home"
            SEARCH -> "Explore"
            SHELF -> "Library"
            LISTS -> "Collections"
            STATS -> "Stats"
        }
    }
}

data class Pick(val work: Work, val fit: Int?, val reason: String)
data class Group(val title: String, val picks: List<Pick>)
data class Metric(val name: String, val value: String)

/** Per-category tally of a library, split by tracking stage. */
data class KindStats(val kind: Kind, val stages: Map<Stage, Int>) {
    val total: Int get() = stages.values.sum()
}

/** Average of the ratings given during one calendar month (`yyyy-MM`). */
data class MonthRating(val month: String, val average: Double, val count: Int)

/** Structured view of the library used by the stats dashboard. */
data class StatsSummary(
    val saved: Int, val ownedGames: Int, val minutes: Long,
    val stages: Map<Stage, Int>, val kinds: List<KindStats>,
    val averageRating: Double?, val rated: Int,
    val themes: List<String>, val monthly: List<MonthRating>, val topRated: List<Entry>,
) {
    val total: Int get() = stages.values.sum()
    fun count(stage: Stage): Int = stages[stage] ?: 0
}

private val accents = Regex("\\p{M}+")
internal fun plainText(value: String) = TextNormalizer.normalize(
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

private val themesEn = mapOf(
    "Ciencia ficción" to "Sci-Fi",
    "Cyberpunk" to "Cyberpunk",
    "Fantasía" to "Fantasy",
    "Acción" to "Action",
    "Aventura" to "Adventure",
    "Drama" to "Drama",
    "Terror" to "Horror",
    "Misterio" to "Mystery",
    "Comedia" to "Comedy",
    "Romance" to "Romance",
    "Suspense" to "Thriller",
    "Animación" to "Animation",
    "Historia" to "History",
    "Crimen" to "Crime",
    "Supervivencia" to "Survival",
    "Estrategia" to "Strategy",
    "Espacio" to "Space",
    "Música" to "Music",
)

fun themeLabel(theme: String, locale: MediaLocale): String =
    if (locale == MediaLocale.EN) themesEn[theme] ?: theme else theme

private val patterns = themes.mapValues { Regex("\\b(${it.value})") }
private fun topics(text: String) = patterns.filterValues { it.containsMatchIn(text) }.keys

private fun Work.tags(): Set<String> {
    val result = topics(plainText("$title ${genres.joinToString(" ")} ${description.take(450)}")).toMutableSet()
    result.addAll(genres.take(8).map { plainText(it) }.filter { it.length in 3..40 && topics(it).isEmpty() })
    return result
}

private val MOVIE_WORDS = setOf("pelicula", "peliculas", "peli", "pelis", "movie", "movies", "film", "films")
private val SERIES_WORDS = setOf("serie", "series", "show", "shows", "tv")
private val BOOK_WORDS = setOf("leer", "libro", "libros", "read", "book", "books", "novela", "novelas")
private val GAME_WORDS = setOf("jugar", "juego", "juegos", "videojuego", "videojuegos", "play", "game", "games")

private fun date(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
fun day(time: Long) = date(time).toString()

/** Reuses the games already in the library for cross-media signals while keeping saved media distinct from owned games. */
class Discovery(val shelf: Shelf, games: List<GameItem>, tags: Map<Int, String>) {
    val ownedGameEntries: Map<String, Entry> = games.filterNot { it.hidden }.map { it.asEntry(tags) }.associateBy { it.work.key }
    val entries: Map<String, Entry> = ownedGameEntries + shelf.entries
    val savedCount: Int get() = shelf.entries.size
    val ownedGameCount: Int get() = ownedGameEntries.size

    private val signals by lazy { entries.values.filter { it.rating != null || it.stage == Stage.DONE } }
    private val favorites by lazy { signals.sortedByDescending { it.rating ?: 6.0 }.filter { (it.rating ?: 6.0) >= 6.0 }.take(100) }
    private val topicsByKey = ConcurrentHashMap<String, Set<String>>()
    private fun tagsOf(work: Work) = topicsByKey.computeIfAbsent(work.key) { work.tags() }
    val weights by lazy {
        buildMap<String, Double> {
            for (entry in signals) for (tag in tagsOf(entry.work)) {
                put(tag, getOrDefault(tag, 0.0) + ((entry.rating ?: 6.0) - 5.5))
            }
        }
    }
    val interests: List<String> by lazy {
        weights.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(6).map { it.key }
    }
    val suggestions: List<String> by lazy {
        weights.entries.filter { it.key in genres && it.value > 0 }
            .sortedByDescending { it.value }.take(3).map { it.key }
    }

    fun pick(work: Work, locale: MediaLocale = MediaLocale.ES): Pick {
        val tags = tagsOf(work)
        val match = tags.filter { (weights[it] ?: 0.0) > 0 }.sortedByDescending { weights[it] }
        val link = favorites.firstOrNull { it.work.key != work.key && it.work.kind != work.kind &&
            match.any { tag -> tag in tagsOf(it.work) } }
        val score = work.score?.let { it.value / it.scale } ?: 0.5
        val taste = tags.sumOf { (weights[it] ?: 0.0).coerceIn(-5.0, 5.0) } / kotlin.math.sqrt(tags.size.coerceAtLeast(1).toDouble())
        val fit = if (signals.isEmpty() || tags.none { it in weights }) null
            else (35 + score * 25 + taste * 3 + if (link != null) 7 else 0).roundToInt().coerceIn(1, 99)
        val reason = when {
            link != null -> {
                val matched = themeLabel(match.first { it in tagsOf(link.work) }, locale)
                if (locale == MediaLocale.EN) "Because of ${link.work.title} · $matched" else "Por ${link.work.title} · $matched"
            }
            match.isNotEmpty() -> {
                val top = match.take(2).joinToString { themeLabel(it, locale) }
                if (locale == MediaLocale.EN) "You like · $top" else "Te gusta · $top"
            }
            else -> ""
        }
        return Pick(work, fit, reason)
    }

    private fun estimatedDurationMinutes(work: Work, entry: Entry?): Int? = when (work.kind) {
        Kind.SERIES, Kind.ANIME -> {
            val perEpisode = work.minutes ?: return null
            val totalEps = work.total ?: return null
            val remaining = (totalEps - (entry?.progress ?: 0)).coerceAtLeast(1)
            (perEpisode.toLong() * remaining).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        else -> work.minutes
    }

    private fun queryWords(normalized: String): Set<String> =
        normalized.split(' ').filter { it.isNotEmpty() }.toSet()

    private fun matchesTitle(q: String, candidates: Iterable<Work>): Boolean =
        q.length >= 3 && candidates.any { plainText(it.title).contains(q) }

    private fun inferredKinds(q: String, words: Set<String>, explicit: Kind?, candidates: Iterable<Work>): Set<Kind> = when {
        explicit != null -> setOf(explicit)
        // If the query matches an actual title in the pool (e.g. "hunger games", "game of thrones"), do not restrict by kind keyword.
        matchesTitle(q, candidates) -> Kind.entries.toSet()
        words.any { it in MOVIE_WORDS } -> setOf(Kind.MOVIE)
        words.any { it in SERIES_WORDS } -> setOf(Kind.SERIES)
        "anime" in words -> setOf(Kind.ANIME)
        words.any { it in BOOK_WORDS } -> setOf(Kind.BOOK)
        words.any { it in GAME_WORDS } -> setOf(Kind.GAME)
        "ver" in words || "watch" in words -> setOf(Kind.MOVIE, Kind.SERIES, Kind.ANIME)
        else -> Kind.entries.toSet()
    }

    /** Local free-text constraints work even without a model or network. */
    fun recommend(
        request: String = "",
        kind: Kind? = null,
        candidates: List<Work> = entries.values.map { it.work },
        locale: MediaLocale = MediaLocale.ES,
    ): List<Pick> {
        val q = plainText(request)
            .replace("dos horas", "2 horas")
            .replace("una hora", "1 hora")
            .replace("two hours", "2 h")
            .replace("one hour", "1 h")
        val duration = Regex("(\\d+)\\s*(min|h)").find(q)?.let {
            it.groupValues[1].toIntOrNull()?.coerceAtMost(10000)?.times(if (it.groupValues[2] == "h") 60 else 1)
        }
        val wanted = topics(q)
        val words = queryWords(q)
        val kinds = inferredKinds(q, words, kind, candidates)
        return candidates.asSequence().filter { work ->
            val entry = entries[work.key]
            val estimatedMin = estimatedDurationMinutes(work, entry)
            work.kind in kinds && (entry == null || entry.stage in listOf(Stage.PENDING, Stage.ACTIVE)) &&
                (duration == null || (estimatedMin ?: Int.MAX_VALUE) <= duration) &&
                (wanted.isEmpty() || wanted.any { it in tagsOf(work) }) &&
                (("buenas criticas" !in q && "good critics" !in q && "acclaimed" !in q) || work.criticScore?.let { it.value / it.scale >= .75 } == true) &&
                (("bien valorad" !in q && "well rated" !in q && "highly rated" !in q) || work.score?.let { it.value / it.scale >= .75 } == true)
        }.map { pick(it, locale) }.sortedByDescending { pick ->
            pick.fit?.toDouble() ?: pick.work.score?.let { it.value / it.scale * 50 } ?: 0.0
        }.take(24).toList()
    }

    fun home(request: String, kind: Kind?, locale: MediaLocale = MediaLocale.ES): List<Group> {
        val q = plainText(request)
        val words = queryWords(q)
        val titleInShelf = matchesTitle(q, shelf.entries.values.map { it.work })
        val wantsGames = kind == Kind.GAME || (request.isNotBlank() && !titleInShelf && words.any { it in GAME_WORDS })
        // Default multimedia home focuses on saved shelf works unless the user explicitly filters or asks for games.
        val sourcePool = if (wantsGames) {
            entries.values
        } else if (shelf.entries.isNotEmpty()) {
            shelf.entries.values
        } else {
            entries.values
        }
        val ongoing = sourcePool.filter { it.stage == Stage.ACTIVE && (kind == null || it.work.kind == kind) }
            .sortedByDescending { it.changed }.take(10)
        val pending = sourcePool.filter { it.stage == Stage.PENDING }
        val varied = if (request.isNotBlank()) recommend(request, kind, sourcePool.map { it.work }, locale)
        else if (kind != null) recommend(kind = kind, candidates = pending.map { it.work }, locale = locale) else {
            val perKind = pending.groupBy { it.work.kind }.values.map { group ->
                recommend(candidates = group.map { it.work }, locale = locale).take(5)
            }
            (0..4).flatMap { i -> perKind.mapNotNull { it.getOrNull(i) }.sortedByDescending { it.fit } }
        }
        val continueTitle = if (locale == MediaLocale.EN) "Continue" else "Continuar"
        val forYouTitle = when {
            request.isNotBlank() -> if (locale == MediaLocale.EN) "Your matches" else "Tus coincidencias"
            else -> if (locale == MediaLocale.EN) "For you" else "Para ti"
        }
        return buildList {
            if (request.isBlank() && ongoing.isNotEmpty()) add(Group(continueTitle, ongoing.map { pick(it.work, locale) }))
            add(Group(forYouTitle, varied.take(16)))
        }
    }

    fun summary(): StatsSummary {
        val all = entries.values
        val ratings = all.mapNotNull { it.rating }
        val monthly = shelf.history.filter { it.rating != null }.groupBy { day(it.date).take(7) }
            .map { (month, events) -> MonthRating(month, events.mapNotNull { it.rating }.average(), events.size) }
            .sortedBy { it.month }.takeLast(12)
        return StatsSummary(
            saved = shelf.entries.size,
            ownedGames = ownedGameEntries.size,
            minutes = watchedMinutes(all),
            stages = Stage.entries.associateWith { stage -> all.count { it.stage == stage } },
            kinds = Kind.entries.map { kind ->
                KindStats(kind, Stage.entries.associateWith { stage -> all.count { it.work.kind == kind && it.stage == stage } })
            }.filter { it.total > 0 }.sortedByDescending { it.total },
            averageRating = ratings.takeIf { it.isNotEmpty() }?.average(),
            rated = ratings.size,
            themes = interests,
            monthly = monthly,
            topRated = all.filter { it.rating != null }
                .sortedWith(compareByDescending<Entry> { it.rating }.thenByDescending { it.changed }).take(5),
        )
    }

    private fun watchedMinutes(all: Collection<Entry>): Long = all.sumOf { when (it.work.kind) {
        Kind.GAME -> it.progress.toLong()
        Kind.MOVIE -> if (it.stage == Stage.DONE) it.work.minutes?.toLong() ?: 0L else 0L
        Kind.ANIME, Kind.SERIES -> it.progress.toLong() * (it.work.minutes ?: 0)
        else -> 0L
    } }

    fun stats(locale: MediaLocale = MediaLocale.ES): List<Metric> {
        val saved = shelf.entries.values
        val all = entries.values
        val ratings = all.mapNotNull { it.rating }
        val time = watchedMinutes(all)
        val en = locale == MediaLocale.EN
        return buildList {
            add(Metric(if (en) "Saved works" else "Obras guardadas", saved.size.toString()))
            add(Metric(if (en) "Owned games" else "Juegos en biblioteca", ownedGameEntries.size.toString()))
            add(Metric(if (en) "Completed" else "Terminadas", all.count { it.stage == Stage.DONE }.toString()))
            add(Metric(if (en) "Estimated hours played & watched" else "Horas de juego y visionado estimadas", (time / 60).toString()))
            if (ratings.isNotEmpty()) add(Metric(if (en) "Average rating" else "Mi nota media", "%.1f".format(ratings.average())))
            for (kind in Kind.entries) add(Metric(kind.label(locale), all.count { it.work.kind == kind }.toString()))
            if (interests.isNotEmpty()) add(Metric(if (en) "Favorite themes" else "Temas favoritos", interests.joinToString { themeLabel(it, locale) }))
            val monthly = shelf.history.filter { it.rating != null }.groupBy { day(it.date).take(7) }
            for ((month, events) in monthly.entries.take(12)) {
                add(Metric(if (en) "Average rating · $month" else "Nota media · $month", "%.1f".format(events.mapNotNull { it.rating }.average())))
            }
        }
    }
}
