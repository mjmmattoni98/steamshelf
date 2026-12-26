package dev.steamshelf.server.views.shelf

import dev.steamshelf.server.views.completionPromptCard

import dev.steamshelf.media.MediaLocale
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.server.views.ICON_SPRITE
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.syncBar
import io.ktor.http.encodeURLPathPart
import kotlinx.html.BODY
import kotlinx.html.ButtonType
import kotlinx.html.HTML
import kotlinx.html.MAIN
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.id
import kotlinx.html.img
import kotlinx.html.lang
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.title
import kotlinx.html.unsafe

/** The unified OmniShelf pages. Paths live here so the cutover to `/` changes one place. */
enum class ShelfNav { HOME, LIBRARY, EXPLORE, LISTS, STATS, SETTINGS, NONE }

object ShelfPaths {
    const val HOME = "/"
    const val LIBRARY = "/library"
    const val EXPLORE = "/explore"
    const val LISTS = "/lists"
    const val STATS = "/stats"
    const val SETTINGS = "/settings"

    /** Owned games keep their /games/{appId} page (its forms and polling live there); everything else is /titles/{key}. */
    fun title(key: String): String {
        val appId = key.takeIf { it.startsWith("owned-") }?.removePrefix("owned-")?.toIntOrNull()
        return if (appId != null) "/games/$appId" else "/titles/${key.encodeURLPathPart()}"
    }
}

/** Picks the Spanish or English text for the page's locale. */
class Tx(val locale: MediaLocale) {
    val es: Boolean get() = locale == MediaLocale.ES

    operator fun invoke(es: String, en: String): String = if (this.es) es else en

    /** Shared string by key from i18n/shared_strings.json (same source as Android strings.xml). */
    fun shared(key: String): String = dev.steamshelf.i18n.SharedStrings.text(key, locale)

    fun sharedPlural(name: String, count: Long): String = dev.steamshelf.i18n.SharedStrings.formatPlural(name, count, locale)
}

/** A whole page in the direction C look; [title] goes before " · OmniShelf" in the browser tab. */
fun HTML.shelfPage(
    title: String?,
    chrome: PageChrome,
    nav: ShelfNav,
    bodyClass: String = "",
    content: MAIN.(Tx) -> Unit,
) {
    val t = Tx(chrome.locale)
    lang = if (t.es) "es" else "en"
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1, viewport-fit=cover")
        meta(name = "color-scheme", content = "light dark")
        script {
            unsafe {
                +"""try{var s=localStorage.getItem("color-scheme");if(s==="light"||s==="dark")document.querySelector('meta[name="color-scheme"]').content=s;}catch(e){}"""
            }
        }
        meta(name = "theme-color", content = "#0c0d10") { attributes["media"] = "(prefers-color-scheme: dark)" }
        meta(name = "theme-color", content = "#f4f4f6") { attributes["media"] = "(prefers-color-scheme: light)" }
        meta(name = "htmx-config", content = """{"historyCacheSize":0,"scrollIntoViewOnBoost":false,"defaultFocusScroll":false}""")
        title { +(title?.let { "$it · OmniShelf" } ?: "OmniShelf") }
        link(rel = "manifest", href = "/manifest.webmanifest")
        link(rel = "icon", href = "/static/icon.svg", type = "image/svg+xml")
        link(rel = "apple-touch-icon", href = "/static/icon-192.png")
        link(rel = "preload", href = "/static/fonts/space-grotesk-latin.woff2") {
            attributes["as"] = "font"
            attributes["type"] = "font/woff2"
            attributes["crossorigin"] = ""
        }
        link(rel = "stylesheet", href = "/static/app.css?v=${chrome.assetVersion}")
        link(rel = "stylesheet", href = "/static/shelf.css?v=${chrome.assetVersion}")
        script(src = "/static/htmx.min.js?v=${chrome.assetVersion}") { defer = true }
        script(src = "/static/app.js?v=${chrome.assetVersion}") { defer = true }
    }
    body(classes = "shelf s-page $bodyClass".trim()) {
        unsafe { +ICON_SPRITE }
        a(href = "#main", classes = "skip-link") { +t("Saltar al contenido", "Skip to content") }
        shelfHeader(chrome, nav, t)
        main {
            id = "main"
            chrome.persistenceWarning?.let { warning ->
                div("om-feedback error") {
                    attributes["role"] = "alert"
                    icon("warning")
                    span { +warning }
                }
            }
            if (chrome.libraryStale) {
                div("om-feedback error s-stale-banner") {
                    attributes["role"] = "status"
                    span { +t("Biblioteca desactualizada: Steam no devolvió una copia completa o falló la última consulta. Se conserva tu última biblioteca buena.", "Library may be out of date: Steam did not return a complete response or the last check failed. Showing your last complete library.") }
                }
            }
            if (chrome.finishPromptShelf != null && chrome.finishPrompts.isNotEmpty()) {
                div("s-wrap") { completionPromptCard(chrome.finishPrompts, chrome.finishPromptShelf, t) }
            }
            content(t)
        }
        div("toasts") {
            id = "toasts"
            attributes["role"] = "region"
            attributes["aria-label"] = t("Notificaciones", "Notifications")
        }
        div("sr-only") {
            p { +t("Avisos para lectores de pantalla", "Screen reader announcements") }
            div {
                id = "announcer"
                attributes["aria-live"] = "polite"
            }
        }
    }
}

internal fun BODY.shelfHeader(chrome: PageChrome, active: ShelfNav, t: Tx) {
    header("s-header") {
        a(href = ShelfPaths.HOME, classes = "s-brand") {
            img(src = "/static/icon.svg", alt = "") { width = "26"; height = "26" }
            span { +"OmniShelf" }
        }
        val account = chrome.account ?: return@header
        nav("s-nav") {
            attributes["aria-label"] = t("Navegación principal", "Primary navigation")
            navLink(ShelfPaths.HOME, "home", t("Inicio", "Home"), active == ShelfNav.HOME)
            navLink(ShelfPaths.LIBRARY, "library", t("Biblioteca", "Library"), active == ShelfNav.LIBRARY)
            navLink(ShelfPaths.EXPLORE, "compass", t("Explorar", "Explore"), active == ShelfNav.EXPLORE)
            navLink(ShelfPaths.LISTS, "bookmark", t("Listas", "Lists"), active == ShelfNav.LISTS)
            navLink(ShelfPaths.STATS, "chart", t("Estadísticas", "Stats"), active == ShelfNav.STATS)
        }
        div("s-header-end") {
            val sync = chrome.sync ?: SyncStatus()
            syncBar(sync, t.es)
            val syncLabel = t("Sincronizar ahora", "Sync now")
            button(type = ButtonType.button, classes = if (sync.running) "icon-btn spinning" else "icon-btn") {
                id = "sync-now"
                attributes["hx-post"] = "/sync"
                attributes["hx-swap"] = "none"
                attributes["title"] = syncLabel
                attributes["aria-label"] = syncLabel
                if (sync.running) attributes["disabled"] = "disabled"
                icon("refresh")
            }
            val settingsLabel = t("Ajustes", "Settings")
            a(href = ShelfPaths.SETTINGS, classes = if (active == ShelfNav.SETTINGS) "avatar-link active" else "avatar-link") {
                if (active == ShelfNav.SETTINGS) attributes["aria-current"] = "page"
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

/** The icon only shows on phones, where the same links become the bar at the bottom. */
private fun kotlinx.html.NAV.navLink(href: String, iconName: String, label: String, current: Boolean) {
    a(href = href) {
        if (current) attributes["aria-current"] = "page"
        icon(iconName)
        span { +label }
    }
}
