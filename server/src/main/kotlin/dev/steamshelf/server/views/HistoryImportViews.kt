package dev.steamshelf.server.views

import dev.steamshelf.media.HistoryRow
import dev.steamshelf.media.HistorySource
import dev.steamshelf.media.ImportJob
import dev.steamshelf.media.ImportPhase
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.server.views.shelf.Tx
import kotlinx.html.*

private const val SHOWN_MISSING = 100

/** Settings › Import: the upload, how the lookup goes, and what to do with what it found. */
fun HTML.historyImportPage(job: ImportJob?, chrome: PageChrome, error: String? = null) {
    val t = Tx(chrome.locale)
    page(t("Importar tu historial", "Import your history"), chrome, "page-settings page-import", activeNav = NavSection.SETTINGS) {
        div("settings") {
            a(href = "/settings#data", classes = "back-link") { icon("arrow-left"); span { +t("Ajustes", "Settings") } }
            h1 { +t("Importar tu historial", "Import your history") }
            if (error != null) p("error-text") { attributes["role"] = "alert"; +error }
            progressSection(job, t)
            if (job == null || job.phase == ImportPhase.DONE) upload(t)
        }
    }
}

fun historyImportFragment(job: ImportJob?, t: Tx): String = renderFragment { progressSection(job, t) }

private fun FlowContent.upload(t: Tx) {
    section("card") {
        h2 { +t("Elige el archivo", "Choose the file") }
        ul {
            li { strong { +"Goodreads" }; +t(": My Books › Import and export › Export Library (.csv).", ": My Books › Import and export › Export Library (.csv).") }
            li { strong { +"Letterboxd" }; +t(": Settings › Data › Export your data. Sube el .zip tal cual.", ": Settings › Data › Export your data. Upload the .zip as it is.") }
            li { strong { +"MyAnimeList" }; +t(": Profile › Export › Anime List. Vale el .xml o el .xml.gz.", ": Profile › Export › Anime List. The .xml or the .xml.gz both work.") }
        }
        form(action = "/settings/import", method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "inline-form") {
            label("field") {
                span { +t("Archivo exportado", "Exported file") }
                input(InputType.file, name = "file") {
                    required = true
                    accept = ".csv,.zip,.xml,.gz"
                    attributes["aria-describedby"] = "import-privacy"
                }
            }
            p("hint") {
                id = "import-privacy"
                +t("El archivo se lee en tu servidor. A los catálogos solo se les preguntan los títulos, y no se guarda nada hasta que lo confirmes.",
                    "The file is read on your server. The catalogs are only asked about the titles, and nothing is saved until you confirm.")
            }
            div("actions") { button(type = ButtonType.submit, classes = "btn primary") { +t("Leer archivo", "Read file") } }
        }
    }
}

private fun FlowContent.discard(t: Tx, label: String) = form(action = "/settings/import/discard", method = FormMethod.post) {
    button(type = ButtonType.submit, classes = "btn") { +label }
}

private fun Tx.row(row: HistoryRow) = listOfNotNull(row.title, row.author.ifBlank { null }, row.year).joinToString(" · ")

private fun TagConsumer<*>.progressSection(job: ImportJob?, t: Tx) = div {
    id = "history-import"
    if (job == null) return@div
    if (job.phase == ImportPhase.MATCHING) {
        attributes["hx-get"] = "/settings/import"
        attributes["hx-trigger"] = "every 2s"
        attributes["hx-swap"] = "outerHTML"
    }
    importStatus(job, t)
}

private fun FlowContent.progressSection(job: ImportJob?, t: Tx) = consumer.progressSection(job, t)

private fun FlowContent.importStatus(job: ImportJob, t: Tx) {
    val source = job.source.label
    section("card") {
        when (job.phase) {
            ImportPhase.MATCHING, ImportPhase.PAUSED -> {
                val done = job.items.count { it.match != null }
                h2 { +t("Buscando tus títulos de $source", "Looking up your $source titles") }
                label {
                    attributes["for"] = "import-progress"
                    +t("$done de ${job.items.size}", "$done of ${job.items.size}")
                }
                progress("s-progress") { id = "import-progress"; attributes["max"] = job.items.size.toString(); attributes["value"] = done.toString() }
                if (job.phase == ImportPhase.PAUSED) {
                    p("error-text") { attributes["role"] = "alert"; +t("El catálogo ha dejado de responder. Lo encontrado hasta ahora está guardado.", "The catalog stopped answering. What was found so far is kept.") }
                    form(action = "/settings/import/resume", method = FormMethod.post) { button(type = ButtonType.submit, classes = "btn primary") { +t("Continuar", "Continue") } }
                } else p("hint") { +t("Puedes salir de esta página: sigue en el servidor.", "You can leave this page: it carries on in the server.") }
                discard(t, t("Cancelar importación", "Cancel import"))
            }
            ImportPhase.REVIEW -> review(job, t)
            ImportPhase.DONE -> {
                h2 { +t("Importación terminada", "Import finished") }
                p { attributes["role"] = "status"; +t("${job.saved} títulos de $source están en tu biblioteca. Las duraciones se completan en segundo plano.", "${job.saved} titles from $source are in your library. Lengths are filled in in the background.") }
                div("actions") { a(href = "/library", classes = "btn primary") { +t("Ver la biblioteca", "Open the library") }; a(href = "/stats#diary", classes = "btn") { +t("Ver el diario", "Open the diary") } }
            }
        }
    }
}

private fun FlowContent.review(job: ImportJob, t: Tx) {
    h2 { +t("Revisa antes de guardar", "Check before saving") }
    p { +t("${job.sure.size} encontrados · ${job.unsure.size} por comprobar · ${job.missing.size} sin encontrar", "${job.sure.size} found · ${job.unsure.size} to check · ${job.missing.size} not found") }
    p("hint") { +t("Lo que ya tienes en la biblioteca conserva tu nota, notas y progreso; solo se rellena lo que falte.", "Titles already in your library keep your rating, notes and progress; only gaps are filled in.") }
    form(action = "/settings/import/apply", method = FormMethod.post, classes = "inline-form") {
        input(InputType.hidden, name = "id") { value = job.id }
        if (job.unsure.isNotEmpty()) fieldSet("s-check") {
            legend { +t("Marca los que sean correctos", "Tick the ones that are right") }
            job.unsure.forEach { item ->
                val work = item.match!!.work!!
                label {
                    input(InputType.checkBox, name = "accept") { value = item.row.id.toString() }
                    span {
                        +t.row(item.row)
                        +" → "
                        strong { +listOfNotNull(work.title, work.by.takeIf { job.source == HistorySource.GOODREADS && it.isNotBlank() }, work.year).joinToString(" · ") }
                    }
                }
            }
        }
        if (job.missing.isNotEmpty()) details {
            summary { +t("Ver los ${job.missing.size} sin encontrar", "Show the ${job.missing.size} not found") }
            ul { job.missing.take(SHOWN_MISSING).forEach { li { +t.row(it.row) } } }
            if (job.missing.size > SHOWN_MISSING) p("hint") { +t("… y ${job.missing.size - SHOWN_MISSING} más", "… and ${job.missing.size - SHOWN_MISSING} more") }
        }
        if (job.missing.isNotEmpty() || job.unsure.isNotEmpty()) div("s-check") {
            label {
                input(InputType.checkBox, name = "missing") { value = "1"; checked = true }
                span { +t("Añadir también los no encontrados y los que no marque, sin portada ni opiniones", "Also add the ones not found and those I don't tick, without cover or reviews") }
            }
        }
        div("actions") { button(type = ButtonType.submit, classes = "btn primary") { +t("Guardar en la biblioteca", "Save to library") } }
    }
    discard(t, t("Descartar", "Discard"))
}
