package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Browse
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Group
import dev.steamshelf.media.upNext
import dev.steamshelf.media.Pick
import dev.steamshelf.media.View
import dev.steamshelf.media.Work
import dev.steamshelf.media.canHaveRelated
import dev.steamshelf.server.views.renderFragment
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.h2
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.ul

/** Where a title's saga and look-alikes will go. They come from several catalogs, so the page doesn't wait for them. */
fun FlowContent.relatedPlaceholder(key: String, work: Work, t: Tx) {
    if (work.canHaveRelated) lazyRelated("/titles/${key.encodeURLPathPart()}/related", // Owned games too, whose page is under /games.
        
        t("Buscando su saga y títulos parecidos…", "Looking for its saga and similar titles…"))
}

/** Where the sagas a search names will go, above its results. */
fun FlowContent.sagasPlaceholder(b: Browse, t: Tx) {
    if (b.namesSaga) lazyRelated("${ShelfPaths.EXPLORE}/sagas?q=${b.query.encodeURLParameter()}&kind=${b.kind?.name.orEmpty()}",
        t("Buscando sagas con ese nombre…", "Looking for sagas by that name…"))
}

private fun FlowContent.lazyRelated(url: String, label: String) = div("s-related") {
    attributes["hx-get"] = url
    attributes["hx-trigger"] = "load"
    attributes["hx-swap"] = "outerHTML"
    attributes["aria-live"] = "polite"
    p("s-sub") { +label }
}

/** [view] has the related groups of a title or a search. Without any, the placeholder just goes away. */
fun relatedFragment(view: View, index: ShelfIndex, t: Tx): String = renderFragment {
    if (view.groups.isNotEmpty()) div("s-related") { view.groups.forEach { relatedLane(it, view, index, t) } }
    else if (view.results.warnings.isNotEmpty()) p("s-sub") {
        if (view.detail != null) +t("Ahora mismo no se han podido consultar los títulos relacionados.", "Related titles aren't available right now.")
        else +t("Ahora mismo no se han podido consultar las sagas.", "Sagas aren't available right now.")
    }
}

/** One row of titles that go together; a saga shows its numbers and marks the title that is open. */
fun FlowContent.relatedLane(group: Group, v: View, index: ShelfIndex, t: Tx) {
    section("s-section") {
        div("s-section-head") { h2 { +group.title } }
        // Only once the saga is under way: before that, the row itself says where to start.
        group.upNext(java.time.Year.now().value) { index[it.key]?.stage }?.let { next ->
            p("s-next") {
                +t("Llevas ${next.done} de ${next.total}. Sigue con ", "You've finished ${next.done} of ${next.total}. Next: ")
                a(href = ShelfPaths.title(v.openKey(next.work, group))) { +(next.position?.let { "$it. " }.orEmpty() + next.work.title) }
            }
        }
        ul("s-lane") {
            group.picks.forEach { pick ->
                val open = pick.work.key == v.detail?.work?.key
                li {
                    if (open) attributes["aria-current"] = "true"
                    workCard(pick, group, v, index, t, open)
                }
            }
        }
    }
}

/** A catalog title, marked when it's already in the library. */
fun FlowContent.workCard(pick: Pick, group: Group, v: View, index: ShelfIndex, t: Tx, open: Boolean = false) {
    val work = pick.work
    val owned = index[work.key]
    val item = owned ?: ShelfItem.of(Entry(work))
    val badge = when {
        open -> t("Estás aquí", "You are here")
        work.gameId != null -> t("Tuyo", "Owned") + " · " + t.stage(item.stage)
        owned != null -> t("En tu biblioteca", "In your library") + " · " + t.stage(owned.stage)
        else -> null
    }
    div("s-card") {
        attributes["data-kind"] = work.kind.name
        a(href = ShelfPaths.title(if (open) v.browse.key else v.openKey(work, group))) {
            cover(item, badge = badge)
            span("s-name") { +(group.positions[work.key]?.let { "$it. " }.orEmpty() + work.title) }
            span("s-meta") {
                +work.subtitle(t.locale)
                if (pick.reason.isNotBlank()) +" · ${pick.fit}% · ${pick.reason}"
            }
        }
    }
}
