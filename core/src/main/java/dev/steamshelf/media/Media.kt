package dev.steamshelf.media

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.PlayStatus
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID
import kotlin.math.roundToInt

private val GAME_KEY_REGEX = Regex("manual-[a-f0-9-]{36}|steam-[0-9]+|owned--?[0-9]+")
private val BOOK_KEY_REGEX = Regex("manual-[a-f0-9-]{36}|ol-OL[0-9]+W")
private val ANIME_KEY_REGEX = Regex("manual-[a-f0-9-]{36}|kitsu-[0-9]+")
private val MOVIE_KEY_REGEX = Regex("manual-[a-f0-9-]{36}|(tmdbmovie|wiki|wikien)-[0-9]+")
private val SERIES_KEY_REGEX = Regex("manual-[a-f0-9-]{36}|(tmdbtv|maze)-[0-9]+")
private val IMDB_REGEX = Regex("tt[0-9]{5,12}")
private val ISBN_REGEX = Regex("[0-9]{13}")
private val VALID_LANGUAGES = setOf("", "es", "en")

enum class MediaLocale { EN, ES }

@Serializable
enum class Kind(val label: String, val progress: String?) {
    GAME("Videojuegos", "Minutos jugados"), MOVIE("Películas", null), SERIES("Series", "Episodio"),
    ANIME("Anime", "Episodios vistos"), BOOK("Libros", "Página");

    fun label(locale: MediaLocale): String = when (locale) {
        MediaLocale.ES -> label
        MediaLocale.EN -> when (this) {
            GAME -> "Games"
            MOVIE -> "Movies"
            SERIES -> "Series"
            ANIME -> "Anime"
            BOOK -> "Books"
        }
    }

    fun progressLabel(locale: MediaLocale): String? = when (locale) {
        MediaLocale.ES -> progress
        MediaLocale.EN -> when (this) {
            GAME -> "Minutes played"
            MOVIE -> null
            SERIES -> "Episode"
            ANIME -> "Episodes watched"
            BOOK -> "Page"
        }
    }
}

@Serializable
enum class Stage(val label: String) {
    PENDING("Pendiente"), ACTIVE("En curso"), DONE("Terminado"), DROPPED("Abandonado");

    fun label(locale: MediaLocale): String = when (locale) {
        MediaLocale.ES -> label
        MediaLocale.EN -> when (this) {
            PENDING -> "Pending"
            ACTIVE -> "In progress"
            DONE -> "Completed"
            DROPPED -> "Dropped"
        }
    }
}

@Serializable
data class Score(
    val source: String, val value: Double, val scale: Int,
    val votes: Int? = null, val critic: Boolean = false, val percent: Boolean = false,
) {
    val label: String get() = label(MediaLocale.ES)

    fun label(locale: MediaLocale): String {
        val votesWord = if (locale == MediaLocale.EN) "votes" else "votos"
        return "${java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()}" +
            (if (percent) "%" else "/$scale") + (votes?.let { " · $it $votesWord" } ?: "")
    }
}

/** The next episode to come out, at [airs] (epoch milliseconds). */
@Serializable
data class NextEpisode(val season: Int, val episode: Int, val airs: Long)

/** An earlier time through a title, before it was started again. */
@Serializable
data class Run(val started: Long? = null, val finished: Long? = null)

private val LIST_ID_REGEX = Regex("[A-Za-z0-9-]{1,64}")
val PACE_RANGE = 5..500

/** Fills a missing date from the other pair, unless the two then contradict each other. */
private fun joinDates(started: Long?, finished: Long?, otherStarted: Long?, otherFinished: Long?): Pair<Long?, Long?> {
    val from = started ?: otherStarted
    val to = finished ?: otherFinished
    return if (from != null && to != null && from > to) started to finished else from to to
}

/** Fills the gaps of a saved title with what an import knows; what the owner already has stays. */
private fun Entry.filledFrom(other: Entry): Entry {
    val untouched = stage == Stage.PENDING && progress == 0
    val base = if (untouched && other.stage != Stage.PENDING)
        copy(stage = other.stage, progress = other.progress, season = other.season, percent = other.percent) else this
    val (from, to) = if (base.stage == other.stage) joinDates(base.started, base.finished, other.started, other.finished) else base.started to base.finished
    return base.copy(rating = rating ?: other.rating, notes = notes.ifBlank { other.notes },
        started = from, finished = to, runs = runs.ifEmpty { other.runs })
}

/** Keys have a provider namespace. A book and its adaptations never share a tracking record. */
@Serializable
data class Work(
    val key: String, val kind: Kind, val title: String, val year: Int? = null,
    val by: String = "", val genres: List<String> = emptyList(),
    val image: String? = null, val link: String? = null, val description: String = "",
    val minutes: Int? = null, val total: Int? = null, val score: Score? = null,
    val steamId: Int? = null, val imdb: String? = null, val isbn: String? = null,
    val criticScore: Score? = null, val language: String = "", val article: String? = null,
    /** Episodes of each season that are already out, from season 1. Empty when the catalog doesn't say. */
    val seasons: List<Int> = emptyList(),
    /** More episodes are expected, so reaching the last one that is out doesn't finish it. */
    val ongoing: Boolean = false,
    val next: NextEpisode? = null,
    /** When the catalog last supplied the length and episodes; 0 when it never did. */
    val checked: Long = 0,
    /** The owner typed the length: the catalog must not replace it. */
    val ownLength: Boolean = false,
    /** Only the minutes are the owner's: which episodes exist still comes from the catalog. */
    val ownMinutes: Boolean = false,
) {
    /** Episodes, or pages, that can be watched or read today. */
    val available: Int? get() = when {
        kind == Kind.SERIES && seasons.isNotEmpty() -> seasons.sum()
        kind == Kind.ANIME && ongoing && next != null -> (next.episode - 1).coerceAtMost(total ?: Int.MAX_VALUE)
        else -> total
    }

    /** This title with the length and episodes [other] knows. */
    fun withLengthOf(other: Work): Work = copy(minutes = other.minutes, total = other.total, seasons = other.seasons,
        ongoing = other.ongoing, next = other.next, checked = other.checked, ownLength = other.ownLength, ownMinutes = other.ownMinutes)

    /** What the catalog says in [found], except for the lengths the owner typed. What airs next is always the catalog's. */
    fun withCatalogOf(found: Work): Work = copy(ongoing = found.ongoing, next = found.next, checked = found.checked,
        minutes = if (ownLength || ownMinutes) minutes else found.minutes,
        total = if (ownLength) total else found.total, seasons = if (ownLength) seasons else found.seasons)

    val gameId: Int? get() = key.takeIf { it.startsWith("owned-") }?.removePrefix("owned-")?.toIntOrNull()
    val imdbReviews: String? get() = imdb?.let { "https://www.imdb.com/title/$it/reviews/" }
    val subtitle: String get() = subtitle(MediaLocale.ES)

    fun subtitle(locale: MediaLocale): String = listOfNotNull(
        kind.label(locale),
        year,
        by.ifBlank { null },
        minutes?.let {
            if (kind == Kind.GAME) {
                if (locale == MediaLocale.EN) "~${it / 60} h" else "${it / 60} h aprox."
            } else {
                "$it min"
            }
        },
        total?.let {
            if (kind == Kind.BOOK) {
                if (locale == MediaLocale.EN) "$it pages" else "$it págs."
            } else {
                if (locale == MediaLocale.EN) "$it episodes" else "$it episodios"
            }
        },
    ).joinToString(" · ")

    fun validate() {
        val keyRegex = when (kind) {
            Kind.GAME -> GAME_KEY_REGEX
            Kind.BOOK -> BOOK_KEY_REGEX
            Kind.ANIME -> ANIME_KEY_REGEX
            Kind.MOVIE -> MOVIE_KEY_REGEX
            Kind.SERIES -> SERIES_KEY_REGEX
        }
        require(key.length <= 64 && key.matches(keyRegex)) { "Invalid work identifier." }
        require(language in VALID_LANGUAGES) { "Unsupported language code." }
        require(title.isNotBlank() && title.length <= 300) { "Title must be 1–300 characters." }
        require(by.length <= 300) { "Creator name is too long (max 300 characters)." }
        require(description.length <= 2000) { "Description is too long (max 2,000 characters)." }
        require(genres.size <= 16 && genres.all { it.length <= 80 }) { "Too many or overly long genres." }
        require(year == null || year in -5000..3000) { "Year is out of valid range." }
        require((minutes == null || minutes > 0) && (total == null || total > 0) && (steamId == null || steamId > 0)) {
            "Duration and count values must be positive."
        }
        require(seasons.size <= 200 && seasons.all { it in 0..5000 }) { "Season lengths are out of range." }
        require(imdb == null || imdb.matches(IMDB_REGEX)) { "Invalid IMDb identifier." }
        require(isbn == null || isbn.matches(ISBN_REGEX)) { "ISBN must be 13 digits." }
        fun validHttps(url: String?) = url == null || (url.length <= 1024 && url.toHttpUrlOrNull()?.isHttps == true)
        require(validHttps(link) && validHttps(image) && validHttps(article)) {
            "External links must be valid HTTPS URLs."
        }
        require(criticScore?.critic != false && score?.critic != true) { "Invalid score classification." }
        score?.let {
            require(it.scale in 1..100 && it.value in 0.0..it.scale.toDouble() && it.source.length <= 60) {
                "Score value is out of range."
            }
        }
        criticScore?.let {
            require(it.scale in 1..100 && it.value in 0.0..it.scale.toDouble() && it.source.length <= 60) {
                "Score value is out of range."
            }
        }
    }
}

@Serializable
data class Entry(
    val work: Work, val stage: Stage = Stage.PENDING, val progress: Int = 0, val season: Int = 1,
    val rating: Double? = null, val notes: String = "", val changed: Long = 0, val percent: Boolean = false,
    /** Kept in the library but left out of lists, stats and picks unless "show hidden" is on. */
    val hidden: Boolean = false,
    /** Epoch milliseconds; null when not known. Filled in when the status changes, and the owner can correct them. */
    val started: Long? = null, val finished: Long? = null,
    /** Earlier times through it, oldest first. */
    val runs: List<Run> = emptyList(),
) {
    /** Episodes watched counting the seasons before this one; null when those seasons' lengths aren't known. */
    val watched: Int? get() = when {
        work.kind != Kind.SERIES || season <= 1 -> progress
        work.seasons.size >= season - 1 -> work.seasons.take(season - 1).sum() + progress
        else -> null
    }

    /** The season and episode to watch next, or null after the last one of a finished series. */
    private fun nextUp(): Pair<Int, Int>? {
        val length = work.seasons.getOrNull(season - 1)
        return when {
            length == null || progress < length -> season to progress + 1
            // Catalogs leave gaps: a season without episodes is skipped.
            work.seasons.drop(season).any { it > 0 } -> season + 1 + work.seasons.drop(season).indexOfFirst { it > 0 } to 1
            !work.ongoing -> null
            work.next?.season == season + 1 -> season + 1 to 1
            else -> season to progress + 1
        }
    }

    val canAdvance: Boolean get() = stage in setOf(Stage.PENDING, Stage.ACTIVE) && when (work.kind) {
        Kind.SERIES -> nextUp() != null
        Kind.ANIME -> progress < (work.total ?: Int.MAX_VALUE)
        else -> false
    }

    /** Everything that is out has been watched, and more is coming. */
    val caughtUp: Boolean get() = work.ongoing && stage == Stage.ACTIVE && work.available.let { out -> out != null && (watched ?: 0) >= out }

    /** The season and episode [advance] marks as watched. */
    val upcoming: Pair<Int, Int>? get() = if (!canAdvance) null else if (work.kind == Kind.SERIES) nextUp() else 1 to progress + 1

    fun advance(): Entry {
        require(canAdvance) { "No remaining episodes to advance." }
        val (nextSeason, episode) = requireNotNull(upcoming)
        val moved = copy(progress = episode, season = nextSeason, stage = Stage.ACTIVE)
        val finished = if (work.kind == Kind.ANIME) episode == work.total
            else work.seasons.isNotEmpty() && moved.nextUp() == null
        return if (finished) moved.copy(stage = Stage.DONE) else moved
    }

    /** Up to [count] episodes on, stopping at the end. */
    fun advance(count: Int): Entry = (1..count.coerceIn(1, 10_000)).fold(this) { entry, _ -> if (entry.canAdvance) entry.advance() else entry }

    /** [pages] further into a book; its last page finishes it. */
    fun read(pages: Int): Entry {
        require(work.kind == Kind.BOOK && pages > 0) { "Enter how many pages you read." }
        val total = work.total
        if (percent) {
            require(total != null) { "Set this book's page count first." }
            val now = (progress + pages * 100.0 / total).roundToInt().coerceIn(progress, 100)
            return copy(progress = now, stage = if (now >= 100) Stage.DONE else Stage.ACTIVE)
        }
        val page = progress + pages
        return if (total != null && page >= total) copy(progress = total, stage = Stage.DONE) else copy(progress = page, stage = Stage.ACTIVE)
    }

    /** Marked as finished, with the progress at its end when the end is known. */
    fun complete(): Entry = when {
        work.kind == Kind.MOVIE || work.kind == Kind.GAME -> copy(stage = Stage.DONE)
        percent -> copy(stage = Stage.DONE, progress = 100)
        work.kind == Kind.SERIES && work.seasons.isNotEmpty() -> copy(stage = Stage.DONE, season = work.seasons.size, progress = work.seasons.last())
        work.kind == Kind.SERIES -> copy(stage = Stage.DONE)
        else -> copy(stage = Stage.DONE, progress = work.total ?: progress)
    }

    /** Starts a finished title again, keeping the time before. A film is watched in one go, so that logs another viewing. */
    fun again(now: Long): Entry {
        require(stage == Stage.DONE) { "Only finished titles can be started again." }
        val earlier = (runs + Run(started, finished)).takeLast(MAX_RUNS)
        return if (work.kind == Kind.MOVIE) copy(runs = earlier, started = null, finished = now)
            else copy(runs = earlier, stage = Stage.ACTIVE, progress = 0, season = 1, started = now, finished = null)
    }

    /** Minutes spent on it so far. A finished title counts whole, even if its progress was never filled in. */
    fun minutesSpent(pagesPerHour: Int): Int {
        fun pages(count: Int) = (count * 60L / pagesPerHour).toInt()
        val whole = when (work.kind) {
            Kind.GAME -> null
            Kind.MOVIE -> work.minutes
            Kind.SERIES, Kind.ANIME -> work.minutes?.let { per -> work.available?.let { (per.toLong() * it).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() } }
            Kind.BOOK -> work.total?.let(::pages)
        }
        val spent = when (work.kind) {
            Kind.GAME -> progress
            Kind.MOVIE -> 0
            Kind.SERIES, Kind.ANIME -> ((work.minutes ?: 0).toLong() * (watched ?: progress)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            Kind.BOOK -> if (percent) work.total?.let { pages(it * progress / 100) } ?: 0 else pages(progress)
        }
        return if (stage == Stage.DONE) maxOf(spent, whole ?: 0) else spent
    }

    /**
     * The dates a change of status implies, for the ones the owner didn't give. Going back from finished to anything
     * else takes the finish date with it.
     */
    internal fun dated(before: Entry?, now: Long): Entry = copy(
        started = started ?: now.takeIf { stage == Stage.ACTIVE && before?.stage != Stage.ACTIVE },
        finished = if (stage != Stage.DONE) null else finished ?: now.takeIf { before?.stage != Stage.DONE },
    )

    /** What the catalog found out about [before] since this copy was read isn't lost by saving the copy. */
    internal fun keepingLength(before: Entry?): Entry {
        val known = before?.work ?: return this
        // Different flags mean the owner has just typed a length or gone back to the catalog's.
        val sameOwner = work.ownLength == known.ownLength && work.ownMinutes == known.ownMinutes
        return if (sameOwner && known.checked > work.checked) copy(work = work.withCatalogOf(known)) else this
    }

    val summary: String get() = summary(MediaLocale.ES)

    fun summary(locale: MediaLocale): String = trackingSummary(work.kind, stage, progress, season, percent, work.total, rating, locale)

    fun validate() {
        work.validate()
        require(work.gameId == null) { "Manage owned games from the Games library." }
        require(season in 1..10000 && (work.kind == Kind.SERIES || season == 1)) { "Season must be between 1 and 10,000." }
        require(!percent || (work.kind == Kind.BOOK && progress in 0..100)) { "Percentage progress must be between 0 and 100 for books." }
        require(progress in 0..10_000_000 && (work.kind != Kind.MOVIE || progress == 0)) { "Progress value is invalid for this media type." }
        if (work.kind == Kind.ANIME && work.total != null) require(progress <= work.total) { "Progress exceeds total episodes (${work.total})." }
        rating?.let(GameRating::validate)
        require(notes.length <= MAX_NOTES) { "Notes are too long (max 2,000 characters)." }
        validateDates(started, finished, runs)
    }
}

const val MAX_NOTES = 2000
const val MAX_RUNS = 50

private fun validateDates(started: Long?, finished: Long?, runs: List<Run>) {
    require(runs.size <= MAX_RUNS) { "Too many earlier times." }
    (runs.flatMap { listOf(it.started, it.finished) } + started + finished).forEach {
        require(it == null || it in 0..MAX_DATE) { "The date is out of range." }
    }
    require(started == null || finished == null || started <= finished + DAY_MS) { "The start date is after the finish date." }
}

private const val DAY_MS = 86_400_000L
private const val MAX_DATE = 32_503_680_000_000L // The year 3000.

private fun trackingSummary(
    kind: Kind, stage: Stage, progress: Int, season: Int, percent: Boolean, total: Int?, rating: Double?, locale: MediaLocale,
): String = listOfNotNull(
    stage.label(locale),
    when {
        progress == 0 -> null
        percent -> if (locale == MediaLocale.EN) "$progress% read" else "$progress% leído"
        kind == Kind.GAME -> "${progress / 60} h ${progress % 60} min"
        kind == Kind.SERIES -> if (locale == MediaLocale.EN) "S$season · E$progress" else "T$season · E$progress"
        else -> "${kind.progressLabel(locale)} $progress" + (total?.let { "/$it" } ?: "")
    },
    rating?.let { "★ ${GameRating.format(it)}" },
).joinToString(" · ")

/** What the owner adds to a game they own: notes and dates. Its status and rating live with the games library. */
@Serializable
data class GameLog(
    val notes: String = "", val started: Long? = null, val finished: Long? = null, val runs: List<Run> = emptyList(),
) {
    val isEmpty: Boolean get() = this == EMPTY

    fun validate() {
        require(notes.length <= MAX_NOTES) { "Notes are too long (max 2,000 characters)." }
        validateDates(started, finished, runs)
    }

    /** Starts a finished game again, keeping the time before. */
    fun again(now: Long): GameLog = copy(runs = (runs + Run(started, finished)).takeLast(MAX_RUNS), started = now, finished = null)

    companion object {
        val EMPTY = GameLog()
    }
}

/** The next title of a saga the owner has started: [done] of [total] finished, the last of them [after]. */
@Serializable
data class UpNext(
    val saga: String, val after: String, val done: Int, val total: Int, val work: Work, val position: String? = null,
)

/**
 * A Library view kept under a name. The filter travels as text: an app that doesn't know a newer filter can't open
 * that view, but still reads the rest of the shelf.
 */
@Serializable
data class SavedView(val id: String, val name: String, val state: String)

fun GameItem.asEntry(tags: Map<Int, String>): Entry = Entry(
    Work("owned-$appId", Kind.GAME, name.take(300), releaseYear, store?.developers?.joinToString().orEmpty().take(300),
        store?.tagIds.orEmpty().mapNotNull { tags[it] }.take(12), capsuleUrls.firstOrNull { it.startsWith("https://") },
        steamAppId?.let { "https://store.steampowered.com/app/$it/" }, store?.shortDescription.orEmpty().take(1500),
        beatHours?.let { (it * 60).toInt() }, score = store?.reviewPercent?.let { Score("Steam", it.toDouble(), 100, store.reviewCount, percent = true) },
        steamId = steamAppId),
    when { dropped -> Stage.DROPPED; beaten -> Stage.DONE; playing || game.playtimeForever > 0 -> Stage.ACTIVE; else -> Stage.PENDING },
    game.playtimeForever, rating = rating, changed = game.lastPlayed * 1000,
)

@Serializable
data class CollectionList(val id: String, val name: String, val keys: List<String> = emptyList())

@Serializable
data class Activity(
    val title: String, val kind: Kind, val summary: String, val date: Long, val rating: Double? = null,
    /** Which title it was and where it stood. Missing in what older versions wrote, which only have [summary]. */
    val key: String = "", val stage: Stage? = null, val progress: Int = 0, val season: Int = 1,
    val percent: Boolean = false, val total: Int? = null,
) {
    fun describe(locale: MediaLocale): String =
        stage?.let { trackingSummary(kind, it, progress, season, percent, total, rating, locale) } ?: summary

    companion object {
        /** [Activity.summary] stays filled in for older apps. */
        fun of(entry: Entry, now: Long) = Activity(entry.work.title, entry.work.kind, entry.summary, now, entry.rating,
            entry.work.key, entry.stage, entry.progress, entry.season, entry.percent, entry.work.total)
    }
}

@Serializable
enum class Operation {
    SAVE, REMOVE, CREATE, RENAME, DELETE, ADD, UNLINK, UP, DOWN,
    /** Notes and dates of an owned game ([Change.game]). */
    GAME,
    /** Keeps [Change.view], replacing the one with its name; and takes the one with id [Change.list] away. */
    VIEW, VIEW_DELETE,
    /** Reading pace, [Change.value] pages an hour. */
    PACE,
    /** Stops suggesting [Change.key] as the next of its saga. */
    DISMISS,
    /**
     * Takes back the last thing logged about [Change.key]: it is again as in [Change.entry], or [Change.game] and
     * [Change.status], and the history forgets it. Refused when the title has changed since [Change.revision].
     */
    UNDO,
}

/** What this version writes in [Change.schema]. */
const val CHANGE_SCHEMA = 2
const val MAX_HISTORY = 2000
const val MAX_VIEWS = 30
const val MAX_ENTRIES = 5000

const val MEDIA_DELTA_HEADER = "X-OmniShelf-Media-Delta"
const val LAST_SYNC_HEADER = "X-OmniShelf-Last-Sync"

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ShelfChangeAck(
    val revision: Long,
    val changedAt: Long? = null,
    val createdListId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val deltaAck: Boolean = true,
)

@Serializable
data class Change(
    val op: Operation, val key: String = "", val entry: Entry? = null, val list: String = "",
    val name: String = "", val revision: Long,
    val game: GameLog? = null, val view: SavedView? = null, val value: Int? = null,
    val status: PlayStatus? = null,
    /** When it was made, if that wasn't now: a phone sends what it kept while it was offline. */
    val at: Long? = null,
    /** 0 in what older apps send. They drop the fields they don't know, see [upgraded]. */
    val schema: Int = 0,
) {
    /** An older app sends a title back without its dates and length. Those are kept rather than erased. */
    fun upgraded(shelf: Shelf): Change {
        if (schema >= CHANGE_SCHEMA || op != Operation.SAVE || entry == null) return this
        val before = shelf.entries[key] ?: return this
        return copy(entry = entry.copy(work = entry.work.withLengthOf(before.work),
            started = before.started, finished = before.finished, runs = before.runs))
    }
}

@Serializable
data class Shelf(
    val entries: Map<String, Entry> = emptyMap(), val lists: List<CollectionList> = emptyList(),
    val history: List<Activity> = emptyList(), val revision: Long = 0,
    val entryRevisions: Map<String, Long> = emptyMap(),
    val listRevisions: Map<String, Long> = emptyMap(),
    /** Notes and dates of owned games, by `owned-<appId>`. */
    val gameLogs: Map<String, GameLog> = emptyMap(),
    val views: List<SavedView> = emptyList(),
    /** Null until the owner sets it. */
    val pagesPerHour: Int? = null,
    val upNext: List<UpNext> = emptyList(),
    /** Titles not to suggest again in [upNext]. */
    val dismissed: List<String> = emptyList(),
    /** 1 once finish dates were recovered from the history older versions kept. */
    val version: Int = 0,
) {
    @Transient @Volatile private var cachedEtag: String? = null

    /** Full content fingerprint covering all mutable entries, works, lists, history, and target revisions. */
    val etag: String get() = cachedEtag ?: computeEtag().also { cachedEtag = it }

    private fun computeEtag(): String {
        var h = 17L
        h = h * 31 + revision
        h = h * 31 + entries.size
        h = h * 31 + lists.size
        h = h * 31 + history.size
        for ((k, e) in entries) {
            h = h * 31 + k.hashCode()
            h = h * 31 + e.hashCode()
        }
        for (l in lists) {
            h = h * 31 + l.hashCode()
        }
        for (event in history) {
            h = h * 31 + event.hashCode()
        }
        h = h * 31 + entryRevisions.hashCode()
        h = h * 31 + listRevisions.hashCode()
        h = h * 31 + gameLogs.hashCode()
        h = h * 31 + views.hashCode()
        h = h * 31 + (pagesPerHour ?: 0)
        h = h * 31 + upNext.hashCode()
        h = h * 31 + dismissed.hashCode()
        h = h * 31 + version
        return "\"shelf-$revision-${java.lang.Long.toHexString(h)}\""
    }

    private fun checkTargetConflict(change: Change) {
        require(change.revision in 0..revision) { "The shelf has changed. Refresh before saving." }
        if (change.revision == revision) return
        val hasTrackedRevs = entryRevisions.isNotEmpty() || listRevisions.isNotEmpty()
        if (!hasTrackedRevs) {
            require(false) { "The shelf has changed. Refresh before saving." }
        }
        when (change.op) {
            Operation.VIEW, Operation.VIEW_DELETE, Operation.PACE, Operation.DISMISS -> Unit
            Operation.SAVE, Operation.REMOVE, Operation.GAME, Operation.UNDO -> {
                val lastMod = entryRevisions[change.key] ?: 0L
                require(lastMod <= change.revision) { "This title was updated elsewhere. Refresh before saving." }
            }
            Operation.CREATE -> {
                val normalized = runCatching { GameList.normalizeName(change.name) }.getOrNull()
                if (normalized != null) {
                    require(lists.none { it.name.equals(normalized, ignoreCase = true) }) { "A list with that name already exists." }
                }
            }
            else -> {
                val lastMod = listRevisions[change.list] ?: 0L
                require(lastMod <= change.revision) { "This list was updated elsewhere. Refresh before saving." }
            }
        }
    }

    fun apply(change: Change, games: Set<String>, now: Long, createdListId: String? = null): Shelf {
        checkTargetConflict(change)
        val nextRev = revision + 1
        val key = change.key
        val updated = when (change.op) {
            Operation.SAVE -> {
                val before = entries[key]
                val entry = requireNotNull(change.entry) { "Missing entry payload." }.copy(changed = now)
                    .keepingLength(before).dated(before, now)
                entry.validate()
                require(entry.work.key == key && (entries[key] == null || entries[key]?.work?.kind == entry.work.kind)) {
                    "Entry key or media category does not match."
                }
                require(entries.size < MAX_ENTRIES || key in entries) { "Shelf limit reached (5,000 works)." }
                // Editing notes, dates or the length isn't progress.
                val progressed = before == null || before.stage != entry.stage || before.progress != entry.progress ||
                    before.season != entry.season || before.percent != entry.percent || before.rating != entry.rating ||
                    before.runs != entry.runs
                copy(
                    entries = entries + (key to entry),
                    history = if (progressed) (listOf(Activity.of(entry, now)) + history).take(MAX_HISTORY) else history,
                    upNext = upNext.filterNot { it.work.key == key },
                    entryRevisions = entryRevisions + (key to nextRev),
                )
            }
            Operation.REMOVE -> {
                require(key in entries) { "Work is not in your shelf." }
                val touchedLists = lists.filter { key in it.keys }.associate { it.id to nextRev }
                copy(
                    entries = entries - key,
                    lists = lists.map { it.copy(keys = it.keys - key) },
                    entryRevisions = entryRevisions + (key to nextRev),
                    listRevisions = listRevisions + touchedLists,
                )
            }
            Operation.CREATE -> {
                require(lists.size < 100) { "List limit reached (100 lists)." }
                // A list made offline already has an ID, which other waiting changes use.
                val proposed = change.list.takeIf { id -> id.matches(LIST_ID_REGEX) && lists.none { it.id == id } }
                val created = CollectionList(createdListId ?: proposed ?: UUID.randomUUID().toString(), newName(change.name))
                copy(
                    lists = lists + created,
                    listRevisions = listRevisions + (created.id to nextRev),
                )
            }
            Operation.GAME -> {
                val log = requireNotNull(change.game) { "Missing game notes." }.also { it.validate() }
                require(key in games) { "Game not found." }
                copy(
                    gameLogs = if (log.isEmpty) gameLogs - key else gameLogs + (key to log),
                    entryRevisions = entryRevisions + (key to nextRev),
                )
            }
            Operation.UNDO -> {
                val entry = change.entry?.also { it.validate() }
                require(if (entry == null) key in games else entry.work.key == key && key in entries) { "Title not found." }
                val log = (change.game ?: GameLog.EMPTY).also { it.validate() }
                val last = history.indexOfFirst { it.key == key }
                copy(
                    entries = if (entry == null) entries else entries + (key to entry.keepingLength(entries[key])),
                    gameLogs = if (entry != null) gameLogs else if (log.isEmpty) gameLogs - key else gameLogs + (key to log),
                    history = history.filterIndexed { i, _ -> i != last },
                    entryRevisions = entryRevisions + (key to nextRev),
                )
            }
            Operation.VIEW -> {
                val view = requireNotNull(change.view) { "Missing view." }
                val name = GameList.normalizeName(view.name)
                require(view.state.length <= 4000 && view.id.matches(LIST_ID_REGEX)) { "That view can't be saved." }
                val same = views.indexOfFirst { it.name.equals(name, ignoreCase = true) }
                require(same >= 0 || views.size < MAX_VIEWS) { "You can keep up to $MAX_VIEWS views." }
                copy(views = if (same >= 0) views.toMutableList().apply { set(same, view.copy(id = views[same].id, name = name)) }
                    else views + view.copy(name = name))
            }
            Operation.VIEW_DELETE -> copy(views = views.filterNot { it.id == change.list })
            Operation.PACE -> {
                val pace = change.value
                require(pace == null || pace in PACE_RANGE) { "Enter between ${PACE_RANGE.first} and ${PACE_RANGE.last} pages an hour." }
                copy(pagesPerHour = pace)
            }
            Operation.DISMISS -> copy(upNext = upNext.filterNot { it.work.key == key }, dismissed = (dismissed - key + key).takeLast(300))
            else -> {
                val target = requireNotNull(lists.find { it.id == change.list }) { "That list no longer exists." }
                val next = when (change.op) {
                    Operation.DELETE -> null
                    Operation.RENAME -> target.copy(name = newName(change.name, target.id))
                    Operation.ADD -> {
                        require(key in entries || key in games) { "Save this title before adding it to a list." }
                        require(key !in target.keys) { "This title is already in the list." }
                        require(target.keys.size < 5000) { "List item limit reached (5,000 items)." }
                        target.copy(keys = target.keys + key)
                    }
                    Operation.UNLINK -> target.copy(keys = target.keys - key)
                    Operation.UP, Operation.DOWN -> {
                        val index = target.keys.indexOf(key)
                        val to = index + if (change.op == Operation.UP) -1 else 1
                        require(index >= 0 && to in target.keys.indices) { "Cannot move item further in that direction." }
                        target.copy(keys = target.keys.toMutableList().apply { add(to, removeAt(index)) })
                    }
                    else -> error("Unhandled list change.")
                }
                copy(
                    lists = lists.mapNotNull { if (it.id == target.id) next else it },
                    listRevisions = listRevisions + (target.id to nextRev),
                )
            }
        }
        return updated.copy(revision = nextRev)
    }

    private fun newName(raw: String, except: String? = null): String {
        val name = GameList.normalizeName(raw)
        require(lists.none { it.id != except && it.name.equals(name, true) }) { "A list with that name already exists." }
        return name
    }

    /** Merge a standalone phone once. Never displace the owner's progress or negative game IDs. */
    fun merge(other: Shelf, remap: (String) -> String?): Shelf {
        require(other.entries.size <= MAX_ENTRIES && other.lists.size <= 100 && other.history.size <= MAX_HISTORY) {
            "Imported shelf exceeds size limits."
        }
        other.history.forEach {
            require(it.title.length <= 300 && it.summary.length <= 200) { "Imported history entry is too long." }
            it.rating?.let(GameRating::validate)
        }
        other.entries.forEach { (key, entry) ->
            entry.validate()
            require(key == entry.work.key) { "Imported entry key mismatch." }
        }
        val mergedEntries = other.entries + entries
        require(mergedEntries.size <= 5000) { "Merged shelf exceeds the 5,000-work limit." }
        val merged = lists.toMutableList()
        for (incoming in other.lists) {
            val name = GameList.normalizeName(incoming.name)
            val index = merged.indexOfFirst { it.name.equals(name, true) }
            val list = merged.getOrNull(index) ?: CollectionList(UUID.randomUUID().toString(), name)
            val keys = incoming.keys.mapNotNull { key -> if (key in mergedEntries) key else remap(key) }
            val value = list.copy(keys = (list.keys + keys).distinct())
            require(value.keys.size <= 5000) { "Merged list exceeds the 5,000-item limit." }
            if (index >= 0) merged[index] = value else merged.add(value)
        }
        require(merged.size <= 100) { "Merged shelf exceeds the 100-list limit." }
        val nextRev = revision + 1
        return copy(
            entries = mergedEntries,
            lists = merged,
            revision = nextRev,
            entryRevisions = entryRevisions + (other.entries.keys - entries.keys).associateWith { nextRev },
            listRevisions = listRevisions + merged.associate { it.id to nextRev },
            // An imported game can have another ID here; without one, the event keeps its text and loses its link.
            history = (history + other.history.map { if (it.key.startsWith("owned-")) it.copy(key = remap(it.key).orEmpty()) else it })
                .distinct().sortedByDescending { it.date }.take(MAX_HISTORY),
            gameLogs = other.gameLogs.entries.mapNotNull { (key, log) ->
                log.validate()
                remap(key)?.let { it to log }
            }.toMap() + gameLogs,
            views = (views + other.views).distinctBy { it.name.lowercase() }.take(MAX_VIEWS),
            pagesPerHour = pagesPerHour ?: other.pagesPerHour?.takeIf { it in PACE_RANGE },
            dismissed = (dismissed + other.dismissed).distinct().takeLast(300),
        )
    }

    /**
     * What the catalogs say now about saved titles, and the [upNext] that follows. Not an edit: it doesn't make a
     * change somebody is about to save conflict.
     */
    fun withCatalog(works: Map<String, Work>, upNext: List<UpNext> = this.upNext): Shelf {
        val updated = works.mapNotNull { (key, work) ->
            val entry = entries[key]?.takeIf { it.work.kind == work.kind } ?: return@mapNotNull null
            key to entry.copy(work = entry.work.withCatalogOf(work))
        }.toMap().filter { (key, entry) -> entry != entries[key] }
        if (updated.isEmpty() && upNext == this.upNext) return this
        return copy(entries = entries + updated, upNext = upNext, revision = revision + 1,
            // Without any tracked revision, every difference would count as a conflict.
            entryRevisions = entryRevisions.ifEmpty { mapOf("" to 0L) })
    }

    /** Adds [incoming] titles at once. For one already here, only what is missing is filled in. */
    fun importing(incoming: List<Entry>, now: Long): Shelf {
        val next = revision + 1
        val changed = LinkedHashMap<String, Entry>()
        for (entry in incoming) {
            entry.validate()
            val key = entry.work.key
            val before = changed[key] ?: entries[key]
            val merged = if (before == null) entry.copy(changed = entry.finished ?: entry.started ?: now) else before.filledFrom(entry)
            if (merged != before) changed[key] = merged
        }
        if (changed.isEmpty()) return this
        require((entries.keys + changed.keys).size <= MAX_ENTRIES) { "Shelf limit reached (5,000 works)." }
        return copy(entries = entries + changed, revision = next, entryRevisions = entryRevisions + changed.keys.associateWith { next })
    }

    /** A change of an owned game's status or rating, with the dates it implies. */
    internal fun withGameEvent(key: String, title: String, before: Stage, stage: Stage, rating: Double?, now: Long): Shelf {
        val next = revision + 1
        val log = gameLogs[key] ?: GameLog.EMPTY
        val dated = if (before == stage) log else log.copy(
            started = log.started ?: now.takeIf { stage == Stage.ACTIVE },
            finished = if (stage == Stage.DONE) log.finished ?: now else null,
        )
        val event = Activity(title.take(300), Kind.GAME, trackingSummary(Kind.GAME, stage, 0, 1, false, null, rating, MediaLocale.ES),
            now, rating, key, stage)
        return copy(gameLogs = if (dated.isEmpty) gameLogs - key else gameLogs + (key to dated),
            history = (listOf(event) + history).take(MAX_HISTORY), revision = next, entryRevisions = entryRevisions + (key to next))
    }

    /** Older versions only wrote down when a title was finished in the history: takes the dates from there, once. */
    internal fun withDatesFromHistory(): Shelf {
        if (version >= 1) return this
        val finished = history.asReversed().filter { it.stage == Stage.DONE || it.stage == null && it.summary.startsWith(Stage.DONE.label) }
            .distinctBy { it.kind to it.title }.associate { (it.kind to it.title) to it.date }
        val dated = entries.mapValues { (_, entry) ->
            if (entry.stage != Stage.DONE || entry.finished != null) entry
            else entry.copy(finished = finished[entry.work.kind to entry.work.title])
        }
        if (dated == entries) return copy(version = 1)
        return copy(entries = dated, version = 1, revision = revision + 1, entryRevisions = entryRevisions.ifEmpty { mapOf("" to 0L) })
    }

    /** Titles saved under the keys of [moves] become the owned games they point to. */
    internal fun adopting(moves: Map<String, String>): Shelf {
        val next = revision + 1
        val logs = gameLogs.toMutableMap()
        for ((key, owned) in moves) {
            val entry = entries[key] ?: continue
            val log = logs[owned] ?: GameLog.EMPTY
            val (started, finished) = joinDates(log.started, log.finished, entry.started, entry.finished)
            val merged = GameLog(listOf(log.notes, entry.notes).filter { it.isNotBlank() }.distinct().joinToString("\n\n").take(MAX_NOTES),
                started, finished, log.runs.ifEmpty { entry.runs })
            if (!merged.isEmpty) logs[owned] = merged
        }
        val touched = lists.filter { list -> list.keys.any { it in moves } }.map { it.id }
        return copy(entries = entries - moves.keys, gameLogs = logs, revision = next,
            lists = lists.map { list -> if (list.id in touched) list.copy(keys = list.keys.map { moves[it] ?: it }.distinct()) else list },
            history = history.map { if (it.key in moves) it.copy(key = moves.getValue(it.key)) else it },
            entryRevisions = entryRevisions + (moves.keys + moves.values).associateWith { next },
            listRevisions = listRevisions + touched.associateWith { next })
    }

    /** Points the logs of owned games at the keys [remap] gives, dropping those without one. */
    internal fun remapGameLogs(remap: (String) -> String?): Shelf {
        val moved = gameLogs.entries.mapNotNull { (key, log) -> remap(key)?.let { it to log } }.toMap()
        return if (moved == gameLogs) this else copy(gameLogs = moved, revision = revision + 1)
    }
}
