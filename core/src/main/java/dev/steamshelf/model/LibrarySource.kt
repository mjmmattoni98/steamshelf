package dev.steamshelf.model

import kotlinx.serialization.Serializable

@Serializable
enum class LibrarySource(val label: String) {
    STEAM("Steam"),
    UBISOFT_CONNECT("Ubisoft Connect"),
    GOG("GOG"),
    EPIC_GAMES("Epic Games"),
    PLAYSTATION("PlayStation"),
    NINTENDO_SWITCH("Nintendo Switch");

    val isSteam: Boolean get() = this == STEAM

    companion object {
        val importable = entries.filterNot { it.isSteam }
    }
}
