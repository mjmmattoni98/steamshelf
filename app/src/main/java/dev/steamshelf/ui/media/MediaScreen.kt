package dev.steamshelf.ui.media

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.steamshelf.ui.common.ArtworkImage
import dev.steamshelf.media.*
import dev.steamshelf.model.GameRating

private val gap = Arrangement.spacedBy(10.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaScreen(
    vm: MediaViewModel, onBack: () -> Unit, onOpen: (String) -> Unit, onGames: () -> Unit,
    onGame: (Int) -> Unit, onSettings: () -> Unit, onIntegrations: () -> Unit,
) {
    val v = vm.view
    val b = vm.browse
    LifecycleResumeEffect(vm) {
        vm.show(refresh = true)
        onPauseOrDispose { }
    }
    Scaffold(topBar = {
        Column {
            TopAppBar(
                title = { Text(v?.detail?.work?.title ?: "OmniShelf", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (vm.initialKey.isNotEmpty()) IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver")
                    }
                },
                actions = {
                    TextButton(onClick = onGames) { Text("Juegos") }
                    IconButton(onClick = { vm.show(refresh = true) }, enabled = !vm.busy) { Icon(Icons.Default.Refresh, "Actualizar") }
                    IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Ajustes") }
                },
            )
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp)) }
        }
    }, bottomBar = {
        if (b.key.isEmpty()) NavigationBar {
            Section.entries.forEach { tab ->
                val icon = when (tab) {
                    Section.HOME -> Icons.Default.Home
                    Section.SEARCH -> Icons.Default.Search
                    Section.SHELF -> Icons.AutoMirrored.Filled.LibraryBooks
                    Section.LISTS -> Icons.Default.Bookmarks
                    Section.STATS -> Icons.Default.BarChart
                }
                NavigationBarItem(
                    selected = b.section == tab,
                    onClick = { if (b.section != tab) vm.show(Browse(tab)) },
                    icon = { Icon(icon, null) },
                    label = { Text(if (tab == Section.STATS) "Datos" else tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }) { insets ->
        key(b) {
            LazyColumn(Modifier.fillMaxSize().padding(insets), contentPadding = PaddingValues(16.dp), verticalArrangement = gap) {
                if (v == null) return@LazyColumn
                items(v.results.warnings) { Text(it, color = MaterialTheme.colorScheme.error) }
                if (v.detail != null) {
                    item { Details(v, vm, onGame, onBack) }
                    item { Opinions(v, vm, onIntegrations) }
                } else when (b.section) {
                    Section.HOME, Section.SEARCH, Section.SHELF -> {
                        item { Search(v, vm, onOpen, onIntegrations) }
                        if (v.groups.all { it.picks.isEmpty() }) item {
                            Text(if (b.section == Section.SEARCH && b.query.isBlank()) "Busca por título, autor o ISBN."
                                else "Sin resultados. Prueba otros filtros o busca en Explorar.")
                            if (b.section != Section.SEARCH) Button({ vm.show(Browse(Section.SEARCH)) }) { Text("Explorar") }
                        }
                        v.groups.filter { it.picks.isNotEmpty() }.forEach { group ->
                            item { Heading(group.title) }
                            if (b.section == Section.SHELF) {
                                items(group.picks, key = { it.work.key }) { pick ->
                                    Card(onClick = { onOpen(v.openKey(pick.work)) }, modifier = Modifier.fillMaxWidth()) {
                                        Row(Modifier.padding(10.dp), horizontalArrangement = gap) {
                                            Cover(pick.work, Modifier.width(72.dp))
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                WorkLabel(pick, v.library.entries[pick.work.key])
                                            }
                                        }
                                    }
                                }
                            } else item {
                                LazyRow(horizontalArrangement = gap) {
                                    items(group.picks, key = { it.work.key }) { pick ->
                                        Card(onClick = { onOpen(v.openKey(pick.work)) }, modifier = Modifier.width(154.dp)) {
                                            Cover(pick.work, Modifier.fillMaxWidth())
                                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                WorkLabel(pick, v.library.entries[pick.work.key])
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            Row(horizontalArrangement = gap) {
                                if (b.page > 0) TextButton({ vm.show(b.copy(page = b.page - 1)) }) { Text("Anterior") }
                                if (v.more) TextButton({ vm.show(b.copy(page = b.page + 1)) }) { Text("Siguiente") }
                            }
                        }
                    }
                    Section.LISTS -> mixed(v, vm, onOpen)
                    Section.STATS -> {
                        item { Heading("Estadísticas") }
                        items(v.library.stats()) {
                            ListItem(headlineContent = { Text(it.name) }, supportingContent = { Text(it.value) })
                        }
                        item { Heading("Historial de seguimiento") }
                        items(v.shelf.history) {
                            ListItem(headlineContent = { Text(it.title) }, supportingContent = { Text("${day(it.date)} · ${it.summary}") })
                        }
                    }
                }
                item {
                    if (v.results.providers.isNotEmpty()) Caption("Fuentes · ${v.results.providers.joinToString()}")
                    if ("TMDB" in v.results.providers) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
                            androidx.compose.foundation.Image(
                                androidx.compose.ui.res.painterResource(dev.steamshelf.R.drawable.tmdb), "TMDB", Modifier.size(36.dp))
                            Caption("This product uses the TMDB API but is not endorsed or certified by TMDB.")
                        }
                    }
                    Caption("TVmaze y Wikipedia · CC BY-SA")
                }
            }
        }
    }
}

@Composable
private fun Heading(label: String) = Text(label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

@Composable
private fun Caption(label: String) = Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Strip(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun Cover(work: Work, modifier: Modifier) {
    Surface(modifier.aspectRatio(2f / 3).clip(RoundedCornerShape(12.dp)), color = MaterialTheme.colorScheme.primaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            Text(work.title.take(1), style = MaterialTheme.typography.displayMedium)
            work.image?.let { ArtworkImage(it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
        }
    }
}

@Composable
private fun WorkLabel(pick: Pick, entry: Entry?) {
    val work = pick.work
    Caption(listOfNotNull(work.kind.label, work.year).joinToString(" · "))
    Text(work.title, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
    if (work.by.isNotEmpty()) Caption(work.by.take(60))
    entry?.let { Caption(it.summary) }
    work.score?.let { Caption("${it.source} · ${it.label}") }
    work.criticScore?.let { Caption("Crítica · ${it.source} · ${it.label}") }
    if (pick.reason.isNotBlank()) Text("${pick.fit}% · ${pick.reason}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun <T> Choice(value: T, options: List<Pair<T, String>>, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }) { Text(options.find { it.first == value }?.second.orEmpty() + " ▾") }
        DropdownMenu(open, { open = false }) {
            options.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = { open = false; select(id) })
            }
        }
    }
}

@Composable
private fun Field(label: String, text: String, multiline: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(text, change, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = !multiline)
}

private val kinds = Kind.entries.map { it to it.label }
private val stages = Stage.entries.map { it to it.label }

@Composable
private fun Search(v: View, vm: MediaViewModel, onOpen: (String) -> Unit, onIntegrations: () -> Unit) {
    val b = v.browse
    var q by rememberSaveable { mutableStateOf(b.query) }
    var kind by rememberSaveable { mutableStateOf(b.kind) }
    var stage by rememberSaveable { mutableStateOf(b.stage) }
    var add by rememberSaveable { mutableStateOf(false) }
    val home = b.section == Section.HOME
    Column(verticalArrangement = gap) {
        Heading(if (home) "¿Qué te apetece hoy?" else b.section.label)
        Caption("${v.library.entries.size} obras · ${v.shelf.lists.size} ${if (v.shelf.lists.size == 1) "lista mixta" else "listas mixtas"}")
        Field(if (home) "Ej. ciencia ficción en dos horas" else "Título o autor", q) { q = it.take(160) }
        Strip {
            Choice(kind, listOf(null to "Todas") + kinds) { kind = it }
            if (b.section == Section.SHELF) Choice(stage, listOf(null to "Estados") + stages) { stage = it }
            Button({ vm.show(b.copy(query = q.trim(), kind = kind, stage = stage, page = 0, topic = false)) }) {
                Text(if (home) "Recomendar" else "Buscar")
            }
        }
        if (home) {
            if (v.results.modelAvailable) {
                Caption("Se enviarán tu petición, temas y hasta 16 candidatos a ${v.results.aiProvider}.")
                OutlinedButton({ vm.show(b.copy(query = q.trim(), kind = kind), analyze = true) }, enabled = !vm.busy) {
                    Text("Consultar a la IA")
                }
                v.results.analysis?.let { Text(it) }
            } else if (!vm.busy) TextButton(onClick = onIntegrations) { Text("Activar IA gratis · OpenRouter") }
            Strip {
                v.library.suggestions.forEach { topic ->
                    AssistChip(onClick = { vm.show(Browse(Section.SEARCH, topic, topic = true)) },
                        label = { Text("Descubrir · $topic") })
                }
            }
        }
        if (b.section == Section.SEARCH) {
            TextButton({ add = !add }) { Text(if (add) "Cancelar" else "Añadir manualmente") }
            if (add) {
                var title by rememberSaveable { mutableStateOf(q) }
                var year by rememberSaveable { mutableStateOf("") }
                var genres by rememberSaveable { mutableStateOf("") }
                var selected by rememberSaveable { mutableStateOf(kind ?: Kind.BOOK) }
                Choice(selected, kinds) { selected = it }
                Field("Título", title) { title = it }
                Field("Año", year) { year = it }
                Field("Géneros separados por comas", genres) { genres = it }
                Button({
                    var key = ""
                    vm.change({
                        val work = manual(selected, title, year, genres)
                        key = work.key
                        Change(Operation.SAVE, key, Entry(work), revision = v.shelf.revision)
                    }) { add = false; onOpen(key) }
                }, enabled = title.isNotBlank() && !vm.busy) { Text("Guardar obra") }
            }
        }
    }
}

@Composable
private fun Details(v: View, vm: MediaViewModel, onGame: (Int) -> Unit, onBack: () -> Unit) {
    val pick = requireNotNull(v.detail)
    val work = pick.work
    val current = v.current
    val links = LocalUriHandler.current
    Column(verticalArrangement = gap) {
        Row(horizontalArrangement = gap) {
            Cover(work, Modifier.width(116.dp))
            Column(Modifier.weight(1f), verticalArrangement = gap) {
                Heading(work.title)
                Caption(work.subtitle)
                if (work.genres.isNotEmpty()) Caption(work.genres.joinToString(" · "))
                if (pick.reason.isNotEmpty()) Text("${pick.fit}% · ${pick.reason}", color = MaterialTheme.colorScheme.primary)
            }
        }
        if (work.description.isNotBlank()) Text(work.description)
        Strip { work.links().forEach { (label, url) -> TextButton({ runCatching { links.openUri(url) } }) { Text(label) } } }
        if (work.gameId != null) {
            Caption(current?.summary.orEmpty())
            Button({ onGame(requireNotNull(work.gameId)) }) { Text("Gestionar juego") }
        } else {
            var show by rememberSaveable { mutableStateOf(current == null) }
            if (current?.canAdvance == true) {
                Button({
                    vm.change({ Change(Operation.SAVE, work.key, current.advance(), revision = v.shelf.revision) })
                }, enabled = !vm.busy) { Text("Visto el episodio ${current.progress + 1}") }
            }
            OutlinedButton({ show = !show }) { Text(current?.summary?.let { "$it · Editar" } ?: "Guardar en mi biblioteca") }
            if (show) key(current?.changed) {
                var stage by rememberSaveable { mutableStateOf(current?.stage ?: Stage.PENDING) }
                var percent by rememberSaveable { mutableStateOf(current?.percent == true) }
                var progress by rememberSaveable { mutableStateOf(current?.progress?.toString().orEmpty()) }
                var season by rememberSaveable { mutableStateOf(current?.season?.toString() ?: "1") }
                var rating by rememberSaveable { mutableStateOf(current?.rating?.toString().orEmpty()) }
                var notes by rememberSaveable { mutableStateOf(current?.notes.orEmpty()) }
                var remove by rememberSaveable { mutableStateOf(false) }
                Strip {
                    Choice(stage, stages) { stage = it }
                    Choice(rating, listOf("" to "Sin nota") + GameRating.VALUES.map { it.toString() to "★ ${GameRating.format(it)}" }) { rating = it }
                }
                if (work.kind == Kind.SERIES) Field("Temporada", season) { season = it }
                if (work.kind == Kind.BOOK) Choice(percent, listOf(false to "Página", true to "Porcentaje")) { percent = it }
                work.kind.progress?.let { label -> Field(if (percent) "Porcentaje leído" else label, progress) { progress = it } }
                Field("Notas privadas", notes, true) { notes = it.take(2000) }
                Row(horizontalArrangement = gap) {
                    Button({
                        vm.change({ Change(Operation.SAVE, work.key, tracking(work, stage, progress, season, rating, notes, percent),
                            revision = v.shelf.revision) }) { show = false }
                    }, enabled = !vm.busy) { Text("Guardar") }
                    if (current != null) TextButton({
                        if (remove) vm.change({ Change(Operation.REMOVE, work.key, revision = v.shelf.revision) }, onBack)
                        else remove = true
                    }) { Text(if (remove) "Confirmar retirada" else "Quitar") }
                }
            }
        }
        if (current != null) Strip {
            v.shelf.lists.forEach { list ->
                val selected = work.key in list.keys
                FilterChip(selected, {
                    vm.change({ Change(if (selected) Operation.UNLINK else Operation.ADD,
                        work.key, list = list.id, revision = v.shelf.revision) })
                }, { Text(list.name) })
            }
        }
        listOf(false, true).forEach { critic ->
            val scores = v.results.scores.filter { it.critic == critic }
            if (scores.isNotEmpty()) {
                Heading(if (critic) "Crítica especializada" else "Comunidad")
                scores.forEach { score ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = gap) {
                            Caption(score.source)
                            Text(score.label, style = MaterialTheme.typography.titleLarge)
                            LinearProgressIndicator(progress = { (score.value / score.scale).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        if ("MDBList" in v.results.providers) TextButton({ runCatching { links.openUri("https://mdblist.com/") } }) { Text("Data via MDBList") }
    }
}

@Composable
private fun Opinions(v: View, vm: MediaViewModel, onIntegrations: () -> Unit) {
    val links = LocalUriHandler.current
    val reviews = v.results.reviews
    var f by remember { mutableStateOf(Filters()) }
    Column(verticalArrangement = gap) {
        if (v.loadingOpinions) {
            Caption("Actualizando valoraciones y opiniones…")
            return@Column
        }
        Heading("Opiniones · ${reviews.size}")
        if (reviews.isEmpty()) {
            val work = requireNotNull(v.detail).work
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = gap) {
                    Text(v.results.noReviews(work))
                    if (v.results.needsComments(work)) Button(onIntegrations) { Text("Conectar TMDB o Trakt") }
                    else if (work.kind in listOf(Kind.MOVIE, Kind.SERIES) && !work.key.startsWith("manual-")) {
                        TextButton(onIntegrations) { Text("Revisar conexiones") }
                    }
                    work.imdbReviews?.let { url ->
                        TextButton({ runCatching { links.openUri(url) } }) { Text("Leer opiniones en IMDb") }
                    }
                }
            }
            return@Column
        }
        if (v.results.canAnalyze) {
            Caption("Se enviarán las opiniones habilitadas y tus temas favoritos a ${v.results.aiProvider}.")
            Button({ vm.show(analyze = true) }, enabled = !vm.busy) { Text("Analizar opiniones con IA") }
        } else TextButton(onIntegrations) {
            Text(if (v.results.modelAvailable) "Revisar permisos de análisis" else "Configurar resúmenes con IA")
        }
        v.results.analysis?.let { Text(it) }
        Strip {
            Choice(f.source, listOf("" to "Fuentes") + reviews.map { it.source }.distinct().map { it to it }) { f = f.copy(source = it) }
            Choice(f.language, listOf("" to "Idiomas") + reviewLanguages(reviews)) { f = f.copy(language = it) }
            Choice(f.opinion, listOf("" to "Valoración", "good" to "Positivas", "mixed" to "Intermedias", "bad" to "Negativas")) { f = f.copy(opinion = it) }
            Choice(f.sort, listOf("" to "Destacadas", "helpful" to "Más útiles", "date" to "Recientes", "rating" to "Mejor nota")) { f = f.copy(sort = it) }
            FilterChip(f.spoilers, { f = f.copy(spoilers = !f.spoilers) }, { Text("Mostrar spoilers") })
        }
        val visible = f.filter(reviews)
        Caption("${visible.size} de ${reviews.size} · Solo se ocultan los spoilers identificados")
        if (visible.isEmpty()) TextButton({ f = Filters() }) { Text("Limpiar filtros") }
        visible.forEach { r ->
            key(r.source, r.text) {
                var expanded by remember { mutableStateOf(false) }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = gap) {
                        Caption(r.label + if (r.spoiler) " · Spoiler" else "")
                        Text(r.text, maxLines = if (expanded) Int.MAX_VALUE else 7, overflow = TextOverflow.Ellipsis)
                        Row {
                            if (r.text.length > 200 || r.text.count { it == '\n' } >= 6) TextButton({ expanded = !expanded }) {
                                Text(if (expanded) "Menos" else "Leer más")
                            }
                            TextButton({ runCatching { links.openUri(r.link) } }) { Text("Original") }
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.mixed(v: View, vm: MediaViewModel, onOpen: (String) -> Unit) {
    val list = v.selectedList
    val rev = v.shelf.revision
    item {
        Column(verticalArrangement = gap) {
            Heading("Listas mixtas")
            Caption("Combina juegos, películas, series, anime y libros desde sus fichas.")
            var name by rememberSaveable { mutableStateOf("") }
            Field("Nombre de la lista", name) { name = it.take(60) }
            Button({ vm.change({ Change(Operation.CREATE, name = name, revision = rev) }) { name = "" } },
                enabled = name.isNotBlank() && !vm.busy) { Text("Crear lista") }
            Strip {
                v.shelf.lists.forEach { item ->
                    FilterChip(list == item, { vm.show(v.browse.copy(list = item.id)) }, { Text("${item.name} · ${item.keys.size}") })
                }
            }
        }
    }
    if (list == null) return
    item {
        var name by rememberSaveable(list.name) { mutableStateOf(list.name) }
        var delete by rememberSaveable { mutableStateOf(false) }
        Field("Nombre", name) { name = it.take(60) }
        Row {
            TextButton({ vm.change({ Change(Operation.RENAME, list = list.id, name = name, revision = rev) }) }) { Text("Renombrar") }
            TextButton({
                if (delete) vm.change({ Change(Operation.DELETE, list = list.id, revision = rev) }) else delete = true
            }) { Text(if (delete) "Confirmar eliminación" else "Eliminar lista") }
        }
    }
    items(list.keys.size) { i ->
        val key = list.keys[i]
        val entry = v.library.entries[key]
        fun move(op: Operation) = vm.change({ Change(op, key, list = list.id, revision = rev) })
        Card(Modifier.fillMaxWidth()) {
            TextButton({ onOpen(key) }, enabled = entry != null) { Text("${i + 1}. ${entry?.work?.title ?: "Obra no disponible"}") }
            Row {
                TextButton({ move(Operation.UP) }, enabled = i > 0) { Text("Subir") }
                TextButton({ move(Operation.DOWN) }, enabled = i < list.keys.lastIndex) { Text("Bajar") }
                TextButton({ move(Operation.UNLINK) }) { Text("Quitar") }
            }
        }
    }
}
