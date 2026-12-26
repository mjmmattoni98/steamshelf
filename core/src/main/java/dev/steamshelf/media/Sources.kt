package dev.steamshelf.media

import dev.steamshelf.data.net.await
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.OwnedGame
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Server-only credentials. No credentials are serialized into snapshots, search results or APKs. */
data class SourceConfig(
    val tmdb: String = "", val trakt: String = "", val mdb: String = "", val hardcover: String = "",
    val twitchId: String = "", val twitchSecret: String = "",
    val reasoning: String = "",
    val aiUrl: String = "", val aiModel: String = "", val aiKey: String = "", val aiSources: Set<String> = emptySet(),
) {
    val freeRouter get() = aiModel == "openrouter/free"
    override fun toString() = "SourceConfig(redacted)"
    companion object {
        fun from(env: Map<String, String>): SourceConfig {
            fun value(name: String) = env["OMNISHELF_$name"]?.trim().orEmpty()
            return SourceConfig(value("TMDB_TOKEN"), value("TRAKT_CLIENT_ID"), value("MDBLIST_KEY"),
                value("HARDCOVER_TOKEN"), value("TWITCH_ID"), value("TWITCH_SECRET"),
                value("AI_REASONING"), value("AI_URL"), value("AI_MODEL"), value("AI_KEY"),
                value("AI_SOURCES").split(',').map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet())
        }
    }
}

@Serializable
data class Review(
    val source: String, val text: String, val link: String, val language: String = "und",
    val author: String = "", val date: String = "", val helpful: Int = 0, val spoiler: Boolean = false,
    val rating: Double? = null, val positive: Boolean? = null, val hours: Int? = null, val citation: Int? = null,
) {
    val label get() = label(MediaLocale.ES)

    fun label(locale: MediaLocale): String = listOfNotNull(
        citation?.let { "[$it]" },
        source,
        author.ifBlank { null },
        date.ifBlank { null },
        language.takeUnless { it == "und" }?.uppercase(),
        hours?.let { "$it h" },
        rating?.let { "★ $it/10" },
        positive?.let {
            if (locale == MediaLocale.EN) (if (it) "Recommended" else "Not recommended")
            else (if (it) "Recomienda" else "No recomienda")
        },
        helpful.takeIf { it > 0 }?.let {
            if (locale == MediaLocale.EN) "$it helpful" else "$it útiles"
        },
    ).joinToString(" · ")
}

fun reviewLanguages(reviews: List<Review>, locale: MediaLocale = MediaLocale.ES) =
    reviews.groupingBy { it.language }.eachCount().map { (code, count) ->
        val label = when (code) {
            "en" -> if (locale == MediaLocale.EN) "English" else "Inglés"
            "es" -> if (locale == MediaLocale.EN) "Spanish" else "Español"
            "und" -> if (locale == MediaLocale.EN) "Unspecified" else "Sin identificar"
            else -> code.uppercase()
        }
        code to "$label ($count)"
    }

// Round-robin across sources and languages so one busy feed cannot fill a whole summary.
private fun List<Review>.highlights(): List<Review> {
    val groups = sortedByDescending { it.helpful }.groupBy { it.source to it.language }.values
    return buildList {
        for (i in 0 until (groups.maxOfOrNull { it.size } ?: 0)) {
            for (group in groups) group.getOrNull(i)?.let { add(it) }
        }
    }
}

data class Filters(
    val source: String = "", val language: String = "", val opinion: String = "",
    val sort: String = "", val spoilers: Boolean = false,
) {
    fun filter(input: List<Review>): List<Review> {
        val reviews = input.filter {
            (source.isBlank() || it.source == source) && (language.isBlank() || it.language == language) &&
                (spoilers || !it.spoiler) && when (opinion) {
                    "good" -> it.positive == true || (it.rating ?: 0.0) >= 7
                    "bad" -> it.positive == false || (it.rating ?: 10.0) < 5
                    "mixed" -> it.rating != null && it.rating >= 5 && it.rating < 7
                    else -> true
                }
        }
        return when (sort) {
            "date" -> reviews.sortedByDescending { it.date }
            "rating" -> reviews.sortedByDescending { it.rating ?: if (it.positive == true) 10.0 else 0.0 }
            "helpful" -> reviews.sortedByDescending { it.helpful }
            else -> reviews.highlights()
        }
    }
}

@Serializable
data class Lookup(
    val query: String = "", val kind: Kind? = null, val work: Work? = null,
    val analyze: Boolean = false, val interests: List<String> = emptyList(),
    val candidates: List<String> = emptyList(), val topic: Boolean = false,
    /** Sagas matching [query], or the saga, author and look-alikes of [work], instead of a search or its reviews. */
    val related: Boolean = false,
    /** Preferred language ("es" or "en") for the titles of [related] works. */
    val language: String = "",
)

@Serializable
data class Results(
    val matches: List<Work> = emptyList(), val scores: List<Score> = emptyList(),
    val reviews: List<Review> = emptyList(), val warnings: List<String> = emptyList(),
    val aiProvider: String = "",
    val modelAvailable: Boolean = false, val analysis: String? = null, val canAnalyze: Boolean = false, val providers: List<String> = emptyList(),
    val related: List<Related> = emptyList(),
) {
    fun needsComments(work: Work) = work.kind in listOf(Kind.MOVIE, Kind.SERIES) &&
        !work.key.startsWith("manual-") && "TMDB" !in providers && "Trakt" !in providers && providers.isNotEmpty()

    fun needsBookReviews(work: Work) = work.kind == Kind.BOOK && !work.key.startsWith("manual-") && "Hardcover" !in providers

    fun noReviews(work: Work, locale: MediaLocale = MediaLocale.ES): String {
        val en = locale == MediaLocale.EN
        return when {
            work.key.startsWith("manual-") ->
                if (en) "To see reviews, search for this title in Explore."
                else "Para ver reseñas, busca la obra en un catálogo de Explorar."
            needsBookReviews(work) ->
                if (en) "Connect Hardcover to fetch book reviews by ISBN."
                else "Conecta Hardcover para buscar reseñas de libros por ISBN."
            needsComments(work) ->
                if (en) (if (work.key.startsWith("maze-")) "TVmaze provides the series rating. " else "") +
                    "Connect TMDB or Trakt to view community reviews without re-adding the title."
                else (if (work.key.startsWith("maze-")) "TVmaze aporta la nota de la serie. " else "") +
                    "Conecta TMDB o Trakt para consultar las reseñas publicadas sin volver a añadir la obra."
            work.kind in listOf(Kind.MOVIE, Kind.SERIES) && providers.isNotEmpty() ->
                if (en) "Connected sources returned no reviews for this title. You can open the external links."
                else "Las fuentes conectadas no han devuelto comentarios para esta obra. Puedes consultar los enlaces originales."
            else -> if (en) "Check the linked external sources." else "Consulta las fuentes enlazadas."
        }
    }

    operator fun plus(other: Results) = Results(matches + other.matches, scores + other.scores,
        reviews + other.reviews, warnings + other.warnings, related = related + other.related)
}

internal fun JsonElement.obj() = this as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.obj(key: String) = get(key)?.obj() ?: JsonObject(emptyMap())
internal fun JsonObject.rows(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun JsonObject.strings(key: String) = (get(key) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
internal fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
internal fun JsonObject.num(key: String) = str(key)?.toIntOrNull()
internal fun JsonObject.year(key: String) = str(key)?.take(4)?.toIntOrNull()
internal fun JsonObject.number(key: String) = str(key)?.toDoubleOrNull()?.takeIf(Double::isFinite)
internal fun JsonObject.bool(key: String) = str(key) == "true"
private val HTML_TAG_REGEX = Regex("<[^>]+>")
private val WHITESPACE_REGEX = Regex("\\s+")
private val ISBN13_REGEX = Regex("[0-9]{13}")
private val OL_EDITION_KEY_REGEX = Regex("/books/OL[0-9]+M")
private val OL_WORK_KEY_REGEX = Regex("/works/OL[0-9]+W")

internal fun String.clean(limit: Int = 1500) = take(limit * 3).replace(HTML_TAG_REGEX, " ")
    .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace(WHITESPACE_REGEX, " ").trim().take(limit)

// Readers write Open Library's descriptions in Markdown and end many of them with lists of other records.
private val MARKDOWN_LINK = Regex("\\[([^\\]]+)](?:\\([^)\\s]*\\)|\\[[^\\]]*])")
private val LINK_TARGET = Regex("(?m)^\\s*\\[[^\\]]+]:\\s*\\S+.*$")
private val OTHER_RECORDS = Regex("(?:^|\\n)[-*_#\\s]*(?:see also|also contained in|contained in|contains)[*_\\s]*:.*$",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val SOURCE_NOTE = Regex("\\(source(?::[^)]*)?\\)|(?m:^\\s*source\\s*$)", RegexOption.IGNORE_CASE)
private val MARKDOWN_MARKS = Regex("(?m)^\\s*[-*_]{3,}\\s*$|\\*{2,3}|__")

/** The description of an Open Library work or edition, as plain text. */
internal fun JsonObject.synopsis(): String = (str("description") ?: obj("description").str("value")).orEmpty()
    .replace(LINK_TARGET, "").replace(MARKDOWN_LINK, "$1").replace(OTHER_RECORDS, "")
    .replace(SOURCE_NOTE, "").replace(MARKDOWN_MARKS, "").clean()

internal class ProviderFailure(val code: Int) : IOException("HTTP $code")

internal data class Genre(val name: String, val category: String, val movie: Int, val tv: Int?, val steamQueryEs: String = name)

internal val genres = mapOf(
    "Ciencia ficción" to Genre("Science fiction", "science-fiction", 878, 10765, "Ciencia ficción"),
    "Fantasía" to Genre("Fantasy", "fantasy", 14, 10765, "Fantasía"),
    "Terror" to Genre("Horror", "horror", 27, null, "Terror"),
    "Comedia" to Genre("Comedy", "comedy", 35, 35, "Comedia"),
    "Drama" to Genre("Drama", "drama", 18, 18, "Drama"),
    "Misterio" to Genre("Mystery", "mystery", 9648, 9648, "Misterio"),
    "Crimen" to Genre("Crime", "crime", 80, 80, "Crimen"),
    "Acción" to Genre("Action", "action", 28, 10759, "Acción"),
    "Aventura" to Genre("Adventure", "adventure", 12, 10759, "Aventura"),
)

private fun JsonObject.isbn() = strings("isbn").firstOrNull { it.matches(ISBN13_REGEX) }

internal fun JsonObject.editionTitle(): String {
    val name = str("title").orEmpty()
    val parts = name.split(" / ")
    return if (parts.size == 2 && parts[0].equals(parts[1], ignoreCase = true)) parts[0] else name
}

internal fun JsonObject.language() = when (strings("language").firstOrNull()) {
    "spa" -> "es"
    "eng" -> "en"
    else -> ""
}

internal fun SteamStoreMatch.asWork(): Work =
    GameItem(OwnedGame(appId, name), store, null, null).asEntry(emptyMap()).work.copy(key = "steam-$appId")

/** An Open Library search row, with the artwork, pages and ISBN of [edition] when there is one. */
internal fun bookWork(id: String, name: String, row: JsonObject, edition: JsonObject?): Work {
    val path = edition?.str("key")?.takeIf { it.matches(OL_EDITION_KEY_REGEX) } ?: "/works/$id"
    val cover = edition?.num("cover_i")?.takeIf { it > 0 } ?: row.num("cover_i")
    return Work("ol-$id", Kind.BOOK, name.take(300),
        row.num("first_publish_year"), row.strings("author_name").take(2).joinToString().take(300),
        row.strings("subject").filter { it.length <= 50 }.take(12),
        cover?.takeIf { it > 0 }?.let { "https://covers.openlibrary.org/b/id/$it-M.jpg" },
        "https://openlibrary.org$path",
        total = edition?.num("number_of_pages")?.takeIf { it > 0 } ?: row.num("number_of_pages_median")?.takeIf { it > 0 },
        score = row.number("ratings_average")?.let { Score("Open Library", it, 5, row.num("ratings_count")) },
        isbn = edition?.isbn() ?: row.isbn(), language = edition?.language().orEmpty())
}

class Sources(
    client: OkHttpClient, internal val config: SourceConfig = SourceConfig(),
    internal val clock: () -> Long = System::currentTimeMillis,
    private val catalog: CatalogCache? = null,
    internal val storeCountry: () -> String = { "US" },
    internal val storeLanguage: () -> String = { "english" },
    nonSteamCatalog: NonSteamCatalog? = null,
) : MediaProvider {
    private val http = client.newBuilder().cache(null).followRedirects(false)
        .callTimeout(12, TimeUnit.SECONDS).build()
    internal val nonSteam: NonSteamCatalog = nonSteamCatalog ?: NonSteamCatalog(
        http, clock = clock,
        credentials = {
            val id = config.twitchId.trim()
            val secret = config.twitchSecret.trim()
            if (id.isNotBlank() && secret.isNotBlank()) id to secret else null
        },
    )
    internal val steam = SteamApi(http, Json { ignoreUnknownKeys = true; coerceInputValues = true })
    private val opinions = Opinions(this, clock)
    private data class Cached(val expires: Long, val approxChars: Int, val result: Results)
    private val cache = LinkedHashMap<String, Cached>(96, .75f, true)
    private var cacheChars = 0
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Results>>()
    private val openLibraryLock = Mutex()
    private var nextOpenLibraryAt = 0L

    internal suspend fun facts(key: String, load: suspend () -> CatalogFacts): CatalogFacts =
        catalog?.get(key, load) ?: load()

    internal suspend fun request(
        url: String, vararg params: Pair<String, Any>, headers: Map<String, String> = emptyMap(),
        body: String? = null, type: String = "application/json", modelTimeoutMs: Long? = null,
    ): JsonElement = Json.parseToJsonElement(requestText(url, *params, headers = headers, body = body, type = type,
        modelTimeoutMs = modelTimeoutMs)).also { data -> require(data is JsonObject || data is JsonArray) }

    internal suspend fun requestText(
        url: String, vararg params: Pair<String, Any>, headers: Map<String, String> = emptyMap(),
        body: String? = null, type: String = "application/json", modelTimeoutMs: Long? = null,
    ): String {
        val target = url.toHttpUrl().newBuilder()
        params.forEach { (key, value) -> target.addQueryParameter(key, value.toString()) }
        val builder = Request.Builder().url(target.build()).header("User-Agent", "OmniShelf/1.8 (https://github.com/mjmmattoni98/steamshelf)")
        headers.forEach { (key, value) -> builder.header(key, value) }
        if (body != null) builder.post(body.toRequestBody(type.toMediaType()))
        val client = if (modelTimeoutMs != null) http.newBuilder().callTimeout(modelTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(80, TimeUnit.SECONDS).build() else http
        val call = client.newCall(builder.build())
        return withContext(Dispatchers.IO) {
            call.await().use {
                if (!it.isSuccessful) throw ProviderFailure(it.code)
                if (it.body.source().request(3_000_001)) throw IOException("Response too large")
                val text = it.body.string()
                if (modelTimeoutMs != null && text.isBlank()) throw IncompleteAnswer(truncated = false)
                text
            }
        }
    }

    private val enabled get() = buildList {
        addAll(listOf("Steam", "Open Library", "Kitsu", "TVmaze", "Wikipedia", "Wikidata"))
        if (config.tmdb.isNotEmpty()) add("TMDB")
        if (config.trakt.isNotEmpty()) add("Trakt")
        if (config.mdb.isNotEmpty()) add("MDBList")
        if (config.hardcover.isNotEmpty()) add("Hardcover")
        if (config.twitchId.isNotBlank() && config.twitchSecret.isNotBlank()) add("IGDB")
    }

    // Enriched results contain the displayed title, artwork and synopsis as well as opinions.
    private fun Work.cacheKey() = "$key:$steamId:$isbn:$imdb:$language:$title:$image"

    /** Snapshot of the configured AI endpoint for explicit single-review translation (keys stay on server). */
    fun aiRuntimeConfig(): AiEndpoint? =
        if (config.aiUrl.isBlank() || config.aiModel.isBlank()) null
        else AiEndpoint(config.aiUrl, config.aiModel, config.aiKey, config.reasoning.takeIf { it.isNotBlank() })

    override fun needsFetch(work: Work): Boolean {
        if (work.key.startsWith("manual-") || work.kind == Kind.GAME && work.steamId == null) return false
        if (work.kind == Kind.SERIES && config.tmdb.isBlank() && config.trakt.isBlank() && config.mdb.isBlank()) return false
        return synchronized(cache) { (cache[work.cacheKey()]?.expires ?: 0L) <= clock() }
    }

    override suspend fun length(work: Work): Work? = lengthOf(work)
    override suspend fun saga(work: Work): Related? = sagaOf(work)
    override suspend fun match(rows: List<HistoryRow>): List<HistoryMatch> = matchHistory(rows)

    override suspend fun lookup(input: Lookup): Results {
        require(input.query.length <= 160 && input.interests.size <= 12 && input.interests.all { it.length <= 80 })
        val work = input.work
        work?.validate()
        val aiProvider = if (config.freeRouter) "OpenRouter" else "el modelo del servidor"
        val modelAvailable = config.aiUrl.isNotBlank() && config.aiModel.isNotBlank()
        if (work == null && input.analyze) {
            require(input.candidates.size <= 16 && input.candidates.all { it.length <= 480 })
            if (!modelAvailable || input.candidates.isEmpty()) return Results(modelAvailable = modelAvailable)
            return attempt(if (aiProvider == "OpenRouter") aiProvider else "IA") { Results(analysis = opinions.guide(input)) }
                .copy(modelAvailable = true, aiProvider = aiProvider, providers = enabled)
        }
        if (work == null && input.query.isBlank()) return Results(providers = enabled, modelAvailable = modelAvailable, aiProvider = aiProvider)
        require(input.language in setOf("", "es", "en")) { "Unsupported language code." }
        val scope = if (input.related) "related:${input.language}:" else ""
        val key = scope + (work?.cacheKey() ?: "search:${input.topic}:${input.kind}:${input.query.lowercase()}")
        val result = synchronized(cache) { cache[key]?.takeIf { it.expires > clock() }?.result } ?: run {
            // Coalesce concurrent requests per exact key without blocking unrelated keys on a shared stripe lock.
            val created = CompletableDeferred<Results>()
            val existing = inFlight.putIfAbsent(key, created)
            if (existing != null) {
                existing.await()
            } else {
                try {
                    val fresh = when {
                        input.related -> if (work == null) sagas(input) else related(work, input.language)
                        work == null -> search(input)
                        else -> opinions.fetch(work)
                    }
                    val ttl = when {
                        input.related -> if (fresh.warnings.isEmpty()) RELATED_TTL_MS else RELATED_RETRY_MS
                        fresh.warnings.isNotEmpty() -> 30_000L
                        work == null -> 300_000L
                        work.kind == Kind.GAME -> 600_000L
                        else -> 3_600_000L
                    }
                    val chars = estimateChars(fresh)
                    synchronized(cache) {
                        cache.remove(key)?.let { cacheChars -= it.approxChars }
                        cache[key] = Cached(clock() + ttl, chars, fresh)
                        cacheChars += chars
                        while (cache.size > MAX_CACHE_ENTRIES || (cacheChars > MAX_CACHE_CHARS && cache.size > 1)) {
                            val oldestKey = cache.keys.first()
                            cache.remove(oldestKey)?.let { cacheChars -= it.approxChars }
                        }
                    }
                    created.complete(fresh)
                    fresh
                } catch (t: Throwable) {
                    created.completeExceptionally(t)
                    throw t
                } finally {
                    inFlight.remove(key, created)
                }
            }
        }
        val eligible = result.reviews.filter { !it.spoiler && it.source.lowercase() in config.aiSources }.highlights().take(18)
        val canAnalyze = eligible.isNotEmpty() && modelAvailable
        val analysis = if (input.analyze && canAnalyze && work != null) {
            attempt(if (aiProvider == "OpenRouter") aiProvider else "IA") { Results(analysis = opinions.analyze(work, eligible, input.interests)) }
        } else Results()
        val reviews = if (analysis.analysis == null) result.reviews else result.reviews.map { review ->
            review.copy(citation = eligible.indexOf(review).takeIf { it >= 0 }?.plus(1))
        }
        return result.copy(reviews = reviews, providers = enabled, modelAvailable = modelAvailable, aiProvider = aiProvider, canAnalyze = canAnalyze, analysis = analysis.analysis,
            warnings = result.warnings + analysis.warnings)
    }

    internal suspend fun attempt(name: String, action: suspend () -> Results): Results = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IncompleteAnswer) {
        Results(warnings = listOf((if (e.truncated) ProviderWarning.TRUNCATED else ProviderWarning.EMPTY).text(name)))
    } catch (e: ProviderFailure) {
        val warning = when (e.code) {
            401, 403 -> ProviderWarning.DENIED
            402 -> ProviderWarning.NO_QUOTA
            429 -> ProviderWarning.RATE_LIMITED
            else -> ProviderWarning.UNAVAILABLE
        }
        Results(warnings = listOf(warning.text(name)))
    } catch (_: Exception) {
        Results(warnings = listOf(ProviderWarning.BAD_ANSWER.text(name)))
    }

    private suspend fun search(input: Lookup) = coroutineScope {
        val q = input.query.trim()
        val genre = if (input.topic) requireNotNull(genres[q]) else null
        val title = TitleQuery(q)
        Kind.entries.filter { input.kind == null || input.kind == it }.map { kind ->
            async {
                attempt(kind.label) {
                    when (kind) {
                        Kind.GAME -> {
                            val lang = storeLanguage()
                            val countryCode = storeCountry()
                            val steamTerm = when {
                                genre == null -> q
                                lang.startsWith("spanish") || lang == "latam" -> genre.steamQueryEs
                                else -> genre.name
                            }
                            Results(steam.searchStore(steamTerm, countryCode, clock(), lang).map { it.asWork() })
                        }
                        Kind.ANIME -> Results(shows(title, kind, genre))
                        Kind.BOOK -> {
                            val query = genre?.let { "subject:\"${it.name}\"" } ?: q
                            Results(catalog?.books { books(query) } ?: books(query))
                        }
                        Kind.MOVIE, Kind.SERIES -> {
                            val primary = if (config.tmdb.isBlank()) Results() else attempt("TMDB") { tmdb(title, kind, genre) }
                            if (primary.matches.isNotEmpty() || (genre != null && kind == Kind.SERIES)) primary
                            else primary + if (kind == Kind.MOVIE) movies(title) else Results(shows(title, kind, genre))
                        }
                    }
                }
            }
        }.awaitAll().fold(Results(), Results::plus)
    }

    /** Reserves a 1 req/s spacing slot without holding the mutex across Open Library HTTP I/O. */
    internal suspend fun openLibrary(path: String, vararg params: Pair<String, Any>): JsonObject {
        val waitMs = openLibraryLock.withLock {
            val now = System.currentTimeMillis()
            val slot = maxOf(now, nextOpenLibraryAt)
            nextOpenLibraryAt = slot + 1050L
            slot - now
        }
        if (waitMs > 0L) delay(waitMs)
        return request("https://openlibrary.org/$path", *params).obj()
    }

    private fun estimateChars(r: Results): Int =
        r.reviews.sumOf { it.text.length + it.author.length + 64 } +
            (r.matches + r.related.flatMap { it.works }).sumOf { it.title.length + it.description.length + 128 } + 256

    private companion object {
        const val MAX_CACHE_ENTRIES = 96
        const val MAX_CACHE_CHARS = 750_000
        const val RELATED_TTL_MS = 12 * 3_600_000L
        const val RELATED_RETRY_MS = 300_000L
    }

    private suspend fun books(q: String): List<Work> {
        val query = TitleQuery(q)
        // lang boosts an edition without filtering out books in other languages.
        val field = if (q.length < 3) "title" else "q"
        suspend fun fetch(limit: Int) = openLibrary("search.json", field to q, "lang" to query.hint.ifBlank { "es" },
            "fields" to "key,title,author_name,first_publish_year,number_of_pages_median,isbn,subject,cover_i," +
                "ratings_count,ratings_average,editions,editions.key,editions.title,editions.cover_i," +
                "editions.language,editions.isbn,editions.number_of_pages", "limit" to limit)
        val data = try {
            fetch(10)
        } catch (e: IOException) {
            // A smaller page can still fit under the upstream timeout on very popular titles.
            if (e is ProviderFailure && e.code !in 500..599) throw e
            currentCoroutineContext().ensureActive()
            fetch(4)
        }
        val hits = query.ranked(data.rows("docs").mapNotNull { row ->
            val id = row.str("key")?.substringAfterLast('/') ?: return@mapNotNull null
            val original = row.str("title").orEmpty()
            val edition = row.obj("editions").rows("docs").filter { it.str("title") != null }
                .maxWithOrNull(compareBy<JsonObject> { query.match(it.editionTitle()) }
                    .thenBy { it.language() == query.hint.ifBlank { "es" } }
                    .thenBy { it.num("cover_i") != null })
                ?.takeIf { query.match(it.editionTitle()) >= query.match(original) }
            val name = edition?.editionTitle() ?: original.ifBlank { return@mapNotNull null }
            bookWork(id, name, row, edition)
        })
        // Enrich only the first exact match, never fetch a separate record for every card.
        val first = hits.firstOrNull()?.takeIf { query.exact(it.title) } ?: return hits
        val details = editionFacts(first) ?: return hits
        return listOf(first.copy(image = details.cover?.let { "https://covers.openlibrary.org/b/id/$it-M.jpg" }
            ?: first.image, total = details.pages ?: first.total, description = details.synopsis)) + hits.drop(1)
    }

    /** What Open Library knows of the edition a book links to, or null when it links to no edition or it fails. */
    private suspend fun editionFacts(work: Work): CatalogFacts? {
        val edition = work.link?.substringAfter("/books/", "")?.takeIf { it.isNotEmpty() } ?: return null
        return optionalTranslation {
            facts("edition-$edition") {
                val book = openLibrary("books/$edition.json")
                require(book.rows("works").any { it.str("key") == "/works/${work.key.removePrefix("ol-")}" })
                // Later uploads can be interior scans or unrelated images. Prefer the earliest
                // cover attached to this edition, excluding Open Library's negative placeholders.
                val cover = book.strings("covers").mapNotNull(String::toIntOrNull).filter { it > 0 }.minOrNull()
                CatalogFacts(cover = cover, pages = book.num("number_of_pages")?.takeIf { it > 0 }, synopsis = book.synopsis())
            }
        }
    }

    /**
     * A search carries no descriptions, so a book's page asks for its own: the one of its edition, which is in the
     * edition's language, or else the one all editions share.
     */
    internal suspend fun bookSynopsis(work: Work): String {
        editionFacts(work)?.synopsis?.ifBlank { null }?.let { return it }
        val id = work.key.removePrefix("ol-")
        return facts("synopsis-$id") {
            val record = openLibrary("works/$id.json")
            // A work merged into another only says where it went.
            val merged = record.str("location")?.takeIf { it.matches(OL_WORK_KEY_REGEX) }
            CatalogFacts(synopsis = (if (merged == null) record else openLibrary("${merged.drop(1)}.json")).synopsis())
        }.synopsis
    }

    internal suspend fun anime(q: String, genre: Genre?): List<Work> {
        val query = TitleQuery(q)
        val params = if (genre == null) arrayOf("filter[text]" to q)
            else arrayOf("filter[categories]" to genre.category, "sort" to "-userCount")
        val data = request("https://kitsu.app/api/edge/anime", *params,
            "page[limit]" to 10, "include" to "categories").obj()
        val genres = data.rows("included").associate { it.str("id") to it.obj("attributes").str("title") }
        return data.rows("data").mapNotNull { animeWork(it, query, genres) }
    }

    /** Without a [query] the anime keeps the name Kitsu files it under. */
    internal fun animeWork(row: JsonObject, query: TitleQuery? = null, genres: Map<String?, String?> = emptyMap()): Work? {
        val a = row.obj("attributes")
        val id = row.num("id") ?: return null
        if (a.bool("nsfw")) return null
        val titles = a.obj("titles")
        val canonical = a.str("canonicalTitle")
        val variants = titles.keys.mapNotNull { locale ->
            titles.str(locale)?.let { it to locale.substringBefore('_').takeIf { code -> code in listOf("en", "es") }.orEmpty() }
        } + listOfNotNull(canonical?.let { it to "" }) +
            a.strings("abbreviatedTitles").filter { query?.exact(it) == true }.map { it to query?.hint.orEmpty() }
        val (name, language) = variants.maxWithOrNull(compareBy<Pair<String, String>> { query?.match(it.first) ?: 0 }
            .thenBy { !query?.hint.isNullOrEmpty() && it.second == query?.hint }
            .thenBy { it.first == canonical }) ?: return null
        return Work("kitsu-$id", Kind.ANIME, name.take(300), a.year("startDate"),
            listOfNotNull(canonical, titles.str("en")).firstOrNull { it != name }.orEmpty().take(300),
            row.obj("relationships").obj("categories").rows("data").mapNotNull { tag -> genres[tag.str("id")] }.take(12),
            a.obj("posterImage").str("medium"), "https://kitsu.app/anime/$id", a.str("synopsis").orEmpty().clean(),
            a.num("episodeLength")?.takeIf { n -> n > 0 }, a.num("episodeCount")?.takeIf { n -> n > 0 },
            a.number("averageRating")?.let { rating -> Score("Kitsu", rating, 100) }, language = language)
    }

    internal suspend fun tmdbGet(path: String, vararg params: Pair<String, Any>) =
        request("https://api.themoviedb.org/3/$path", *params,
            headers = mapOf("Authorization" to "Bearer ${config.tmdb}")).obj()

    private suspend fun tmdb(query: TitleQuery, kind: Kind, genre: Genre?): Results = coroutineScope {
        val locales = if (genre != null) listOf("es") else listOf("es", "en")
        val results = locales.map { language ->
            async { attempt("TMDB ${language.uppercase()}") { Results(tmdbPage(query, kind, genre, language)) } }
        }.awaitAll().fold(Results(), Results::plus)
        val preferred = query.hint.ifBlank { "es" }
        val matches = results.matches.groupBy { it.key }.values.map { variants ->
            val best = variants.maxWith(compareBy<Work> { query.match(it.title) }.thenBy { it.language == preferred })
            best.copy(image = best.image ?: variants.firstNotNullOfOrNull { it.image },
                description = best.description.ifBlank { variants.firstNotNullOfOrNull { it.description.ifBlank { null } }.orEmpty() })
        }
        results.copy(matches = query.ranked(matches).take(10))
    }

    private suspend fun tmdbPage(query: TitleQuery, kind: Kind, genre: Genre?, language: String): List<Work> {
        val type = if (kind == Kind.MOVIE) "movie" else "tv"
        val data = if (genre == null) tmdbGet("search/$type", "query" to query.text, "language" to if (language == "en") "en-US" else "es-ES")
        else {
            val filter = if (kind == Kind.MOVIE) genre.movie else genre.tv ?: return emptyList()
            tmdbGet("discover/$type", "language" to "es-ES", "vote_count.gte" to 250, "with_genres" to filter)
        }
        return data.rows("results").take(10).mapNotNull { tmdbWork(it, kind, language, query) }
    }

    internal fun tmdbWork(row: JsonObject, kind: Kind, language: String, query: TitleQuery? = null): Work? {
        val type = if (kind == Kind.MOVIE) "movie" else "tv"
        val id = row.num("id") ?: return null
        val localized = row.str("title") ?: row.str("name")
        val original = row.str("original_title") ?: row.str("original_name")
        val name = if (original != null && query?.exact(original) == true && row.str("original_language") == language)
            original else localized ?: original ?: return null
        // Lists carry genre ids; a title's own page carries the full genres.
        val ids = row.strings("genre_ids").mapNotNull(String::toIntOrNull) + row.rows("genres").mapNotNull { it.num("id") }
        return Work("tmdb$type-$id", kind, name,
            row.year("release_date") ?: row.year("first_air_date"), language = language,
            genres = genres.filterValues { genre -> (if (kind == Kind.MOVIE) genre.movie else genre.tv) in ids }.keys.toList(),
            image = row.str("poster_path")?.let { path -> "https://image.tmdb.org/t/p/w342$path" },
            link = "https://www.themoviedb.org/$type/$id", description = row.str("overview").orEmpty().clean(),
            score = row.number("vote_average")?.takeIf { (row.num("vote_count") ?: 0) > 0 }
                ?.let { score -> Score("TMDB", score, 10, row.num("vote_count")) })
    }

    internal suspend fun series(q: String) = (request("https://api.tvmaze.com/search/shows", "q" to q) as JsonArray).mapNotNull {
        mazeWork(it.obj().obj("show"))
    }

    internal fun mazeWork(show: JsonObject): Work? {
        val id = show.num("id") ?: return null
        return Work("maze-$id", Kind.SERIES, show.str("name") ?: return null, show.year("premiered"),
            genres = show.strings("genres"), image = show.obj("image").str("medium"), link = show.str("url"),
            description = show.str("summary").orEmpty().clean(), minutes = show.num("averageRuntime"),
            score = show.obj("rating").number("average")?.let { n -> Score("TVmaze", n, 10) },
            imdb = show.obj("externals").str("imdb"),
            language = when (show.str("language")) { "Spanish" -> "es"; "English" -> "en"; else -> "" })
    }

}
