package dev.steamshelf.i18n

import dev.steamshelf.media.MediaLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedStringsTest {
    @Test
    fun `English and Spanish have identical string keys and compatible format specifiers`() {
        val en = SharedStrings.allStrings(MediaLocale.EN)
        val es = SharedStrings.allStrings(MediaLocale.ES)
        assertTrue(en.size >= 780)
        assertEquals(en.keys, es.keys)
        for ((key, enText) in en) {
            val esText = es.getValue(key)
            assertTrue("Blank EN for $key", enText.isNotBlank())
            assertTrue("Blank ES for $key", esText.isNotBlank())
            assertEquals("Format specifiers for $key", specifiers(enText), specifiers(esText))
        }
    }

    @Test
    fun `Plurals cover English quantities and select one and other correctly`() {
        val en = SharedStrings.allPlurals(MediaLocale.EN)
        val es = SharedStrings.allPlurals(MediaLocale.ES)
        assertTrue(en.isNotEmpty())
        assertEquals(en.keys, es.keys)
        for ((name, quantities) in en) {
            for ((quantity, enText) in quantities) {
                val esText = es.getValue(name)[quantity]
                assertTrue("Missing ES plural $name:$quantity", esText != null)
                assertEquals("Format mismatch $name:$quantity", specifiers(enText), specifiers(esText!!))
            }
        }
        val sample = en.entries.first { (_, qs) -> "one" in qs && "other" in qs }.key
        assertEquals(SharedStrings.pluralFor(sample, 1, MediaLocale.EN), en.getValue(sample).getValue("one"))
        assertEquals(SharedStrings.pluralFor(sample, 2, MediaLocale.ES), es.getValue(sample).getValue("other"))
    }

    private fun specifiers(text: String): List<String> =
        Regex("%(?:\\d+\\$)?[a-zA-Z]").findAll(text).map { it.value }.sorted().toList()
}
