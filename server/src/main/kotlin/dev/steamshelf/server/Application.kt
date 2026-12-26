package dev.steamshelf.server

import dev.steamshelf.media.Artwork
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.server.routes.apiRoutes
import dev.steamshelf.server.routes.featureApiRoutes
import dev.steamshelf.server.routes.agentSessionRoutes
import dev.steamshelf.server.routes.personalFeatureRoutes
import dev.steamshelf.server.routes.personalExtraRoutes
import dev.steamshelf.server.routes.mediaRoutes
import dev.steamshelf.server.routes.gameRoutes
import dev.steamshelf.server.routes.journalRoutes
import dev.steamshelf.server.routes.libraryRoutes
import dev.steamshelf.server.routes.listRoutes
import dev.steamshelf.server.routes.recommendationRoutes
import dev.steamshelf.server.routes.settingsRoutes
import dev.steamshelf.server.routes.shelfRoutes
import dev.steamshelf.server.routes.setupRoutes
import dev.steamshelf.server.routes.syncRoutes
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.errorPage
import dev.steamshelf.server.views.respondHtmlPage
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.excludeContentType
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.util.cio.ChannelWriteException
import kotlinx.coroutines.flow.first
import org.slf4j.event.Level
import java.io.IOException
import java.nio.channels.ClosedChannelException
import java.util.Properties
import java.util.zip.CRC32

object BuildInfo {
    private val props: Properties by lazy {
        Properties().also { p ->
            BuildInfo::class.java.classLoader.getResourceAsStream("steamshelf-build.properties")?.use(p::load)
        }
    }

    val version: String by lazy { props.getProperty("version") ?: "dev" }

    /** Exact source commit baked at build time (full SHA in CI, "unknown" only for ad-hoc local builds). */
    val commit: String by lazy {
        props.getProperty("commit")?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: System.getenv("STEAMSHELF_GIT_COMMIT")?.takeIf { it.isNotBlank() }
            ?: "unknown"
    }

    val shortCommit: String get() = if (commit == "unknown") commit else commit.take(12)

    val imageTag: String get() = System.getenv("STEAMSHELF_IMAGE_TAG")?.takeIf { it.isNotBlank() } ?: "latest"
    val imageRef: String get() = System.getenv("STEAMSHELF_IMAGE_REF").orEmpty()

    /** Changes whenever the CSS or JS does, so browsers can cache them for a year (`?v=` in their URLs). */
    val assetVersion: String by lazy {
        val crc = CRC32()
        listOf("static/app.css", "static/shelf.css", "static/app.js", "static/htmx.min.js").forEach { path ->
            BuildInfo::class.java.classLoader.getResourceAsStream(path)?.use { crc.update(it.readBytes()) }
        }
        java.lang.Long.toHexString(crc.value)
    }

    val manifest: String by lazy {
        BuildInfo::class.java.classLoader.getResource("manifest.webmanifest")!!.readText()
    }
}

// A navigation closes EventSource. CIO may first notice on the next heartbeat, after the route has sent headers.
internal fun isEventDisconnect(path: String, cause: Throwable): Boolean =
    path == "/events" && cause is ChannelWriteException && generateSequence(cause.cause) { it.cause }.any {
        it is ClosedChannelException ||
            (it is IOException && (it.message == "Broken pipe" || it.message == "Connection reset by peer"))
    }

/** The web app. [sessionKey] signs the session cookies. */
fun Application.steamShelf(container: ServerContainer, sessionKey: ByteArray) {
    install(AutoHeadResponse)
    install(Compression) {
        gzip {
            excludeContentType(ContentType.Image.Any)
            excludeContentType(ContentType.Text.EventStream)
        }
    }
    install(SSE)
    install(CallLogging) {
        level = Level.INFO
        filter { call ->
            val path = call.request.path()
            !path.startsWith("/static") && path != "/health" && !path.startsWith("/artwork/") && !path.startsWith("/api/v1/artwork/")
        }
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            val path = call.request.path()
            if (call.response.isCommitted && isEventDisconnect(path, cause)) return@exception
            call.application.environment.log.error("Request failed: $path", cause)
            if (call.response.isCommitted) return@exception
            when {
                path.startsWith("/api/") -> {
                    call.respondText(
                        """{"error":"Something went wrong."}""",
                        ContentType.Application.Json,
                        HttpStatusCode.InternalServerError,
                    )
                }
                call.request.header("HX-Request") == "true" -> {
                    call.respondText("Something went wrong.", status = HttpStatusCode.InternalServerError)
                }
                else -> {
                    val chrome = call.pageChrome(container)
                    call.respondHtmlPage(HttpStatusCode.InternalServerError) {
                        errorPage(chrome, "Something went wrong", "The server couldn't show this page. Check its logs, then try again.")
                    }
                }
            }
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            if (call.request.header("HX-Request") == "true" || call.request.path().startsWith("/api/")) {
                return@status call.respond(HttpStatusCode.NotFound)
            }
            val chrome = call.pageChrome(container)
            call.respondHtmlPage(HttpStatusCode.NotFound) { errorPage(chrome, "Page not found", "There's nothing at this address.") }
        }
    }
    installAuth(container, sessionKey)

    val chrome: suspend ApplicationCall.() -> PageChrome = { pageChrome(container) }

    routing {
        staticResources("/static", "static") {
            cacheControl { listOf(CacheControl.MaxAge(maxAgeSeconds = 365 * 24 * 3600), Immutable) }
        }
        get("/manifest.webmanifest") {
            call.respondText(BuildInfo.manifest, ContentType("application", "manifest+json"))
        }
        get("/favicon.ico") { call.respondRedirect("/static/icon.svg", permanent = true) }
        get("/health") { call.respondText("ok") }

        authRoutes(container) { call -> PageChrome(assetVersion = BuildInfo.assetVersion, locale = call.uiLocale()) }

        authenticate(SETUP_AUTH) { setupRoutes(container, chrome) }

        authenticate(AGENT_AUTH) {
            agentSessionRoutes(container)
        }

        authenticate(API_AUTH) {
            get("/api/v1/meta") { call.respondServerBuildInfo() }
            get("/api/v1/artwork/{reference}") { call.artwork(container) }
            apiRoutes(container)
        }

        authenticate(OWNER_AUTH) {
            personalFeatureRoutes(container, chrome)
            personalExtraRoutes(container, chrome)
            get("/artwork/{reference}") { call.artwork(container) }
            mediaRoutes(container, chrome)
            shelfRoutes(container, chrome)
            libraryRoutes()
            recommendationRoutes(container, chrome)
            listRoutes(container, chrome)
            gameRoutes(container, chrome)
            settingsRoutes(container, chrome)
            journalRoutes(container, chrome)
            syncRoutes(container)
        }
    }
}

private suspend fun ApplicationCall.respondServerBuildInfo() {
    val json = kotlinx.serialization.json.Json.encodeToString(
        ServerBuildInfo.serializer(),
        ServerBuildInfo(
            version = BuildInfo.version,
            commit = BuildInfo.commit,
            imageTag = BuildInfo.imageTag,
            imageRef = BuildInfo.imageRef,
            assetVersion = BuildInfo.assetVersion,
        ),
    )
    respondText(json, ContentType.Application.Json)
}

private suspend fun ApplicationCall.artwork(container: ServerContainer) {
    val reference = parameters["reference"].orEmpty()
    val url = Artwork.decodeReference(reference) ?: return respond(HttpStatusCode.BadRequest)
    container.repository.awaitLoaded()
    var file = container.artwork.getByReference(reference)
    if (file == null) {
        response.header("Cache-Control", "no-store")
        return respond(HttpStatusCode.BadGateway)
    }
    response.header("Cache-Control", "private, max-age=2592000, immutable")
    response.header("X-Content-Type-Options", "nosniff")
    try {
        respondFile(file)
    } catch (_: java.io.FileNotFoundException) {
        // Guard against a narrow TOCTOU window if trim() evicted a transient file just before respondFile.
        file = container.artwork.getByReference(reference)
        if (file == null) {
            response.header("Cache-Control", "no-store")
            return respond(HttpStatusCode.BadGateway)
        }
        respondFile(file)
    } catch (_: java.nio.file.NoSuchFileException) {
        file = container.artwork.getByReference(reference)
        if (file == null) {
            response.header("Cache-Control", "no-store")
            return respond(HttpStatusCode.BadGateway)
        }
        respondFile(file)
    }
}

fun ApplicationCall.uiLocale(): MediaLocale {
    val accept = request.header(HttpHeaders.AcceptLanguage).orEmpty()
    var bestEs = -1.0
    var bestEn = -1.0
    for (part in accept.split(',')) {
        val segments = part.split(';')
        val tag = segments.firstOrNull()?.trim()?.lowercase().orEmpty()
        if (tag.isEmpty()) continue
        val q = segments.drop(1)
            .map { it.trim().lowercase() }
            .firstOrNull { it.startsWith("q=") }
            ?.removePrefix("q=")
            ?.toDoubleOrNull()
            ?.coerceIn(0.0, 1.0)
            ?: 1.0
        if (q <= 0.0) continue
        when {
            tag == "es" || tag.startsWith("es-") -> if (q > bestEs) bestEs = q
            tag == "en" || tag.startsWith("en-") -> if (q > bestEn) bestEn = q
        }
    }
    return if (bestEs > bestEn) MediaLocale.ES else MediaLocale.EN
}

/** The top bar shows the account and sync status only to the signed-in owner. */
private suspend fun ApplicationCall.pageChrome(container: ServerContainer): PageChrome {
    val owner = principal<Owner>()
    val validPrompts = if (owner == null) emptyList() else buildList {
        val shelf = container.repository.shelf.value
        for ((key, title) in container.activeFinishPrompts()) {
            val keep = if (key.startsWith("owned-")) {
                val appId = key.removePrefix("owned-").toIntOrNull()
                val item = appId?.let { container.repository.item(it) }
                item != null && item.status != dev.steamshelf.model.PlayStatus.HIDDEN
            } else {
                shelf.entries[key]?.stage == dev.steamshelf.media.Stage.DONE
            }
            if (keep) add(key to title) else container.dismissFinishPrompt(key)
        }
    }
    return PageChrome(
        account = owner?.let { container.settings.account.first() ?: it.account },
        sync = if (owner != null) container.repository.sync.value else null,
        assetVersion = BuildInfo.assetVersion,
        locale = uiLocale(),
        persistenceWarning = if (owner != null) container.repository.persistenceWarning.value else null,
        libraryStale = owner != null && container.repository.libraryStale.value,
        finishPromptShelf = if (owner != null) container.repository.shelf.value else null,
        finishPrompts = validPrompts,
    )
}

private object Immutable : CacheControl(null) {
    override fun toString(): String = "immutable"
}
