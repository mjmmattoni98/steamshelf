package dev.steamshelf.server.views

import dev.steamshelf.media.*
import kotlinx.html.*

fun HTML.integrationPage(chrome: PageChrome, state: IntegrationState, work: String, message: String?, failed: Boolean) {
    page("IA y opiniones", chrome, "page-media page-integrations", NavSection.MEDIA) {
        fun FORM.identify(action: String, provider: Integration? = null) {
            input(InputType.hidden, name = "revision") { value = state.revision.toString() }
            input(InputType.hidden, name = "work") { value = work }
            input(InputType.hidden, name = "action") { value = action }
            if (provider != null) input(InputType.hidden, name = "provider") { value = provider.name }
        }
        val back = if (work.isEmpty()) "/media" else "/media?key=$work"
        a(back, classes = "back-link") { icon("arrow-left"); +if (work.isEmpty()) "Inicio" else "Volver a la ficha" }
        h1 { +"IA y opiniones" }
        p("om-subtle") { +"Las conexiones se comparten entre la web y Android. Las claves se guardan cifradas en tu servidor." }
        if (state.unreadable) p("om-alert") { +"No se pueden leer las credenciales. Restaura integrations.key en el servidor." }
        if (message != null) div(if (failed) "om-feedback error" else "om-feedback") {
            attributes["role"] = if (failed) "alert" else "status"
            icon(if (failed) "warning" else "check-circle")
            span { +message }
            if (!failed && work.isNotEmpty()) a(back, classes = "btn small") { +"Volver a la ficha" }
        }
        val order = if (work.isBlank()) Integration.entries else listOf(Integration.TMDB, Integration.TRAKT, Integration.OPENROUTER)
        order.forEach { provider ->
            val saved = provider in state.saved
            val enabled = saved || provider in state.environment
            section("om-box om-connection") {
                id = provider.name.lowercase()
                div("om-section-title") {
                    h2 { icon(if (provider == Integration.OPENROUTER) "sparkles" else "users"); +provider.label }
                    span(if (enabled) "om-state on" else "om-state") { +state.status(provider) }
                }
                p { +provider.description }
                if (provider == Integration.OPENROUTER && state.customModel) p("om-subtle") {
                    +"El modelo del servidor se usa cuando OpenRouter está desconectado."
                }
                form(action = "/settings/integrations", method = FormMethod.post, classes = "om-form") {
                    identify("key", provider)
                    label("om-field om-expand") {
                        span { +provider.credential }
                        input(InputType.password, name = "secret") {
                            placeholder = if (saved) "Pega otra clave para sustituirla" else "Pega aquí tu ${provider.credential}"
                            required = true
                            maxLength = "2048"
                            attributes["autocomplete"] = "new-password"
                            attributes["spellcheck"] = "false"
                            attributes["autocapitalize"] = "none"
                        }
                    }
                    button(type = ButtonType.submit, classes = "btn primary") { +"Comprobar y guardar" }
                }
                div("om-connection-actions") {
                    a(provider.url, target = "_blank") { rel = "noopener noreferrer"; +"Obtener ${provider.credential}"; icon("external") }
                    if (saved) details {
                        summary { +"Eliminar clave" }
                        form(action = "/settings/integrations", method = FormMethod.post) {
                            identify("remove", provider)
                            button(type = ButtonType.submit, classes = "btn danger small") { +"Confirmar eliminación" }
                        }
                    }
                }
                if (provider == Integration.OPENROUTER) {
                    p("om-subtle") { +"Solo al pedir una recomendación se envían tu petición, temas y candidatos a OpenRouter y al proveedor del modelo. Tus notas privadas quedan fuera." }
                    if (saved) form(action = "/settings/integrations", method = FormMethod.post, classes = "om-permissions") {
                        identify("consent")
                        h3 { +"Análisis de opiniones" }
                        p { +"Elige de qué fuentes permites enviar extractos al pulsar «Analizar». Solo activa contenido que puedas compartir." }
                        div("om-options") {
                            summarySources.forEach { (key, name) ->
                                label {
                                    input(InputType.checkBox, name = "sources") { value = key; checked = key in state.summaries }
                                    +name
                                }
                            }
                        }
                        button(type = ButtonType.submit, classes = "btn") { +"Guardar permisos" }
                    }
                }
            }
        }
        p("om-subtle") { +"TVmaze aporta puntuaciones. TMDB y Trakt añaden opiniones cuando las hay. La IA no genera comentarios de usuarios." }
    }
}
