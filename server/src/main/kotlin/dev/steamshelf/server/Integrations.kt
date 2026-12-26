package dev.steamshelf.server

import dev.steamshelf.data.SettingsStore
import dev.steamshelf.data.net.await
import dev.steamshelf.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val OPENROUTER = "https://openrouter.ai/api/v1"

@Serializable
private class SavedIntegrations(
    val owner: String, val revision: Long, val keys: Map<Integration, String>, val summaries: Set<String>,
)

/** The server must use the tokens again. Keep the encryption key separate from the preferences.
 * A complete backup of the data directory includes both and must be treated as sensitive. */
private class IntegrationCipher(val file: File) {
    private val random = SecureRandom()

    private fun cipher(mode: Int, nonce: ByteArray): Cipher {
        if (!file.exists() && mode == Cipher.ENCRYPT_MODE) {
            val tmp = if (file.toPath().fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.createTempFile(file.parentFile.toPath(), ".key-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            } else Files.createTempFile(file.parentFile.toPath(), ".key-", ".tmp")
            try {
                Files.write(tmp, ByteArray(32).also(random::nextBytes))
                Files.move(tmp, file.toPath())
            } finally { Files.deleteIfExists(tmp) }
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(file.readBytes(), "AES"), GCMParameterSpec(128, nonce))
        }
    }

    fun seal(value: SavedIntegrations): String {
        val nonce = ByteArray(12).also(random::nextBytes)
        val data = Json.encodeToString(SavedIntegrations.serializer(), value).toByteArray()
        return Base64.getEncoder().encodeToString(nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(data))
    }

    fun open(value: String): SavedIntegrations {
        val data = Base64.getDecoder().decode(value)
        val plain = cipher(Cipher.DECRYPT_MODE, data.copyOf(12)).doFinal(data, 12, data.size - 12)
        return Json.decodeFromString(SavedIntegrations.serializer(), plain.decodeToString())
    }
}

class Integrations(
    private val server: ServerSettings, private val settings: SettingsStore, config: ServerConfig,
    private val http: OkHttpClient, private val clock: () -> Long,
    private val catalog: CatalogCache? = null,
    private val storeCountry: () -> String = { "US" },
    private val storeLanguage: () -> String = { "english" },
) : MediaProvider {
    private val base = config.sources
    private val cipher = IntegrationCipher(File(config.dataDir, "integrations.key"))
    private val lock = Mutex()
    private val reviewTranslator = ReviewTranslator(http, Json { ignoreUnknownKeys = true })
    private val checker = http.newBuilder().cache(null).followRedirects(false).callTimeout(12, TimeUnit.SECONDS).build()
    private val environmentSgdb = config.steamGridDbKey.trim()
    private val environment = buildSet {
        if (base.tmdb.isNotBlank()) add(Integration.TMDB)
        if (base.trakt.isNotBlank()) add(Integration.TRAKT)
        if (base.hardcover.isNotBlank()) add(Integration.HARDCOVER)
        if (environmentSgdb.isNotBlank()) add(Integration.STEAMGRIDDB)
    }
    private val empty = SavedIntegrations("", 0, emptyMap(), emptySet())
    private var saved = empty
    @Volatile private var current = Sources(http, base, clock, catalog, storeCountry, storeLanguage)
    @Volatile private var unreadable = false

    init {
        runBlocking(Dispatchers.IO) {
            val blob = server.integrations() ?: return@runBlocking
            val data = try { cipher.open(blob) } catch (_: Exception) {
                unreadable = true
                return@runBlocking
            }
            if (data.owner == settings.account.first()?.steamId) activate(data)
        }
    }

    private fun activate(data: SavedIntegrations) {
        val router = data.keys[Integration.OPENROUTER]
        var config = base.copy(tmdb = data.keys[Integration.TMDB] ?: base.tmdb, trakt = data.keys[Integration.TRAKT] ?: base.trakt,
            hardcover = data.keys[Integration.HARDCOVER] ?: base.hardcover)
        if (router != null) {
            config = config.copy(aiUrl = "$OPENROUTER/chat/completions", aiModel = "openrouter/free",
                aiKey = router, aiSources = data.summaries, reasoning = "")
        }
        // Swap the whole provider set. An in-flight lookup can only populate its old cache.
        current = Sources(http, config, clock, catalog, storeCountry, storeLanguage)
        saved = data
        reviewTranslator.clearCache()
    }

    override suspend fun lookup(input: Lookup) = current.lookup(input)
    override fun needsFetch(work: Work) = current.needsFetch(work)
    override suspend fun length(work: Work) = current.length(work)
    override suspend fun saga(work: Work) = current.saga(work)
    override suspend fun match(rows: List<HistoryRow>) = current.match(rows)

    /** Explicit one-review translation; keys never leave the server and cache stays memory-only. */
    suspend fun translateOneReview(
        reviewId: String, text: String, source: String, target: MediaLocale, locale: MediaLocale,
    ): ReviewTranslation {
        val snapshot = lock.withLock {
            Triple(current.aiRuntimeConfig(), saved.summaries + base.aiSources, saved.keys.containsKey(Integration.OPENROUTER))
        }
        return reviewTranslator.translate(reviewId, text, source, target, snapshot.first, snapshot.second, locale)
    }

    private fun state() = IntegrationState(saved.revision, saved.keys.keys, environment, saved.summaries,
        base.aiUrl.isNotBlank() && base.aiModel.isNotBlank(), unreadable)

    suspend fun status() = lock.withLock { state() }

    /** Effective SteamGridDB key (UI-saved wins over environment); sent only to SteamGridDB by the artwork service. */
    suspend fun steamGridDbKey(): String? = lock.withLock {
        saved.keys[Integration.STEAMGRIDDB]?.takeIf { it.isNotBlank() } ?: environmentSgdb.takeIf { it.isNotBlank() }
    }

    suspend fun clear() = lock.withLock {
        withContext(NonCancellable) {
            server.saveIntegrations(null)
            unreadable = false
            activate(empty)
        }
    }

    suspend fun update(owner: String, edit: IntegrationEdit): IntegrationState {
        val provider = edit.provider
        val key = edit.secret.trim().removePrefix("Bearer ").trim()
        require(!unreadable) { "No se pueden descifrar las claves. Restaura integrations.key desde tu copia del servidor." }
        if (provider == null) {
            require(!edit.remove && key.isEmpty() && edit.summaries?.all { it in summarySources } == true) {
                "Selecciona fuentes válidas."
            }
        } else {
            require(edit.summaries == null && (if (edit.remove) key.isEmpty() else key.length in 8..2048 && key.all { it.code in 33..126 })) {
                "Comprueba el formato de la credencial."
            }
            if (!edit.remove) verify(provider, key)
        }
        return lock.withLock {
            require(settings.account.first()?.steamId == owner && saved.revision == edit.revision) {
                "Los ajustes han cambiado. Actualiza la página antes de guardar."
            }
            val keys = saved.keys.toMutableMap()
            var summaries = saved.summaries
            if (provider == null) {
                require(Integration.OPENROUTER in keys) { "Conecta primero OpenRouter." }
                summaries = requireNotNull(edit.summaries)
            } else if (edit.remove) {
                keys.remove(provider)
                if (provider == Integration.OPENROUTER) summaries = emptySet()
            } else keys[provider] = key
            val next = SavedIntegrations(owner, saved.revision + 1, keys, summaries)
            withContext(NonCancellable + Dispatchers.IO) {
                server.saveIntegrations(cipher.seal(next))
                activate(next)
                state()
            }
        }
    }

    private suspend fun verify(provider: Integration, key: String) = withContext(Dispatchers.IO) {
        val request = Request.Builder().header("Accept", "application/json")
        when (provider) {
            Integration.OPENROUTER -> request.url("$OPENROUTER/key").header("Authorization", "Bearer $key")
            Integration.TMDB -> request.url("https://api.themoviedb.org/3/authentication").header("Authorization", "Bearer $key")
            Integration.TRAKT -> request.url("https://api.trakt.tv/genres/shows")
                .header("trakt-api-key", key).header("trakt-api-version", "2").header("Content-Type", "application/json")
            Integration.HARDCOVER -> request.url("https://api.hardcover.app/v1/graphql").header("Authorization", "Bearer $key")
                .header("User-Agent", "OmniShelf/1.8 (https://github.com/mjmmattoni98/steamshelf)")
                .post("""{"query":"{ me { id } }"}""".toRequestBody("application/json".toMediaType()))
            Integration.STEAMGRIDDB -> request.url("https://www.steamgriddb.com/api/v2/grids/steam/1245620")
                .header("Authorization", "Bearer $key")
        }
        try {
            checker.newCall(request.build()).await().use { response ->
                require(response.code !in listOf(400, 401, 403)) { "${provider.label} ha rechazado la credencial. Comprueba el campo y los permisos." }
                require(response.code != 429) { "${provider.label} ha alcanzado su límite de solicitudes. Prueba más tarde." }
                if (!response.isSuccessful || response.body.source().request(262145)) throw IOException()
                val json = runCatching { Json.parseToJsonElement(response.body.string()) }.getOrNull()
                val valid = when (provider) {
                    Integration.OPENROUTER -> (json as? JsonObject)?.get("data") is JsonObject
                    Integration.TMDB -> (json as? JsonObject)?.get("success") == JsonPrimitive(true)
                    Integration.TRAKT -> json is JsonArray && json.isNotEmpty()
                    // Older responses wrap the user in a list; GraphQL auth errors may still use HTTP 200.
                    Integration.HARDCOVER -> {
                        val data = json as? JsonObject
                        require(data?.get("errors") == null) { "Hardcover ha rechazado la credencial. Comprueba el campo y los permisos." }
                        when (val me = (data?.get("data") as? JsonObject)?.get("me")) {
                            is JsonObject -> true
                            is JsonArray -> me.isNotEmpty()
                            else -> false
                        }
                    }
                    Integration.STEAMGRIDDB -> (json as? JsonObject)?.get("success") == JsonPrimitive(true)
                }
                if (!valid) throw IOException()
            }
        } catch (_: IOException) {
            throw IllegalArgumentException("No se pudo comprobar la conexión con ${provider.label}. La configuración anterior se conserva.")
        }
    }
}
