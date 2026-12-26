package dev.steamshelf.server

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.steamshelf.data.steam.SteamLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

/** Public metadata for a scoped desktop-agent token (never contains the hash or raw secret). */
data class AgentTokenInfo(
    val id: String,
    val label: String,
    val createdAt: Long,
    val lastUsedAt: Long = 0,
)

@kotlinx.serialization.Serializable
private data class StoredAgentTokens(val entries: Map<String, Entry> = emptyMap()) {
    @kotlinx.serialization.Serializable
    data class Entry(val id: String, val label: String, val createdAt: Long, val lastUsedAt: Long = 0)
}

data class ServerPrefs(
    /** Steam language code for store text and tag names (on the phone this follows the device language). */
    val storeLanguage: String = SteamLanguage.ENGLISH,
    /** Two-letter country the store data is requested for. */
    val storeCountry: String = "US",
    /** Session cookies issued before this time (epoch millis) are refused; moved forward on sign-out. */
    val sessionsValidAfter: Long = 0,
    /** Whether a bearer token for mobile / API clients is currently configured. */
    val hasApiToken: Boolean = false,
)

/** Settings only the server has, stored next to the shared [dev.steamshelf.data.SettingsStore] in the data directory. */
class ServerSettings private constructor(
    private val store: DataStore<Preferences>,
    val prefs: StateFlow<ServerPrefs>,
) {
    private object Keys {
        val LANGUAGE = stringPreferencesKey("store_language")
        val COUNTRY = stringPreferencesKey("store_country")
        val SESSIONS_VALID_AFTER = longPreferencesKey("sessions_valid_after")
        val SESSION_KEY = stringPreferencesKey("session_signing_key")
        val INTEGRATIONS = stringPreferencesKey("media_integrations_v1")
        val API_TOKEN_HASH = stringPreferencesKey("api_token_hash")
        val SHELF_VIEW = stringPreferencesKey("shelf_view_v1")
        val AGENT_TOKENS = stringPreferencesKey("agent_tokens_v1")
    }

    /** Creates a token that can ONLY submit desktop session reports; shown once to the owner. */
    suspend fun generateAgentToken(label: String): Pair<AgentTokenInfo, String> {
        val cleanLabel = label.trim().replace(Regex("\\s+"), " ").take(60).ifBlank { "Agente de sesiones" }
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val token = "osag_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val hashHex = sha256Hex(token)
        val id = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        store.edit { p ->
            val current = decodeAgentTokens(p[Keys.AGENT_TOKENS])
            p[Keys.AGENT_TOKENS] = tokenJson.encodeToString(
                StoredAgentTokens.serializer(),
                StoredAgentTokens(current.entries + (hashHex to StoredAgentTokens.Entry(id, cleanLabel, now, 0))),
            )
        }
        return AgentTokenInfo(id, cleanLabel, now, 0) to token
    }

    suspend fun revokeAgentToken(id: String): Boolean {
        var removed = false
        store.edit { p ->
            val current = decodeAgentTokens(p[Keys.AGENT_TOKENS])
            val filtered = current.entries.filterValues { it.id != id }
            removed = filtered.size != current.entries.size
            if (removed) {
                if (filtered.isEmpty()) p.remove(Keys.AGENT_TOKENS)
                else p[Keys.AGENT_TOKENS] = tokenJson.encodeToString(StoredAgentTokens.serializer(), StoredAgentTokens(filtered))
            }
        }
        return removed
    }

    suspend fun revokeAllAgentTokens() = store.edit { it.remove(Keys.AGENT_TOKENS) }

    suspend fun listAgentTokens(): List<AgentTokenInfo> =
        decodeAgentTokens(store.data.first()[Keys.AGENT_TOKENS]).entries.values
            .map { AgentTokenInfo(it.id, it.label, it.createdAt, it.lastUsedAt) }
            .sortedByDescending { it.createdAt }

    /** Constant-time hash comparison; returns the token ID on success so callers can scope authorization. */
    suspend fun agentTokenIdFor(candidate: String): String? {
        if (!candidate.startsWith("osag_") || candidate.length > 128) return null
        val actual = sha256(candidate)
        val entries = decodeAgentTokens(store.data.first()[Keys.AGENT_TOKENS]).entries
        val entry = entries.entries.firstOrNull { (hashHex, _) ->
            val expected = runCatching { HexFormat.of().parseHex(hashHex) }.getOrNull() ?: return@firstOrNull false
            MessageDigest.isEqual(expected, actual)
        }?.value ?: return null
        return entry.id
    }

    suspend fun verifyAgentToken(candidate: String): Boolean = agentTokenIdFor(candidate) != null

    suspend fun noteAgentTokenUsed(tokenId: String, epochMillis: Long = System.currentTimeMillis()) {
        store.edit { p ->
            val current = decodeAgentTokens(p[Keys.AGENT_TOKENS])
            val updated = current.entries.mapValues { (_, entry) ->
                if (entry.id == tokenId && epochMillis - entry.lastUsedAt >= AGENT_TOUCH_INTERVAL_MS)
                    entry.copy(lastUsedAt = epochMillis) else entry
            }
            if (updated != current.entries) {
                p[Keys.AGENT_TOKENS] = tokenJson.encodeToString(StoredAgentTokens.serializer(), StoredAgentTokens(updated))
            }
        }
    }

    private fun decodeAgentTokens(raw: String?): StoredAgentTokens =
        raw?.let { runCatching { tokenJson.decodeFromString(StoredAgentTokens.serializer(), it) }.getOrNull() }
            ?: StoredAgentTokens()

    /** The Library's last view as its canonical query string; a bare /library opens it again. */
    suspend fun shelfView(): String? = store.data.first()[Keys.SHELF_VIEW]

    suspend fun saveShelfView(query: String) {
        store.edit { if (query.isEmpty()) it.remove(Keys.SHELF_VIEW) else it[Keys.SHELF_VIEW] = query.take(2000) }
    }

    internal suspend fun integrations(): String? = store.data.first()[Keys.INTEGRATIONS]

    internal suspend fun saveIntegrations(value: String?) {
        store.edit { if (value == null) it.remove(Keys.INTEGRATIONS) else it[Keys.INTEGRATIONS] = value }
    }

    suspend fun setStore(language: String, country: String) = store.edit {
        it[Keys.LANGUAGE] = language
        it[Keys.COUNTRY] = country
    }

    /** Signs every browser out: their session cookies were issued before [epochMillis]. */
    suspend fun invalidateSessions(epochMillis: Long) = store.edit { it[Keys.SESSIONS_VALID_AFTER] = epochMillis }

    /** Creates (or replaces) the bearer token used by the Android app; only its SHA-256 hash is stored. */
    suspend fun generateApiToken(): String {
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val hash = sha256Hex(token)
        store.edit { it[Keys.API_TOKEN_HASH] = hash }
        return token
    }

    suspend fun revokeApiToken() = store.edit { it.remove(Keys.API_TOKEN_HASH) }

    suspend fun verifyApiToken(candidate: String): Boolean {
        if (candidate.isBlank()) return false
        val storedHex = store.data.first()[Keys.API_TOKEN_HASH] ?: return false
        val expected = runCatching { HexFormat.of().parseHex(storedHex) }.getOrNull() ?: return false
        val actual = sha256(candidate)
        return MessageDigest.isEqual(expected, actual)
    }

    /** The key that signs session cookies; made on first start and kept, so restarts don't sign anyone out. */
    suspend fun sessionKey(): ByteArray {
        store.data.first()[Keys.SESSION_KEY]?.let { return HexFormat.of().parseHex(it) }
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        var stored: String? = null
        store.edit { p ->
            // Another caller may have made one in the meantime.
            stored = p[Keys.SESSION_KEY] ?: HexFormat.of().formatHex(key).also { p[Keys.SESSION_KEY] = it }
        }
        return HexFormat.of().parseHex(checkNotNull(stored))
    }

    companion object {
        private fun sha256(value: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

        private fun sha256Hex(value: String): String = HexFormat.of().formatHex(sha256(value))
        private const val AGENT_TOUCH_INTERVAL_MS = 15L * 60 * 1000
        private val tokenJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

        /** Opens the settings and waits for the first read, so [prefs] never shows defaults over stored values. */
        suspend fun open(store: DataStore<Preferences>, scope: CoroutineScope): ServerSettings {
            val prefs = store.data.map { p ->
                ServerPrefs(
                    storeLanguage = p[Keys.LANGUAGE] ?: SteamLanguage.ENGLISH,
                    storeCountry = p[Keys.COUNTRY] ?: "US",
                    sessionsValidAfter = p[Keys.SESSIONS_VALID_AFTER] ?: 0,
                    hasApiToken = !p[Keys.API_TOKEN_HASH].isNullOrBlank(),
                )
            }.stateIn(scope)
            return ServerSettings(store, prefs)
        }
    }
}
