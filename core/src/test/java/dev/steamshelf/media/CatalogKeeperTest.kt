package dev.steamshelf.media

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.data.*
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.steam.SteamApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

class CatalogKeeperTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var now = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
    private val calls = CopyOnWriteArrayList<HttpUrl>()
    @After fun stop() = scope.cancel()

    private fun client(answer: (HttpUrl) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        calls += chain.request().url
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(answer(chain.request().url).toResponseBody()).build()
    }.build()

    private fun sources(config: SourceConfig = SourceConfig(), answer: (HttpUrl) -> String) = Sources(client(answer), config, clock = { now })

    private suspend fun repository(): LibraryRepository {
        val http = client { throw IOException("offline") }
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("s${System.nanoTime()}.preferences_pb") }, testJson)
        return LibraryRepository(SteamApi(http, testJson), ProtonDbApi(http, testJson), HltbApi(http, testJson),
            CacheStore(tmp.newFolder(), testJson), settings, scope, { now }).also { it.awaitLoaded() }
    }

    private suspend fun LibraryRepository.save(entry: Entry) = changeShelf(Change(Operation.SAVE, entry.work.key, entry, revision = shelf.value.revision))

    private fun maze(status: String, vararg episodes: Triple<Int, Int, String>) = """{"id":1,"name":"Show","status":"$status","averageRuntime":50,"_embedded":{"episodes":[${
        episodes.joinToString(",") { (season, number, date) -> """{"season":$season,"number":$number,"type":"regular","airstamp":"${date}T20:00:00+00:00"}""" }}]}}"""
    private val show = Work("maze-1", Kind.SERIES, "Show")

    @Test fun tvmazeSaysWhatIsOutAndWhatComesNext() = runBlocking {
        val airing = sources { maze("Running", Triple(1, 1, "2025-01-01"), Triple(1, 2, "2025-01-08"), Triple(2, 1, "2026-12-20"), Triple(2, 2, "2026-12-27"), Triple(2, 3, "2027-01-03")) }
        val work = airing.length(show)!!
        assertEquals(listOf(2, 1), work.seasons)
        assertEquals(listOf(50, 3, true, now), listOf(work.minutes, work.total, work.ongoing, work.checked))
        assertEquals(NextEpisode(2, 2, Instant.parse("2026-12-27T20:00:00Z").toEpochMilli()), work.next)
        work.validate()
        val byYear = sources { maze("Ended", Triple(2021, 1, "2021-01-01"), Triple(2022, 1, "2022-01-01")) }.length(show)!!
        assertEquals("seasons numbered by year aren't thousands of seasons", emptyList<Int>() to 2, byYear.seasons to byYear.total)
    }

    @Test fun tmdbCountsOnlyTheEpisodesOutInTheSeasonOnAir() = runBlocking {
        val tmdb = Work("tmdbtv-9", Kind.SERIES, "Show")
        val answer = """{"status":"Returning Series","episode_run_time":[],"seasons":[{"season_number":0,"episode_count":5},{"season_number":1,"episode_count":9},{"season_number":2,"episode_count":10},{"season_number":3,"episode_count":8}],
            "last_episode_to_air":{"season_number":2,"episode_number":4,"runtime":48},"next_episode_to_air":{"season_number":2,"episode_number":5,"air_date":"2026-12-25"}}"""
        val work = sources(SourceConfig(tmdb = "token")) { answer }.length(tmdb)!!
        assertEquals(listOf(9, 4), work.seasons)
        assertEquals(listOf(48, 13), listOf(work.minutes, work.total))
        assertEquals(2 to 5, work.next!!.let { it.season to it.episode })
        assertNull("without a key it can't be asked", sources { answer }.length(tmdb))
    }

    @Test fun animeOnAirCountsUpToTheEpisodeBeforeTheNext() = runBlocking {
        val source = sources { url -> if (url.host == "graphql.anilist.co") """{"data":{"Media":{"nextAiringEpisode":{"episode":7,"airingAt":1798293600}}}}"""
            else """{"data":{"id":"5","attributes":{"status":"current","episodeCount":13,"episodeLength":24}},"included":[{"type":"mappings","attributes":{"externalSite":"myanimelist/anime","externalId":"77"}}]}""" }
        val work = source.length(Work("kitsu-5", Kind.ANIME, "Anime"))!!
        assertEquals(listOf(13, 6, 24), listOf(work.total, work.available, work.minutes))
        val entry = Entry(work, Stage.ACTIVE, 6)
        assertTrue(entry.caughtUp)
        assertEquals(0, dev.steamshelf.shelf.ShelfItem.of(entry).minutesLeft)
    }

    @Test fun savedTitlesAreFilledInOnceAndFollowedShowsDaily() = runBlocking {
        val repo = repository()
        repo.save(Entry(show, Stage.ACTIVE, 1))
        repo.save(Entry(Work("manual-00000000-0000-0000-0000-000000000000", Kind.BOOK, "Mine")))
        val source = sources { maze("Running", Triple(1, 1, "2025-01-01"), Triple(1, 2, "2025-01-08"), Triple(1, 3, "2026-12-24")) }
        val keeper = CatalogKeeper(repo, source, { now }, pauseMs = 0)
        keeper.refresh()
        assertEquals(listOf(2), repo.shelf.value.entries.getValue("maze-1").work.seasons)
        assertEquals(1, calls.size)
        keeper.refresh()
        assertEquals("nothing new to ask", 1, calls.size)
        now += 2 * 24 * 3_600_000L
        keeper.refresh()
        assertEquals("the episode that aired since is there", listOf(3), repo.shelf.value.entries.getValue("maze-1").work.seasons)
        assertEquals(1, repo.shelf.value.history.count { it.kind == Kind.SERIES })
    }

    @Test fun aCatalogThatIsDownIsLeftAloneForAWhile() = runBlocking {
        val repo = repository()
        repo.save(Entry(show, Stage.ACTIVE, 1))
        val keeper = CatalogKeeper(repo, sources { throw IOException("down") }, { now }, pauseMs = 0)
        repeat(3) { keeper.refresh() }
        assertEquals(1, calls.size)
        now += CatalogKeeper.RETRY_MS + 1
        keeper.refresh()
        assertEquals(2, calls.size)
    }

    @Test fun finishingAVolumeSuggestsTheNextUntilItIsDismissed() = runBlocking {
        fun volume(id: Int) = Work("ol-OL${id}W", Kind.BOOK, "Volume $id", 2000 + id, total = 100)
        val saga = Related(Relation.SAGA, "Mistborn", (1..3).map(::volume), (1..3).associate { "ol-OL${it}W" to "$it" })
        var asked = 0
        val source = object : MediaProvider {
            override suspend fun lookup(input: Lookup) = Results()
            override suspend fun saga(work: Work): Related { asked++; return saga }
        }
        val repo = repository()
        val keeper = CatalogKeeper(repo, source, { now }, pauseMs = 0)
        repo.save(Entry(volume(1), Stage.DONE))
        keeper.refresh()
        assertEquals(listOf("Volume 2", "Mistborn", 1, 3), repo.shelf.value.upNext.single().let { listOf(it.work.title, it.saga, it.done, it.total) })
        repo.save(Entry(volume(2), Stage.DONE))
        assertTrue("saving it takes the suggestion away", repo.shelf.value.upNext.isEmpty())
        keeper.refresh()
        assertEquals("Volume 3", repo.shelf.value.upNext.single().work.title)
        assertEquals("the saga is remembered", 1, asked)
        repo.changeShelf(Change(Operation.DISMISS, "ol-OL3W", revision = repo.shelf.value.revision))
        keeper.refresh()
        assertTrue(repo.shelf.value.upNext.isEmpty())
    }

    @Test fun anImportSavesNothingUntilItIsConfirmed() = runBlocking {
        val repo = repository()
        val csv = "Date,Name,Year,Letterboxd URI,Rating\n1,Dune,2021,u,4.5\n1,Heat,1995,u,4\n1,Home video,2001,u,3\n"
        var fail = true
        val source = object : MediaProvider {
            override suspend fun lookup(input: Lookup) = Results()
            override suspend fun match(rows: List<HistoryRow>): List<HistoryMatch> {
                if (fail) throw IOException("down")
                return rows.map { when (it.title) {
                    "Dune" -> HistoryMatch(Work("wiki-1", Kind.MOVIE, "Dune", 2021), true)
                    "Heat" -> HistoryMatch(Work("wiki-2", Kind.MOVIE, "Heat (?)", 1996), false)
                    else -> HistoryMatch()
                } }
            }
        }
        val importer = HistoryImporter(repo, source, CacheStore(tmp.newFolder(), testJson), scope, pauseMs = 1)
        suspend fun phase(phase: ImportPhase) = withTimeout(10_000) { importer.job.first { it?.phase == phase }!! }
        importer.start(csv.toByteArray())
        phase(ImportPhase.PAUSED)
        fail = false
        importer.resume()
        val job = phase(ImportPhase.REVIEW)
        assertEquals(listOf(1, 1, 1), listOf(job.sure.size, job.unsure.size, job.missing.size))
        assertTrue(repo.shelf.value.entries.isEmpty())
        // The same film is already saved from TMDB.
        repo.save(Entry(Work("tmdbmovie-438631", Kind.MOVIE, "Dune", 2021), Stage.DONE, notes = "Mine"))
        val done = importer.apply(ImportChoice(job.id, accept = emptySet(), addMissing = true))
        assertEquals(ImportPhase.DONE, done.phase)
        val saved = repo.shelf.value.entries
        assertEquals(9.0, saved.getValue("tmdbmovie-438631").rating!!, .0)
        assertEquals("Mine", saved.getValue("tmdbmovie-438631").notes)
        assertFalse("wiki-1" in saved)
        assertEquals("the rejected match and the unknown one are added by hand", setOf("Heat", "Home video"),
            saved.values.filter { it.work.key.startsWith("manual-") }.map { it.work.title }.toSet())
        assertTrue(runCatching { importer.apply(ImportChoice(job.id)) }.isFailure)
    }

    /** Real catalogs: OMNISHELF_LIVE_TEST=1. */
    @Test fun live() = runBlocking {
        assumeTrue(System.getenv("OMNISHELF_LIVE_TEST") == "1")
        val source = Sources(OkHttpClient())
        val severance = source.length(Work("maze-44933", Kind.SERIES, "Severance"))!!
        println("Severance ${severance.seasons} ongoing=${severance.ongoing} next=${severance.next} ${severance.minutes} min")
        println("One Piece " + source.length(Work("kitsu-12", Kind.ANIME, "One Piece"))!!.let { "${it.total} next=${it.next} ${it.minutes}" })
        val books = listOf(HistoryRow(0, Kind.BOOK, "The Name of the Wind", 2007, "Patrick Rothfuss", "9780756404741", total = 662),
            HistoryRow(1, Kind.BOOK, "Piranesi", 2020, "Susanna Clarke"), HistoryRow(2, Kind.BOOK, "La sombra del viento", 2001, "Carlos Ruiz Zafón"),
            HistoryRow(3, Kind.BOOK, "Zxqv no such book", 2001, "Nobody Atall"))
        source.match(books).forEach { println("BOOK ${it.sure} ${it.work?.key} ${it.work?.title} ${it.work?.by} ${it.work?.total}") }
        val films = listOf("The Dark Knight" to 2008, "Dune" to 2021, "Dune" to 1984, "Parasite" to 2019, "Spirited Away" to 2001, "Pan's Labyrinth" to 2006,
            "The Platform" to 2019, "Heat" to 1995, "It" to 2017, "Zxqv" to 2011).mapIndexed { i, (t, y) -> HistoryRow(i, Kind.MOVIE, t, y) }
        films.zip(source.match(films)) { row, it -> println("FILM ${row.title} (${row.year}) -> ${it.sure} ${it.work?.key} ${it.work?.title} ${it.work?.year}") }
        source.match(listOf(1, 5114, 21, 99999999).mapIndexed { i, id -> HistoryRow(i, Kind.ANIME, "x", malId = id) }).forEach { println("ANIME ${it.sure} ${it.work?.key} ${it.work?.title}") }
        for (work in listOf(Work("ol-OL8479867W", Kind.BOOK, "The Name of the Wind", 2007, "Patrick Rothfuss"),
            Work("ol-OL5738148W", Kind.BOOK, "The Final Empire", 2006, "Brandon Sanderson"))) {
            val saga = source.saga(work)
            println("SAGA ${work.title}: ${saga?.name} " + saga?.works?.map { "${saga.positions[it.key]} ${it.title} ${it.year}" } +
                " next=" + saga?.let { CatalogKeeper.nextOf(it, 2026) { w -> Stage.DONE.takeIf { w.key == work.key } } }?.work?.title)
        }
    }

    @Test fun aFailedAnswerDoesNotEraseWhatWasKnown() = runBlocking {
        val known = Work("kitsu-5", Kind.ANIME, "Anime", total = 12, ongoing = true, next = NextEpisode(1, 6, now + 1000))
        val source = sources { url -> if (url.host == "graphql.anilist.co") throw IOException("down")
            else """{"data":{"id":"5","attributes":{"status":"current","episodeCount":12,"episodeLength":24}},"included":[{"attributes":{"externalSite":"myanimelist/anime","externalId":"77"}}]}""" }
        assertEquals(known.next, source.length(known)!!.next)
        assertEquals(5, source.length(known)!!.available)
    }
}
