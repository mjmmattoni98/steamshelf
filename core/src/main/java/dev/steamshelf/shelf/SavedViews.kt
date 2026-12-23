package dev.steamshelf.shelf

import dev.steamshelf.media.SavedView
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/** What a saved Library view opens. A null [sort] groups titles by status. */
@Serializable
data class ViewState(val filter: ShelfFilter = ShelfFilter(), val sort: ShelfSort? = null, val query: String = "")

private val viewJson = Json { ignoreUnknownKeys = true }

fun savedView(name: String, state: ViewState, id: String = UUID.randomUUID().toString()): SavedView =
    SavedView(id, name, viewJson.encodeToString(ViewState.serializer(), state))

/** Null when a newer version saved it with a filter this one doesn't know. */
fun SavedView.open(): ViewState? = runCatching { viewJson.decodeFromString(ViewState.serializer(), state) }.getOrNull()

/** How many titles the view has now. */
fun ViewState.count(index: ShelfIndex, lists: List<ShelfList>): Int = ShelfQuery.filter(index, filter, query, lists).size
