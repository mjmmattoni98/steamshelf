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

/**
 * [relation] marks titles that go together, such as a saga in reading order with its [positions] by key. Their previews
 * are kept under [previewId], because the search below may show the same book in another edition.
 */
data class Group(
    val title: String, val picks: List<Pick>,
    val relation: Relation? = null, val positions: Map<String, String> = emptyMap(),
    val previewId: String = "",
)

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

internal fun plainText(value: String): String {
    if (value.isEmpty()) return ""
    var ascii = true
    for (i in 0 until value.length) {
        if (value[i].code >= 128) {
            ascii = false
            break
        }
    }
    if (ascii) return TextNormalizer.normalize(value)
    val nfd = Normalizer.normalize(value, Normalizer.Form.NFD)
    val stripped = StringBuilder(nfd.length)
    var i = 0
    while (i < nfd.length) {
        val cp = nfd.codePointAt(i)
        val charCount = Character.charCount(cp)
        val type = Character.getType(cp)
        if (type != Character.NON_SPACING_MARK.toInt() &&
            type != Character.COMBINING_SPACING_MARK.toInt() &&
            type != Character.ENCLOSING_MARK.toInt()
        ) {
            if (charCount == 1) stripped.append(cp.toChar()) else stripped.appendCodePoint(cp)
        }
        i += charCount
    }
    return TextNormalizer.normalize(stripped.toString())
}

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

private class ThemeTerm(val term: String, val bits: Int)

private val THEME_NAMES: Array<String> = themes.keys.toTypedArray()
private val ALL_THEMES_MASK: Int = (1 shl THEME_NAMES.size) - 1

private object ThemeIndex {
    val buckets: Array<Array<ThemeTerm>?>
    val bucketMasks: IntArray

    init {
        val byTerm = LinkedHashMap<String, Int>()
        themes.entries.forEachIndexed { bitIndex, (_, pattern) ->
            val bit = 1 shl bitIndex
            for (term in pattern.split('|')) {
                byTerm[term] = (byTerm[term] ?: 0) or bit
            }
        }
        val lists = Array<MutableList<ThemeTerm>?>(26) { null }
        val masks = IntArray(26)
        for ((term, bits) in byTerm) {
            val idx = term[0].code - 'a'.code
            val bucket = lists[idx] ?: ArrayList<ThemeTerm>().also { lists[idx] = it }
            bucket.add(ThemeTerm(term, bits))
            masks[idx] = masks[idx] or bits
        }
        buckets = Array(26) { i -> lists[i]?.toTypedArray() }
        bucketMasks = masks
    }
}

/**
 * Unicode-aware word character check (consistent across Android ICU, JDK 17, and JDK 21+ / GraalVM)
 * so theme matching does not diverge across platforms when non-ASCII letters sit adjacent to ASCII terms.
 */
private fun isWordCharAt(text: String, index: Int): Boolean {
    val c = text[index]
    val code = c.code
    if (code < 128) {
        return (code in 'a'.code..'z'.code) ||
            (code in '0'.code..'9'.code) ||
            (code in 'A'.code..'Z'.code) ||
            code == '_'.code
    }
    if (Character.isLowSurrogate(c) && index > 0 && Character.isHighSurrogate(text[index - 1])) {
        return Character.isLetterOrDigit(Character.toCodePoint(text[index - 1], c))
    }
    return Character.isLetterOrDigit(c)
}

/** Single-pass equivalent of running `\b(alt1|alt2|...)` for all 18 themes. */
internal fun topicsMask(text: String): Int {
    val len = text.length
    if (len == 0) return 0
    var mask = 0
    var atWordBoundary = true
    val bucketMasks = ThemeIndex.bucketMasks
    val buckets = ThemeIndex.buckets
    for (i in 0 until len) {
        val c = text[i]
        if (atWordBoundary) {
            val idx = c.code - 'a'.code
            if (idx in 0..25) {
                val bucketMask = bucketMasks[idx]
                if ((bucketMask and mask.inv()) != 0) {
                    val bucket = buckets[idx]!!
                    for (j in bucket.indices) {
                        val entry = bucket[j]
                        if ((mask and entry.bits) != entry.bits && text.startsWith(entry.term, i)) {
                            mask = mask or entry.bits
                            if (mask == ALL_THEMES_MASK) return mask
                        }
                    }
                }
            }
        }
        atWordBoundary = !isWordCharAt(text, i)
    }
    return mask
}

private fun maskToTopics(mask: Int): LinkedHashSet<String> {
    if (mask == 0) return LinkedHashSet(0)
    val result = LinkedHashSet<String>(Integer.bitCount(mask) * 2)
    var bits = mask
    while (bits != 0) {
        val idx = Integer.numberOfTrailingZeros(bits)
        result.add(THEME_NAMES[idx])
        bits = bits and (bits - 1)
    }
    return result
}

internal fun topics(text: String): Set<String> = maskToTopics(topicsMask(text))

private class CachedWorkTags(val h1: Long, val h2: Long, val tags: Set<String>)

private const val MAX_WORK_TAG_CACHE = 10_240
private val WORK_TAG_CACHE = object : LinkedHashMap<String, CachedWorkTags>(1024, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedWorkTags>) = size > MAX_WORK_TAG_CACHE
}

private fun mix64(z0: Long): Long {
    var z = z0
    z = (z xor (z ushr 33)) * -0xae502812aa7333L
    z = (z xor (z ushr 33)) * -0x3b314601e57a13adL
    return z xor (z ushr 33)
}

private fun tagInputFingerprint(work: Work, out: LongArray) {
    var h1 = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
    var h2 = -0x61c8864680b583ebL // Golden ratio 64-bit seed

    fun feed(v: Long) {
        h1 = (h1 xor v) * 0x100000001b3L
        h2 = java.lang.Long.rotateLeft(h2 xor (v * -0x61c8864680b583ebL), 27) * -0x7044d8b15e5f6189L
    }

    fun feedString(s: String, limit: Int = s.length) {
        val n = minOf(s.length, limit)
        feed(n.toLong())
        for (i in 0 until n) {
            feed(s[i].code.toLong())
        }
    }

    feedString(work.title)
    feed(work.genres.size.toLong())
    for (g in work.genres) {
        feedString(g)
    }
    feedString(work.description, 450)
    out[0] = mix64(h1)
    out[1] = mix64(h2)
}

private fun Work.computeTags(): Set<String> {
    val normTitle = plainText(title)
    val genreCount = genres.size
    val normGenres = if (genreCount == 0) emptyArray() else Array(genreCount) { plainText(genres[it]) }
    val descSlice = if (description.length <= 450) description else description.substring(0, 450)
    val normDesc = plainText(descSlice)

    var estLen = normTitle.length + normDesc.length + 2
    for (ng in normGenres) estLen += ng.length + 1
    val combined = StringBuilder(estLen)
    fun appendToken(tok: String) {
        if (tok.isNotEmpty()) {
            if (combined.isNotEmpty()) combined.append(' ')
            combined.append(tok)
        }
    }
    appendToken(normTitle)
    for (ng in normGenres) appendToken(ng)
    appendToken(normDesc)

    val mask = topicsMask(combined.toString())
    val result = maskToTopics(mask)
    val extraLimit = minOf(8, normGenres.size)
    for (i in 0 until extraLimit) {
        val ng = normGenres[i]
        if (ng.length in 3..40 && topicsMask(ng) == 0) {
            result.add(ng)
        }
    }
    return result
}

private fun Work.tagsCached(): Set<String> {
    val fp = LongArray(2)
    tagInputFingerprint(this, fp)
    val h1 = fp[0]
    val h2 = fp[1]
    val hit = synchronized(WORK_TAG_CACHE) {
        val existing = WORK_TAG_CACHE[key]
        if (existing != null && existing.h1 == h1 && existing.h2 == h2) existing.tags else null
    }
    if (hit != null) return hit
    val computed = computeTags()
    synchronized(WORK_TAG_CACHE) {
        WORK_TAG_CACHE[key] = CachedWorkTags(h1, h2, computed)
    }
    return computed
}

internal fun buildOwnedGameEntries(games: List<GameItem>, tags: Map<Int, String>): Map<String, Entry> {
    val map = LinkedHashMap<String, Entry>((games.size * 4) / 3 + 1)
    for (g in games) {
        if (!g.hidden) {
            val entry = g.asEntry(tags)
            map[entry.work.key] = entry
        }
    }
    return map
}

private val DURATION_REGEX = Regex("(\\d+)\\s*(min|h)")
private val MOVIE_WORDS = setOf("pelicula", "peliculas", "peli", "pelis", "movie", "movies", "film", "films")
private val SERIES_WORDS = setOf("serie", "series", "show", "shows", "tv")
private val BOOK_WORDS = setOf("leer", "libro", "libros", "read", "book", "books", "novela", "novelas")
private val GAME_WORDS = setOf("jugar", "juego", "juegos", "videojuego", "videojuegos", "play", "game", "games")

private fun date(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
fun day(time: Long) = date(time).toString()

private class FavoriteTagSlot(
    val firstIdx: Int,
    val first: Entry,
    var altIdx: Int = -1,
    var alt: Entry? = null,
)

/** Reuses the games already in the library for cross-media signals while keeping saved media distinct from owned games. */
class Discovery internal constructor(
    val shelf: Shelf,
    val ownedGameEntries: Map<String, Entry>,
    private val sharedOwnedTags: ConcurrentHashMap<String, Set<String>>? = null,
) {
    constructor(shelf: Shelf, games: List<GameItem>, tags: Map<Int, String>) : this(
        shelf,
        buildOwnedGameEntries(games, tags),
        null,
    )

    val entries: Map<String, Entry> = if (shelf.entries.isEmpty()) {
        ownedGameEntries
    } else {
        LinkedHashMap<String, Entry>(((ownedGameEntries.size + shelf.entries.size) * 4) / 3 + 1).apply {
            putAll(ownedGameEntries)
            putAll(shelf.entries)
        }
    }
    val savedCount: Int get() = shelf.entries.size
    val ownedGameCount: Int get() = ownedGameEntries.size

    private val signals by lazy { entries.values.filter { it.rating != null || it.stage == Stage.DONE } }
    private val favorites by lazy { signals.sortedByDescending { it.rating ?: 6.0 }.filter { (it.rating ?: 6.0) >= 6.0 }.take(100) }
    private val favoritesByTag by lazy {
        val index = HashMap<String, FavoriteTagSlot>(64)
        favorites.forEachIndexed { idx, fav ->
            val favKind = fav.work.kind
            for (tag in tagsOf(fav.work)) {
                val slot = index[tag]
                if (slot == null) {
                    index[tag] = FavoriteTagSlot(idx, fav)
                } else if (slot.alt == null && favKind != slot.first.work.kind) {
                    slot.altIdx = idx
                    slot.alt = fav
                }
            }
        }
        index
    }
    private val topicsByKey = ConcurrentHashMap<String, Set<String>>()
    private val normalizedTitles = ConcurrentHashMap<String, String>()

    private fun tagsOf(work: Work): Set<String> {
        topicsByKey[work.key]?.let { cached ->
            // Fast path when the same Discovery instance already resolved this key (and no external candidate collision).
            if (entries[work.key]?.work === work) return cached
        }
        val shared = sharedOwnedTags
        if (shared != null && ownedGameEntries[work.key]?.work === work) {
            return shared.computeIfAbsent(work.key) { work.tagsCached() }
        }
        val tags = work.tagsCached()
        if (entries[work.key]?.work === work) {
            topicsByKey[work.key] = tags
        }
        return tags
    }

    private fun normalizedTitle(work: Work): String {
        if (entries[work.key]?.work === work) {
            return normalizedTitles.computeIfAbsent(work.key) { plainText(work.title) }
        }
        return plainText(work.title)
    }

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
        var bestIdx = Int.MAX_VALUE
        var link: Entry? = null
        var fallbackScan = false
        if (match.isNotEmpty()) {
            val index = favoritesByTag
            for (tag in match) {
                val slot = index[tag] ?: continue
                if (slot.firstIdx >= bestIdx) continue
                if (slot.first.work.kind != work.kind) {
                    if (slot.first.work.key != work.key) {
                        bestIdx = slot.firstIdx
                        link = slot.first
                    } else {
                        fallbackScan = true
                        break
                    }
                } else {
                    val alt = slot.alt
                    if (alt != null && slot.altIdx < bestIdx) {
                        if (alt.work.key != work.key) {
                            bestIdx = slot.altIdx
                            link = alt
                        } else {
                            fallbackScan = true
                            break
                        }
                    }
                }
            }
            if (fallbackScan) {
                link = favorites.firstOrNull {
                    it.work.key != work.key && it.work.kind != work.kind && match.any { tag -> tag in tagsOf(it.work) }
                }
            }
        }
        val score = work.score?.let { it.value / it.scale } ?: 0.5
        val taste = tags.sumOf { (weights[it] ?: 0.0).coerceIn(-5.0, 5.0) } / kotlin.math.sqrt(tags.size.coerceAtLeast(1).toDouble())
        val fit = if (signals.isEmpty() || tags.none { it in weights }) null
            else (35 + score * 25 + taste * 3 + if (link != null) 7 else 0).roundToInt().coerceIn(1, 99)
        val reason = when {
            link != null -> {
                val linkTags = tagsOf(link.work)
                val matched = themeLabel(match.first { it in linkTags }, locale)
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
        if (normalized.isEmpty()) emptySet() else normalized.split(' ').filterTo(HashSet()) { it.isNotEmpty() }

    private fun matchesTitle(q: String, candidates: Iterable<Work>): Boolean =
        q.length >= 3 && candidates.any { normalizedTitle(it).contains(q) }

    private fun matchesEntryTitle(q: String, candidates: Collection<Entry>): Boolean =
        q.length >= 3 && candidates.any { normalizedTitle(it.work).contains(q) }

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
        val duration = if (q.isEmpty()) null else DURATION_REGEX.find(q)?.let {
            it.groupValues[1].toIntOrNull()?.coerceAtMost(10000)?.times(if (it.groupValues[2] == "h") 60 else 1)
        }
        val wanted = if (q.isEmpty()) emptySet() else topics(q)
        val words = queryWords(q)
        val kinds = inferredKinds(q, words, kind, candidates)
        val requireGoodCritics = q.isNotEmpty() && ("buenas criticas" in q || "good critics" in q || "acclaimed" in q)
        val requireWellRated = q.isNotEmpty() && ("bien valorad" in q || "well rated" in q || "highly rated" in q)
        return candidates.asSequence().filter { work ->
            val entry = entries[work.key]
            val estimatedMin = if (duration == null) null else estimatedDurationMinutes(work, entry)
            work.kind in kinds &&
                (entry == null || entry.stage == Stage.PENDING || entry.stage == Stage.ACTIVE) &&
                (duration == null || (estimatedMin ?: Int.MAX_VALUE) <= duration) &&
                (wanted.isEmpty() || wanted.any { it in tagsOf(work) }) &&
                (!requireGoodCritics || work.criticScore?.let { it.value / it.scale >= .75 } == true) &&
                (!requireWellRated || work.score?.let { it.value / it.scale >= .75 } == true)
        }.map { pick(it, locale) }.sortedByDescending { pick ->
            pick.fit?.toDouble() ?: pick.work.score?.let { it.value / it.scale * 50 } ?: 0.0
        }.take(24).toList()
    }

    fun home(request: String, kind: Kind?, locale: MediaLocale = MediaLocale.ES): List<Group> {
        val q = plainText(request)
        val words = queryWords(q)
        val titleInShelf = matchesEntryTitle(q, shelf.entries.values)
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
        val stageCountArr = IntArray(Stage.entries.size)
        val kindStageArr = Array(Kind.entries.size) { IntArray(Stage.entries.size) }
        var ratingSum = 0.0
        var ratingCount = 0
        var minutes = 0L
        val ratedEntries = ArrayList<Entry>()
        for (entry in all) {
            val sOrd = entry.stage.ordinal
            val kOrd = entry.work.kind.ordinal
            stageCountArr[sOrd]++
            kindStageArr[kOrd][sOrd]++
            entry.rating?.let { r ->
                ratingSum += r
                ratingCount++
                ratedEntries.add(entry)
            }
            minutes += when (entry.work.kind) {
                Kind.GAME -> entry.progress.toLong()
                Kind.MOVIE -> if (entry.stage == Stage.DONE) entry.work.minutes?.toLong() ?: 0L else 0L
                Kind.ANIME, Kind.SERIES -> entry.progress.toLong() * (entry.work.minutes ?: 0)
                else -> 0L
            }
        }
        val monthly = shelf.history.filter { it.rating != null }.groupBy { day(it.date).take(7) }
            .map { (month, events) -> MonthRating(month, events.mapNotNull { it.rating }.average(), events.size) }
            .sortedBy { it.month }.takeLast(12)
        val stagesMap = Stage.entries.associateWith { stageCountArr[it.ordinal] }
        val kindsList = Kind.entries.mapNotNull { kind ->
            val counts = kindStageArr[kind.ordinal]
            var total = 0
            for (c in counts) total += c
            if (total == 0) null
            else KindStats(kind, Stage.entries.associateWith { counts[it.ordinal] })
        }.sortedByDescending { it.total }
        return StatsSummary(
            saved = shelf.entries.size,
            ownedGames = ownedGameEntries.size,
            minutes = minutes,
            stages = stagesMap,
            kinds = kindsList,
            averageRating = if (ratingCount > 0) ratingSum / ratingCount else null,
            rated = ratingCount,
            themes = interests,
            monthly = monthly,
            topRated = ratedEntries
                .sortedWith(compareByDescending<Entry> { it.rating }.thenByDescending { it.changed }).take(5),
        )
    }

    fun stats(locale: MediaLocale = MediaLocale.ES): List<Metric> {
        val saved = shelf.entries.values
        val all = entries.values
        var doneCount = 0
        var ratingSum = 0.0
        var ratingCount = 0
        var time = 0L
        val kindCounts = IntArray(Kind.entries.size)
        for (entry in all) {
            if (entry.stage == Stage.DONE) doneCount++
            entry.rating?.let {
                ratingSum += it
                ratingCount++
            }
            kindCounts[entry.work.kind.ordinal]++
            time += when (entry.work.kind) {
                Kind.GAME -> entry.progress.toLong()
                Kind.MOVIE -> if (entry.stage == Stage.DONE) entry.work.minutes?.toLong() ?: 0L else 0L
                Kind.ANIME, Kind.SERIES -> entry.progress.toLong() * (entry.work.minutes ?: 0)
                else -> 0L
            }
        }
        val en = locale == MediaLocale.EN
        return buildList {
            add(Metric(if (en) "Saved works" else "Obras guardadas", saved.size.toString()))
            add(Metric(if (en) "Owned games" else "Juegos en biblioteca", ownedGameEntries.size.toString()))
            add(Metric(if (en) "Completed" else "Terminadas", doneCount.toString()))
            add(Metric(if (en) "Estimated hours played & watched" else "Horas de juego y visionado estimadas", (time / 60).toString()))
            if (ratingCount > 0) add(Metric(if (en) "Average rating" else "Mi nota media", "%.1f".format(ratingSum / ratingCount)))
            for (kind in Kind.entries) add(Metric(kind.label(locale), kindCounts[kind.ordinal].toString()))
            if (interests.isNotEmpty()) add(Metric(if (en) "Favorite themes" else "Temas favoritos", interests.joinToString { themeLabel(it, locale) }))
            val monthly = shelf.history.filter { it.rating != null }.groupBy { day(it.date).take(7) }
            for ((month, events) in monthly.entries.take(12)) {
                add(Metric(if (en) "Average rating · $month" else "Nota media · $month", "%.1f".format(events.mapNotNull { it.rating }.average())))
            }
        }
    }
}
