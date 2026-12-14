package dev.steamshelf.media

import kotlinx.serialization.Serializable

@Serializable
enum class Integration(val label: String, val credential: String, val description: String, val url: String) {
    OPENROUTER("OpenRouter", "API key", "Recomendaciones y resúmenes con openrouter/free. Solo modelos gratuitos, sujetos a disponibilidad y cuota.", "https://openrouter.ai/settings/keys"),
    TMDB("TMDB", "API Read Access Token", "Reseñas de cine y series en español e inglés. Copia el token de lectura desde los ajustes de API.", "https://www.themoviedb.org/settings/api"),
    TRAKT("Trakt", "Client ID", "Comentarios y valoraciones de películas y series. Crea una aplicación y copia su Client ID.", "https://trakt.tv/oauth/applications"),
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
    fun status(provider: Integration) = when (provider) {
        in saved -> "Conectado"
        in environment -> "Configurado en el servidor"
        else -> "Sin conectar"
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
}
