package dev.steamshelf.media

/** The work a details form describes, by field name. A blank length means none. */
fun Work.withDetails(field: (String) -> String?): Work {
    fun number(name: String): Int? = field(name)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        requireNotNull(it.toIntOrNull()?.takeIf { n -> n in 1..100_000 }) { "Enter a whole number." }
    }
    // A book's pages and a film's minutes are only looked up when they are missing.
    if (field("reset") == "1") return copy(ownLength = false, ownMinutes = false, checked = 0,
        total = total.takeIf { kind != Kind.BOOK }, minutes = minutes.takeIf { kind != Kind.MOVIE })
    val byHand = key.startsWith("manual-")
    val episodes = if (kind == Kind.SERIES || kind == Kind.ANIME) field("total").orEmpty().split(',', ' ').filter { it.isNotBlank() }.map {
        requireNotNull(it.trim().toIntOrNull()?.takeIf { n -> n in 0..5000 }) { "Enter whole numbers separated by commas." }
    } else null
    val sized = when {
        episodes == null -> copy(minutes = if (kind == Kind.BOOK) minutes else number("minutes"), total = if (kind == Kind.BOOK) number("total") else total)
        else -> copy(minutes = number("minutes"), total = episodes.sum().takeIf { it > 0 }, seasons = if (kind == Kind.SERIES && episodes.isNotEmpty()) episodes else emptyList())
    }
    val episodesChanged = sized.total != total || sized.seasons != seasons
    val minutesChanged = sized.minutes != minutes
    val episodic = kind == Kind.SERIES || kind == Kind.ANIME
    val named = if (!byHand) sized else sized.copy(
        title = field("title").orEmpty().trim(), by = field("by").orEmpty().trim(), year = field("year")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            requireNotNull(it.toIntOrNull()) { "Invalid year." }
        },
        genres = field("genres").orEmpty().split(',').map(String::trim).filter(String::isNotBlank).take(16),
        image = field("image")?.trim()?.ifEmpty { null }, description = field("description").orEmpty().trim(),
    )
    return if (byHand) named else named.copy(ownLength = ownLength || episodesChanged || minutesChanged && !episodic,
        ownMinutes = ownMinutes || minutesChanged && episodic)
}
