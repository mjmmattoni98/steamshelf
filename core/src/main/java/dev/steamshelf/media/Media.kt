package dev.steamshelf.media

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.GameRating
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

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

/** Keys have a provider namespace. A book and its adaptations never share a tracking record. */
@Serializable
data class Work(
    val key: String, val kind: Kind, val title: String, val year: Int? = null,
    val by: String = "", val genres: List<String> = emptyList(),
    val image: String? = null, val link: String? = null, val description: String = "",
    val minutes: Int? = null, val total: Int? = null, val score: Score? = null,
    val steamId: Int? = null, val imdb: String? = null, val isbn: String? = null,
    val criticScore: Score? = null, val language: String = "", val article: String? = null,
) {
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
) {
    val canAdvance: Boolean get() = stage in setOf(Stage.PENDING, Stage.ACTIVE) &&
        (work.kind == Kind.SERIES || work.kind == Kind.ANIME && progress < (work.total ?: Int.MAX_VALUE))
    fun advance(): Entry {
        require(canAdvance) { "No remaining episodes to advance." }
        val finished = work.kind == Kind.ANIME && progress + 1 == work.total
        return copy(progress = progress + 1, stage = if (finished) Stage.DONE else Stage.ACTIVE)
    }

    val summary: String get() = summary(MediaLocale.ES)

    fun summary(locale: MediaLocale): String = listOfNotNull(
        stage.label(locale),
        when {
            progress == 0 -> null
            percent -> if (locale == MediaLocale.EN) "$progress% read" else "$progress% leído"
            work.kind == Kind.GAME -> "${progress / 60} h ${progress % 60} min"
            work.kind == Kind.SERIES -> if (locale == MediaLocale.EN) "S$season · E$progress" else "T$season · E$progress"
            else -> "${work.kind.progressLabel(locale)} $progress" + (work.total?.let { "/$it" } ?: "")
        },
        rating?.let { "★ ${GameRating.format(it)}" },
    ).joinToString(" · ")

    fun validate() {
        work.validate()
        require(work.gameId == null) { "Manage owned games from the Games library." }
        require(season in 1..10000 && (work.kind == Kind.SERIES || season == 1)) { "Season must be between 1 and 10,000." }
        require(!percent || (work.kind == Kind.BOOK && progress in 0..100)) { "Percentage progress must be between 0 and 100 for books." }
        require(progress in 0..10_000_000 && (work.kind != Kind.MOVIE || progress == 0)) { "Progress value is invalid for this media type." }
        if (work.kind == Kind.ANIME && work.total != null) require(progress <= work.total) { "Progress exceeds total episodes (${work.total})." }
        rating?.let(GameRating::validate)
        require(notes.length <= 2000) { "Notes are too long (max 2,000 characters)." }
    }
}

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
data class Activity(val title: String, val kind: Kind, val summary: String, val date: Long, val rating: Double? = null)

@Serializable
enum class Operation { SAVE, REMOVE, CREATE, RENAME, DELETE, ADD, UNLINK, UP, DOWN }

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
)

@Serializable
data class Shelf(
    val entries: Map<String, Entry> = emptyMap(), val lists: List<CollectionList> = emptyList(),
    val history: List<Activity> = emptyList(), val revision: Long = 0,
    val entryRevisions: Map<String, Long> = emptyMap(),
    val listRevisions: Map<String, Long> = emptyMap(),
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
            Operation.SAVE, Operation.REMOVE -> {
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
                val entry = requireNotNull(change.entry) { "Missing entry payload." }.copy(changed = now)
                entry.validate()
                require(entry.work.key == key && (entries[key] == null || entries[key]?.work?.kind == entry.work.kind)) {
                    "Entry key or media category does not match."
                }
                require(entries.size < 5000 || key in entries) { "Shelf limit reached (5,000 works)." }
                val event = Activity(entry.work.title, entry.work.kind, entry.summary, now, entry.rating)
                copy(
                    entries = entries + (key to entry),
                    history = (listOf(event) + history).take(500),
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
                val created = CollectionList(createdListId ?: UUID.randomUUID().toString(), newName(change.name))
                copy(
                    lists = lists + created,
                    listRevisions = listRevisions + (created.id to nextRev),
                )
            }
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
        require(other.entries.size <= 5000 && other.lists.size <= 100 && other.history.size <= 500) {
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
            history = (history + other.history).distinct().sortedByDescending { it.date }.take(500),
        )
    }
}
