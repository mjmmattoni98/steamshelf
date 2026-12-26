package dev.steamshelf.server

import java.io.File
import dev.steamshelf.media.SourceConfig

/** Server settings from environment variables (see docker-compose.yml and the README). */
data class ServerConfig(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    /** Settings, the library cache and the HTTP cache. */
    val dataDir: File = File("data"),
    /**
     * The address the browser uses, e.g. https://raspberrypi.your-tailnet.ts.net. Null works it out from each
     * request, which is right behind `tailscale serve` (it passes the original host and X-Forwarded-Proto).
     */
    val publicUrl: String? = null,
    /**
     * Allows signing in over plain HTTP, for local development. Session cookies are then sent without the
     * Secure flag; leave it off when SteamShelf is reached through HTTPS.
     */
    val allowHttp: Boolean = false,
    /**
     * Trusts X-Forwarded-Proto / X-Forwarded-Host from non-loopback peers (loopback proxies such as
     * local `tailscale serve` are always trusted). Keep false unless behind an external trusted proxy.
     */
    val trustProxy: Boolean = false,
    val heroicCache: File? = null,
    val sources: SourceConfig = SourceConfig(),
    /** Optional environment fallback for SteamGridDB; a key saved in Integrations UI takes precedence. */
    val steamGridDbKey: String = "",
) {
    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerConfig = ServerConfig(
            sources = SourceConfig.from(env),
            host = env["STEAMSHELF_HOST"]?.takeIf { it.isNotBlank() } ?: "0.0.0.0",
            port = env["STEAMSHELF_PORT"]?.toIntOrNull() ?: 8080,
            dataDir = File(env["STEAMSHELF_DATA_DIR"]?.takeIf { it.isNotBlank() } ?: "data"),
            publicUrl = env["STEAMSHELF_PUBLIC_URL"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() },
            allowHttp = env["STEAMSHELF_ALLOW_HTTP"]?.trim()?.lowercase() in setOf("1", "true", "yes"),
            trustProxy = env["STEAMSHELF_TRUST_PROXY"]?.trim()?.lowercase() in setOf("1", "true", "yes"),
            heroicCache = env["STEAMSHELF_HEROIC_CACHE_DIR"]?.takeIf { it.isNotBlank() }?.let(::File)
                ?: HeroicLibraries.findCache(env),
            steamGridDbKey = env["OMNISHELF_STEAMGRIDDB_KEY"]?.trim().orEmpty(),
        )
    }
}
