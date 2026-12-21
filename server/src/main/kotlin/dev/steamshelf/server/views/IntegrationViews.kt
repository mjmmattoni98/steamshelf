package dev.steamshelf.server.views

import dev.steamshelf.media.*
import kotlinx.html.*

fun HTML.integrationPage(chrome: PageChrome, state: IntegrationState, work: String, message: String?, failed: Boolean) {
    val es = chrome.locale == MediaLocale.ES
    page(if (es) "IA y opiniones" else "AI & reviews", chrome, "page-media page-integrations", NavSection.SETTINGS) {
        fun FORM.identify(action: String, provider: Integration? = null) {
            input(InputType.hidden, name = "revision") { value = state.revision.toString() }
            input(InputType.hidden, name = "work") { value = work }
            input(InputType.hidden, name = "action") { value = action }
            if (provider != null) input(InputType.hidden, name = "provider") { value = provider.name }
        }
        val back = if (work.isEmpty()) dev.steamshelf.server.views.shelf.ShelfPaths.HOME else dev.steamshelf.server.views.shelf.ShelfPaths.title(work)
        a(back, classes = "back-link") {
            icon("arrow-left")
            +if (work.isEmpty()) (if (es) "Inicio" else "Home") else (if (es) "Volver a la ficha" else "Back to title")
        }
        h1 { +(if (es) "IA y opiniones" else "AI & reviews") }
        p("om-subtle") {
            +(if (es) "Las conexiones se comparten entre la web y Android. Las claves se guardan cifradas en tu servidor."
            else "Connections are shared between the web app and Android. Credentials are stored encrypted on your server.")
        }
        if (state.unreadable) p("om-alert") {
            attributes["role"] = "alert"
            +(if (es) "No se pueden leer las credenciales. Restaura integrations.key en el servidor."
            else "Credentials cannot be decrypted. Restore integrations.key on the server.")
        }
        if (message != null) div(if (failed) "om-feedback error" else "om-feedback") {
            attributes["role"] = if (failed) "alert" else "status"
            icon(if (failed) "warning" else "check-circle")
            span { +message }
            if (!failed && work.isNotEmpty()) a(back, classes = "btn small") { +(if (es) "Volver a la ficha" else "Back to title") }
        }
        val order = if (work.isBlank()) Integration.entries else listOf(Integration.TMDB, Integration.TRAKT, Integration.HARDCOVER, Integration.OPENROUTER)
        order.forEach { provider ->
            val saved = provider in state.saved
            val enabled = saved || provider in state.environment
            section("om-box om-connection") {
                id = provider.name.lowercase()
                div("om-section-title") {
                    h2 { icon(if (provider == Integration.OPENROUTER) "sparkles" else "users"); +provider.label }
                    span(if (enabled) "om-state on" else "om-state") { +state.status(provider, chrome.locale) }
                }
                p { +provider.description(chrome.locale) }
                if (provider == Integration.OPENROUTER && state.customModel) p("om-subtle") {
                    +(if (es) "El modelo del servidor se usa cuando OpenRouter está desconectado."
                    else "The server's configured model is used while OpenRouter is disconnected.")
                }
                form(action = "/settings/integrations", method = FormMethod.post, classes = "om-form") {
                    identify("key", provider)
                    label("om-field om-expand") {
                        span { +provider.credential }
                        input(InputType.password, name = "secret") {
                            placeholder = if (saved) {
                                if (es) "Pega otra clave para sustituirla" else "Paste another key to replace it"
                            } else {
                                if (es) "Pega aquí tu ${provider.credential}" else "Paste your ${provider.credential} here"
                            }
                            required = true
                            maxLength = "2048"
                            attributes["autocomplete"] = "new-password"
                            attributes["spellcheck"] = "false"
                            attributes["autocapitalize"] = "none"
                        }
                    }
                    button(type = ButtonType.submit, classes = "btn primary") {
                        +(if (es) "Comprobar y guardar" else "Verify & save")
                    }
                }
                div("om-connection-actions") {
                    a(provider.url, target = "_blank") {
                        rel = "noopener noreferrer"
                        +(if (es) "Obtener ${provider.credential}" else "Get ${provider.credential}")
                        icon("external")
                    }
                    if (saved) details {
                        summary { +(if (es) "Eliminar clave" else "Remove key") }
                        form(action = "/settings/integrations", method = FormMethod.post) {
                            identify("remove", provider)
                            button(type = ButtonType.submit, classes = "btn danger small") {
                                +(if (es) "Confirmar eliminación" else "Confirm removal")
                            }
                        }
                    }
                }
                if (provider == Integration.OPENROUTER) {
                    p("om-subtle") {
                        +(if (es) "Solo al pedir una recomendación se envían tu petición, temas y candidatos a OpenRouter y al proveedor del modelo. Tus notas privadas quedan fuera."
                        else "Only when you request a recommendation are your prompt, themes, and candidates sent to OpenRouter and the model provider. Private notes are never sent.")
                    }
                    if (saved) form(action = "/settings/integrations", method = FormMethod.post, classes = "om-permissions") {
                        identify("consent")
                        h3 { +(if (es) "Análisis de opiniones" else "Review analysis") }
                        p {
                            +(if (es) "Elige de qué fuentes permites enviar extractos al pulsar «Analizar». Solo activa contenido que puedas compartir."
                            else "Choose which sources may send review excerpts when you click Analyze.")
                        }
                        div("om-options") {
                            summarySources.forEach { (key, name) ->
                                label {
                                    input(InputType.checkBox, name = "sources") { value = key; checked = key in state.summaries }
                                    +name
                                }
                            }
                        }
                        button(type = ButtonType.submit, classes = "btn") {
                            +(if (es) "Guardar permisos" else "Save permissions")
                        }
                    }
                }
            }
        }
        p("om-subtle") {
            +(if (es) "TVmaze aporta puntuaciones. TMDB, Trakt y Hardcover añaden opiniones cuando las hay. La IA no genera comentarios de usuarios."
            else "TVmaze provides ratings. TMDB, Trakt and Hardcover add community reviews when available. AI does not fabricate user comments.")
        }
    }
}
