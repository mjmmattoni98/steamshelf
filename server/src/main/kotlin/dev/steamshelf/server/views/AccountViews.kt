package dev.steamshelf.server.views

import dev.steamshelf.data.LibraryImport
import dev.steamshelf.data.SyncPrefs
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.PACE_RANGE
import dev.steamshelf.model.Account
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.server.Format
import dev.steamshelf.server.STORE_LANGUAGES
import dev.steamshelf.server.ServerPrefs
import dev.steamshelf.server.label
import dev.steamshelf.server.library.key
import dev.steamshelf.shelf.DEFAULT_PAGES_PER_HOUR
import kotlinx.html.ButtonType
import kotlinx.html.FormEncType
import kotlinx.html.fieldSet
import kotlinx.html.legend
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.HTMLTag
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.img
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.textArea

private const val API_KEY_PAGE = "https://steamcommunity.com/dev/apikey"

fun HTML.loginPage(chrome: PageChrome, error: String?) {
    val es = chrome.locale == MediaLocale.ES
    page(if (es) "Iniciar sesión" else "Sign in", chrome, "page-auth") {
        div("auth-card") {
            img(src = "/static/icon.svg", alt = "", classes = "auth-logo") { width = "64"; height = "64" }
            h1 { +"OmniShelf" }
            p("lead") {
                +(if (es) "Juegos, películas, series, anime y libros. Guarda tu progreso y descubre qué elegir después."
                else "Games, movies, series, anime, and books. Track your progress and discover what to pick next.")
            }
            if (error != null) p("error-text") {
                attributes["role"] = "alert"
                +error
            }
            a(href = "/auth/steam", classes = "btn primary steam-btn") { +"Sign in through Steam" }
            p("hint") {
                +(if (es) "Inicias sesión en la página oficial de Steam. Steam solo indica a OmniShelf qué cuenta ha accedido; tu contraseña nunca pasa por aquí."
                else "You sign in on Steam's own page. Steam only tells OmniShelf which account signed in; your password never reaches it.")
            }
        }
    }
}

/** Someone other than the owner signed in through Steam. */
fun HTML.notOwnerPage(chrome: PageChrome) {
    page("Not your shelf", chrome, "page-auth") {
        div("auth-card") {
            img(src = "/static/icon.svg", alt = "", classes = "auth-logo") { width = "64"; height = "64" }
            h1 { +"This OmniShelf belongs to another Steam account" }
            p("lead") {
                +"It shows the library of the account that set it up. To use a different account, sign out of that one in OmniShelf's settings first."
            }
            p("hint") {
                +"If Steam signed you in automatically with the wrong account, sign out on "
                a(href = "https://steamcommunity.com", classes = "inline") {
                    attributes["target"] = "_blank"
                    attributes["rel"] = "noopener noreferrer"
                    +"steamcommunity.com"
                }
                +" and try again."
            }
            a(href = "/auth/steam", classes = "btn") { +"Try another account" }
        }
    }
}

/** Second step after signing in through Steam: the Web API key. */
fun HTML.setupPage(chrome: PageChrome, steamId: String, apiKey: String, language: String, country: String, error: String?) {
    page("Connect", chrome, "page-auth") {
        form(action = "/setup", method = FormMethod.post, classes = "auth-card setup") {
            h1 { +"Connect your library" }
            div("step") {
                span("step-label") { +"STEP 1" }
                h2 { +"Your Steam account" }
                p("ok-text") {
                    icon("check-circle")
                    span { +"Signed in through Steam · SteamID $steamId" }
                }
            }
            div("step") {
                span("step-label") { +"STEP 2" }
                h2 { +"Steam Web API key" }
                p {
                    +"Steam only shares your full library and playtime through its Web API, which needs a free personal key. On the key page, enter any domain name (for example \"localhost\") and copy the key."
                }
                a(href = API_KEY_PAGE, classes = "btn") {
                    attributes["target"] = "_blank"
                    attributes["rel"] = "noopener noreferrer"
                    span { +"Get your API key" }
                    icon("external")
                }
                label("field") {
                    span { +"API key" }
                    input(type = InputType.text, name = "api_key", classes = "mono") {
                        value = apiKey
                        required = true
                        attributes["autocomplete"] = "off"
                        attributes["spellcheck"] = "false"
                        attributes["autocapitalize"] = "off"
                        attributes["pattern"] = "[0-9A-Fa-f]{32}"
                        attributes["title"] = "32 letters and numbers (0–9, A–F)"
                    }
                }
            }
            div("step") {
                span("step-label") { +"STEP 3" }
                h2 { +"Store language" }
                storeFields(language, country)
            }
            if (error != null) p("error-text") { +error }
            button(type = ButtonType.submit, classes = "btn primary") { +"Connect" }
            p("hint") { +"Your key stays on this server and is only sent to api.steampowered.com." }
        }
    }
}

private fun FlowContent.storeFields(language: String, country: String) {
    p("hint") {
        +"Store descriptions and tag names are fetched in this language (English where Steam has no translation). The country decides which store entries are available."
    }
    div("field-row") {
        label("field") {
            span { +"Language" }
            select {
                name = "language"
                STORE_LANGUAGES.forEach { (code, name) ->
                    option {
                        value = code
                        selected = code == language
                        +name
                    }
                }
            }
        }
        label("field narrow") {
            span { +"Country" }
            input(type = InputType.text, name = "country", classes = "mono") {
                value = country
                maxLength = "2"
                required = true
                attributes["pattern"] = "[A-Za-z]{2}"
                attributes["title"] = "Two-letter country code, e.g. US or ES"
                attributes["autocapitalize"] = "characters"
                attributes["spellcheck"] = "false"
            }
        }
    }
}

data class SettingsModel(
    val account: Account,
    val syncPrefs: SyncPrefs,
    val serverPrefs: ServerPrefs,
    val sync: SyncStatus,
    val version: String,
    val now: Long,
    val keyError: String? = null,
    val importedCounts: Map<LibrarySource, Int> = emptyMap(),
    val heroicAvailable: Boolean = false,
    val heroicResult: String? = null,
    val serverUrl: String = "",
    val newApiToken: String? = null,
    val familyCount: Int = 0,
    val familyError: String? = null,
    /** Null for the default pace. */
    val pagesPerHour: Int? = null,
    val importing: Boolean = false,
    val agentTokens: List<dev.steamshelf.server.AgentTokenInfo> = emptyList(),
    val newAgentToken: String? = null,
    val newAgentTokenLabel: String? = null,
    val buildCommit: String = "",
    val imageTag: String = "latest",
    val imageRef: String = "",
    val libraryStale: Boolean = false,
)

fun HTML.settingsPage(model: SettingsModel, chrome: PageChrome) {
    page("Settings", chrome, "page-settings", activeNav = NavSection.SETTINGS) {
        settingsContent(model)
    }
}

/** htmx forms on this page replace the whole #settings block with the one in the response. */
private fun HTMLTag.settingsTarget() {
    attributes["hx-target"] = "#settings"
    attributes["hx-select"] = "#settings"
    attributes["hx-swap"] = "outerHTML"
}

/** Reading pace, backups and imported histories. */
private fun FlowContent.dataSections(model: SettingsModel) {
    section("card") {
        id = "reading"
        h2 { +"Reading pace" }
        form(action = "/settings/pace", method = FormMethod.post, classes = "inline-form") {
            label("field narrow") {
                span { +"Pages an hour" }
                input(type = InputType.number, name = "pages") {
                    value = (model.pagesPerHour ?: DEFAULT_PAGES_PER_HOUR).toString()
                    min = PACE_RANGE.first.toString()
                    max = PACE_RANGE.last.toString()
                    attributes["aria-describedby"] = "pace-hint"
                    attributes["inputmode"] = "numeric"
                }
            }
            p("hint") {
                id = "pace-hint"
                +"Turns page counts into time in Tonight, the time filters and Stats. Also used on a paired phone."
            }
            div("actions") { button(type = ButtonType.submit, classes = "btn primary") { +"Save pace" } }
        }
    }
    section("card") {
        id = "data"
        h2 { +"Backup and import" }
        p("hint") { +"The backup has your titles, notes, lists, ratings, dates, game statuses and saved views. It has no Steam key, tokens or connected services, but it does have your private notes." }
        div("actions") {
            a(href = "/settings/backup", classes = "btn primary") { attributes["download"] = ""; +"Download backup (.json)" }
            a(href = "/settings/backup?includeImages=1", classes = "btn") { attributes["download"] = ""; +"Backup with private images (.zip)" }
            a(href = "/settings/library.csv", classes = "btn") { attributes["download"] = ""; +"Export as a spreadsheet (CSV)" }
            a(href = "/settings/import", classes = "btn") { +(if (model.importing) "Continue importing" else "Import Goodreads, Letterboxd or MyAnimeList") }
        }
        details {
            summary("btn") { +"Restore a backup" }
            form(action = "/settings/restore", method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "inline-form") {
                attributes["aria-label"] = "Restore a backup"
                label("field") {
                    span { +"Backup file (.json or .zip with images)" }
                    input(type = InputType.file, name = "file") { required = true; accept = ".json,.zip,application/json,application/zip" }
                }
                fieldSet("s-check") {
                    legend { +"What to do with what is here now" }
                    label {
                        input(type = InputType.radio, name = "mode") { value = "merge"; checked = true }
                        span { +"Keep it, and add what is missing" }
                    }
                    label {
                        input(type = InputType.radio, name = "mode") { value = "replace" }
                        span { +"Replace it with the backup" }
                    }
                }
                div("actions") { button(type = ButtonType.submit, classes = "btn primary") { +"Restore" } }
            }
        }
    }
}

fun FlowContent.settingsContent(model: SettingsModel) {
    val account = model.account
    div("settings") {
        id = "settings"
        a(href = "/", classes = "back-link") {
            attributes["data-back"] = ""
            icon("arrow-left")
            span { +"Home" }
        }
        h1 { +"Settings" }
        a("/settings/integrations", classes = "btn primary") {
            icon("sparkles")
            +"AI, reviews & art · OpenRouter, TMDB, Trakt, Hardcover & SteamGridDB"
        }
        settingsPersonalSections(model)
        if (model.libraryStale) {
            section("card") {
                attributes["role"] = "status"
                h2 { +"Library out of date" }
                p { +"Steam didn't return a complete library in the last sync. The last complete library is still shown and sync will retry automatically." }
            }
        }

        section("card") {
            h2 { +"Steam account" }
            div("account-row") {
                account.avatarUrl?.let { img(src = it, alt = "", classes = "avatar large") { width = "56"; height = "56" } }
                div {
                    strong { +account.personaName.ifBlank { "Steam user" } }
                    p("hint") { +"SteamID ${account.steamId}" }
                }
                account.profileUrl?.let {
                    a(href = it, classes = "btn ghost") {
                        attributes["target"] = "_blank"
                        attributes["rel"] = "noopener noreferrer"
                        span { +"View profile" }
                        icon("external")
                    }
                }
            }
            div("setting-line") {
                div {
                    strong { +"Steam Web API key" }
                    p("hint mono") { +"••••••••••••••••••••••••••••${account.apiKey.takeLast(4)}" }
                }
            }
            details("change-key") {
                if (model.keyError != null) attributes["open"] = "open"
                summary("btn") { +"Change API key" }
                form(classes = "inline-form") {
                    attributes["hx-post"] = "/settings/api-key"
                    settingsTarget()
                    label("field") {
                        span { +"New API key" }
                        input(type = InputType.text, name = "api_key", classes = "mono") {
                            required = true
                            attributes["autocomplete"] = "off"
                            attributes["spellcheck"] = "false"
                            attributes["autocapitalize"] = "off"
                        }
                    }
                    if (model.keyError != null) p("error-text") { +model.keyError }
                    div("actions") {
                        button(type = ButtonType.submit, classes = "btn primary") { +"Save" }
                        a(href = API_KEY_PAGE, classes = "btn ghost") {
                            attributes["target"] = "_blank"
                            attributes["rel"] = "noopener noreferrer"
                            span { +"Open the Steam key page" }
                            icon("external")
                        }
                    }
                }
            }
            div("actions") {
                button(type = ButtonType.button, classes = "btn danger") {
                    attributes["hx-post"] = "/settings/sign-out"
                    attributes["hx-confirm"] =
                        "Sign out? This deletes your API key, media library, notes, lists, ratings, history, game statuses and hand-picked matches from this server. Download a backup first if you may want them back."
                    +"Sign out"
                }
            }
        }

        dataSections(model)

        section("card") {
            id = "mobile-sync"
            h2 { +"Mobile app & API" }
            p("hint") {
                +"Connect the OmniShelf Android app to this server (for example over Tailscale) to share your library, game statuses, imported platforms and HowLongToBeat matches."
            }
            if (model.serverUrl.isNotBlank()) {
                div("setting-line") {
                    div {
                        strong { +"Server address" }
                        p("hint mono") { +model.serverUrl }
                    }
                    button(type = ButtonType.button, classes = "btn ghost copy-btn") {
                        attributes["data-copy"] = model.serverUrl
                        attributes["aria-label"] = "Copy server address"
                        icon("copy")
                        span { +"Copy" }
                    }
                }
            }
            model.newApiToken?.let { token ->
                div("setting-line token-reveal") {
                    div {
                        strong { +"New access token" }
                        p("hint") { +"Copy this token into the Android app now. For your security it won't be shown again." }
                        p("mono") {
                            id = "api-token-value"
                            code { +token }
                        }
                    }
                    button(type = ButtonType.button, classes = "btn copy-btn") {
                        attributes["data-copy"] = token
                        attributes["aria-label"] = "Copy access token"
                        icon("copy")
                        span { +"Copy" }
                    }
                }
            }
            p("hint") {
                +if (model.serverPrefs.hasApiToken) "An access token is active." else "No access token created yet."
            }
            div("actions") {
                form(action = "/settings/api-token", method = FormMethod.post) {
                    attributes["hx-post"] = "/settings/api-token"
                    if (model.serverPrefs.hasApiToken) {
                        attributes["hx-confirm"] = "Generate a new access token? Devices using the current token will need the new one."
                    }
                    settingsTarget()
                    button(type = ButtonType.submit, classes = "btn primary") {
                        +if (model.serverPrefs.hasApiToken) "Regenerate token" else "Create access token"
                    }
                }
                if (model.serverPrefs.hasApiToken) {
                    form(action = "/settings/api-token/revoke", method = FormMethod.post) {
                        attributes["hx-post"] = "/settings/api-token/revoke"
                        attributes["hx-confirm"] = "Revoke the access token? Connected mobile apps will no longer be able to sync."
                        settingsTarget()
                        button(type = ButtonType.submit, classes = "btn danger") { +"Revoke token" }
                    }
                }
            }
        }

        section("card") {
            id = "platform-libraries"
            h2 { +"Other game libraries" }
            if (model.heroicAvailable) {
                val path = "/settings/libraries/heroic"
                form(action = path, method = FormMethod.post) {
                    attributes["aria-label"] = "Heroic libraries"
                    attributes["hx-post"] = path
                    attributes["hx-disabled-elt"] = "find button"
                    settingsTarget()
                    p("hint") { +"Sync replaces your Epic and GOG lists with the latest copies saved by Heroic on the server." }
                    div("actions") {
                        button(type = ButtonType.submit, classes = "btn") { +"Sync from Heroic" }
                    }
                    model.heroicResult?.let { result -> p("hint") { +result } }
                }
            }
            p("hint") { +"You can also import a list from Playnite or enter your titles." }
            LibrarySource.importable.forEach { source ->
                val count = model.importedCounts[source]
                div("setting-line") {
                    div {
                        strong { +source.label }
                        p("hint") { +if (count == null) "No games imported" else "$count ${if (count == 1) "game" else "games"}" }
                    }
                    a(href = "/settings/libraries/${source.key}", classes = "btn") {
                        attributes["aria-label"] = "${if (count == null) "Import" else "Edit"} ${source.label} library"
                        +if (count == null) "Import" else "Edit"
                    }
                }
            }
        }

        section("card") {
            id = "steam-family"
            h2 { +"Steam Family" }
            p("hint") {
                +"Games other members of your Steam Family share with you. Steam only lists them for a signed-in session, "
                +"not for the API key, so paste a sign-in token below. It's used once and not saved; the list is kept until you refresh it."
            }
            div("setting-line") {
                div {
                    strong { +"Family games" }
                    p("hint") {
                        +if (model.familyCount == 0) "None imported" else "${model.familyCount} ${if (model.familyCount == 1) "game" else "games"}"
                    }
                }
                if (model.familyCount > 0) {
                    form(action = "/settings/family/remove", method = FormMethod.post) {
                        attributes["hx-post"] = "/settings/family/remove"
                        attributes["hx-confirm"] = "Remove the Steam Family games from your library?"
                        settingsTarget()
                        button(type = ButtonType.submit, classes = "btn danger") { +"Remove" }
                    }
                }
            }
            details("change-key") {
                if (model.familyError != null) attributes["open"] = "open"
                summary("btn") { +if (model.familyCount == 0) "Import family games" else "Refresh family games" }
                form(classes = "inline-form") {
                    attributes["hx-post"] = "/settings/family"
                    attributes["hx-disabled-elt"] = "find button"
                    settingsTarget()
                    p("hint") {
                        +"1. Sign in on the Steam store in this browser. 2. Open the token page. "
                        +"3. Copy everything it shows (or just the webapi_token value) and paste it here."
                    }
                    label("field") {
                        span { +"Sign-in token" }
                        input(type = InputType.password, name = "token", classes = "mono") {
                            required = true
                            attributes["autocomplete"] = "off"
                            attributes["spellcheck"] = "false"
                            attributes["autocapitalize"] = "off"
                        }
                    }
                    if (model.familyError != null) p("error-text") { +model.familyError }
                    div("actions") {
                        button(type = ButtonType.submit, classes = "btn primary") { +"Import" }
                        a(href = SteamApi.STORE_TOKEN_URL, classes = "btn ghost") {
                            attributes["target"] = "_blank"
                            attributes["rel"] = "noopener noreferrer"
                            span { +"Open the token page" }
                            icon("external")
                        }
                    }
                }
            }
        }

        section("card") {
            h2 { +"Data sources" }
            form(classes = "switch-list") {
                attributes["hx-post"] = "/settings/sources"
                attributes["hx-trigger"] = "change"
                settingsTarget()
                settingSwitch("ProtonDB ratings", "Fetch Linux/Proton compatibility for every game.", "protondb", model.syncPrefs.autoProtonDb)
                settingSwitch(
                    "HowLongToBeat times",
                    "Look up every game on HowLongToBeat. Big libraries take a few minutes the first time; results are cached for a month.",
                    "hltb",
                    model.syncPrefs.autoHltb,
                )
                settingSwitch("Include free games", "Show free-to-play games you've launched.", "free_games", model.syncPrefs.includeFreeGames)
            }
        }

        section("card") {
            h2 { +"Steam store" }
            form(classes = "store-form") {
                attributes["hx-post"] = "/settings/store"
                settingsTarget()
                storeFields(model.serverPrefs.storeLanguage, model.serverPrefs.storeCountry)
                div("actions") { button(type = ButtonType.submit, classes = "btn primary") { +"Save" } }
            }
        }

        section("card") {
            h2 { +"Sync" }
            p {
                id = "settings-sync-status"
                +when {
                    model.sync.running -> model.sync.label() + "…"
                    model.syncPrefs.lastLibrarySync > 0 -> "Library last synced ${Format.relativeTime(model.syncPrefs.lastLibrarySync, model.now)}"
                    else -> "Not synced yet"
                }
            }
            p("hint") { +"The library syncs by itself every six hours, whether or not this page is open." }
            div("actions") {
                button(type = ButtonType.button, classes = "btn primary") {
                    attributes["hx-post"] = "/sync"
                    attributes["hx-swap"] = "none"
                    +"Sync now"
                }
                button(type = ButtonType.button, classes = "btn") {
                    attributes["hx-post"] = "/sync/refresh"
                    attributes["hx-swap"] = "none"
                    +"Refresh everything"
                }
                button(type = ButtonType.button, classes = "btn") {
                    attributes["hx-post"] = "/sync/clear-cache"
                    attributes["hx-swap"] = "none"
                    attributes["hx-confirm"] = "Clear all cached ratings, times and store data and fetch them again?"
                    +"Clear cache"
                }
            }
            p("hint") {
                +"Refresh re-downloads ratings and times even if they're cached. Your hand-picked HowLongToBeat matches, personal ratings and game statuses are kept."
            }
        }

        section("card") {
            h2 { +"Appearance" }
            p("hint") {
                +"Choose how OmniShelf looks on this browser. System follows your device theme automatically."
            }
            div("segmented theme-control") {
                attributes["role"] = "radiogroup"
                attributes["aria-label"] = "Color scheme"
                attributes["data-theme-control"] = ""
                label {
                    input(type = InputType.radio, name = "theme_scheme") {
                        value = "system"
                        checked = true
                    }
                    icon("monitor")
                    span {
                        attributes["data-theme-system-label"] = ""
                        +"System"
                    }
                }
                label {
                    input(type = InputType.radio, name = "theme_scheme") {
                        value = "light"
                    }
                    icon("sun")
                    span { +"Light" }
                }
                label {
                    input(type = InputType.radio, name = "theme_scheme") {
                        value = "dark"
                    }
                    icon("moon")
                    span { +"Dark" }
                }
            }
        }

        section("card") {
            h2 { +"About" }
            img(src = "/static/tmdb.svg", alt = "TMDB") { width = "110" }
            p("hint") { +"This product uses the TMDB API but is not endorsed or certified by TMDB." }
            p("hint") {
                +"OmniShelf ${model.version}. Library data from the Steam Web API, compatibility ratings from ProtonDB and completion times from HowLongToBeat. Not affiliated with Valve, ProtonDB or HowLongToBeat."
            }
            div("actions") {
                a(href = "https://www.protondb.com", classes = "btn ghost") {
                    attributes["target"] = "_blank"
                    attributes["rel"] = "noopener noreferrer"
                    span { +"ProtonDB" }
                    icon("external")
                }
                a(href = "https://howlongtobeat.com", classes = "btn ghost") {
                    attributes["target"] = "_blank"
                    attributes["rel"] = "noopener noreferrer"
                    span { +"HowLongToBeat" }
                    icon("external")
                }
            }
        }
    }
}

private fun FlowContent.settingSwitch(title: String, hint: String, name: String, on: Boolean) {
    label("switch-row") {
        span("switch-text") {
            strong { +title }
            span("hint") { +hint }
        }
        // Unchecked boxes aren't submitted, so the server reads a missing name as "off".
        input(type = InputType.checkBox, name = name, classes = "switch") {
            value = "1"
            checked = on
            attributes["role"] = "switch"
        }
    }
}

fun HTML.errorPage(
    chrome: PageChrome,
    title: String,
    message: String,
    backHref: String = "/",
    backLabel: String? = null,
    activeNav: NavSection = NavSection.OTHER,
) {
    val es = chrome.locale == MediaLocale.ES
    val label = backLabel ?: if (backHref.startsWith("/media")) {
        if (es) "Volver a Multimedia" else "Back to media"
    } else {
        if (es) "Volver a la biblioteca" else "Back to the library"
    }
    page(title, chrome, "page-auth", activeNav) {
        div("auth-card") {
            h1 { +title }
            p("lead") { +message }
            a(href = backHref, classes = "btn primary") { +label }
        }
    }
}

fun HTML.libraryImportPage(chrome: PageChrome, source: LibrarySource, games: String, saved: Boolean, error: String? = null) {
    val path = "/settings/libraries/${source.key}"
    page("${source.label} library", chrome, "page-settings", activeNav = NavSection.SETTINGS) {
        div("settings") {
            a(href = "/settings#platform-libraries", classes = "back-link") {
                icon("arrow-left")
                span { +"Settings" }
            }
            h1 {
                id = "import-title"
                +"${source.label} library"
            }
            section("card") {
                form(action = path, method = FormMethod.post, classes = "inline-form") {
                    attributes["aria-labelledby"] = "import-title"
                    div("field") {
                        label { attributes["for"] = "import-games"; +"Game list (required)" }
                        p("hint") {
                            id = "import-hint"
                            +"Paste a Playnite export or enter one title per line. A tab followed by total minutes played is optional. Saving replaces this platform’s list."
                        }
                        textArea(rows = "10") {
                            id = "import-games"
                            name = "games"
                            attributes["required"] = "required"
                            attributes["maxlength"] = LibraryImport.MAX_CHARS.toString()
                            attributes["aria-describedby"] = if (error == null) "import-hint" else "import-hint import-error"
                            if (error != null) {
                                attributes["aria-invalid"] = "true"
                                attributes["autofocus"] = "autofocus"
                            }
                            +games
                        }
                        if (error != null) p("error-text") { id = "import-error"; +error }
                    }
                    div("actions") {
                        button(type = ButtonType.submit, classes = "btn primary") { +"Save library" }
                    }
                }
            }
            if (saved) {
                details("card") {
                    summary { +"Remove imported library" }
                    form(action = "$path/remove", method = FormMethod.post) {
                        attributes["aria-label"] = "Remove ${source.label} library"
                        p("hint") { +"Remove all imported ${source.label} titles from your library?" }
                        div("actions") {
                            button(type = ButtonType.submit, classes = "btn danger") { +"Remove ${source.label} library" }
                        }
                    }
                }
            }
        }
    }
}


private fun FlowContent.settingsPersonalSections(model: SettingsModel) {
    section("card") {
        h2 { +"Steam achievements and milestones" }
        p("hint") {
            +"Uses official Steam Web API endpoints (no DLL hooks or overlays). Only played games fetch unlock history; schemas for unplayed games load lazily on their page. A 429 pauses the batch and resumes later."
        }
        form(classes = "switch-list") {
            attributes["hx-post"] = "/settings/sources"
            attributes["hx-trigger"] = "change"
            settingsTarget()
            input(type = InputType.hidden, name = "achievements_form") { value = "1" }
            settingSwitch("Auto-fetch achievements", "Fetch Steam achievements for played games in the background sync.", "auto_achievements", model.syncPrefs.autoAchievements)
            p("hint") { +"Diary milestones (date of the exact unlock crossing each threshold):" }
            for (threshold in listOf(25, 50, 75, 100)) {
                label {
                    input(type = InputType.checkBox, name = "ms_$threshold") { value = "1"; checked = threshold in model.syncPrefs.achievementMilestones }
                    span { +"$threshold %" }
                }
            }
        }
    }

    section("card") {
        id = "session-agents"
        h2 { +"Desktop session agents" }
        p("hint") {
            +"Optional local helper for PC executables you choose. Uses its own scoped token that can ONLY submit session intervals — it cannot read your library, notes or settings."
        }
        form(action = "/settings/agent-tokens", method = FormMethod.post, classes = "inline-form") {
            label("field") {
                span { +"Agent label (e.g. Gaming PC)" }
                input(type = InputType.text, name = "label") { maxLength = "60"; placeholder = "Gaming PC" }
            }
            button(type = ButtonType.submit, classes = "btn primary") { +"Create agent token" }
        }
        val oneTime = model.newAgentToken
        if (oneTime != null) {
            div("om-feedback") {
                attributes["role"] = "status"
                p { +"Token for ${model.newAgentTokenLabel.orEmpty()} (shown only once — copy it now):" }
                p { code { id = "agent-token-value"; +oneTime } }
            }
        }
        if (model.agentTokens.isNotEmpty()) {
            div {
                model.agentTokens.forEach { t ->
                    div("inline-form") {
                        strong { +t.label }
                        span("hint") { +(" · created ${Format.date(t.createdAt / 1000)}" + if (t.lastUsedAt > 0) " · used ${Format.relativeTime(t.lastUsedAt, model.now)}" else " · never used yet") }
                        form(action = "/settings/agent-tokens/revoke", method = FormMethod.post) {
                            input(type = InputType.hidden, name = "id") { value = t.id }
                            button(type = ButtonType.submit, classes = "btn danger ghost") { +"Revoke" }
                        }
                    }
                }
            }
        }
        details {
            summary { +"How to run the desktop agent" }
            p("hint") { +"Build or download the agent package, create its config with --init, put the token above in token or env STEAMSHELF_AGENT_TOKEN, list only the executables you want to watch, and run it:" }
            p { code { +"./gradlew :session-agent:distZip  →  bin/steamshelf-session-agent --config session-agent.json" } }
        }
    }

    section("card") {
        id = "build-info"
        h2 { +"Server version and rollback" }
        p { +"Version ${model.version} · commit" }
        p { code { +model.buildCommit } }
        p("hint") { +("Requested image tag: ${model.imageTag}" + if (model.imageRef.isNotBlank()) " · pinned ref: ${model.imageRef}" else "") }
        p("hint") {
            +"Rollback to an exact tested commit by setting STEAMSHELF_IMAGE_TAG=<full-commit-sha> in .env and running docker compose pull && docker compose up -d. Or pin an immutable digest with STEAMSHELF_IMAGE_REF=ghcr.io/mjmmattoni98/steamshelf-server@sha256:… (images are signed with Cosign and have SBOM and provenance attestations)."
        }
    }
}
