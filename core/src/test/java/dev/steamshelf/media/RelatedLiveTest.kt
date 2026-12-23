package dev.steamshelf.media

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Runs against the public catalogs with OMNISHELF_LIVE_TEST=1; prints what a reader would see. */
class RelatedLiveTest {
    private val api = Sources(OkHttpClient(), storeLanguage = { "spanish" }, storeCountry = { "ES" })

    private fun show(title: String, results: Results) {
        println("\n## $title ${results.warnings.ifEmpty { "" }}")
        results.related.forEach { group ->
            println("  ${group.heading(MediaLocale.ES)}: " + group.works.joinToString(" | ") { work ->
                (group.positions[work.key]?.let { "$it. " } ?: "") + work.title + if (work.image == null) " (sin portada)" else ""
            })
            group.works.forEach { it.validate() }
        }
    }

    @Test fun sagasByName() {
        assumeTrue(System.getenv("OMNISHELF_LIVE_TEST") == "1")
        runBlocking {
            for ((query, kind) in listOf("trilogía nacidos de la bruma" to Kind.BOOK, "crónica del asesino de reyes" to Kind.BOOK,
                "saga geralt de rivia" to Kind.BOOK, "Harry Potter" to null, "Dune" to Kind.MOVIE)) {
                val results = api.lookup(Lookup(query, kind, related = true, language = "es"))
                show(query, results)
                assertTrue(query, results.related.any { it.relation == Relation.SAGA && it.works.size >= 3 })
            }
            assertTrue(api.lookup(Lookup("el camino", Kind.BOOK, related = true)).also { show("el camino", it) }.related.isEmpty())
        }
    }

    @Test fun relatedTitles() {
        assumeTrue(System.getenv("OMNISHELF_LIVE_TEST") == "1")
        runBlocking {
            listOf("El imperio final" to Kind.BOOK, "El nombre del viento" to Kind.BOOK, "Dune" to Kind.MOVIE,
                "Breaking Bad" to Kind.SERIES, "Attack on Titan" to Kind.ANIME, "The Witcher 3" to Kind.GAME).map { (title, kind) ->
                async {
                    val work = api.lookup(Lookup(title, kind)).matches.first()
                    val start = System.nanoTime()
                    val results = api.lookup(Lookup(work = work, related = true, language = "es"))
                    Triple(work, results, (System.nanoTime() - start) / 1_000_000)
                }
            }.awaitAll().forEach { (work, results, millis) ->
                show("${work.title} [${work.key}] $millis ms", results)
                assertTrue(work.title, results.related.any { it.relation == Relation.SAGA })
                assertTrue(work.title, results.related.any { it.relation == Relation.SIMILAR })
            }
        }
    }
}
