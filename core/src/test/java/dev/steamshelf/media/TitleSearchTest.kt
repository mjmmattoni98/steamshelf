package dev.steamshelf.media

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class TitleSearchTest {
    private val calls = CopyOnWriteArrayList<HttpUrl>()
    private fun catalog(tmdb: Boolean = false, response: (HttpUrl) -> String): Sources {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            calls += url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response(url).toResponseBody()).build()
        }.build()
        return Sources(client, if (tmdb) SourceConfig(tmdb = "fake") else SourceConfig())
    }

    @Test fun matchingEditionKeepsWorkIdAndRatingsButUsesItsOwnCoverAndIsbn() = runBlocking {
        val source = catalog {
            assertEquals("es", it.queryParameter("lang"))
            assertTrue("editions.title" in it.queryParameter("fields").orEmpty())
            """{"docs":[{"key":"/works/OL1W","title":"The Wind","cover_i":10,"ratings_average":4.3,
                "isbn":["9780000000000"],"editions":{"docs":[
                {"title":"The Wind","language":["eng"],"cover_i":11},
                {"title":"El viento","language":["spa"],"cover_i":12,"isbn":["9781234567890"],"number_of_pages":320}]}},
                {"key":"/works/OL2W","title":"Wind","cover_i":13}]}"""
        }
        val works = source.lookup(Lookup("El viento", Kind.BOOK)).matches
        val book = works.first()
        assertEquals("ol-OL1W", book.key)
        assertEquals("El viento", book.title)
        assertEquals("9781234567890", book.isbn)
        assertEquals(320, book.total)
        assertTrue(book.image!!.endsWith("/12-M.jpg"))
        assertEquals(4.3, book.score!!.value, .01)
        assertEquals("Wind", works[1].title)
        assertEquals(1, calls.size)
    }

    @Test fun exactOriginalWinsWhenOnlyEditionIsUnrelatedToTheQuery() = runBlocking {
        val source = catalog {
            """{"docs":[{"key":"/works/OL1W","title":"Foundation","cover_i":10,
                "editions":{"docs":[{"title":"Fundación","cover_i":11,"language":["spa"]}]}}]}"""
        }
        val book = source.lookup(Lookup("Foundation", Kind.BOOK)).matches.single()
        assertEquals("Foundation", book.title)
        assertTrue(book.image!!.endsWith("/10-M.jpg"))
    }

    @Test fun shortTitlesAreStillSearchable() = runBlocking {
        val source = catalog {
            assertEquals("It", it.queryParameter("title"))
            """{"docs":[{"key":"/works/OL1W","title":"It","cover_i":1,
                "editions":{"docs":[{"title":"It","language":["eng"]}]}}]}"""
        }
        assertTrue(source.lookup(Lookup("It", Kind.BOOK)).matches.single().image!!.endsWith("/1-M.jpg"))
    }

    @Test fun smallerPageStillIncludesEditionsAfterAnUpstreamTimeout() = runBlocking {
        val source = catalog {
            if (it.queryParameter("limit") == "10") throw java.net.SocketTimeoutException()
            assertTrue("editions.cover_i" in it.queryParameter("fields").orEmpty())
            """{"docs":[{"key":"/works/OL1W","title":"Dune",
                "editions":{"docs":[{"title":"Dune / Dune","language":["spa"],"cover_i":2}]}}]}"""
        }
        val book = source.lookup(Lookup("Dune", Kind.BOOK)).matches.single()
        assertEquals("Dune", book.title)
        assertTrue(book.image!!.endsWith("/2-M.jpg"))
        assertEquals(listOf("10", "4"), calls.map { it.queryParameter("limit") })
    }

    @Test fun tmdbUsesMatchingTitleArtworkAndSynopsisAndStillFetchesBothReviewLanguages() = runBlocking {
        val source = catalog(tmdb = true) { url ->
            val english = url.queryParameter("language") == "en-US"
            val lang = if (english) "en" else "es"
            val title = if (english) "The Departure" else "La partida"
            val reviews = """{"results":[{"content":"review $lang"}]}"""
            when {
                "/search/" in url.encodedPath -> """{"results":[{"id":7,"name":"$title","poster_path":"/$lang.jpg",
                    "overview":"$lang"},{"id":8,"name":"Other"}]}"""
                url.encodedPath.endsWith("/reviews") -> reviews
                else -> """{"overview":"details $lang","reviews":$reviews}"""
            }
        }
        for (kind in listOf(Kind.MOVIE, Kind.SERIES)) {
            for ((language, title) in listOf("en" to "The Departure", "es" to "La partida")) {
                val hits = source.lookup(Lookup(title, kind)).matches
                assertEquals(2, hits.size)
                val work = hits.first()
                assertEquals(title, work.title)
                assertTrue(work.image!!.endsWith("/$language.jpg"))
                val details = source.lookup(Lookup(work = work))
                assertEquals(title, details.matches.single().title)
                assertEquals("details $language", details.matches.single().description)
                assertEquals(setOf("es", "en"), details.reviews.map { it.language }.toSet())
            }
        }
    }

    @Test fun tmdbLanguageFailureKeepsOtherResults() = runBlocking {
        val source = catalog(tmdb = true) {
            if (it.queryParameter("language") == "es-ES") throw IOException("offline")
            """{"results":[{"id":9,"title":"The Wind"}]}"""
        }
        val result = source.lookup(Lookup("El viento", Kind.MOVIE))
        assertEquals("The Wind", result.matches.single().title)
        assertEquals(1, result.warnings.size)
    }

    @Test fun filmTranslationsHaveOneStableKeyAndDifferentTextEvenAfterDetailCaching() = runBlocking {
        val source = catalog { url ->
            when {
                url.host == "www.wikidata.org" -> """{"entities":{"Q42":{"claims":{}}}}"""
                url.queryParameter("pageids") != null -> """{"query":{"pages":{"42":{"pageprops":{"wikibase_item":"Q42"}}}}}"""
                url.host == "en.wikipedia.org" -> """{"query":{"pages":[{"pageid":99,"title":"The Godfather",
                    "terms":{"description":["1972 film"]},"pageprops":{"wikibase_item":"Q42"},"extract":"English",
                    "langlinks":[{"title":"El padrino (película)"}]}]}}"""
                else -> """{"query":{"pages":[{"pageid":42,"title":"El padrino (película)","extract":"Español",
                    "terms":{"description":["película de 1972"]},"pageprops":{"wikibase_item":"Q42"}}]}}"""
            }
        }
        for ((title, overview) in listOf("El padrino" to "Español", "The Godfather" to "English")) {
            val movie = source.lookup(Lookup(title, Kind.MOVIE)).matches.single()
            assertEquals("wiki-42", movie.key)
            assertEquals(title, movie.title)
            assertEquals(overview, source.lookup(Lookup(work = movie)).matches.single().description)
        }
    }

    @Test fun fallbackEnglishFilmNeverUsesAnotherWikisPageNumber() = runBlocking {
        val source = catalog { url ->
            when {
                url.host == "es.wikipedia.org" -> throw IOException("unavailable")
                url.queryParameter("pageids") != null -> """{"query":{"pages":{}}}"""
                else -> """{"query":{"pages":[{"pageid":3,"title":"A film","terms":{"description":["2024 film"]}}]}}"""
            }
        }
        val movie = source.lookup(Lookup("La película", Kind.MOVIE)).matches.single()
        movie.validate()
        assertEquals("wikien-3", movie.key)
        source.lookup(Lookup(work = movie))
        assertTrue(calls.any { it.host == "en.wikipedia.org" && it.queryParameter("pageids") == "3" })
    }

    @Test fun releaseAliasKeepsItsSpanishSynopsisAndUsesThePosterOfTheSameFilm() = runBlocking {
        val source = catalog { url ->
            if (url.host == "en.wikipedia.org") {
                """{"query":{"pages":[
                    {"pageid":10,"pageprops":{"wikibase_item":"Q100"},"thumbnail":{"source":"https://example.org/remake.jpg"}},
                    {"pageid":11,"pageprops":{"wikibase_item":"Q101"},"thumbnail":{"source":"https://example.org/original.jpg"}}]}}"""
            } else {
                """{"query":{"pages":[{"pageid":15,"title":"Inception","terms":{"description":["película de 2010"]},
                    "pageprops":{"wikibase_item":"Q101"},"langlinks":[{"title":"Inception"}],
                    "extract":"Inception (titulada: Origen en España y El origen en Hispanoamérica) es una película."}]}}"""
            }
        }
        val movie = source.lookup(Lookup("origen", Kind.MOVIE)).matches.single()
        assertEquals("Origen", movie.title)
        assertEquals("es", movie.language)
        assertTrue(movie.description.contains("es una película"))
        assertEquals("https://example.org/original.jpg", movie.image)
    }

    @Test fun tvmazeAliasWorksWhenTheTranslationServicesAreDown() = runBlocking {
        val source = catalog { url ->
            when (url.encodedPath) {
                "/search/shows" -> """[{"show":{"id":82,"name":"Game of Thrones","language":"English"}}]"""
                "/shows/82/akas" -> """[{"name":"Juego de Tronos","country":{"code":"ES"}}]"""
                else -> throw IOException("offline")
            }
        }
        val series = source.lookup(Lookup("juego de tronos", Kind.SERIES)).matches.single()
        assertEquals("Juego de Tronos", series.title)
        assertEquals("es", series.language)
        assertEquals("maze-82", series.key)
    }

    @Test fun seriesCanBeFoundEvenIfTvmazeDoesNotIndexTheSpanishRelease() = runBlocking {
        val source = catalog { url ->
            when (url.host) {
                "api.tvmaze.com" -> if (url.queryParameter("q") == "Severance")
                    """[{"show":{"id":44933,"name":"Severance","externals":{"imdb":"tt11280740"}}}]""" else "[]"
                "www.wikidata.org" -> """{"search":[{"label":"Severance","match":{"text":"Separación"},
                    "description":"American television series"}]}"""
                else -> """{"query":{"pages":[]}}"""
            }
        }
        val hit = source.lookup(Lookup("Separación", Kind.SERIES)).matches.single()
        assertEquals("Separación", hit.title)
        assertEquals("maze-44933", hit.key)
        assertEquals("tt11280740", hit.imdb)
    }

    @Test fun animeMatchesTheAliasToItsSourceAndNeverRelabelsTheFirstUnrelatedHit() = runBlocking {
        val source = catalog { url ->
            when {
                url.host == "es.wikipedia.org" -> """{"query":{"pages":[{"pageid":7,"title":"Shingeki no Kyojin",
                    "terms":{"description":["serie de manga"]},"langlinks":[{"title":"Attack on Titan"}],
                    "extract":"Shingeki no Kyojin, también conocida como Ataque a los titanes en España."}]}}"""
                url.queryParameter("filter[text]") == "Ataque a los titanes" ->
                    """{"data":[{"id":"1","attributes":{"canonicalTitle":"Teen Titans"}}]}"""
                else -> """{"data":[{"id":"7442","attributes":{"canonicalTitle":"Shingeki no Kyojin",
                    "titles":{"en":"Attack on Titan","ja_jp":"進撃の巨人"}}}]}"""
            }
        }
        for (title in listOf("Ataque a los titanes", "Attack on Titan", "Shingeki no Kyojin")) {
            val work = source.lookup(Lookup(title, Kind.ANIME)).matches.first()
            assertEquals("kitsu-7442", work.key)
            assertEquals(title, work.title)
        }
    }

    @Test fun optionalTranslationsFailIndependentlyAndPreserveOriginalText() = runBlocking {
        val source = catalog { url ->
            if (url.host != "kitsu.app") throw IOException("unavailable")
            """{"data":[{"id":"1","attributes":{"canonicalTitle":"原題"}}]}"""
        }
        assertEquals("原題", source.lookup(Lookup("El viento", Kind.ANIME)).matches.single().title)
    }
}
