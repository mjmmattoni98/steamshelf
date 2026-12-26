package dev.steamshelf.media

import kotlinx.serialization.Serializable

@Serializable
enum class Integration(val label: String, val credential: String, val description: String, val url: String) {
    OPENROUTER("OpenRouter", "API key", "Recomendaciones y resúmenes con openrouter/free. Solo modelos gratuitos, sujetos a disponibilidad y cuota.", "https://openrouter.ai/settings/keys"),
    TMDB("TMDB", "API Read Access Token", "Reseñas de cine y series en español e inglés. Copia el token de lectura desde los ajustes de API.", "https://www.themoviedb.org/settings/api"),
    TRAKT("Trakt", "Client ID", "Comentarios y valoraciones de películas y series. Crea una aplicación y copia su Client ID.", "https://trakt.tv/oauth/applications"),
    HARDCOVER("Hardcover", "API token", "Valoraciones y reseñas de libros localizados por ISBN-13. Copia el token desde los ajustes de API de tu cuenta.", "https://hardcover.app/account/api"),
    STEAMGRIDDB("SteamGridDB", "API key", "Arte personalizado para tus juegos: portadas, heroes, logos e iconos. La clave se guarda cifrada en el servidor.", "https://www.steamgriddb.com/profile/preferences/api");

    fun description(locale: MediaLocale): String = when (locale) {
        MediaLocale.ES -> description
        MediaLocale.EN -> when (this) {
            OPENROUTER -> "Recommendations and review summaries via openrouter/free. Free models only, subject to availability and quota."
            TMDB -> "Movie and TV reviews in English and Spanish. Copy the Read Access Token from your TMDB API settings."
            TRAKT -> "Movie and TV community comments and ratings. Create an app and copy its Client ID."
            HARDCOVER -> "Book ratings and reviews matched by ISBN-13. Copy the token from your account's API settings."
            STEAMGRIDDB -> "Custom game artwork: covers, heroes, logos and icons. The key is stored encrypted on your server."
        }
    }
}

val summarySources = mapOf("steam" to "Steam", "kitsu" to "Kitsu", "tmdb" to "TMDB", "trakt" to "Trakt", "hardcover" to "Hardcover")

@Serializable
data class IntegrationState(
    val revision: Long = 0,
    val saved: Set<Integration> = emptySet(),
    val environment: Set<Integration> = emptySet(),
    val summaries: Set<String> = emptySet(),
    val customModel: Boolean = false, val unreadable: Boolean = false,
) {
    fun status(provider: Integration): String = status(provider, MediaLocale.ES)

    fun status(provider: Integration, locale: MediaLocale): String = when (provider) {
        in saved -> if (locale == MediaLocale.EN) "Connected" else "Conectado"
        in environment -> if (locale == MediaLocale.EN) "Configured on server" else "Configurado en el servidor"
        else -> if (locale == MediaLocale.EN) "Not connected" else "Sin conectar"
    }
}

@Serializable
class IntegrationEdit(
    val revision: Long, val provider: Integration? = null, val secret: String = "",
    val remove: Boolean = false, val summaries: Set<String>? = null,
)

fun interface MediaProvider {
    suspend fun lookup(input: Lookup): Results
    fun needsFetch(work: Work): Boolean = true

    /** [work] with its current length and episodes; null when its catalog can't be asked. Failures are thrown. */
    suspend fun length(work: Work): Work? = null

    /** The saga [work] belongs to, in order. Failures are thrown. */
    suspend fun saga(work: Work): Related? = null

    /** The catalog title of each of [rows], all of one category. Failures are thrown. */
    suspend fun match(rows: List<HistoryRow>): List<HistoryMatch> = rows.map { HistoryMatch() }
}
