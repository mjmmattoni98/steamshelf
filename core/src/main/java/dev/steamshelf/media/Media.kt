package dev.steamshelf.media

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.GameRating
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

@Serializable
enum class Kind(val label: String, val progress: String?) {
    GAME("Videojuegos", "Minutos jugados"), MOVIE("Películas", null), SERIES("Series", "Episodio"),
    ANIME("Anime", "Episodios vistos"), BOOK("Libros", "Página"),
}

@Serializable
enum class Stage(val label: String) {
    PENDING("Pendiente"), ACTIVE("En curso"), DONE("Terminado"), DROPPED("Abandonado"),
}

@Serializable
data class Score(
    val source: String, val value: Double, val scale: Int,
    val votes: Int? = null, val critic: Boolean = false, val percent: Boolean = false,
) {
    val label: String get() = "${java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()}" +
        (if (percent) "%" else "/$scale") + (votes?.let { " · $it votos" } ?: "")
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
    val subtitle: String get() = listOfNotNull(kind.label, year, by.ifBlank { null },
        minutes?.let { if (kind == Kind.GAME) "${it / 60} h aprox." else "$it min" },
        total?.let { if (kind == Kind.BOOK) "$it págs." else "$it episodios" }).joinToString(" · ")

    fun validate() {
        val pattern = when (kind) {
            Kind.GAME -> "steam-[0-9]+|owned--?[0-9]+"
            Kind.BOOK -> "ol-OL[0-9]+W"
            Kind.ANIME -> "kitsu-[0-9]+"
            Kind.MOVIE -> "(tmdbmovie|wiki|wikien)-[0-9]+"
            Kind.SERIES -> "(tmdbtv|maze)-[0-9]+"
        }
        require(key.length <= 64 && key.matches(Regex("manual-[a-f0-9-]{36}|$pattern")))
        require(language in setOf("", "es", "en"))
        require(title.isNotBlank() && title.length <= 300 && by.length <= 300 && description.length <= 2000)
        require(genres.size <= 16 && genres.all { it.length <= 80 })
        require(year == null || year in -5000..3000)
        require(listOfNotNull(minutes, total, steamId).all { it > 0 })
        require(imdb == null || imdb.matches(Regex("tt[0-9]{5,12}")))
        require(isbn == null || isbn.matches(Regex("[0-9]{13}")))
        require(listOfNotNull(link, image, article).all { it.length <= 1024 && it.toHttpUrlOrNull()?.isHttps == true })
        require(criticScore?.critic != false && score?.critic != true)
        listOfNotNull(score, criticScore).forEach { require(it.scale in 1..100 && it.value in 0.0..it.scale.toDouble() && it.source.length <= 60) }
    }
}

@Serializable
data class Entry(
    val work: Work, val stage: Stage = Stage.PENDING, val progress: Int = 0, val season: Int = 1,
    val rating: Double? = null, val notes: String = "", val changed: Long = 0, val percent: Boolean = false,
) {
    val canAdvance: Boolean get() = stage in setOf(Stage.PENDING, Stage.ACTIVE) &&
        (work.kind == Kind.SERIES || work.kind == Kind.ANIME && progress < (work.total ?: Int.MAX_VALUE))
    fun advance(): Entry {
        require(canAdvance) { "No quedan episodios pendientes." }
        val finished = work.kind == Kind.ANIME && progress + 1 == work.total
        return copy(progress = progress + 1, stage = if (finished) Stage.DONE else Stage.ACTIVE)
    }

    val summary: String get() = listOfNotNull(stage.label, when {
        progress == 0 -> null
        percent -> "$progress% leído"
        work.kind == Kind.GAME -> "${progress / 60} h ${progress % 60} min"
        work.kind == Kind.SERIES -> "T$season · E$progress"
        else -> "${work.kind.progress} $progress" + (work.total?.let { "/$it" } ?: "")
    }, rating?.let { "★ ${GameRating.format(it)}" }).joinToString(" · ")

    fun validate() {
        work.validate()
        require(work.gameId == null) { "Gestiona este juego desde Juegos." }
        require(season in 1..10000 && (work.kind == Kind.SERIES || season == 1))
        require(!percent || (work.kind == Kind.BOOK && progress in 0..100)) { "El porcentaje debe estar entre 0 y 100." }
        require(progress in 0..10_000_000 && (work.kind != Kind.MOVIE || progress == 0))
        if (work.kind == Kind.ANIME && work.total != null) require(progress <= work.total) { "Demasiados episodios." }
        rating?.let(GameRating::validate)
        require(notes.length <= 2000)
    }
}

fun GameItem.asEntry(tags: Map<Int, String>): Entry = Entry(
    Work("owned-$appId", Kind.GAME, name.take(300), releaseYear, store?.developers?.joinToString().orEmpty().take(300),
        store?.tagIds.orEmpty().mapNotNull { tags[it] }.take(12), capsuleUrls.firstOrNull { it.startsWith("https://") },
        steamAppId?.let { "https://store.steampowered.com/app/$it/" }, store?.shortDescription.orEmpty().take(1500),
        beatHours?.let { (it * 60).toInt() }, score = store?.reviewPercent?.let { Score("Steam", it.toDouble(), 100, store.reviewCount, percent = true) },
        steamId = steamAppId),
    when { dropped -> Stage.DROPPED; beaten -> Stage.DONE; game.playtimeForever > 0 -> Stage.ACTIVE; else -> Stage.PENDING },
    game.playtimeForever, rating = rating, changed = game.lastPlayed * 1000,
)

@Serializable
data class CollectionList(val id: String, val name: String, val keys: List<String> = emptyList())

@Serializable
data class Activity(val title: String, val kind: Kind, val summary: String, val date: Long, val rating: Double? = null)

@Serializable
enum class Operation { SAVE, REMOVE, CREATE, RENAME, DELETE, ADD, UNLINK, UP, DOWN }

@Serializable
data class Change(
    val op: Operation, val key: String = "", val entry: Entry? = null, val list: String = "",
    val name: String = "", val revision: Long,
)

@Serializable
data class Shelf(
    val entries: Map<String, Entry> = emptyMap(), val lists: List<CollectionList> = emptyList(),
    val history: List<Activity> = emptyList(), val revision: Long = 0,
) {
    val etag: String get() = "\"shelf-$revision\""

    fun apply(change: Change, games: Set<String>, now: Long): Shelf {
        require(change.revision == revision) { "La biblioteca ha cambiado. Actualiza antes de guardar." }
        val key = change.key
        val updated = when (change.op) {
            Operation.SAVE -> {
                val entry = requireNotNull(change.entry).copy(changed = now)
                entry.validate()
                require(entry.work.key == key && (entries[key] == null || entries[key]?.work?.kind == entry.work.kind))
                require(entries.size < 5000 || key in entries)
                val event = Activity(entry.work.title, entry.work.kind, entry.summary, now, entry.rating)
                copy(entries = entries + (key to entry), history = (listOf(event) + history).take(500))
            }
            Operation.REMOVE -> {
                require(key in entries)
                copy(entries = entries - key, lists = lists.map { it.copy(keys = it.keys - key) })
            }
            Operation.CREATE -> {
                require(lists.size < 100)
                copy(lists = lists + CollectionList(UUID.randomUUID().toString(), newName(change.name)))
            }
            else -> {
                val target = requireNotNull(lists.find { it.id == change.list }) { "La lista ya no existe." }
                val next = when (change.op) {
                    Operation.DELETE -> null
                    Operation.RENAME -> target.copy(name = newName(change.name, target.id))
                    Operation.ADD -> {
                        require(key in entries || key in games) { "Guarda la obra antes de añadirla." }
                        require(key !in target.keys && target.keys.size < 5000)
                        target.copy(keys = target.keys + key)
                    }
                    Operation.UNLINK -> target.copy(keys = target.keys - key)
                    Operation.UP, Operation.DOWN -> {
                        val index = target.keys.indexOf(key)
                        val to = index + if (change.op == Operation.UP) -1 else 1
                        require(index >= 0 && to in target.keys.indices)
                        target.copy(keys = target.keys.toMutableList().apply { add(to, removeAt(index)) })
                    }
                }
                copy(lists = lists.mapNotNull { if (it.id == target.id) next else it })
            }
        }
        return updated.copy(revision = revision + 1)
    }

    private fun newName(raw: String, except: String? = null): String {
        val name = GameList.normalizeName(raw)
        require(lists.none { it.id != except && it.name.equals(name, true) }) { "Ya existe esa lista." }
        return name
    }

    /** Merge a standalone phone once. Never displace the owner's progress or negative game IDs. */
    fun merge(other: Shelf, remap: (String) -> String?): Shelf {
        require(other.entries.size <= 5000 && other.lists.size <= 100 && other.history.size <= 500)
        other.history.forEach {
            require(it.title.length <= 300 && it.summary.length <= 200)
            it.rating?.let(GameRating::validate)
        }
        other.entries.forEach { (key, entry) -> entry.validate(); require(key == entry.work.key) }
        val mergedEntries = other.entries + entries
        require(mergedEntries.size <= 5000)
        val merged = lists.toMutableList()
        for (incoming in other.lists) {
            val name = GameList.normalizeName(incoming.name)
            val index = merged.indexOfFirst { it.name.equals(name, true) }
            val list = merged.getOrNull(index) ?: CollectionList(UUID.randomUUID().toString(), name)
            val keys = incoming.keys.mapNotNull { key -> if (key in mergedEntries) key else remap(key) }
            val value = list.copy(keys = (list.keys + keys).distinct())
            require(value.keys.size <= 5000)
            if (index >= 0) merged[index] = value else merged.add(value)
        }
        require(merged.size <= 100)
        return copy(entries = mergedEntries, lists = merged, revision = revision + 1,
            history = (history + other.history).distinct().sortedByDescending { it.date }.take(500))
    }
}
