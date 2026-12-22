package dev.steamshelf.media

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderWarningsTest {
    @Test
    fun `every warning reads in either language, whichever it was written in`() {
        for (warning in ProviderWarning.entries) {
            val es = warning.text("Open Library", MediaLocale.ES)
            val en = warning.text("Open Library", MediaLocale.EN)
            assertEquals(en, ProviderWarning.localize(es, MediaLocale.EN))
            assertEquals(es, ProviderWarning.localize(en, MediaLocale.ES))
            assertEquals(es, ProviderWarning.localize(es, MediaLocale.ES))
        }
    }

    @Test
    fun `names that are words are translated and unknown text is left alone`() {
        assertEquals("Books isn't available right now.", ProviderWarning.localize("Libros no está disponible en este momento.", MediaLocale.EN))
        assertEquals("AI returned an empty answer. Try again later.", ProviderWarning.localize(ProviderWarning.EMPTY.text("IA"), MediaLocale.EN))
        assertEquals("Something else", ProviderWarning.localize("Something else", MediaLocale.EN))
    }
}
