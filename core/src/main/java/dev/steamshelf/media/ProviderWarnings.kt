package dev.steamshelf.media

private const val NAME = "{name}"

/**
 * What went wrong with a catalog or AI provider, in both languages. Lookups are cached and travel to paired
 * phones as plain text, before anyone knows the reader's language, so they're written in Spanish and
 * [localize] turns them into the page's language when it's shown.
 */
internal enum class ProviderWarning(private val es: String, private val en: String) {
    TRUNCATED(
        "{name} ha agotado el límite de tokens de la respuesta. Vuelve a intentarlo más tarde.",
        "{name} ran out of response tokens. Try again later.",
    ),
    EMPTY("{name} ha devuelto una respuesta vacía. Vuelve a intentarlo más tarde.", "{name} returned an empty answer. Try again later."),
    DENIED(
        "{name} ha rechazado el acceso. Revisa la clave y los permisos en Ajustes.",
        "{name} refused access. Check its key and permissions in Settings.",
    ),
    NO_QUOTA("{name} no tiene cuota disponible para esta consulta.", "{name} has no quota left for this request."),
    RATE_LIMITED("Se ha alcanzado el límite de {name}. Prueba de nuevo más tarde.", "The {name} limit was reached. Try again later."),
    UNAVAILABLE("{name} no está disponible en este momento.", "{name} isn't available right now."),
    BAD_ANSWER("{name} no ha respondido correctamente.", "{name} didn't respond correctly."),
    SERVER_UNREACHABLE(
        "No se ha podido conectar con el servidor. Revisa la conexión y la versión de OmniShelf.",
        "Could not reach the server. Check your connection and OmniShelf version.",
    );

    fun text(name: String = "", locale: MediaLocale = MediaLocale.ES): String =
        (if (locale == MediaLocale.ES) es else en).replace(NAME, providerName(name, locale))

    private val patterns = listOf(es, en).map { template ->
        Regex(template.split(NAME).joinToString("(.+)") { Regex.escape(it) })
    }

    private fun nameIn(message: String): String? =
        patterns.firstNotNullOfOrNull { it.matchEntire(message) }?.let { it.groupValues.getOrElse(1) { "" } }

    companion object {
        /** Names that are words rather than brands: Spanish to English. */
        private val names = Kind.entries.associate { it.label(MediaLocale.ES) to it.label(MediaLocale.EN) } +
            mapOf("IA" to "AI", "el modelo del servidor" to "the server's model")

        fun providerName(name: String, locale: MediaLocale): String =
            if (locale == MediaLocale.EN) names[name] ?: name
            else names.entries.firstOrNull { it.value == name }?.key ?: name

        /** [message] in [locale]; text that isn't one of ours is left alone. */
        fun localize(message: String, locale: MediaLocale): String =
            entries.firstNotNullOfOrNull { warning -> warning.nameIn(message)?.let { warning.text(it, locale) } } ?: message
    }
}

internal fun Results.localized(locale: MediaLocale): Results = copy(
    warnings = warnings.map { ProviderWarning.localize(it, locale) },
    aiProvider = ProviderWarning.providerName(aiProvider, locale),
)
