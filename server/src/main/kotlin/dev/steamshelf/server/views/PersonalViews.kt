package dev.steamshelf.server.views

import dev.steamshelf.data.achievements.AchievementMilestone
import dev.steamshelf.data.achievements.AchievementStats
import dev.steamshelf.data.achievements.AchievementStats as SteamAchStats
import dev.steamshelf.data.achievements.GameAchievementDetails
import dev.steamshelf.data.achievements.GameAchievementSummary
import dev.steamshelf.media.ActiveSession
import dev.steamshelf.media.ArtworkOverride
import dev.steamshelf.media.FieldConflict
import dev.steamshelf.media.Kind
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.SgdbAsset
import dev.steamshelf.media.Souvenir
import dev.steamshelf.server.views.shelf.ShelfNav
import dev.steamshelf.model.GameRating
import dev.steamshelf.shelf.AnnualRecap
import dev.steamshelf.shelf.RecapOptions
import dev.steamshelf.shelf.RecapSvg
import kotlinx.html.unsafe
import kotlinx.html.strong
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.shelfPage
import io.ktor.http.encodeURLParameter
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.article
import kotlinx.html.button
import kotlinx.html.id
import kotlinx.html.h1
import kotlinx.html.HTML
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.small
import kotlinx.html.span
import kotlinx.html.summary
import kotlinx.html.textArea
import java.time.Instant
import java.time.ZoneId

data class GamePersonalModel(
    val appId: Int,
    val name: String,
    val gameUuid: String = "",
    val steamOverlayId: Int? = null,
    val summary: GameAchievementSummary? = null,
    val details: GameAchievementDetails? = null,
    val detailsRequested: Boolean = false,
    val showSpoilers: Boolean = false,
    val milestones: List<AchievementMilestone> = emptyList(),
    val souvenirs: List<Souvenir> = emptyList(),
    val artwork: ArtworkOverride? = null,
    val sgdbTab: String = "",
    val sgdbAssets: List<SgdbAsset> = emptyList(),
    val sgdbError: String? = null,
    val nonSteamPlatforms: List<String> = emptyList(),
    val nonSteamIds: Map<String, String> = emptyMap(),
    val activeSession: ActiveSession? = null,
    val now: Long = 0,
)

data class StatsPersonalModel(
    val achievementStats: AchievementStats = AchievementStats(),
    val milestones: List<AchievementMilestone> = emptyList(),
    val souvenirs: List<Souvenir> = emptyList(),
    val sessionMinutesByKind: Map<Kind, Long> = emptyMap(),
    val sessionCount: Int = 0,
)

fun FlowContent.gamePersonalExtras(model: GamePersonalModel, t: Tx) {
    val es = t.es
    // 1. Achievements
    section("s-section") {
        attributes["id"] = "achievements"
        h2 { +t("Logros de Steam", "Steam achievements") }
        val s = model.summary
        if (s == null || s.total == 0) {
            p("s-sub") {
                +when {
                    s?.privateOrUnavailable == true -> t("Los logros de este juego son privados o no están disponibles en Steam.", "Steam achievements for this game are private or unavailable.")
                    model.detailsRequested -> t("Este juego no tiene logros de Steam o aún no se han cargado.", "This game has no Steam achievements or they haven't loaded yet.")
                    else -> t("Pulsa para consultar sus logros oficiales en Steam. Solo se consultan desbloqueos de juegos jugados.", "Load official Steam achievements. Unlock history is only requested for games you've played.")
                }
            }
        } else {
            p {
                strong { +"${s.unlocked}/${s.total} (${s.completionPercent.toInt()}%)" }
                if (s.lastUnlockTime > 0) {
                    span("s-sub") { +(" · " + t("Último desbloqueo: ", "Last unlocked: ") + shortDate(s.lastUnlockTime * 1000)) }
                }
            }
        }
        val baseUrl = "/games/${model.appId}?achievements=1"
        div("link-row") {
            a(href = "$baseUrl#achievements", classes = "btn small") {
                +if (model.details != null) t("Actualizar logros", "Refresh achievements") else t("Ver lista de logros", "Load achievement list")
            }
            a(href = "/games/${model.appId}?achievements=1&refreshAchievements=1#achievements", classes = "btn small ghost") {
                +t("Forzar consulta", "Force refresh")
            }
            if (model.details != null && model.details.items.any { it.info.hidden }) {
                val spoilerUrl = if (model.showSpoilers) "$baseUrl#achievements" else "$baseUrl&spoilers=1#achievements"
                a(href = spoilerUrl, classes = "btn small ghost") {
                    +if (model.showSpoilers) t("Ocultar spoilers de logros", "Hide achievement spoilers") else t("Mostrar logros ocultos", "Show hidden achievements")
                }
            }
        }
        model.details?.let { details ->
            val items = details.items
            if (items.isEmpty()) p("s-sub") { +t("Sin logros en Steam.", "No Steam achievements.") }
            else div("om-achievements-grid") {
                items.take(200).forEach { item ->
                    val mask = item.info.hidden && !item.achieved && !model.showSpoilers
                    div(if (item.achieved) "om-achievement is-unlocked" else "om-achievement") {
                        val iconUrl = if (mask) null else (if (item.achieved) item.info.iconUrl else (item.info.grayIconUrl ?: item.info.iconUrl))
                        if (iconUrl != null && iconUrl.startsWith("https://")) {
                            img(src = iconUrl, alt = "", classes = "om-achievement-icon") { width = "40"; height = "40"; attributes["loading"] = "lazy" }
                        }
                        div {
                            strong { +if (mask) t("Logro oculto", "Hidden achievement") else item.info.displayName.take(120) }
                            if (item.achieved) {
                                p("s-sub") { +(t("Desbloqueado · ", "Unlocked · ") + shortDate(item.unlockTime * 1000)) }
                            } else if (!mask && item.info.description.isNotBlank()) {
                                p("s-sub") { +item.info.description.take(220) }
                            }
                            item.info.globalPercent?.let { pct ->
                                small("s-sub") { +String.format(java.util.Locale.US, "%.1f%% global", pct) }
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Milestones diary and private souvenirs
    section("s-section") {
        h2 { +t("Hitos y souvenirs privados", "Milestones and private souvenirs") }
        p("s-sub") {
            +t(
                "Los souvenirs son capturas tuyas guardadas en tu servidor (o en este dispositivo), nunca públicas y opcionales en la copia de seguridad.",
                "Souvenirs are your own screenshots stored on your server (or device), always private and optional in backups.",
            )
        }
        val milestoneIds = model.milestones.associate { it.id to it }
        val mySouvenirs = model.souvenirs.filter { it.targetKey.startsWith("owned-") || it.targetKey in milestoneIds }
        if (mySouvenirs.isNotEmpty()) {
            div("om-souvenir-grid") {
                mySouvenirs.forEach { s ->
                    article("om-souvenir") {
                        a(href = "/souvenirs/image/${s.imageId}", target = "_blank") {
                            attributes["rel"] = "noopener"
                            img(src = "/souvenirs/image/${s.imageId}", alt = s.title.ifBlank { "Souvenir" }) { attributes["loading"] = "lazy" }
                        }
                        if (s.title.isNotBlank()) strong { +s.title }
                        if (s.caption.isNotBlank()) p("s-sub") { +s.caption }
                        form(action = "/souvenirs/delete", method = FormMethod.post) {
                            hiddenInput("id", s.id)
                            hiddenInput("return_to", "/games/${model.appId}#achievements")
                            button(type = ButtonType.submit, classes = "btn small ghost") { +t("Eliminar souvenir", "Delete souvenir") }
                        }
                    }
                }
            }
        }
        form(action = "/souvenirs/attach", method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "om-form") {
            hiddenInput("return_to", "/games/${model.appId}#achievements")
            label("om-field") {
                span { +t("Destino del souvenir", "Attach souvenir to") }
                select {
                    attributes["name"] = "target_key"
                    option { value = "owned-${model.appId}";  +model.name.take(60)  }
                    model.milestones.forEach { m ->
                        option { value = m.id; +"${m.threshold}% · ${shortDate(m.achievedAt)}" }
                    }
                }
            }
            label("om-field") {
                span { +t("Captura (JPG, PNG o WebP, máx. 4 MB)", "Screenshot (JPG, PNG or WebP, max 4 MB)") }
                input(InputType.file, name = "image_file") { attributes["accept"] = "image/jpeg,image/png,image/webp" }
            }
            label("om-field") {
                span { +t("Pie opcional (privado)", "Optional caption (private)") }
                input(InputType.text, name = "caption") { maxLength = "500" }
            }
            button(type = ButtonType.submit, classes = "btn primary small") { +t("Guardar souvenir", "Save souvenir") }
        }
    }

    // 3. Session timer
    section("s-section") {
        h2 { +t("Sesión de juego", "Play session") }
        titleSessionControls(
            targetKey = "owned-${model.appId}",
            returnTo = "/games/${model.appId}",
            session = model.activeSession,
            now = model.now,
            t = t,
        )
    }

    // 4. Custom artwork & SteamGridDB
    section("s-section") {
        attributes["id"] = "custom-art"
        h2 { +t("Arte personalizado", "Custom artwork") }
        if (model.nonSteamPlatforms.isNotEmpty()) {
            p("s-sub") { +(t("Plataformas: ", "Platforms: ") + model.nonSteamPlatforms.joinToString(", ")) }
        }
        p("s-sub") {
            +t("Elige portada, hero o logo de SteamGridDB, pega una URL HTTPS o sube tu propia imagen. Se guarda en tu servidor y se cachea en el móvil.",
                "Pick cover, hero or logo art from SteamGridDB, paste an HTTPS URL or upload an image. Saved on your server and cached on your phone.")
        }
        val back = "/games/${model.appId}#custom-art"
        form(action = "/games/${model.appId}/artwork", method = FormMethod.post, classes = "om-form") {
            hiddenInput("return_to", back)
            label("om-field") {
                span { +t("Ranura", "Slot") }
                select {
                    attributes["name"] = "slot"
                    option { value = "COVER";  +t("Portada", "Cover")  }
                    option { value = "HERO";  +t("Hero / banner", "Hero / banner")  }
                    option { value = "LOGO";  +t("Logo", "Logo")  }
                }
            }
            label("om-field") {
                span { +t("URL HTTPS de la imagen", "HTTPS image URL") }
                input(InputType.url, name = "url") { placeholder = "https://…" }
            }
            div("actions") {
                button(type = ButtonType.submit, classes = "btn primary small") { +t("Guardar URL", "Save URL") }
                button(type = ButtonType.submit, classes = "btn small") { attributes["name"] = "clear"; value = "1"; +t("Quitar de esta ranura", "Clear this slot") }
            }
        }
        form(action = "/games/${model.appId}/artwork/upload-form", method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "om-form") {
            hiddenInput("return_to", back)
            label("om-field") {
                span { +t("Subir para", "Upload for") }
                select {
                    attributes["name"] = "slot"
                    option { value = "COVER";  +t("Portada", "Cover")  }
                    option { value = "HERO";  +t("Hero", "Hero")  }
                    option { value = "LOGO";  +t("Logo", "Logo")  }
                }
            }
            label("om-field") {
                input(InputType.file, name = "image_file") { attributes["accept"] = "image/jpeg,image/png,image/webp" }
            }
            button(type = ButtonType.submit, classes = "btn small") { +t("Subir archivo", "Upload file") }
        }
        form(action = "/games/${model.appId}/artwork", method = FormMethod.post) {
            hiddenInput("return_to", back)
            hiddenInput("reset", "1")
            button(type = ButtonType.submit, classes = "btn small ghost") { +t("Restaurar arte por defecto", "Restore default artwork") }
        }

        h3 { +t("Explorar SteamGridDB", "Browse SteamGridDB") }
        div("link-row") {
            listOf("grid" to t("Portadas", "Covers"), "hero" to t("Heroes", "Heroes"), "logo" to t("Logos", "Logos")).forEach { (tab, labelText) ->
                a(href = "/games/${model.appId}?artworkPicker=$tab#custom-art", classes = "btn small ${if (model.sgdbTab == tab) "primary" else "ghost"}") { +labelText }
            }
        }
        model.sgdbError?.let { err ->
            p("s-sub") { attributes["role"] = "status"; +(err + " · ") }
            a(href = "/settings/integrations", classes = "btn small ghost") { +t("Configurar SteamGridDB", "Set up SteamGridDB") }
        }
        if (model.sgdbAssets.isNotEmpty()) {
            div("om-sgdb-grid") {
                model.sgdbAssets.forEach { asset ->
                    val slot = when (model.sgdbTab) {
                        "hero" -> "HERO"; "logo" -> "LOGO"; else -> "COVER"
                    }
                    article("om-sgdb-card") {
                        img(src = asset.thumb, alt = "") { attributes["loading"] = "lazy" }
                        form(action = "/games/${model.appId}/artwork", method = FormMethod.post) {
                            hiddenInput("slot", slot)
                            hiddenInput("url", asset.url)
                            hiddenInput("return_to", back)
                            button(type = ButtonType.submit, classes = "btn small primary") {
                                +if (asset.width > 0) "${asset.width}×${asset.height}" else t("Elegir", "Pick")
                            }
                        }
                    }
                }
            }
        }
    }
}

fun FlowContent.homePersonalBanners(conflicts: List<FieldConflict>, sessions: List<ActiveSession>, now: Long, t: Tx) {
    if (conflicts.isEmpty() && sessions.isEmpty()) return
    div("om-home-extras") {
        if (sessions.isNotEmpty()) {
            section("s-box om-session-card") {
                h2 { +t("Sesiones activas", "Active sessions") }
                sessions.forEach { s ->
                    div("om-session-row") {
                        val secs = s.displaySeconds(now)
                        strong { +"${s.title} · ${secs / 3600} h ${(secs % 3600) / 60} min" }
                        if (s.needsConfirmation) {
                            p("s-sub") {
                                attributes["role"] = "status"
                                +t("¿Sigues ahí? Llevas más de ${s.capSeconds / 3600} h y el contador se ha pausado para no contar tiempo olvidado.",
                                    "Still there? Over ${s.capSeconds / 3600} h elapsed; the timer paused so forgotten time isn't counted.")
                            }
                        }
                        div("actions") {
                            sessionButton(t(if (s.runningSince != null) "Pausar" else "Reanudar", if (s.runningSince != null) "Pause" else "Resume"), if (s.runningSince != null) "pause" else "resume", s.id, "/")
                            sessionButton(t("+2 h", "+2 h"), "extend", s.id, "/")
                            form(action = "/sessions/action", method = FormMethod.post, classes = "om-inline-form") {
                                hiddenInput("action", "stop")
                                hiddenInput("session_id", s.id)
                                hiddenInput("return_to", "/")
                                input(InputType.number, name = "duration_minutes") { min = "1"; max = "1440"; placeholder = "min" }
                                button(type = ButtonType.submit, classes = "btn small primary") { +t("Terminar y guardar", "Finish & save") }
                            }
                        }
                    }
                }
            }
        }
        if (conflicts.isNotEmpty()) {
            section("s-box om-conflicts-card") {
                h2 { +t("Cambios en conflicto en dos dispositivos", "Edits conflicted on two devices") }
                p("s-sub") { +t("Lo que no choca ya se ha combinado. Elige qué valor conservar solo en estos grupos.", "Non-overlapping edits were merged automatically. Pick only for these specific groups.") }
                conflicts.forEach { c ->
                    article("om-conflict-item") {
                        h3 { +conflictGroupLabel(c.group, t) }
                        c.diffs.forEach { diff ->
                            p("s-sub") { +"${diff.field}: ${t("servidor", "server")} «${diff.serverText}» · ${t("tu copia", "your copy")} «${diff.clientText}»" }
                        }
                        form(action = "/conflicts/resolve", method = FormMethod.post, classes = "om-inline-form") {
                            hiddenInput("conflict_id", c.id)
                            hiddenInput("return_to", "/")
                            button(type = ButtonType.submit, classes = "btn small") { attributes["name"] = "choice"; value = "SERVER"; +t("Conservar el actual", "Keep current") }
                            button(type = ButtonType.submit, classes = "btn small primary") { attributes["name"] = "choice"; value = "MINE"; +t("Usar mi valor", "Use my value") }
                        }
                    }
                }
            }
        }
    }
}

fun FlowContent.statsPersonalExtras(model: StatsPersonalModel, t: Tx) {
    div("link-row") {
        a(href = "/stats/recap", classes = "btn primary") { +t("Crear Recap anual compartible", "Create shareable annual Recap") }
    }
    section("s-section") {
        h2 { +t("Logros de Steam", "Steam achievements") }
        val st = model.achievementStats
        div("s-stats-grid om-mini-stats") {
            div("s-box") { strong { +st.completed100Games.toString() }; p("s-sub") { +t("Juegos al 100 %", "100% games") } }
            div("s-box") { strong { +"${st.averageCompletionPercent.toInt()}%" }; p("s-sub") { +t("Media de logros (jugados)", "Avg completion (played)") } }
        }
        if (st.rarestUnlocks.isNotEmpty()) {
            h3 { +t("Tus logros más raros", "Your rarest unlocks") }
            div("om-rarest-list") {
                st.rarestUnlocks.forEach { r ->
                    div("om-achievement is-unlocked") {
                        r.iconUrl?.takeIf { it.startsWith("https://") }?.let { u ->
                            img(src = u, alt = "", classes = "om-achievement-icon") { width = "36"; height = "36"; attributes["loading"] = "lazy" }
                        }
                        div {
                            strong { +r.displayName }
                            p("s-sub") { +("${r.gameName}" + (r.globalPercent?.let { pct -> String.format(java.util.Locale.US, " · %.1f%% global", pct) } ?: "")) }
                        }
                    }
                }
            }
        }
    }

    section("s-section") {
        h2 { +t("Sesiones registradas con cronómetro y agente", "Timer and agent sessions") }
        val totalMinutes = model.sessionMinutesByKind.values.sum()
        if (model.sessionCount == 0) {
            p("s-sub") { +t("Aún no hay sesiones cerradas. Inicia un cronómetro desde una ficha o conecta el agente de escritorio.", "No finished sessions yet. Start a timer from a title page or connect the desktop agent.") }
        } else {
            val summaryText = "${totalMinutes / 60} h ${totalMinutes % 60} min · ${model.sessionCount} " + t("sesiones", "sessions")
            p { +summaryText }
            div("link-row") {
                model.sessionMinutesByKind.filterValues { it > 0 }.forEach { (kind, mins) ->
                    span("s-sub") { +"${kind.label(t.locale)}: ${mins / 60} h ${mins % 60} min" }
                }
            }
        }
    }

    if (model.milestones.isNotEmpty()) {
        section("s-section") {
            h2 { +t("Diario de hitos de logros", "Achievement milestone diary") }
            p("s-sub") { +t("Fechas históricas del desbloqueo exacto que cruzó cada hito (solo umbrales configurados).", "Historical unlock dates of the achievement that crossed each milestone (configured thresholds only).") }
            model.milestones.take(24).forEach { m ->
                article("s-box") {
                    strong { +"${m.threshold}% · ${m.gameName}" }
                    p("s-sub") { +(shortDate(m.achievedAt) + " · " + "${m.unlockedAtMoment}/${m.total}") }
                    val shots = model.souvenirs.filter { it.targetKey == m.id }.take(3)
                    if (shots.isNotEmpty()) {
                        div("om-souvenir-strip") {
                            shots.forEach { s ->
                                a(href = "/souvenirs/image/${s.imageId}", target = "_blank") {
                                    img(src = "/souvenirs/image/${s.imageId}", alt = s.caption.ifBlank { "Souvenir" }) { attributes["loading"] = "lazy" }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

fun HTML.recapPage(recap: dev.steamshelf.shelf.AnnualRecap, options: RecapOptions, chrome: PageChrome, years: List<Int>) {
    shelfPage(if (chrome.locale == MediaLocale.ES) "Tu recap ${options.year}" else "Your ${options.year} recap", chrome, ShelfNav.STATS, "page-recap") { t ->
        div("s-wrap") {
            h1("s-display") { +t("Recap anual local", "Local annual recap") }
            p("s-sub") { +t("Se calcula y se dibuja aquí sin subir datos ni notas privadas a ningún servicio. Ocultos excluidos salvo que los actives.",
                "Computed and drawn here. No data or private notes are uploaded. Hidden titles are excluded unless enabled.") }
            form(action = "/stats/recap", method = FormMethod.get, classes = "om-form om-recap-controls") {
                label("om-field") {
                    span { +t("Año", "Year") }
                    select {
                        attributes["name"] = "year"
                        (years + options.year).distinct().sortedDescending().forEach { y ->
                            option { value = y.toString(); selected = y == options.year; +y.toString() }
                        }
                    }
                }
                Kind.entries.forEach { kind ->
                    label("om-check") {
                        input(InputType.checkBox, name = "kind") {
                            value = kind.name
                            checked = kind in options.kinds
                        }
                        +kind.label(if (t.es) MediaLocale.ES else MediaLocale.EN)
                    }
                }
                label("om-check") {
                    input(InputType.checkBox, name = "hidden") { value = "1"; checked = options.includeHidden }
                    +t("Incluir ocultos", "Include hidden")
                }
                button(type = ButtonType.submit, classes = "btn") { +t("Vista previa", "Preview") }
            }
            val params = buildList {
                add("year=${options.year}")
                options.kinds.forEach { add("kind=${it.name}") }
                if (options.includeHidden) add("hidden=1")
            }.joinToString("&")
            div("link-row") {
                a(href = "/stats/recap.svg?$params", classes = "btn") {
                    attributes["download"] = "omnishelf-recap-${options.year}.svg" +t("Descargar SVG", "Download SVG") }
                button(type = ButtonType.button, classes = "btn primary") {
                    id = "recap-download-png"
                    attributes["data-year"] = options.year.toString()
                    +t("Descargar PNG (local)", "Download PNG (local)")
                }
                a(href = "/stats", classes = "btn ghost") { +t("Volver a Estadísticas", "Back to Stats") }
            }
            div("om-recap-svg") {
                id = "recap-svg-wrap"
                unsafe { +RecapSvg.render(recap, t.locale) }
            }
        }
    }
}

fun FlowContent.completionPromptCard(prompts: List<Pair<String, String>>, shelf: dev.steamshelf.media.Shelf, t: Tx) {
    if (prompts.isEmpty()) return
    section("s-box om-finish-prompt") {
        val (targetKey, title) = prompts.first()
        h2 { +t("¡Terminado! ¿Quieres dejar nota y unas líneas?", "Finished! Want to leave a rating and a short review?") }
        p("s-sub") { +("$title · " + t("Todo es privado y solo se guarda en tu OmniShelf.", "Everything is private and stays in your OmniShelf.")) }
        val currentRating = if (targetKey.startsWith("owned-")) null else shelf.entries[targetKey]?.rating
        val currentNotes = if (targetKey.startsWith("owned-")) shelf.gameLogs[targetKey]?.notes.orEmpty() else shelf.entries[targetKey]?.notes.orEmpty()
        form(action = "/closing-prompt/save", method = FormMethod.post, classes = "om-form") {
            hiddenInput("target_key", targetKey)
            hiddenInput("prompt_token", targetKey)
            label("om-field") {
                span { +t("Tu nota (1–10)", "Your rating (1–10)") }
                input(InputType.text, name = "rating") { value = currentRating?.let(GameRating::format).orEmpty(); placeholder = "8.5" }
            }
            label("om-field") {
                span { +t("Mini reseña privada (se añade a tus notas)", "Private mini review (appended to your notes)") }
                textArea { name = "review"; maxLength = "2000"; attributes["placeholder"] = if (t.es) "Dos líneas sin publicar nada…" else "A couple of private lines…" }
            }
            div("actions") {
                button(type = ButtonType.submit, classes = "btn primary small") { +t("Guardar", "Save") }
            }
        }
        form(action = "/closing-prompt/dismiss", method = FormMethod.post) {
            hiddenInput("target_key", targetKey)
            button(type = ButtonType.submit, classes = "btn small ghost") { +t("Ahora no", "Not now") }
        }
    }
}

internal fun FlowContent.titleSessionControls(
    targetKey: String,
    returnTo: String,
    session: ActiveSession?,
    now: Long,
    t: Tx,
) {
    if (session == null) {
        form(action = "/sessions/action", method = FormMethod.post, classes = "om-form") {
            hiddenInput("action", "start")
            hiddenInput("target_key", targetKey)
            hiddenInput("return_to", returnTo)
            hiddenInput("device_id", "web")
            button(type = ButtonType.submit, classes = "btn small") { +t("Iniciar sesión con cronómetro", "Start session timer") }
        }
        return
    }
    val secs = session.displaySeconds(now)
    p { +"${session.title} · ${secs / 3600} h ${(secs % 3600) / 60} min" }
    if (session.needsConfirmation) {
        p("s-sub") {
            attributes["role"] = "status"
            +t(
                "¿Sigues ahí? Llevas más de ${session.capSeconds / 3600} h y el contador se ha pausado para no contar tiempo olvidado.",
                "Still there? Over ${session.capSeconds / 3600} h elapsed; the timer paused so forgotten time isn't counted.",
            )
        }
    }
    div("actions") {
        sessionButton(t(if (session.runningSince != null) "Pausar" else "Reanudar", if (session.runningSince != null) "Pause" else "Resume"), if (session.runningSince != null) "pause" else "resume", session.id, returnTo)
        sessionButton(t("+2 h", "+2 h"), "extend", session.id, returnTo)
        form(action = "/sessions/action", method = FormMethod.post, classes = "om-inline-form") {
            hiddenInput("action", "stop")
            hiddenInput("session_id", session.id)
            hiddenInput("return_to", returnTo)
            input(InputType.number, name = "duration_minutes") { min = "1"; max = "1440"; placeholder = "min" }
            button(type = ButtonType.submit, classes = "btn small primary") { +t("Terminar y guardar", "Finish & save") }
        }
    }
}

private fun FlowContent.hiddenInput(name: String, value: String) {
    input(InputType.hidden, name = name) { this.value = value }
}

private fun FlowContent.sessionButton(labelText: String, action: String, sessionId: String, returnTo: String) {
    form(action = "/sessions/action", method = FormMethod.post, classes = "om-inline-form") {
        hiddenInput("action", action)
        hiddenInput("session_id", sessionId)
        hiddenInput("return_to", returnTo)
        button(type = ButtonType.submit, classes = "btn small") { +labelText }
    }
}

private fun shortDate(epochMillis: Long): String =
    runCatching { Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate().toString() }.getOrDefault("")

private fun conflictGroupLabel(group: String, t: Tx): String = when (group) {
    "PROGRESS" -> t("Progreso y estado", "Progress and status")
    "RATING" -> t("Valoración", "Rating")
    "NOTES" -> t("Notas privadas", "Private notes")
    "DATES" -> t("Fechas", "Dates")
    "HIDDEN" -> t("Oculto en biblioteca", "Hidden flag")
    "LENGTH" -> t("Duración o longitud", "Length or duration")
    else -> group
}
