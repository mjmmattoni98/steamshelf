package dev.steamshelf.server

import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamOpenId
import dev.steamshelf.model.Account
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.loginPage
import dev.steamshelf.server.views.notOwnerPage
import dev.steamshelf.server.views.respondHtmlPage
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.server.auth.session
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.SessionTransportTransformerMessageAuthentication
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** The signed session cookie: who signed in through Steam, and when. */
data class WebSession(val steamId: String, val issuedAt: Long)

/** Signed in as the account this server belongs to. */
data class Owner(val account: Account)

/** Signed in through Steam on a server that isn't set up yet; may enter the API key. */
data class PendingOwner(val steamId: String)

/** Authenticated desktop session agent: valid ONLY for scoped agent endpoints, never for full library/media APIs. */
data class AgentPrincipal(val tokenId: String)

const val OWNER_AUTH = "owner"
const val SETUP_AUTH = "setup"
const val API_AUTH = "api"
const val AGENT_AUTH = "agent"
private const val SESSION_COOKIE = "steamshelf_session"
internal const val OAUTH_STATE_COOKIE = "steamshelf_oauth_state"
private const val SESSION_MAX_AGE_MS = 90L * 24 * 60 * 60 * 1000
private val LOOPBACK_PEERS = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")
private val SAFE_HOST = Regex("^[A-Za-z0-9.-]+(:[0-9]{1,5})?$|^\\[[0-9A-Fa-f:]+\\](:[0-9]{1,5})?$")
private val STATE_RANDOM = SecureRandom()

private object WebSessionSerializer : SessionSerializer<WebSession> {
    override fun serialize(session: WebSession): String = "${session.steamId}.${session.issuedAt}"

    // A cookie in an unexpected shape is treated like no session (validation rejects the empty id).
    override fun deserialize(text: String): WebSession {
        val id = text.substringBefore('.')
        val issuedAt = text.substringAfter('.', "").toLongOrNull()
        return if (issuedAt == null) WebSession("", 0) else WebSession(id, issuedAt)
    }
}

fun Application.installAuth(container: ServerContainer, sessionKey: ByteArray) {
    val config = container.config
    install(Sessions) {
        cookie<WebSession>(SESSION_COOKIE) {
            serializer = WebSessionSerializer
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = !config.allowHttp
            cookie.maxAgeInSeconds = SESSION_MAX_AGE_MS / 1000
            // Lax still sends the cookie when Steam redirects back to the callback, but not with cross-site POSTs.
            cookie.extensions["SameSite"] = "Lax"
            transform(SessionTransportTransformerMessageAuthentication(sessionKey))
        }
    }
    install(Authentication) {
        session<WebSession>(OWNER_AUTH) {
            validate { session ->
                if (!container.sessionIsCurrent(session)) return@validate null
                container.settings.account.first()?.takeIf { it.steamId == session.steamId }?.let(::Owner)
            }
            challenge { redirectToLogin(call) }
        }
        session<WebSession>(SETUP_AUTH) {
            validate { session ->
                if (!container.sessionIsCurrent(session)) return@validate null
                if (container.settings.account.first() != null) null else PendingOwner(session.steamId)
            }
            challenge { redirectToLogin(call) }
        }
        bearer(API_AUTH) {
            realm = "SteamShelf"
            authenticate { credential ->
                if (!config.allowHttp && !baseUrl(config).startsWith("https://")) return@authenticate null
                if (!container.serverSettings.verifyApiToken(credential.token)) return@authenticate null
                container.settings.account.first()?.let(::Owner)
            }
        }
        bearer(AGENT_AUTH) {
            realm = "OmniShelf session agent"
            authenticate { credential ->
                if (!config.allowHttp && !baseUrl(config).startsWith("https://")) return@authenticate null
                val tokenId = container.serverSettings.agentTokenIdFor(credential.token) ?: return@authenticate null
                AgentPrincipal(tokenId)
            }
        }
    }
    installSameOriginCheck(config)
}

private fun ServerContainer.sessionIsCurrent(session: WebSession): Boolean {
    val now = clock()
    return session.steamId.isNotEmpty() &&
        session.issuedAt >= serverSettings.prefs.value.sessionsValidAfter &&
        now - session.issuedAt < SESSION_MAX_AGE_MS
}

private suspend fun redirectToLogin(call: ApplicationCall) {
    when {
        // htmx would swap the login page into part of the page; ask it to navigate instead.
        call.request.header("HX-Request") == "true" -> {
            call.response.header("HX-Redirect", "/login")
            call.respond(HttpStatusCode.Unauthorized)
        }
        call.request.uri.startsWith("/events") -> call.respond(HttpStatusCode.Unauthorized)
        else -> call.respondRedirect("/login")
    }
}

/**
 * Refuses state-changing requests from other sites (on top of the SameSite cookie): browsers send Origin with
 * every POST, and it has to be this server.
 */
private fun Application.installSameOriginCheck(config: ServerConfig) {
    intercept(ApplicationCallPipeline.Plugins) {
        val method = call.request.httpMethod
        if (method == HttpMethod.Get || method == HttpMethod.Head || method == HttpMethod.Options) return@intercept
        val origin = call.request.header(HttpHeaders.Origin)
        val fetchSite = call.request.header("Sec-Fetch-Site")
        val allowed = setOfNotNull(call.baseUrl(config.copy(publicUrl = null)), config.publicUrl)
        val crossSite = (origin != null && origin !in allowed) || fetchSite == "cross-site"
        if (crossSite) {
            call.respondText("Cross-site request refused.", status = HttpStatusCode.Forbidden)
            finish()
        }
    }
}

private fun isLoopbackPeer(peer: String?): Boolean {
    val clean = peer?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
    val unmapped = clean.removePrefix("::ffff:")
    return clean in LOOPBACK_PEERS ||
        unmapped in LOOPBACK_PEERS ||
        unmapped.startsWith("127.") ||
        clean == "::ffff:7f00:1"
}

/**
 * Where the browser reaches this server, e.g. https://raspberrypi.tailnet.ts.net. [config]'s public URL wins;
 * otherwise X-Forwarded-Proto / X-Forwarded-Host are honored only when [ServerConfig.trustProxy] is set or
 * the direct socket peer address is loopback (e.g. local `tailscale serve`), preventing LAN header spoofing
 * and avoiding reverse-DNS lookups on `remoteHost`.
 */
fun ApplicationCall.baseUrl(config: ServerConfig?): String {
    config?.publicUrl?.let { return it }
    val local = request.local
    val trustForwarded = config?.trustProxy == true || isLoopbackPeer(local.remoteAddress)
    val forwardedProto = if (trustForwarded) {
        request.header("X-Forwarded-Proto")?.substringBefore(',')?.trim()?.lowercase()
            ?.takeIf { it == "http" || it == "https" }
    } else {
        null
    }
    val forwardedHost = if (trustForwarded) {
        request.header("X-Forwarded-Host")?.substringBefore(',')?.trim()
            ?.takeIf { SAFE_HOST.matches(it) }
    } else {
        null
    }
    val scheme = forwardedProto ?: local.scheme
    if (forwardedHost != null) {
        val defaultSuffix = if (scheme == "https") ":443" else ":80"
        return "$scheme://${forwardedHost.removeSuffix(defaultSuffix)}"
    }
    val defaultPort = if (scheme == "https") 443 else 80
    val port = local.serverPort
    return "$scheme://${local.serverHost}${if (port == defaultPort || port <= 0) "" else ":$port"}"
}

/**
 * Steam's assertions carry a timestamped nonce; each one is accepted once and only while fresh, so a callback
 * URL that leaked (browser history, logs) can't be replayed to sign in.
 */
class NonceGuard(private val clock: () -> Long) {
    private val seen = ConcurrentHashMap<String, Long>()

    fun accept(nonce: String?): Boolean {
        if (nonce.isNullOrBlank() || nonce.length < 20) return false
        val issued = runCatching { Instant.parse(nonce.take(20)).toEpochMilli() }.getOrNull() ?: return false
        val now = clock()
        if (now - issued > MAX_AGE_MS || issued - now > MAX_AGE_MS) return false
        seen.entries.removeIf { now - it.value > 2 * MAX_AGE_MS }
        return seen.putIfAbsent(nonce, now) == null
    }

    private companion object {
        const val MAX_AGE_MS = 5 * 60 * 1000L
    }
}

private val log = LoggerFactory.getLogger("dev.steamshelf.server.Auth")

private fun newLoginState(): String {
    val bytes = ByteArray(16)
    STATE_RANDOM.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

internal fun ApplicationCall.issueOpenIdState(allowHttp: Boolean): String {
    val state = newLoginState()
    response.cookies.append(
        Cookie(
            name = OAUTH_STATE_COOKIE,
            value = state,
            maxAge = 300,
            path = "/auth/steam/callback",
            secure = !allowHttp,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
    return state
}

fun Route.authRoutes(container: ServerContainer, chrome: (ApplicationCall) -> PageChrome) {
    val nonces = NonceGuard(container.clock)

    get("/login") {
        val session = call.sessions.get<WebSession>()
        val account = container.settings.account.first()
        if (session != null && account != null && session.steamId == account.steamId && container.sessionIsCurrent(session)) {
            return@get call.respondRedirect("/")
        }
        val layout = chrome(call)
        val es = layout.locale == dev.steamshelf.media.MediaLocale.ES
        val error = when (call.request.queryParameters["error"]) {
            "insecure" -> if (es) {
                "Abre SteamShelf desde su dirección HTTPS (https://…ts.net) para iniciar sesión, o activa STEAMSHELF_ALLOW_HTTP=true para HTTP."
            } else {
                "Open SteamShelf through its HTTPS address (https://…ts.net) to sign in, or set STEAMSHELF_ALLOW_HTTP=true for plain HTTP."
            }
            "cancelled" -> if (es) "Inicio de sesión cancelado." else "Sign-in was cancelled."
            "state" -> if (es) "La sesión de inicio caducó o no empezó en este navegador. Inténtalo de nuevo." else "Sign-in session expired or did not start in this browser. Please try again."
            "replay" -> if (es) "Respuesta de inicio de sesión caducada o repetida. Vuelve a iniciar sesión." else "Stale or replayed sign-in response. Please sign in again."
            "verify" -> if (es) "Steam no pudo verificar el inicio de sesión. Inténtalo de nuevo." else "Steam couldn't verify the sign-in. Please try again."
            "failed" -> if (es) "Error al iniciar sesión. Inténtalo de nuevo." else "Sign-in failed. Please try again."
            else -> null
        }
        call.respondHtmlPage { loginPage(layout, error) }
    }

    get("/auth/steam") {
        val base = call.baseUrl(container.config)
        if (!container.config.allowHttp && !base.startsWith("https://")) return@get call.respondRedirect("/login?error=insecure")
        val state = call.issueOpenIdState(container.config.allowHttp)
        call.respondRedirect(SteamOpenId.loginUrl(returnTo = "$base/auth/steam/callback?state=$state", realm = "$base/"))
    }

    get("/auth/steam/callback") {
        val base = call.baseUrl(container.config)
        val params = call.request.queryParameters
        val cookieState = call.request.cookies[OAUTH_STATE_COOKIE]
        val queryState = params["state"]
        call.response.cookies.append(
            Cookie(
                name = OAUTH_STATE_COOKIE,
                value = "",
                maxAge = 0,
                path = "/auth/steam/callback",
                secure = !container.config.allowHttp,
                httpOnly = true,
                extensions = mapOf("SameSite" to "Lax"),
            ),
        )
        val validState = !cookieState.isNullOrBlank() &&
            !queryState.isNullOrBlank() &&
            MessageDigest.isEqual(cookieState.toByteArray(Charsets.UTF_8), queryState.toByteArray(Charsets.UTF_8))
        if (!validState) {
            log.info("Steam sign-in rejected: missing or mismatched login state cookie")
            return@get call.respondRedirect("/login?error=state")
        }
        val returnTo = "$base/auth/steam/callback?state=$queryState"
        val steamId = try {
            if (params["openid.mode"] != "cancel" && !nonces.accept(params["openid.response_nonce"])) {
                return@get call.respondRedirect("/login?error=replay")
            }
            SteamOpenId.verify(container.http, base + call.request.uri, returnTo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SteamApiException) {
            log.info("Steam sign-in failed: {}", e.message)
            val code = when (e.reason) {
                SteamApiException.Reason.SIGN_IN_CANCELLED -> "cancelled"
                SteamApiException.Reason.SIGN_IN_NOT_VERIFIED -> "verify"
                else -> "failed"
            }
            return@get call.respondRedirect("/login?error=$code")
        } catch (e: Exception) {
            log.info("Steam sign-in failed: {}", e.message)
            return@get call.respondRedirect("/login?error=failed")
        }

        val account = container.settings.account.first()
        if (account != null && account.steamId != steamId) {
            log.warn("Refused sign-in by {}: this server belongs to another account", steamId)
            call.sessions.clear<WebSession>()
            return@get call.respondHtmlPage(HttpStatusCode.Forbidden) { notOwnerPage(chrome(call)) }
        }
        call.sessions.set(WebSession(steamId, container.clock()))
        call.respondRedirect(if (account == null) "/setup" else "/")
    }
}

fun ApplicationCall.owner(): Owner = checkNotNull(principal<Owner>()) { "Route needs authenticate(OWNER_AUTH)" }

fun ApplicationCall.agentPrincipal(): AgentPrincipal =
    checkNotNull(principal<AgentPrincipal>()) { "Route needs authenticate(AGENT_AUTH)" }
