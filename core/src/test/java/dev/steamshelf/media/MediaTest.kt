package dev.steamshelf.media

import dev.steamshelf.data.CacheStore
import dev.steamshelf.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class MediaTest {
    private val book = Work("ol-OL893414W", Kind.BOOK, "Dune", genres = listOf("Science fiction"), isbn = "9781234567890")
    private val movie = Work("tmdbmovie-438631", Kind.MOVIE, "Dune", genres = listOf("Ciencia ficción"), minutes = 155)
    private val anime = Work("kitsu-46474", Kind.ANIME, "Frieren", total = 28)
    private val game = Work("steam-620", Kind.GAME, "Portal 2", steamId = 620)
    private fun save(shelf: Shelf, entry: Entry) =
        shelf.apply(Change(Operation.SAVE, entry.work.key, entry, revision = shelf.revision), emptySet(), 100)

    @Test fun trackingAndMixedLists() {
        var shelf = save(Shelf(), tracking(book, Stage.ACTIVE, "42", "", "8,5", "private"))
        shelf = save(shelf, Entry(movie))
        assertEquals(2, shelf.entries.size)
        assertEquals(8.5, shelf.entries[book.key]!!.rating!!, .001)
        fun change(op: Operation, key: String = "") {
            shelf = shelf.apply(Change(op, key, list = shelf.lists.firstOrNull()?.id.orEmpty(),
                name = "Favoritos", revision = shelf.revision), setOf("owned--5"), 100)
        }
        change(Operation.CREATE)
        change(Operation.ADD, book.key)
        change(Operation.ADD, "owned--5")
        change(Operation.UP, "owned--5")
        assertEquals(listOf("owned--5", book.key), shelf.lists.single().keys)
        val restored = Json.decodeFromString(Shelf.serializer(), Json.encodeToString(Shelf.serializer(), shelf))
        assertEquals(shelf, restored)
        val merged = save(Shelf(), Entry(book, rating = 9.0)).merge(shelf) { "owned--18" }
        assertEquals(9.0, merged.entries.getValue(book.key).rating!!, .01)
        assertEquals(listOf("owned--18", book.key), merged.lists.single().keys)
        change(Operation.REMOVE, book.key)
        assertEquals(listOf("owned--5"), shelf.lists.single().keys)
        assertTrue(movie.key in shelf.entries)
        assertThrows(IllegalArgumentException::class.java) {
            shelf.apply(Change(Operation.DELETE, list = shelf.lists.single().id, revision = 0), emptySet(), 100)
        }
    }

    @Test fun moveATitleToAPositionInItsList() {
        val keys = listOf("owned-1", "owned-2", "owned-3", "owned-4")
        val shelf = Shelf(lists = listOf(CollectionList("l1", "Next", keys)), revision = 5, listRevisions = mapOf("l1" to 5))
        fun move(on: Shelf, key: String, to: Int?, schema: Int = 0, at: Long = 100) =
            on.apply(Change(Operation.MOVE, key, list = "l1", value = to, revision = on.revision, schema = schema), emptySet(), at)
        for (schema in listOf(0, CHANGE_SCHEMA)) {
            val down = move(shelf, "owned-1", 2, schema)
            assertEquals(listOf("owned-2", "owned-3", "owned-1", "owned-4"), down.lists.single().keys)
            assertEquals(6L, down.revision)
            assertEquals(keys, move(down, "owned-1", 0, schema).lists.single().keys)
            assertEquals(listOf("owned-1", "owned-3", "owned-4", "owned-2"), move(shelf, "owned-2", 99, schema).lists.single().keys)
            for (bad in listOf(null, -1)) assertThrows(IllegalArgumentException::class.java) { move(shelf, "owned-1", bad, schema) }
        }
        // Replayed after a wait: a title since removed, or an order changed later elsewhere, stays as it is.
        assertEquals(keys, move(shelf, "owned-9", 0, CHANGE_SCHEMA).lists.single().keys)
        val later = move(shelf, "owned-4", 0, CHANGE_SCHEMA, at = 200)
        assertEquals(later.lists, move(later, "owned-1", 3, CHANGE_SCHEMA, at = 150).lists)
        val change = Change(Operation.MOVE, "owned-1", list = "l1", value = 2, revision = 5)
        assertEquals(change, Json.decodeFromString(Change.serializer(), Json.encodeToString(Change.serializer(), change)))
    }

    @Test fun rejectInvalidProgressAndExternalReferences() {
        for (invalid in listOf(Entry(book, progress = -1), Entry(anime, progress = 29), Entry(book, rating = 7.4),
            Entry(book, progress = 101, percent = true), Entry(anime, progress = 2, percent = true),
            Entry(movie, progress = 1), Entry(book.copy(link = "javascript:alert(1)")), Entry(game.copy(key = "owned--1")),
            Entry(book.copy(isbn = "bad")), Entry(movie.copy(key = book.key)))) {
            assertThrows(IllegalArgumentException::class.java) { save(Shelf(), invalid) }
        }
        val percentage = tracking(book, Stage.ACTIVE, "33", "", "", "", percent = true)
        assertTrue(percentage.summary.contains("33% leído"))
        val groups = Discovery(save(Shelf(), percentage), emptyList(), emptyMap()).home("", null)
        assertEquals(1, groups.flatMap { it.picks }.size)
        val series = tracking(Work("maze-1", Kind.SERIES, "Test"), Stage.ACTIVE, "3", "2", "", "")
        assertTrue(series.summary.contains("T2 · E3"))
    }

    @Test fun advanceEpisodePreservesDetailsAndCompletesAnime() {
        val start = Entry(anime, progress = 27, notes = "seguir mañana", rating = 9.0)
        val done = start.advance()
        assertEquals(start.copy(progress = 28, stage = Stage.DONE), done)
        assertThrows(IllegalArgumentException::class.java) { done.advance() }
        val episode = Entry(Work("maze-44933", Kind.SERIES, "Severance"), progress = 3, season = 2)
        assertEquals("En curso · T2 · E4", episode.advance().summary)
        assertFalse(Entry(book).canAdvance)
    }

    @Test fun moviesLinkToLetterboxdAndSeriesDoNot() {
        assertEquals("https://letterboxd.com/search/Dune/", movie.links()["Letterboxd"])
        val series = Work("maze-44933", Kind.SERIES, "Severance", imdb = "tt11280740")
        assertEquals(null, series.links()["Letterboxd"])
        assertEquals(
            listOf("TMDB", "FilmAffinity", "Letterboxd", "IMDb"),
            movie.copy(link = "https://www.themoviedb.org/movie/438631").links().keys.toList(),
        )
        assertEquals(
            listOf("TVmaze", "FilmAffinity", "IMDb"),
            series.copy(link = "https://www.tvmaze.com/shows/44933/severance").links().keys.toList(),
        )
    }

    @Test fun booksLinkToGoodreadsAndHardcover() {
        val links = Work("ol-1", Kind.BOOK, "El día de la Trilla", link = "https://openlibrary.org/works/OL1W").links()
        assertEquals(listOf("Open Library", "Goodreads", "Hardcover"), links.keys.toList())
        assertEquals("https://hardcover.app/search?q=El+d%C3%ADa+de+la+Trilla", links["Hardcover"])
    }

    @Test fun acrossCategories() {
        val games = listOf(GameItem(OwnedGame(620, "Portal 2"), StoreInfo(620, 1, tagIds = listOf(1)), null, null,
            status = PlayStatus.FINISHED, rating = 9.0))
        val discovery = Discovery(save(save(Shelf(), Entry(movie)), Entry(movie.copy(key = "tmdbmovie-2", minutes = 90))),
            games, mapOf(1 to "Sci-Fi"))
        val pick = discovery.recommend("Quiero ver ciencia ficción en dos horas").single()
        assertTrue(pick.reason.contains("Portal 2"))
        assertEquals(90, pick.work.minutes)
        assertTrue(discovery.recommend("Quiero leer").isEmpty())
    }

    private val calls = CopyOnWriteArrayList<Request>()
    private fun fake(reply: (Request) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        calls += request
        val body = reply(request)
        Response.Builder().code(200).message("OK").request(request).protocol(Protocol.HTTP_1_1)
            .body(body.toResponseBody()).build()
    }.build()

    private val router = SourceConfig(
        aiUrl = "https://openrouter.ai/api/v1/chat/completions",
        aiModel = "openrouter/free",
        aiSources = setOf("steam"),
    )
    private val guide = Lookup(query = "Aventura", analyze = true, candidates = listOf("Portal 2"))

    @Test fun freeRouterRetriesTruncatedReviewOnceWithoutExposingReasoning() = runBlocking {
        val requests = mutableListOf<String>()
        val client = fake { request ->
            if (request.url.host != "openrouter.ai") {
                """{"response":{"reviews":[{"review":"Excelente","language":"spanish"}]}}"""
            } else {
                requests += okio.Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
                if (requests.size == 1) {
                    """{"choices":[{"finish_reason":"length","message":{"content":"partial","reasoning":"private"}}]}"""
                } else """{"choices":[{"finish_reason":"stop","message":{"content":"Muy buen juego [1]"}}]}"""
            }
        }
        val result = Sources(client, router).lookup(Lookup(work = game, analyze = true))
        assertTrue(result.analysis!!.endsWith("Muy buen juego [1]"))
        assertEquals(1, result.reviews.single().citation)
        assertTrue(result.warnings.isEmpty())
        assertEquals(2, requests.size)
        assertTrue(
            requests.all {
                it.contains("openrouter/free") && it.contains("Excelente") &&
                    !it.contains("partial") && !it.contains("private")
            },
        )
        val bodies = requests.map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf(4096, 8192), bodies.map { it.getValue("max_tokens").jsonPrimitive.int })
        assertTrue(bodies.all { it.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content == "none" })
        assertEquals(4, calls.size) // Two review languages, two completions.
    }

    @Test fun freeRouterStopsAfterTwoUnusableAnswers() = runBlocking {
        val result = Sources(
            fake {
                if (calls.size == 1) """{"choices":[{"message":{"content":null,"reasoning":"private"}}]}"""
                else """{"choices":[{"finish_reason":"length","message":{"content":"not complete"}}]}"""
            },
            router,
        ).lookup(guide)
        assertNull(result.analysis)
        assertTrue(result.warnings.single().contains("límite de tokens"))
        assertEquals(2, calls.size)
    }

    @Test fun freeRouterRecoversFromStalledOrEmptyResponsesAndProviderOutages() = runBlocking {
        for (failure in listOf("timeout", "empty", "unavailable")) {
            calls.clear()
            val result = Sources(
                fake {
                    if (calls.size > 1) """{"choices":[{"message":{"content":"Portal 2"}}]}"""
                    else when (failure) {
                        "timeout" -> throw java.net.SocketTimeoutException()
                        "empty" -> "  "
                        else -> """{"error":{"code":503}}"""
                    }
                },
                router,
            ).lookup(guide)
            assertEquals("Portal 2", result.analysis)
            assertEquals(2, calls.size)
        }
    }

    @Test fun freeRouterDoesNotRetryQuotaOrModerationErrors() = runBlocking {
        for (error in listOf(
            """{"error":{"code":429,"message":"sensitive"}}""",
            """{"choices":[{"error":{"code":401}}]}""",
            """{"choices":[{"finish_reason":"content_filter","message":{"content":null}}]}""",
        )) {
            calls.clear()
            val result = Sources(fake { error }, router).lookup(guide)
            assertNull(result.analysis)
            assertFalse(result.warnings.single().contains("sensitive"))
            assertEquals(1, calls.size)
        }
    }

    @Test fun customModelKeepsItsOwnReasoningAndTokenBudgetWithoutRetrying() = runBlocking {
        val local = router.copy(aiUrl = "http://localhost/v1/chat/completions", aiModel = "local", reasoning = "none")
        val result = Sources(fake { """{"choices":[{"finish_reason":"length","message":{"content":null}}]}""" }, local)
            .lookup(guide)
        assertNull(result.analysis)
        val request = okio.Buffer().apply { calls.single().body!!.writeTo(this) }.readUtf8()
        val body = Json.parseToJsonElement(request).jsonObject
        assertEquals("none", body.getValue("reasoning_effort").jsonPrimitive.content)
        assertEquals(1800, body.getValue("max_tokens").jsonPrimitive.int)
    }

    @Test fun publicFactsSurviveRestartButExpireAndNeverCopyWorkText() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("shelf-public-facts").toFile()
        try {
            var now = 1_000L
            val client = fake {
                when (it.url.host) {
                    "openlibrary.org" -> if (it.url.encodedPath == "/search.json")
                        """{"docs":[{"key":"/works/OL893414W","title":"Dune","ratings_average":4.3,"ratings_count":450}]}"""
                    else """{"summary":{"average":4.4,"count":456}}"""
                    "es.wikipedia.org" -> """{"query":{"pages":{"42":{"pageprops":{"wikibase_item":"Q1"}}}}}"""
                    "www.wikidata.org" -> """{"entities":{"Q1":{"claims":{"P345":[{"mainsnak":{"datavalue":{"value":"tt1160419"}}}]}}}}"""
                    else -> error("Unexpected catalog")
                }
            }
            fun restart() = Sources(client, clock = { now }, catalog = CatalogCache(CacheStore(dir, Json)) { now })
            val source = restart()
            val found = source.lookup(Lookup("Dune", Kind.BOOK)).matches.single()
            assertEquals(4.3, source.lookup(Lookup(work = found)).scores.single().value, 0.01)
            assertEquals("the rating came with the search; only the description is missing", 2, calls.size)
            val wiki = Work("wiki-42", Kind.MOVIE, "Personal title")
            assertEquals("tt1160419", source.lookup(Lookup(work = wiki)).matches.single().imdb)
            val cold = restart()
            assertEquals(4.3, cold.lookup(Lookup(work = book)).scores.single().value, 0.01)
            assertEquals("tt1160419", cold.lookup(Lookup(work = wiki.copy(title = "Other"))).matches.single().imdb)
            assertEquals(4, calls.size)
            assertFalse(dir.resolve("catalog-facts.json").readText().contains("Personal title"))
            now += 86_400_001
            assertEquals(4.4, cold.lookup(Lookup(work = book)).scores.single().value, 0.01)
            assertEquals(6, calls.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun booksSavedWithoutADescriptionGetTheirEditionsOrTheWorks() = runBlocking {
        val edition = book.copy(link = "https://openlibrary.org/books/OL7M")
        var ownText = ""
        val client = fake {
            when (it.url.encodedPath) {
                "/books/OL7M.json" -> """{"works":[{"key":"/works/OL893414W"}],"description":"$ownText"}"""
                "/works/OL893414W.json" -> """{"type":{"key":"/type/redirect"},"location":"/works/OL2W"}"""
                "/works/OL2W.json" -> """{"description":{"type":"/type/text","value":"**Arrakis**, the [desert](https://example.org) planet.\r\n\r\n---\r\n\r\nPaul.\r\n\r\n([source][1])\r\n\r\n  [1]: https://example.org/a\r\n\r\n---\r\n\r\nAlso contained in:\r\n\r\n- [Omnibus](https://example.org/b)"}}"""
                else -> """{"summary":{}}"""
            }
        }
        suspend fun describe(work: Work) = Sources(client).lookup(Lookup(work = work)).also { assertEquals(emptyList<String>(), it.warnings) }
            .matches.single().description
        assertEquals("Arrakis, the desert planet. Paul.", describe(edition))
        ownText = "El planeta desierto."
        assertEquals("El planeta desierto.", describe(edition))
        calls.clear()
        assertEquals("Mine", describe(edition.copy(description = "Mine")))
        assertTrue(calls.single().url.encodedPath.endsWith("/ratings.json"))
    }

    @Test fun titlesWithoutASpanishOverviewShowTheEnglishOne() = runBlocking {
        val client = fake { """{"overview":"","translations":{"translations":[{"iso_639_1":"fr","data":{"overview":"Non"}},
            {"iso_639_1":"en","data":{"overview":"A desert planet"}}]}}""" }
        suspend fun describe(work: Work) = Sources(client, SourceConfig(tmdb = "fake")).lookup(Lookup(work = work)).matches.single().description
        assertEquals("A desert planet", describe(movie))
        assertEquals("Un planeta desierto", describe(movie.copy(description = "Un planeta desierto")))
    }

    @Test fun parallelRequestsShareCacheAndAnalysisRequiresExplicitConsent() = runBlocking {
        val client = fake {
            when (it.url.host) {
                "api.steampowered.com" -> """{"response":{"reviews":[
                    {"language":"spanish","review":"Excelente","voted_up":true,"author":{"playtime_at_review":300}},
                    {"review":"[spoiler]secret","language":"spanish"}]}}"""
                "localhost" -> {
                    val body = okio.Buffer().apply { it.body!!.writeTo(this) }.readUtf8()
                    assertFalse(body.contains("secret"))
                    assertTrue(body.contains("Excelente"))
                    """{"choices":[{"message":{"content":"Análisis [1]"}}]}"""
                }
                else -> error("unknown host")
            }
        }
        val sources = Sources(client, SourceConfig(aiUrl = "http://localhost/v1/chat/completions",
            aiModel = "test", aiSources = setOf("steam")))
        val results = List(8) { async { sources.lookup(Lookup(work = game)) } }.awaitAll()
        assertEquals(2, calls.size)
        val reviews = results.first().reviews
        assertEquals(5, Filters().filter(reviews).single().hours)
        assertEquals(2, Filters(spoilers = true).filter(reviews).size)
        assertEquals(1, Filters(opinion = "good").filter(reviews).size)
        assertEquals(0, Filters(language = "en").filter(reviews).size)
        assertTrue(sources.lookup(Lookup(work = game, analyze = true)).analysis!!.contains("Análisis"))
        assertEquals(3, calls.size)
    }

    @Test fun bothLanguagesAreShownAndSummarizedEvenWithManySpanishReviews() = runBlocking {
        val client = fake {
            when {
                it.url.host == "localhost" -> {
                    val body = okio.Buffer().apply { it.body!!.writeTo(this) }.readUtf8()
                    assertTrue(body.contains("Great cast"))
                    assertTrue(body.contains("Muy buena"))
                    """{"choices":[{"message":{"content":"Análisis [1, 2]"}}]}"""
                }
                it.url.queryParameter("language") == "en-US" ->
                    """{"results":[{"content":"Great cast"},{"content":"Muy buena 1"}]}"""
                else -> {
                    val rows = (1..20).joinToString(",") { n -> """{"content":"Muy buena $n"}""" }
                    """{"reviews":{"results":[$rows]}}"""
                }
            }
        }
        val source = Sources(client, SourceConfig(tmdb = "fake", aiUrl = "http://localhost/v1/chat/completions",
            aiModel = "test", aiSources = setOf("tmdb")))
        val result = source.lookup(Lookup(work = movie, analyze = true))
        assertEquals(21, result.reviews.size)
        assertEquals(20, Filters(language = "es").filter(result.reviews).size)
        assertEquals("Great cast", Filters(language = "en").filter(result.reviews).single().text)
        assertEquals(listOf("es", "en"), Filters().filter(result.reviews).take(2).map { it.language })
        assertEquals(18, result.reviews.count { it.citation != null })
        assertEquals(2, result.reviews.single { it.language == "en" }.citation)
    }

    @Test fun englishReviewsSurviveAnUnavailableSpanishEndpoint() = runBlocking {
        val client = fake {
            if (it.url.queryParameter("language") == "en-US") """{"results":[{"content":"Excellent"}]}""" else "invalid"
        }
        val result = Sources(client, SourceConfig(tmdb = "fake")).lookup(Lookup(work = movie))
        assertEquals("en", result.reviews.single().language)
        assertTrue(result.warnings.single().contains("TMDB ES"))
    }

    @Test fun aggregateScoresAndCommentsWithoutLosingPartialResults() = runBlocking {
        val client = fake {
            when (it.url.host) {
                "api.themoviedb.org" -> """{"runtime":155,"genres":[{"name":"Ciencia ficción"}],
                    "reviews":{"results":[{"content":"Una joya","url":"https://example.org/a","author_details":{"rating":9}}]}}"""
                "api.mdblist.com" -> """{"ratings":[{"source":"tomatoes","value":92},{"source":"letterboxd","value":4.3}],
                    "reviews":[{"quote":"Fantástica","url":"https://example.org/b"}]}"""
                "api.trakt.tv" -> when {
                    it.url.encodedPath.startsWith("/search") -> """[{"movie":{"ids":{"tmdb":438631,"trakt":1}}}]"""
                    it.url.encodedPath.endsWith("/ratings") -> """{"rating":8.4,"votes":15}"""
                    else -> """[{"id":7,"comment":"Great movie","likes":15,"user":{"username":"Ada"}}]"""
                }
                else -> error("unexpected")
            }
        }
        val result = Sources(client, SourceConfig("tmdb", "trakt", "mdb")).lookup(Lookup(work = movie))
        assertEquals(emptyList<String>(), result.warnings)
        assertEquals(3, result.reviews.size)
        assertEquals("Trakt", Filters().filter(result.reviews).first().source)
        assertEquals("und", result.reviews.single { it.source == "Trakt" }.language)
        assertEquals("Rotten Tomatoes", result.scores.single { it.critic }.source)
        assertEquals("Rotten Tomatoes", result.matches.single().criticScore?.source)
        assertEquals(5, result.scores.single { it.source == "Letterboxd" }.scale)
        assertTrue(calls.filter { it.url.host != "api.themoviedb.org" }.all { it.header("Authorization") == null })
        val partial = Sources(fake { "bad" }, SourceConfig(tmdb = "x")).lookup(Lookup(work = movie.copy(score = Score("TMDB", 8.0, 10))))
        assertTrue(partial.warnings.isNotEmpty())
        assertEquals(8.0, partial.scores.single().value, .01)
    }

    @Test fun existingTelevisionEntryCanUseNewProviderWithoutGuessingByTitle() = runBlocking {
        val series = Work("maze-179", Kind.SERIES, "The Wire", imdb = "tt0306414", minutes = 60)
        val client = fake {
            when (it.url.encodedPath) {
                "/3/find/tt0306414" -> """{"tv_results":[{"id":1438}]}"""
                "/3/tv/1438/reviews" -> """{"results":[]}"""
                "/3/tv/1438" -> """{"reviews":{"results":[{"content":"Excelente"}]}}"""
                else -> error("Unexpected lookup")
            }
        }
        val result = Sources(client, SourceConfig(tmdb = "test")).lookup(Lookup(work = series))
        assertEquals("Excelente", result.reviews.single().text)
        assertEquals(series, result.matches.single())
    }

    @Test fun distinguishesCriticsAndCommunityWhenMakingSuggestions() {
        val audience = movie.copy(score = Score("TMDB", 9.0, 10))
        val critics = movie.copy(key = "tmdbmovie-1", criticScore = Score("Metacritic", 81.0, 100, critic = true))
        val discovery = Discovery(save(save(Shelf(), Entry(audience)), Entry(critics)), emptyList(), emptyMap())
        assertEquals(critics, discovery.recommend("película con buenas críticas").single().work)
        assertEquals(audience, discovery.recommend("película bien valorada").single().work)
    }

    @Test fun seriesDurationFilterChecksRemainingWatchTime() {
        val shortMovie = movie.copy(key = "tmdbmovie-1", minutes = 95)
        val longSeries = Work("maze-10", Kind.SERIES, "Long Show", 2020, minutes = 45, total = 10)
        val almostDoneSeries = Work("maze-11", Kind.SERIES, "Almost Done", 2020, minutes = 45, total = 10)
        var shelf = Shelf()
        shelf = save(shelf, Entry(shortMovie))
        shelf = save(shelf, Entry(longSeries, stage = Stage.PENDING, progress = 0))
        shelf = save(shelf, Entry(almostDoneSeries, stage = Stage.ACTIVE, progress = 8)) // 2 * 45 = 90 min left
        val discovery = Discovery(shelf, emptyList(), emptyMap())
        val picks = discovery.recommend("ver algo en dos horas").map { it.work.key }.toSet()
        assertTrue(shortMovie.key in picks)
        assertTrue(almostDoneSeries.key in picks)
        assertFalse(longSeries.key in picks)
    }

    @Test fun nonOverlappingShelfEditsSucceedWhileConflictingTargetEditsFail() {
        val bookA = manual(Kind.BOOK, "Dune", "1965", "")
        val bookB = manual(Kind.BOOK, "Foundation", "1951", "")
        val initial = Shelf()
        val afterA = initial.apply(Change(Operation.SAVE, bookA.key, Entry(bookA, notes = "first"), revision = 0), emptySet(), 100L)
        // Different work edited against base revision 0 succeeds.
        val afterB = afterA.apply(Change(Operation.SAVE, bookB.key, Entry(bookB, notes = "second"), revision = 0), emptySet(), 200L)
        assertEquals(2, afterB.entries.size)
        // Editing bookA again against stale revision 0 fails because bookA changed at revision 1.
        val conflict = runCatching {
            afterB.apply(Change(Operation.SAVE, bookA.key, Entry(bookA, notes = "stale"), revision = 0), emptySet(), 300L)
        }.exceptionOrNull()
        assertTrue(conflict is IllegalArgumentException)
        // Content-fingerprinted etag distinguishes edits even if revision/timestamp were identical.
        val modifiedCopy = afterB.copy(entries = afterB.entries + (bookA.key to Entry(bookA, notes = "different")))
        assertFalse(afterB.etag == modifiedCopy.etag)
    }

    @Test fun wholeWordKindMatchingAvoidsFalseSubstringsAndIncludesOwnedGamesForPlayIntent() {
        val yearbook = manual(Kind.MOVIE, "Yearbook Film", "2020", "Drama")
        val hungerGames = manual(Kind.MOVIE, "The Hunger Games", "2012", "Action")
        val ownedPortal = GameItem(
            game = OwnedGame(appId = 620, name = "Portal 2", playtimeForever = 0),
            store = StoreInfo(appId = 620, fetchedAt = 1L, found = true, tagIds = listOf(19)),
            proton = null,
            hltb = null,
        )
        val shelf = save(save(Shelf(), Entry(yearbook)), Entry(hungerGames))
        val discovery = Discovery(shelf, listOf(ownedPortal), mapOf(19 to "Sci-Fi"))
        // "yearbook" must NOT trigger BOOK kind filter, and "hunger games" must match the movie instead of forcing Kind.GAME.
        assertTrue(discovery.recommend("yearbook").any { it.work.key == yearbook.key })
        assertTrue(discovery.recommend("hunger games").any { it.work.key == hungerGames.key })
        assertTrue(discovery.home("hunger games", null, MediaLocale.EN).flatMap { it.picks }.any { it.work.key == hungerGames.key })
        // "play something" widens home() to include owned games even when saved media exists.
        val playGroups = discovery.home("play something", null, MediaLocale.EN)
        assertTrue(playGroups.flatMap { it.picks }.any { it.work.gameId == 620 })
    }

    @Test fun bookAndGameCredentials() = runBlocking {
        val client = fake {
            when (it.url.host) {
                "api.hardcover.app" -> """{"data":{"editions":[{"book":{"slug":"dune","rating":4.2,
                  "user_books":[{"review_raw":"Great world","rating":4.5,"review_has_spoilers":true}]}}]}}"""
                "api.igdb.com" -> """[{"game":{"aggregated_rating":91.3,"aggregated_rating_count":7}}]"""
                "id.twitch.tv" -> """{"access_token":"sample","expires_in":86400}"""
                else -> "{}"
            }
        }
        val sources = Sources(client, SourceConfig(hardcover = "token", twitchId = "test", twitchSecret = "secret"))
        assertTrue(sources.lookup(Lookup(work = book)).reviews.single().spoiler)
        assertEquals(7, sources.lookup(Lookup(work = game)).scores.single().votes)
        assertEquals("Bearer sample", calls.first { it.url.host == "api.igdb.com" }.header("Authorization"))
    }

    @Test fun textNormalizerAndPlainTextMatchOriginalRegexSemantics() {
        val oldTrademarks = Regex("[™®©]")
        val oldNonAlphaNum = Regex("[^\\p{L}\\p{N}]+")
        val oldSpaces = Regex("\\s+")
        val oldAccents = Regex("\\p{M}+")
        fun refNormalize(s: String): String = s
            .lowercase(java.util.Locale.ROOT)
            .replace(oldTrademarks, "")
            .replace("&", " and ")
            .replace(oldNonAlphaNum, " ")
            .replace(oldSpaces, " ")
            .trim()
        fun refPlain(s: String): String = refNormalize(
            java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(oldAccents, ""),
        )

        val corpus = listOf(
            "",
            "   ",
            "&",
            "&&",
            "D&D",
            "a & b",
            "BioShock™2",
            "Half-Life® 2: Episode One©",
            "a™&b",
            "a ™b",
            "123_abc---def",
            "Ciencia ficción · Acción & Fantasía!",
            "İstanbul İa café naïve résumé",
            "日本語 Ⅰ ² test",
            "🚀 Space & Time — 2077!",
        )
        for (sample in corpus) {
            assertEquals("normalize mismatch for '$sample'", refNormalize(sample), dev.steamshelf.model.TextNormalizer.normalize(sample))
            assertEquals("plainText mismatch for '$sample'", refPlain(sample), plainText(sample))
        }
    }

    @Test fun topicsMatcherMatchesOriginal18ThemeRegexesAndHandlesBoundaryCases() {
        val refThemes = mapOf(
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
        ).mapValues { Regex(it.value) }
        // A term starts a word when the code point before it is not a letter, digit or '_'. Spelled out instead of
        // \b, whose meaning differs between JDK 17, JDK 19+ (ASCII-only, so GraalVM 25) and Android.
        fun startsWord(text: String, at: Int) =
            at == 0 || text.codePointBefore(at).let { it != '_'.code && !Character.isLetterOrDigit(it) }
        fun Regex.matchesWordIn(text: String) = (0 until text.length).any { startsWord(text, it) && matchesAt(text, it) }

        val samples = listOf(
            "",
            "sci fi",
            "science fiction space opera",
            "cyberpunk dystopia",
            "futuristic detective noir thriller",
            "myscience 2drama _drama nonhorror",
            "πdrama",
            "—drama",
            "\uD835\uDC1Adrama",
            "ciencia ficcion ciberpunk fantasia hechiceria accion aventura",
            "interstellar music comedy romance anime animation",
            "survival strategy historical crime mystery horror",
            "plain ordinary everyday words without matching terms",
        )
        for (sample in samples) {
            val expected = refThemes.filterValues { it.matchesWordIn(sample) }.keys
            assertEquals("topics mismatch for '$sample'", expected, topics(sample))
        }

        // Cross-field multi-word theme ("Science" + "Fiction" across adjacent genres) must still match Ciencia ficción.
        val crossField = Work("tmdbmovie-99", Kind.MOVIE, "Untitled", genres = listOf("Science", "Fiction"))
        val d = Discovery(save(Shelf(), Entry(crossField, stage = Stage.DONE, rating = 9.0)), emptyList(), emptyMap())
        assertTrue("Ciencia ficción" in d.weights)
    }

    @Test fun discoveryTagCacheInvalidatesWhenWorkContentChangesAndIndexedFavoritesMatchLinearScan() {
        val key = "tmdbmovie-777"
        val v1 = Work(key, Kind.MOVIE, "Alpha", description = "A classic horror story in a haunted house.")
        val v2 = Work(key, Kind.MOVIE, "Alpha", description = "A romantic comedy full of humor and music.")

        val d1 = Discovery(save(Shelf(), Entry(v1, stage = Stage.DONE, rating = 9.0)), emptyList(), emptyMap())
        assertTrue("Terror" in d1.weights)
        assertFalse("Comedia" in d1.weights)

        val d2 = Discovery(save(Shelf(), Entry(v2, stage = Stage.DONE, rating = 9.0)), emptyList(), emptyMap())
        assertTrue("Comedia" in d2.weights)
        assertTrue("Música" in d2.weights)
        assertFalse("Terror" in d2.weights)

        // Indexed favoritesByTag must pick the highest-rated cross-kind favorite, skipping same-kind favorites.
        val favMovie = Work("tmdbmovie-1", Kind.MOVIE, "Top Sci-Fi Movie", genres = listOf("Sci-Fi"))
        val favBook = Work("ol-OL1W", Kind.BOOK, "Top Sci-Fi Book", genres = listOf("Sci-Fi"))
        val candMovie = Work("tmdbmovie-2", Kind.MOVIE, "Candidate Movie", genres = listOf("Sci-Fi"))
        val candGame = Work("steam-42", Kind.GAME, "Candidate Game", genres = listOf("Sci-Fi"))
        var shelf = Shelf()
        shelf = save(shelf, Entry(favMovie, stage = Stage.DONE, rating = 10.0))
        shelf = save(shelf, Entry(favBook, stage = Stage.DONE, rating = 9.0))
        val d3 = Discovery(shelf, emptyList(), emptyMap())

        // For a MOVIE candidate, must skip favMovie (same kind) and link to favBook.
        val moviePick = d3.pick(candMovie, MediaLocale.EN)
        assertTrue(moviePick.reason.contains("Top Sci-Fi Book"))
        // For a GAME candidate, must link to the highest-rated favorite (favMovie).
        val gamePick = d3.pick(candGame, MediaLocale.EN)
        assertTrue(gamePick.reason.contains("Top Sci-Fi Movie"))
    }

    @Test fun localModelWithSyntheticOpinions() {
        val model = System.getenv("OMNISHELF_TEST_MODEL")
        assumeTrue(!model.isNullOrBlank())
        runBlocking {
            val api = Sources(OkHttpClient(), SourceConfig(reasoning = "none", aiUrl = "http://127.0.0.1:11434/v1/chat/completions", aiModel = model))
            val sample = listOf(
                Review("Demo", "Me encanta la banda sonora pero la historia avanza muy lentamente.", "https://example.org/1"),
                Review("Demo", "Buena música. Agradezco su ritmo pausado para relajarme.", "https://example.org/2"),
            )
            val response = Opinions(api, System::currentTimeMillis).analyze(movie.copy(title = "Ejemplo"), sample, listOf("Música"))
            println(response)
            assertTrue(response.length > 70)
            val guide = api.lookup(Lookup(query = "Quiero ver una película de ciencia ficción", analyze = true,
                candidates = listOf("Horizonte azul · Película · Ciencia ficción", "Viaje · Libro · Historia")))
            println(guide.analysis)
            assertTrue(guide.analysis.orEmpty().contains("Horizonte", ignoreCase = true))
        }
    }

    @Test fun livePublicCatalogs() {
        assumeTrue(System.getenv("OMNISHELF_LIVE_TEST") == "1")
        runBlocking {
            val api = Sources(OkHttpClient())
            for ((kind, title) in mapOf(Kind.GAME to "Portal 2", Kind.ANIME to "Frieren", Kind.BOOK to "Dune",
                Kind.SERIES to "The Wire", Kind.MOVIE to "Dune")) {
                val hits = api.lookup(Lookup(title, kind))
                val first = hits.matches.firstOrNull()
                println("$kind · ${hits.matches.size} hits · ${hits.warnings} · ${first?.title}")
                requireNotNull(first).validate()
                val details = api.lookup(Lookup(work = first))
                println("$kind · ${details.reviews.size} reviews · ${details.scores.size} scores · ${details.warnings}")
                println("Languages: ${reviewLanguages(details.reviews)}")
                if (kind == Kind.GAME) assertEquals(setOf("es", "en"), details.reviews.map { it.language }.toSet())
                if (kind in setOf(Kind.GAME, Kind.ANIME)) assertTrue(details.reviews.isNotEmpty())
            }
        }
    }
}
