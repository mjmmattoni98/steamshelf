package dev.steamshelf.server

import dev.steamshelf.data.ImportedTitle
import dev.steamshelf.data.LibraryImport
import dev.steamshelf.model.LibrarySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException

internal object HeroicLibraries {
    private const val CACHE_LIMIT = 8 * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    private data class Cache(val source: LibrarySource, val file: String, val field: String)
    private val caches = listOf(
        Cache(LibrarySource.EPIC_GAMES, "legendary_library.json", "library"),
        Cache(LibrarySource.GOG, "gog_library.json", "games"),
    )

    @Serializable
    private data class Game(val title: String)

    data class Result(val libraries: Map<LibrarySource, List<ImportedTitle>>, val unavailable: List<LibrarySource>)

    fun findCache(env: Map<String, String>): File? {
        val home = env["HOME"]?.takeIf { it.isNotBlank() }?.let(::File)
        val config = env["XDG_CONFIG_HOME"]?.takeIf { it.isNotBlank() }?.let(::File) ?: home?.resolve(".config")
        return listOfNotNull(
            config?.resolve("heroic/store_cache"),
            home?.resolve(".var/app/com.heroicgameslauncher.hgl/config/heroic/store_cache"),
        ).firstOrNull { dir -> caches.any { dir.resolve(it.file).isFile } }
    }

    suspend fun read(dir: File): Result = withContext(Dispatchers.IO) {
        val libraries = mutableMapOf<LibrarySource, List<ImportedTitle>>()
        val unavailable = mutableListOf<LibrarySource>()
        for (cache in caches) {
            val titles = try {
                readCache(dir.resolve(cache.file), cache.field)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (titles == null) unavailable += cache.source else libraries[cache.source] = titles
        }
        Result(libraries, unavailable)
    }

    private fun readCache(file: File, field: String): List<ImportedTitle> {
        require(file.isFile)
        val bytes = file.inputStream().use { it.readNBytes(CACHE_LIMIT + 1) }
        require(bytes.size <= CACHE_LIMIT)
        val root = json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
        val games = json.decodeFromJsonElement(
            kotlinx.serialization.builtins.ListSerializer(Game.serializer()),
            requireNotNull(root[field]),
        )
        val titles = games.joinToString("\n") { game ->
            require(game.title.isNotBlank())
            game.title.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        }
        return LibraryImport.parse(titles)
    }
}
