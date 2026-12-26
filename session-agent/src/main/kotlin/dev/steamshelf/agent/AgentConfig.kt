package dev.steamshelf.agent

import dev.steamshelf.data.server.ServerUrl
import dev.steamshelf.media.Kind
import dev.steamshelf.session.MatchMode
import dev.steamshelf.session.WatchedProcessRule
import dev.steamshelf.session.isValidAgentId
import dev.steamshelf.session.validateWatchedProcessRules
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

const val PLACEHOLDER_TOKEN = "PEGA_AQUI_EL_TOKEN_DEL_AGENTE"
const val TOKEN_ENV_VAR = "STEAMSHELF_AGENT_TOKEN"
const val TOKEN_SYSTEM_PROPERTY = "steamshelf.agent.token"
const val CONFIG_ENV_VAR = "STEAMSHELF_AGENT_CONFIG"
const val MAX_CONFIG_BYTES = 2L * 1024L * 1024L

/**
 * Local configuration for the desktop session agent.
 *
 * [spoolFile] is always resolved relative to the directory containing the config file and must canonicalize
 * to a regular file location INSIDE that directory (no absolute paths, `..` escapes, or symlinks escaping outside).
 * The bearer token can live in `token` (config file should be chmod 600) or — preferred — in environment variable
 * `STEAMSHELF_AGENT_TOKEN` (which takes precedence over config `token` and system property `steamshelf.agent.token`).
 */
@Serializable
data class AgentConfig(
    val serverUrl: String,
    val token: String = "",
    val agentId: String = "desktop-agent",
    val deviceLabel: String = "",
    val pollIntervalSeconds: Long = 15,
    val flushIntervalSeconds: Long = 120,
    val maxSegmentMinutes: Int = 60,
    val rules: List<WatchedProcessRule> = emptyList(),
    val spoolFile: String = "spool.json",
) {
    fun normalizedServerUrl(): String = ServerUrl.normalize(serverUrl)
        ?: throw IllegalArgumentException(
            "serverUrl inválido: usa HTTPS (HTTP solo en localhost/loopback) sin credenciales en la URL. / " +
                "Invalid serverUrl: HTTPS required (HTTP only on loopback), no embedded credentials.",
        )

    /** Validates non-secret structure and ranges. Token validity for network runs is checked with [validateAgentToken]. */
    fun validate() {
        normalizedServerUrl()
        require(isValidAgentId(agentId)) { "agentId inválido / must match [A-Za-z0-9_-]{1,64}" }
        require(deviceLabel.length <= 80 && deviceLabel.none { it.isISOControl() }) {
            "deviceLabel inválido / must be <=80 chars without control characters"
        }
        require(pollIntervalSeconds in 5L..300L) { "pollIntervalSeconds fuera de rango / must be in 5..300" }
        require(flushIntervalSeconds in 15L..1_800L) { "flushIntervalSeconds fuera de rango / must be in 15..1800" }
        require(maxSegmentMinutes in 1..60) { "maxSegmentMinutes fuera de rango / must be in 1..60" }
        require(flushIntervalSeconds <= maxSegmentMinutes.toLong() * 60L) {
            "flushIntervalSeconds ($flushIntervalSeconds) no puede superar maxSegmentMinutes*60 (${maxSegmentMinutes * 60})"
        }
        validateWatchedProcessRules(rules, maxRules = 500)
        require(spoolFile.isNotBlank() && '\u0000' !in spoolFile) { "spoolFile inválido" }
        if (token.isNotEmpty()) {
            require(token.none { it.isISOControl() } && token.length <= 512) { "token contiene caracteres inválidos / invalid token characters" }
        }
    }

    /**
     * Resolves [spoolFile] inside [configDir]. Throws [IllegalArgumentException] if the canonical target escapes
     * [configDir] (via `..`, absolute path or symlink) or points at [configFile] itself.
     */
    fun resolveSpoolFile(configDir: File, configFile: File? = null): File {
        val rel = File(spoolFile)
        require(!rel.isAbsolute) { "spoolFile debe ser relativo al directorio de configuración / must be relative" }
        val base = configDir.canonicalFile
        val resolved = File(base, spoolFile).canonicalFile
        require(resolved != base && resolved.toPath().startsWith(base.toPath())) {
            "spoolFile no puede salir del directorio de configuración / spoolFile must stay inside the config directory"
        }
        val cfgCanonical = configFile?.canonicalFile ?: configDir.canonicalFile.resolve("__never_config__")
        require(resolved != cfgCanonical) { "spoolFile no puede ser el propio archivo de configuración" }
        return resolved
    }

    /** Token precedence: `STEAMSHELF_AGENT_TOKEN` env > `steamshelf.agent.token` system property > config `token`. */
    fun resolvedToken(): String = resolvedTokenInternal(System.getenv(), System.getProperty(TOKEN_SYSTEM_PROPERTY))

    fun resolvedToken(env: Map<String, String>): String = resolvedTokenInternal(env, null)

    private fun resolvedTokenInternal(env: Map<String, String>, sysProp: String?): String {
        val envToken = env[TOKEN_ENV_VAR]?.trim().orEmpty()
        if (envToken.isNotEmpty()) return envToken
        val propToken = sysProp?.trim().orEmpty()
        if (propToken.isNotEmpty()) return propToken
        return token.trim()
    }

    companion object {
        val jsonFormat: Json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            coerceInputValues = true
            prettyPrint = true
            encodeDefaults = true
        }

        fun load(file: File, env: Map<String, String> = System.getenv()): AgentConfig {
            require(file.exists() && file.isFile) { "Archivo de configuración no encontrado / config file not found: ${file.absolutePath}" }
            require(file.length() <= MAX_CONFIG_BYTES) { "Archivo de configuración demasiado grande (>2 MiB)" }
            val bytes = file.inputStream().use { input ->
                input.readNBytes((MAX_CONFIG_BYTES + 1L).toInt())
            }
            require(bytes.size.toLong() <= MAX_CONFIG_BYTES) { "Archivo de configuración demasiado grande (>2 MiB)" }
            val parsed = jsonFormat.decodeFromString(serializer(), String(bytes, Charsets.UTF_8))
            val validated = parsed.copy(
                serverUrl = parsed.normalizedServerUrl(),
                token = parsed.resolvedToken(env),
            )
            validated.validate()
            // Also validates canonical spool containment eagerly so bad paths fail at load time.
            validated.resolveSpoolFile(file.absoluteFile.parentFile ?: File("."), file)
            return validated
        }

        fun writeInitExample(file: File, overwrite: Boolean = false): File {
            check(!file.exists() || overwrite) {
                "El archivo ya existe (no se sobrescribe) / Config already exists, refusing to overwrite: ${file.absolutePath}"
            }
            val example = AgentConfig(
                serverUrl = "https://mi-servidor.ejemplo.com",
                token = PLACEHOLDER_TOKEN,
                agentId = UUID.randomUUID().toString(),
                deviceLabel = "PC escritorio",
                pollIntervalSeconds = 15,
                flushIntervalSeconds = 120,
                maxSegmentMinutes = 60,
                spoolFile = "spool.json",
                rules = listOf(
                    WatchedProcessRule(
                        id = "eldenring",
                        match = "eldenring.exe",
                        mode = MatchMode.NAME,
                        targetKey = "",
                        title = "ELDEN RING",
                        kind = Kind.GAME,
                        steamAppId = 1245620,
                    ),
                    WatchedProcessRule(
                        id = "ejemplo-no-steam",
                        match = "ejemplo-juego.exe",
                        mode = MatchMode.EXACT_NAME,
                        targetKey = "manual-00000000-0000-0000-0000-000000000000",
                        title = "Ejemplo (edita targetKey y match antes de usar)",
                        kind = Kind.GAME,
                    ),
                ),
            )
            file.absoluteFile.parentFile?.mkdirs()
            file.writeText(jsonFormat.encodeToString(serializer(), example) + "\n", Charsets.UTF_8)
            setOwnerOnlyPermissions(file)
            return file
        }
    }
}

/**
 * Validates the token actually used for network uploads. Blank, placeholder, and control-char tokens are rejected
 * with a message that NEVER includes the token itself.
 */
fun validateAgentToken(token: String): String {
    val clean = token.trim()
    require(clean.isNotBlank() && clean != PLACEHOLDER_TOKEN) {
        "Token de agente no configurado o placeholder. Crea un token en Ajustes → Agentes de sesión (scope SESSIONS_WRITE) " +
            "y expórtalo como $TOKEN_ENV_VAR o ponlo en 'token' del config (chmod 600). / Set a scoped agent token."
    }
    require(clean.length in 8..512 && clean.none { it.isISOControl() || it.isWhitespace() }) {
        "Formato de token inválido (8..512 caracteres sin espacios ni controles) / Invalid token format"
    }
    return clean
}

/** Best-effort `rw-------` on POSIX filesystems; silently ignored where POSIX permissions aren't supported. */
internal fun setOwnerOnlyPermissions(file: File) {
    try {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
    } catch (_: UnsupportedOperationException) {
        // Non-POSIX filesystem (e.g. Windows): ACLs already limit access to the user profile.
    } catch (_: IOException) {
        // Best effort only.
    } catch (_: SecurityException) {
        // Best effort only.
    }
}
