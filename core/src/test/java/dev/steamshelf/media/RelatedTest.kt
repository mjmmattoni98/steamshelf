package dev.steamshelf.media

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class RelatedTest {
    private val calls = CopyOnWriteArrayList<HttpUrl>()
    private fun catalog(config: SourceConfig = SourceConfig(), response: (HttpUrl) -> String): Sources {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            calls += url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response(url).toResponseBody()).build()
        }.build()
        return Sources(client, config)
    }

    private fun row(vararg cells: Pair<String, String>) = cells.joinToString(",", "{", "}") { (name, value) ->
        "\"$name\":{\"value\":\"" + (if (value.matches(Regex("Q\\d+"))) "http://www.wikidata.org/entity/$value" else value) + "\"}"
    }
    private fun rows(vararg rows: String) = """{"results":{"bindings":[${rows.joinToString(",")}]}}"""

    private fun volume(id: String, es: String, en: String, position: String?, date: String, book: String) = row(
        *listOfNotNull("s" to "Q1", "w" to id, "sagaNames" to "en:The Kingkiller Chronicle|es:Crónica del asesino de reyes",
            "aliases" to "Cronica del asesino de reyes", "names" to "en:$en|es:$es", "date" to "${date}T00:00:00Z",
            "author" to "Patrick Rothfuss", "book" to book, position?.let { "position" to it }).toTypedArray())

    private val kingkiller = rows(
        volume("Q30", "La música del silencio", "The Slow Regard of Silent Things", null, "2014-10-28", "OL9M"),
        volume("Q20", "El temor de un hombre sabio", "The Wise Man's Fear", "2", "2011-03-01", "OL2W"),
        // Open Library merged this work into another one, so its id no longer finds anything.
        volume("Q10", "El nombre del viento", "The Name of the Wind", "1", "2007-03-27", "OL999W"),
    )

    private fun book(id: String, title: String, author: String, readers: Int, vararg subjects: String, spanish: String? = null) =
        """{"key":"/works/$id","title":"$title","author_name":["$author"],"cover_i":7,"readinglog_count":$readers,
            "subject":[${subjects.joinToString(",") { "\"$it\"" }}],"editions":{"docs":[${
            spanish?.let { """{"key":"/books/OL1M","title":"$it","language":["spa"]}""" }.orEmpty()}]}}"""
    private fun docs(vararg books: String) = """{"docs":[${books.joinToString(",")}]}"""

    private val rothfuss = docs(
        book("OL1W", "The Name of the Wind", "Patrick Rothfuss", 1800, "Wizards", "Magic", "Fiction", "series:x", spanish = "El nombre del viento"),
        book("OL2W", "The Wise Man's Fear", "Patrick Rothfuss", 600),
        book("OL3W", "The Slow Regard of Silent Things", "Patrick Rothfuss", 160),
        book("OL4W", "The Wise Man's Fear 1/2", "Patrick Rothfuss", 30),
        book("OL5W", "Kingkiller Chronicle 3 Books Set", "Patrick Rothfuss", 40),
        book("OL6W", "ROGUES", "Patrick Rothfuss", 90, spanish = "CANALLAS Y VALIENTES"),
        book("OL7W", "Nome del vento", "Patrick Rothfuss", 1),
    )

    private val wind = Work("ol-OL1W", Kind.BOOK, "El nombre del viento", 2007, "Patrick Rothfuss", listOf("Wizards"), language = "es")

    @Test fun aSagaIsFoundByItsSpanishNameAndListedInReadingOrder() = runBlocking {
        val source = catalog { url ->
            when {
                url.host == "query.wikidata.org" -> kingkiller
                url.queryParameter("q")!!.startsWith("key:") -> docs(book("OL2W", "The Wise Man's Fear", "Patrick Rothfuss", 600))
                else -> rothfuss
            }
        }
        val saga = source.lookup(Lookup("trilogía crónica del asesino de reyes", Kind.BOOK, related = true, language = "es")).related.single()
        assertEquals(Relation.SAGA, saga.relation)
        assertEquals("Saga · Crónica del asesino de reyes", saga.heading(MediaLocale.ES))
        assertEquals(listOf("El nombre del viento", "El temor de un hombre sabio", "La música del silencio"), saga.works.map { it.title })
        assertEquals("the merged work is found by title", "ol-OL1W", saga.works.first().key)
        assertEquals(mapOf("ol-OL1W" to "1", "ol-OL2W" to "2"), saga.positions)
        saga.works.forEach { it.validate() }
        val search = calls.first { it.host == "query.wikidata.org" }.queryParameter("query")!!
        assertTrue(search, "\"crónica asesino reyes haswbstatement:" in search)
        assertEquals(listOf("key:(/works/OL999W OR /works/OL2W)", "author_name:\"Patrick Rothfuss\""),
            calls.mapNotNull { it.queryParameter("q") })
    }

    @Test fun aNameThatOnlySharesAWordOrIsTooShortIsNotASaga() = runBlocking {
        val source = catalog { if (it.host == "query.wikidata.org") kingkiller else rothfuss }
        assertTrue(source.lookup(Lookup("reyes magos", Kind.BOOK, related = true)).related.isEmpty())
        val before = calls.size
        for (query in listOf("la saga", "it", "1984", "9788401337208", "\"} DROP")) {
            source.lookup(Lookup(query, Kind.BOOK, related = true))
        }
        assertTrue(calls.drop(before).all { url -> "DROP haswbstatement" in url.queryParameter("query").orEmpty() })
        assertTrue(source.lookup(Lookup("crónica", Kind.ANIME, related = true)).related.isEmpty())
    }

    @Test fun aBookShowsItsSagaThenItsAuthorThenSimilarBooksByOthers() = runBlocking {
        val source = catalog { url ->
            val query = url.queryParameter("q").orEmpty()
            when {
                url.host == "query.wikidata.org" -> kingkiller
                query.startsWith("subject:") -> docs(
                    book("OL20W", "Winter's Heart", "Robert Jordan", 300, "Wizards", "Magic"),
                    book("OL21W", "The Eye of the World", "Robert Jordan", 3000, "Magic", "Quests", "Trees", "Wolves"),
                    book("OL22W", "Cooking", "Someone Else", 9000, "Magic", "Food", "Recipes", "Kitchens"),
                    book("OL23W", "Rogues", "Patrick Rothfuss", 900, "Wizards", "Magic"),
                )
                else -> rothfuss
            }
        }
        val groups = source.lookup(Lookup(work = wind, related = true, language = "es")).related
        assertEquals(listOf(Relation.SAGA, Relation.CREATOR, Relation.SIMILAR), groups.map { it.relation })
        assertEquals(listOf("ol-OL1W", "ol-OL2W", "ol-OL3W"), groups[0].works.map { it.key })
        assertEquals("no box sets, splits, stray editions or volumes of the saga", listOf("Canallas y valientes"), groups[1].works.map { it.title })
        assertEquals("one book per author, the best known", listOf("The Eye of the World", "Cooking"), groups[2].works.map { it.title })
        val similar = calls.mapNotNull { it.queryParameter("q") }.single { it.startsWith("subject:") }
        assertTrue(similar, "\"Wizards\" OR \"Magic\")" in similar && "Fiction" !in similar && "series:x" !in similar)
    }

    @Test fun openLibrarysOwnSeriesStandInWhenWikidataIsDown() = runBlocking {
        fun volume(id: String, title: String, position: Int) = """{"key":"/works/$id","title":"$title","author_name":["Patrick Rothfuss"],
            "cover_i":1,"readinglog_count":50,"series_key":["OL5L"],"series_name":["Kingkiller"],"series_position":["$position"]}"""
        val source = catalog {
            if (it.host == "query.wikidata.org") throw IOException("down")
            docs(volume("OL2W", "Second", 2), volume("OL1W", "First", 1), book("OL8W", "Other", "Patrick Rothfuss", 60))
        }
        val results = source.lookup(Lookup(work = wind, related = true))
        assertEquals(listOf("ol-OL1W", "ol-OL2W"), results.related.first().works.map { it.key })
        assertEquals("1", results.related.first().positions["ol-OL1W"])
        assertEquals(listOf("Other"), results.related.first { it.relation == Relation.CREATOR }.works.map { it.title })
        assertEquals(1, results.warnings.size)
    }

    @Test fun aSingleUnnumberedBookBetweenTwoVolumesTakesTheMissingNumber() {
        fun member(id: String, position: String?, date: String) = SagaMember(id, emptyMap(), position, date, null, emptyList(), emptyList(),
            emptyList(), emptyList(), emptyList(), null, null)
        val volumes = listOf(member("a", "6", "1997"), member("b", null, "1999"), member("c", "8", "2013"))
        assertEquals(listOf("6", "7", "8"), volumes.withMissingNumbers().map { it.position })
        val ambiguous = volumes + member("d", null, "2001")
        assertEquals(listOf("6", null, "8", null), ambiguous.withMissingNumbers().map { it.position })
    }

    @Test fun aGameShowsItsSagaStudioAndPopularLookAlikesWithoutDlc() = runBlocking {
        fun game(id: Int, saga: String, position: String?) = row(*listOfNotNull("s" to saga, "w" to "Q$id", "sagaNames" to "mul:The Witcher",
            "names" to "en:G$id", "game" to "$id", position?.let { "position" to it }).toTypedArray())
        val source = catalog { url ->
            when {
                url.host == "query.wikidata.org" -> rows(game(20, "Q1", "2"), game(30, "Q1", "3"), game(31, "Q1", null), game(30, "Q2", null), game(40, "Q2", null))
                "morelike" in url.encodedPath -> """<div data-ds-appid="30"></div><h2 class="morelike_section_divider">Default</h2><div id="released">
                    <a data-ds-appid="70"></a></div><h2 class="morelike_section_divider">Upcoming</h2><a data-ds-appid="80"></a>
                    <h2 class="morelike_section_divider">Top Sellers</h2><a data-ds-appid="60"></a><a data-ds-appid="20"></a>"""
                url.encodedPath == "/search/results/" -> {
                    assertEquals("Studio, Inc.", url.queryParameter("developer"))
                    """{"items":[{"name":"x","logo":"https://cdn/steam/apps/50/a.jpg"},{"name":"y","logo":"https://cdn/steam/apps/30/a.jpg"}]}"""
                }
                else -> Regex("\"appid\":(\\d+)").findAll(url.queryParameter("input_json")!!).joinToString(",", """{"response":{"store_items":[""", "]}}") {
                    val id = it.groupValues[1]
                    """{"appid":$id,"name":"Game $id","type":${if (id == "31") 4 else 0},"success":1,"basic_info":{"developers":[{"name":"Studio, Inc."}]}}"""
                }
            }
        }
        val owned = Work("owned-30", Kind.GAME, "Game 30", steamId = 30)
        val groups = source.lookup(Lookup(work = owned, related = true)).related
        assertEquals("the franchise joins the series of the same name", listOf("steam-20", "owned-30", "steam-40"), groups[0].works.map { it.key })
        assertEquals(mapOf("steam-20" to "2", "owned-30" to "3"), groups[0].positions)
        assertEquals("Studio, Inc.", groups[1].name)
        assertEquals(listOf("steam-50"), groups[1].works.map { it.key })
        assertEquals(listOf("steam-60", "steam-70"), groups[2].works.map { it.key })
    }

    @Test fun animeFollowsEverySeasonFromAnyOfThem() = runBlocking {
        fun anime(id: Int, year: Int) = """{"type":"anime","id":"$id","attributes":{"canonicalTitle":"Season $id","startDate":"$year-01-01"}}"""
        fun link(role: String, id: Int) = """{"attributes":{"role":"$role"},"relationships":{"destination":{"data":{"type":"anime","id":"$id"}}}}"""
        val source = catalog { url ->
            when (url.encodedPath) {
                "/api/edge/anime/2/media-relationships" -> """{"data":[${link("prequel", 1)},${link("sequel", 3)},${link("side_story", 9)},${link("character", 8)}],
                    "included":[${anime(1, 2013)},${anime(3, 2018)},${anime(9, 2014)},${anime(8, 2014)}]}"""
                "/api/edge/anime/1/media-relationships" -> """{"data":[${link("sequel", 2)}],"included":[${anime(2, 2017)}]}"""
                "/api/edge/anime/3/media-relationships" -> """{"data":[${link("prequel", 2)},${link("sequel", 4)}],"included":[${anime(2, 2017)},${anime(4, 2020)}]}"""
                "/api/edge/anime/2/mappings" -> """{"data":[{"attributes":{"externalSite":"myanimelist/anime","externalId":"100"}}]}"""
                "/api/edge/mappings" -> """{"data":[{"attributes":{"externalId":"201"},"relationships":{"item":{"data":{"id":"51"}}}},
                    {"attributes":{"externalId":"200"},"relationships":{"item":{"data":{"id":"50"}}}}],"included":[${anime(50, 2019)},${anime(51, 2019)}]}"""
                "/" -> """{"data":{"Media":{"recommendations":{"nodes":[{"rating":9,"mediaRecommendation":{"idMal":200,"type":"ANIME"}},
                    {"rating":5,"mediaRecommendation":{"idMal":201,"type":"ANIME"}},{"rating":-1,"mediaRecommendation":{"idMal":202,"type":"ANIME"}}]}}}}"""
                else -> """{"data":[]}"""
            }
        }
        val groups = source.lookup(Lookup(work = Work("kitsu-2", Kind.ANIME, "Season 2", 2017), related = true)).related
        assertEquals(listOf(1, 2, 3, 4, 9).map { "kitsu-$it" }, groups[0].works.map { it.key })
        assertEquals("Saga", groups[0].heading(MediaLocale.ES))
        assertEquals(listOf("kitsu-50", "kitsu-51"), groups[1].works.map { it.key })
        assertEquals("200,201", calls.single { it.encodedPath == "/api/edge/mappings" }.queryParameter("filter[externalId]"))
    }

    @Test fun tmdbFilmsUseTheirCollectionDirectorAndRecommendations() = runBlocking {
        fun film(id: Int, date: String, extra: String = "") = """{"id":$id,"title":"Film $id","release_date":"$date"$extra}"""
        val source = catalog(SourceConfig(tmdb = "fake")) { url ->
            assertEquals("es-ES", url.queryParameter("language"))
            when (url.encodedPath) {
                "/3/movie/1" -> """{"belongs_to_collection":{"id":5},"credits":{"crew":[{"id":9,"job":"Director","name":"Ana"}]},
                    "recommendations":{"results":[${film(2, "2024")},${film(7, "2010")}]}}"""
                "/3/collection/5" -> """{"name":"Dune - Colección","parts":[${film(3, "")},${film(2, "2024-01-01")},${film(1, "2021-01-01")}]}"""
                "/3/person/9/movie_credits" -> """{"crew":[${film(6, "2015", ",\"job\":\"Director\",\"vote_count\":5")},
                    ${film(8, "2016", ",\"job\":\"Producer\"")},${film(4, "2016", ",\"job\":\"Director\",\"vote_count\":50")},${film(1, "2021", ",\"job\":\"Director\"")}]}"""
                else -> error(url)
            }
        }
        val groups = source.lookup(Lookup(work = Work("tmdbmovie-1", Kind.MOVIE, "Film 1"), related = true)).related
        assertEquals(listOf("Saga · Dune", "Más de Ana", "Películas parecidas"), groups.map { it.heading(MediaLocale.ES) })
        assertEquals(listOf(listOf(1, 2, 3), listOf(4, 6), listOf(7)), groups.map { group -> group.works.map { it.key.substringAfter('-').toInt() } })
    }

    @Test fun manualTitlesAndFailuresNeverBreakThePage() = runBlocking {
        val source = catalog { throw IOException("offline") }
        val manual = Work("manual-12345678-1234-1234-1234-123456789012", Kind.BOOK, "Mine")
        assertEquals(Results().related, source.lookup(Lookup(work = manual, related = true)).related)
        assertEquals(0, calls.size)
        val results = source.lookup(Lookup(work = wind, related = true))
        assertTrue(results.related.isEmpty())
        assertEquals(results.warnings.distinct(), results.warnings)
    }
}
