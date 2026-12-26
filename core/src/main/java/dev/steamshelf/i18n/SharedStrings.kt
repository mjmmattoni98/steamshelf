package dev.steamshelf.i18n

import dev.steamshelf.media.MediaLocale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Single source of truth for user-facing strings shared by Android (`strings.xml`) and the server (`Text.kt`, `Tx`).
 * `tools/sync-strings.py` writes the Android XML files from this JSON and verifies zero drift in CI.
 */
object SharedStrings {
    @Serializable
    private data class StringTable(val strings: Map<String, Map<String, String>>, val plurals: Map<String, Map<String, Map<String, String>>>)

    private val table: StringTable by lazy {
        val stream = requireNotNull(SharedStrings::class.java.classLoader.getResourceAsStream(RESOURCE)) {
            "Missing bundled strings resource $RESOURCE"
        }
        stream.use { input -> json.decodeFromString(StringTable.serializer(), input.readBytes().decodeToString()) }
    }

    private val json = Json { ignoreUnknownKeys = true }

    const val RESOURCE = "i18n/shared_strings.json"

    fun text(key: String, locale: MediaLocale): String = lookup(key, locale)
        ?: throw IllegalArgumentException("Unknown shared string key: $key")

    fun textOrNull(key: String, locale: MediaLocale): String? = lookup(key, locale)

    fun en(key: String): String = text(key, MediaLocale.EN)
    fun es(key: String): String = text(key, MediaLocale.ES)

    fun pluralTemplate(name: String, quantity: String, locale: MediaLocale): String? {
        val code = locale.name.lowercase()
        return table.plurals[code]?.get(name)?.get(quantity)
            ?: table.plurals["en"]?.get(name)?.get(quantity)
    }

    /** Selects CLDR `one` for 1 and `other` otherwise, falling back to `other`/`one` for missing quantities. */
    fun pluralFor(name: String, count: Long, locale: MediaLocale): String {
        val code = locale.name.lowercase()
        val byQuantity = table.plurals[code]?.get(name) ?: table.plurals["en"]?.get(name).orEmpty()
        val exact = byQuantity[quantityName(count, code)]
        return exact ?: byQuantity["other"] ?: byQuantity.values.firstOrNull()
            ?: throw IllegalArgumentException("Unknown shared plural key: $name")
    }

    fun formatPlural(name: String, count: Long, locale: MediaLocale): String {
        val template = pluralFor(name, count, locale)
        val javaLocale = if (locale == MediaLocale.ES) Locale.forLanguageTag("es") else Locale.ENGLISH
        return runCatching { String.format(javaLocale, template, count) }.getOrDefault(template)
    }

    fun allStrings(locale: MediaLocale): Map<String, String> = table.strings[locale.name.lowercase()].orEmpty()
    fun allPlurals(locale: MediaLocale): Map<String, Map<String, String>> = table.plurals[locale.name.lowercase()].orEmpty()

    private fun quantityName(count: Long, language: String): String = when {
        language == "en" && count == 1L -> "one"
        language == "es" && count == 1L -> "one"
        else -> "other"
    }

    private fun lookup(key: String, locale: MediaLocale): String? {
        val code = locale.name.lowercase()
        return table.strings[code]?.get(key) ?: table.strings["en"]?.get(key)
    }
}
