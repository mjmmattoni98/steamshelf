package dev.steamshelf.server.views

import dev.steamshelf.server.views.shelf.ShelfNav
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.shelfHeader

import dev.steamshelf.media.MediaLocale
import dev.steamshelf.model.Account
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.server.label
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.html.BODY
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.MAIN
import kotlinx.html.TagConsumer
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.head
import kotlinx.html.id
import kotlinx.html.header
import kotlinx.html.html
import kotlinx.html.h2
import kotlinx.html.img
import kotlinx.html.lang
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.stream.appendHTML
import kotlinx.html.title
import kotlinx.html.unsafe

enum class NavSection { MEDIA, LIBRARY, RECOMMENDATIONS, LISTS, SETTINGS, OTHER }

/** Shared by every page: who is signed in, sync status, UI locale, persistence warnings, and asset version. */
data class PageChrome(
    val account: Account? = null,
    val sync: SyncStatus? = null,
    val assetVersion: String,
    val locale: MediaLocale = MediaLocale.EN,
    val persistenceWarning: String? = null,
    val libraryStale: Boolean = false,
    val finishPromptShelf: dev.steamshelf.media.Shelf? = null,
    val finishPrompts: List<Pair<String, String>> = emptyList(),
)

/** A whole page; [title] goes before " · OmniShelf" in the browser tab. */
fun HTML.page(
    title: String?,
    chrome: PageChrome,
    bodyClass: String,
    activeNav: NavSection = NavSection.OTHER,
    content: MAIN.() -> Unit,
) {
    val localizedPage = bodyClass.contains("page-media") || bodyClass.contains("page-integrations") || bodyClass.contains("page-import") || bodyClass.contains("page-auth")
    val es = localizedPage && chrome.locale == MediaLocale.ES
    lang = if (es) "es" else "en"
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1, viewport-fit=cover")
        meta(name = "color-scheme", content = "light dark")
        script {
            unsafe {
                +"""try{var s=localStorage.getItem("color-scheme");if(s==="light"||s==="dark")document.querySelector('meta[name="color-scheme"]').content=s;}catch(e){}"""
            }
        }
        // The browser bar follows the page's colours (the phone's address bar, the installed app's title bar).
        meta(name = "theme-color", content = "#10151c") { attributes["media"] = "(prefers-color-scheme: dark)" }
        meta(name = "theme-color", content = "#f6f8fb") { attributes["media"] = "(prefers-color-scheme: light)" }
        meta(name = "htmx-config", content = """{"historyCacheSize":0,"scrollIntoViewOnBoost":false,"defaultFocusScroll":false}""")
        title { +(title?.let { "$it · OmniShelf" } ?: "OmniShelf") }
        link(rel = "manifest", href = "/manifest.webmanifest")
        link(rel = "icon", href = "/static/icon.svg", type = "image/svg+xml")
        link(rel = "apple-touch-icon", href = "/static/icon-192.png")
        link(rel = "stylesheet", href = "/static/app.css?v=${chrome.assetVersion}")
        link(rel = "stylesheet", href = "/static/shelf.css?v=${chrome.assetVersion}")
        script(src = "/static/htmx.min.js?v=${chrome.assetVersion}") { defer = true }
        script(src = "/static/app.js?v=${chrome.assetVersion}") { defer = true }
    }
    body(classes = "shelf $bodyClass") {
        unsafe { +ICON_SPRITE }
        a(href = "#main", classes = "skip-link") { +(if (es) "Saltar al contenido" else "Skip to content") }
        // Every page shares the unified header; older pages keep their own content layout.
        val nav = when (activeNav) {
            NavSection.MEDIA, NavSection.RECOMMENDATIONS -> ShelfNav.HOME
            NavSection.LIBRARY -> ShelfNav.LIBRARY
            NavSection.LISTS -> ShelfNav.LISTS
            NavSection.SETTINGS -> ShelfNav.SETTINGS
            NavSection.OTHER -> ShelfNav.NONE
        }
        shelfHeader(chrome, nav, Tx(if (es) MediaLocale.ES else MediaLocale.EN))
        main {
            id = "main"
            chrome.persistenceWarning?.let { warning ->
                div("om-feedback error") {
                    attributes["role"] = "alert"
                    icon("warning")
                    span { +warning }
                }
            }
            content()
        }
        // Notifications always go in this one named region. app.js announces each toast with ariaNotify(),
        // or through the live region below where the browser doesn't have it.
        div("toasts") {
            id = "toasts"
            attributes["role"] = "region"
            attributes["aria-label"] = if (es) "Notificaciones" else "Notifications"
        }
        div("sr-only") {
            p { +(if (es) "Avisos para lectores de pantalla" else "Screen reader announcements") }
            div {
                id = "announcer"
                attributes["aria-live"] = "polite"
            }
        }
    }
}

private fun BODY.topBar(chrome: PageChrome, activeNav: NavSection, es: Boolean) {
    header("topbar") {
        a(href = "/media", classes = "brand") {
            if (activeNav == NavSection.MEDIA) attributes["aria-current"] = "page"
            img(src = "/static/icon.svg", alt = "") { width = "28"; height = "28" }
            span { +"OmniShelf" }
        }
        chrome.account?.let { account ->
            val sync = chrome.sync ?: SyncStatus()
            syncBar(sync, es)
            nav("top-actions") {
                attributes["aria-label"] = if (es) "Navegación principal" else "Primary navigation"
                val mediaLabel = if (es) "Multimedia" else "Media"
                a(href = "/media", classes = if (activeNav == NavSection.MEDIA) "icon-btn nav-switch active" else "icon-btn nav-switch") {
                    if (activeNav == NavSection.MEDIA) attributes["aria-current"] = "page"
                    attributes["aria-label"] = mediaLabel
                    attributes["title"] = mediaLabel
                    icon("grid")
                    span("nav-label") { +mediaLabel }
                }
                val gamesLabel = if (es) "Juegos" else "Games"
                a(href = "/", classes = if (activeNav == NavSection.LIBRARY) "icon-btn nav-switch active" else "icon-btn nav-switch") {
                    if (activeNav == NavSection.LIBRARY) attributes["aria-current"] = "page"
                    attributes["aria-label"] = gamesLabel
                    attributes["title"] = gamesLabel
                    icon("gamepad")
                    span("nav-label") { +gamesLabel }
                }
                val recLabel = if (es) "Para ti" else "For you"
                val recTitle = if (es) "Recomendaciones de juegos" else "Game recommendations"
                a(href = "/recommendations", classes = if (activeNav == NavSection.RECOMMENDATIONS) "icon-btn active" else "icon-btn") {
                    if (activeNav == NavSection.RECOMMENDATIONS) attributes["aria-current"] = "page"
                    attributes["title"] = recTitle
                    attributes["aria-label"] = recTitle
                    icon("sparkles")
                    span("nav-label") { +recLabel }
                }
                val listsLabel = if (es) "Listas de juegos" else "Game lists"
                a(href = "/lists", classes = if (activeNav == NavSection.LISTS) "icon-btn active" else "icon-btn") {
                    if (activeNav == NavSection.LISTS) attributes["aria-current"] = "page"
                    attributes["title"] = listsLabel
                    attributes["aria-label"] = listsLabel
                    icon("bookmark")
                    span("nav-label") { +listsLabel }
                }
                val syncLabel = if (es) "Sincronizar ahora" else "Sync now"
                button(type = ButtonType.button, classes = if (sync.running) "icon-btn spinning" else "icon-btn") {
                    id = "sync-now"
                    attributes["hx-post"] = "/sync"
                    attributes["hx-swap"] = "none"
                    attributes["title"] = syncLabel
                    attributes["aria-label"] = syncLabel
                    if (sync.running) attributes["disabled"] = "disabled"
                    icon("refresh")
                }
                val settingsLabel = if (es) "Ajustes" else "Settings"
                a(href = "/settings", classes = if (activeNav == NavSection.SETTINGS) "avatar-link active" else "avatar-link") {
                    if (activeNav == NavSection.SETTINGS) attributes["aria-current"] = "page"
                    attributes["title"] = settingsLabel
                    val avatar = account.avatarUrl
                    if (avatar != null) {
                        img(src = avatar, alt = settingsLabel, classes = "avatar") { width = "32"; height = "32" }
                    } else {
                        icon("settings")
                        span("sr-only") { +settingsLabel }
                    }
                }
            }
        }
    }
}

/** Filled in by app.js from /events; rendered here so the first paint is already right. */
internal fun FlowContent.syncBar(sync: SyncStatus, es: Boolean) {
    val pct = if (sync.total > 0) (sync.done * 100 / sync.total).coerceIn(0, 100) else 0
    val stopLabel = if (es) "Detener sincronización" else "Stop syncing"
    div("sync") {
        id = "sync"
        attributes["role"] = "status"
        attributes["aria-live"] = "polite"
        attributes["data-error-id"] = sync.errorId.toString()
        attributes["data-running"] = sync.running.toString()
        attributes["data-phase"] = sync.phase?.name.orEmpty()
        if (!sync.running) attributes["hidden"] = "hidden"
        div("sync-text") {
            span("spinner") { attributes["aria-hidden"] = "true" }
            span("sync-label") { +sync.label() }
        }
        div(if (sync.total > 0) "bar" else "bar indeterminate") {
            attributes["role"] = "progressbar"
            attributes["aria-label"] = if (es) "Progreso de sincronización" else "Sync progress"
            attributes["aria-valuemin"] = "0"
            attributes["aria-valuemax"] = "100"
            if (sync.total > 0) attributes["aria-valuenow"] = pct.toString()
            span { attributes["style"] = "width:${pct}%" }
        }
        button(type = ButtonType.button, classes = "icon-btn small") {
            attributes["hx-post"] = "/sync/stop"
            attributes["hx-swap"] = "none"
            attributes["title"] = stopLabel
            attributes["aria-label"] = stopLabel
            icon("stop")
        }
    }
}

/** An icon from [ICON_SPRITE]; decorative, so screen readers skip it. */
fun FlowContent.icon(name: String, classes: String = "icon") {
    consumer.onTagContentUnsafe { +"""<svg class="$classes" aria-hidden="true" focusable="false"><use href="#i-$name"/></svg>""" }
}

/** Renders a full page as a string, without pretty-printing (whitespace between inline elements matters in places). */
fun renderPage(block: HTML.() -> Unit): String = buildString {
    append("<!DOCTYPE html>\n")
    appendHTML(prettyPrint = false).html(block = block)
}

/** Renders loose elements (htmx fragments). */
fun renderFragment(block: TagConsumer<StringBuilder>.() -> Unit): String {
    val out = StringBuilder()
    out.appendHTML(prettyPrint = false).block()
    return out.toString()
}

suspend fun ApplicationCall.respondHtmlPage(status: HttpStatusCode = HttpStatusCode.OK, block: HTML.() -> Unit) {
    // Pages change with every sync: always revalidate, but stay eligible for the back/forward cache.
    response.header(HttpHeaders.CacheControl, "no-cache")
    response.header(HttpHeaders.Vary, "HX-Request")
    respondText(renderPage(block), ContentType.Text.Html.withParameter("charset", "utf-8"), status)
}

suspend fun ApplicationCall.respondHtmlFragment(html: String, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(html, ContentType.Text.Html.withParameter("charset", "utf-8"), status)
}

fun FlowContent.emptyState(title: String, message: String, action: (FlowContent.() -> Unit)? = null) {
    div("empty-state") {
        h2 { +title }
        p { +message }
        action?.invoke(this)
    }
}

/** Feather-style icons (MIT), stroked with currentColor so they follow the text colour. */
internal val ICON_SPRITE = """
<svg xmlns="http://www.w3.org/2000/svg" style="display:none">
<symbol id="i-home" viewBox="0 0 24 24"><path d="M3 11l9-8 9 8"/><path d="M5 9.5V20a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V9.5"/><path d="M10 21v-6h4v6"/></symbol>
<symbol id="i-library" viewBox="0 0 24 24"><rect x="3" y="4" width="4" height="16" rx="1"/><rect x="9" y="4" width="4" height="16" rx="1"/><path d="M15.6 5.2l3-.8a1 1 0 0 1 1.2.7l2.7 13.2a1 1 0 0 1-.7 1.2l-2.9.8a1 1 0 0 1-1.2-.7L14.9 6.4a1 1 0 0 1 .7-1.2z"/></symbol>
<symbol id="i-compass" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><polygon points="15.8 8.2 13.8 13.8 8.2 15.8 10.2 10.2 15.8 8.2"/></symbol>
<symbol id="i-chart" viewBox="0 0 24 24"><path d="M4 20V10m8 10V4m8 16v-7"/></symbol>
<symbol id="i-search" viewBox="0 0 24 24"><circle cx="11" cy="11" r="7"/><line x1="20" y1="20" x2="16.2" y2="16.2"/></symbol>
<symbol id="i-filter" viewBox="0 0 24 24"><line x1="4" y1="6" x2="20" y2="6"/><line x1="7" y1="12" x2="17" y2="12"/><line x1="10" y1="18" x2="14" y2="18"/></symbol>
<symbol id="i-x" viewBox="0 0 24 24"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></symbol>
<symbol id="i-check" viewBox="0 0 24 24"><polyline points="20 6 9 17 4 12"/></symbol>
<symbol id="i-clock" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><polyline points="12 7 12 12 15.5 14"/></symbol>
<symbol id="i-warning" viewBox="0 0 24 24"><path d="M10.29 3.86 1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z"/><line x1="12" y1="9" x2="12" y2="13"/><line x1="12" y1="17" x2="12.01" y2="17"/></symbol>
<symbol id="i-refresh" viewBox="0 0 24 24"><polyline points="23 4 23 10 17 10"/><polyline points="1 20 1 14 7 14"/><path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"/></symbol>
<symbol id="i-grid" viewBox="0 0 24 24"><rect x="3" y="3" width="7" height="7" rx="1"/><rect x="14" y="3" width="7" height="7" rx="1"/><rect x="14" y="14" width="7" height="7" rx="1"/><rect x="3" y="14" width="7" height="7" rx="1"/></symbol>
<symbol id="i-list" viewBox="0 0 24 24"><line x1="8" y1="6" x2="21" y2="6"/><line x1="8" y1="12" x2="21" y2="12"/><line x1="8" y1="18" x2="21" y2="18"/><line x1="3" y1="6" x2="3.01" y2="6"/><line x1="3" y1="12" x2="3.01" y2="12"/><line x1="3" y1="18" x2="3.01" y2="18"/></symbol>
<symbol id="i-arrow-down" viewBox="0 0 24 24"><line x1="12" y1="5" x2="12" y2="19"/><polyline points="19 12 12 19 5 12"/></symbol>
<symbol id="i-grip" viewBox="0 0 24 24"><line x1="5" y1="9" x2="19" y2="9"/><line x1="5" y1="15" x2="19" y2="15"/></symbol>
<symbol id="i-arrow-up" viewBox="0 0 24 24"><line x1="12" y1="19" x2="12" y2="5"/><polyline points="5 12 12 5 19 12"/></symbol>
<symbol id="i-arrow-left" viewBox="0 0 24 24"><line x1="19" y1="12" x2="5" y2="12"/><polyline points="12 19 5 12 12 5"/></symbol>
<symbol id="i-external" viewBox="0 0 24 24"><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/><polyline points="15 3 21 3 21 9"/><line x1="10" y1="14" x2="21" y2="3"/></symbol>
<symbol id="i-play" viewBox="0 0 24 24"><polygon points="6 4 20 12 6 20 6 4"/></symbol>
<symbol id="i-flag" viewBox="0 0 24 24"><path d="M4 15s1-1 4-1 5 2 8 2 4-1 4-1V3s-1 1-4 1-5-2-8-2-4 1-4 1z"/><line x1="4" y1="22" x2="4" y2="15"/></symbol>
<symbol id="i-block" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><line x1="5.6" y1="5.6" x2="18.4" y2="18.4"/></symbol>
<symbol id="i-eye" viewBox="0 0 24 24"><path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/></symbol>
<symbol id="i-eye-off" viewBox="0 0 24 24"><path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19m-6.72-1.07a3 3 0 1 1-4.24-4.24"/><line x1="1" y1="1" x2="23" y2="23"/></symbol>
<symbol id="i-grip" viewBox="0 0 24 24"><circle cx="9" cy="6" r="1.5" fill="currentColor" stroke="none"/><circle cx="15" cy="6" r="1.5" fill="currentColor" stroke="none"/><circle cx="9" cy="12" r="1.5" fill="currentColor" stroke="none"/><circle cx="15" cy="12" r="1.5" fill="currentColor" stroke="none"/><circle cx="9" cy="18" r="1.5" fill="currentColor" stroke="none"/><circle cx="15" cy="18" r="1.5" fill="currentColor" stroke="none"/></symbol>
<symbol id="i-terminal" viewBox="0 0 24 24"><polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/></symbol>
<symbol id="i-info" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><line x1="12" y1="16" x2="12" y2="12"/><line x1="12" y1="8" x2="12.01" y2="8"/></symbol>
<symbol id="i-check-circle" viewBox="0 0 24 24"><path d="M21 11.08V12a9 9 0 1 1-5.34-8.22"/><polyline points="21 4 12 13.01 9 10.01"/></symbol>
<symbol id="i-dice" viewBox="0 0 24 24"><rect x="3" y="3" width="18" height="18" rx="4"/><circle cx="8" cy="8" r="1.3" fill="currentColor"/><circle cx="16" cy="8" r="1.3" fill="currentColor"/><circle cx="12" cy="12" r="1.3" fill="currentColor"/><circle cx="8" cy="16" r="1.3" fill="currentColor"/><circle cx="16" cy="16" r="1.3" fill="currentColor"/></symbol>
<symbol id="i-edit" viewBox="0 0 24 24"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z"/></symbol>
<symbol id="i-stop" viewBox="0 0 24 24"><rect x="6" y="6" width="12" height="12" rx="2"/></symbol>
<symbol id="i-bookmark" viewBox="0 0 24 24"><path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z"/></symbol>
<symbol id="i-plus" viewBox="0 0 24 24"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></symbol>
<symbol id="i-minus" viewBox="0 0 24 24"><line x1="5" y1="12" x2="19" y2="12"/></symbol>
<symbol id="i-star" viewBox="0 0 24 24"><polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2" fill="currentColor"/></symbol>
<symbol id="i-sparkles" viewBox="0 0 24 24"><path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9L12 3z"/><path d="M19 15l.9 2.1L22 18l-2.1.9L19 21l-.9-2.1L16 18l2.1-.9L19 15z"/><path d="M5 2l.7 1.7L7.4 4.4 5.7 5.1 5 6.8 4.3 5.1 2.6 4.4 4.3 3.7 5 2z"/></symbol>
<symbol id="i-users" viewBox="0 0 24 24"><path d="M17 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M23 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/></symbol>
<symbol id="i-copy" viewBox="0 0 24 24"><rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></symbol>
<symbol id="i-gamepad" viewBox="0 0 24 24"><rect x="2" y="6" width="20" height="12" rx="4"/><line x1="6" y1="12" x2="10" y2="12"/><line x1="8" y1="10" x2="8" y2="14"/><circle cx="15.5" cy="11" r="0.8" fill="currentColor"/><circle cx="17.5" cy="13" r="0.8" fill="currentColor"/></symbol>
<symbol id="i-sun" viewBox="0 0 24 24"><circle cx="12" cy="12" r="4"/><line x1="12" y1="2" x2="12" y2="5"/><line x1="12" y1="19" x2="12" y2="22"/><line x1="4.93" y1="4.93" x2="7.05" y2="7.05"/><line x1="16.95" y1="16.95" x2="19.07" y2="19.07"/><line x1="2" y1="12" x2="5" y2="12"/><line x1="19" y1="12" x2="22" y2="12"/><line x1="4.93" y1="19.07" x2="7.05" y2="16.95"/><line x1="16.95" y1="7.05" x2="19.07" y2="4.93"/></symbol>
<symbol id="i-moon" viewBox="0 0 24 24"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></symbol>
<symbol id="i-monitor" viewBox="0 0 24 24"><rect x="2" y="3" width="20" height="14" rx="2"/><line x1="8" y1="21" x2="16" y2="21"/><line x1="12" y1="17" x2="12" y2="21"/></symbol>
<symbol id="i-settings" viewBox="0 0 24 24"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06A1.65 1.65 0 0 0 4.68 15a1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06A1.65 1.65 0 0 0 9 4.68a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06A1.65 1.65 0 0 0 19.4 9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></symbol>
</svg>
""".trimIndent()
