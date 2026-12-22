package dev.steamshelf.data

import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.data.server.RemoteAccount
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Work
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LibraryVersionTest {
    private val snapshot = LibrarySnapshot(
        account = RemoteAccount("76561198000000001", "Player"),
        games = listOf(OwnedGame(10, "Hollow Knight"), OwnedGame(20, "Celeste")),
        statuses = mapOf(10 to PlayStatus.FINISHED, 20 to PlayStatus.PLAYING),
        shelf = Shelf(entries = mapOf("ol-1" to Entry(Work("ol-1", Kind.BOOK, "Dune"), Stage.ACTIVE))),
        lastLibrarySync = 1_000,
    )

    @Test
    fun `the version ignores sync time and order but nothing else`() {
        val etag = snapshot.contentEtag()
        assertEquals(etag, snapshot.copy(lastLibrarySync = 2_000).contentEtag())
        assertEquals(etag, snapshot.copy(games = snapshot.games.reversed()).contentEtag())
        assertEquals(etag, snapshot.copy(statuses = mapOf(20 to PlayStatus.PLAYING, 10 to PlayStatus.FINISHED)).contentEtag())

        assertNotEquals(etag, snapshot.copy(statuses = snapshot.statuses - 20).contentEtag())
        assertNotEquals(etag, snapshot.copy(account = RemoteAccount("76561198000000001", "Renamed")).contentEtag())
        assertNotEquals(etag, snapshot.copy(games = snapshot.games.map { it.copy(playtimeForever = 5) }).contentEtag())
        assertNotEquals(etag, snapshot.copy(shelf = Shelf()).contentEtag())
    }

    /** A fixed value: anything that differs between processes (enum hash codes, say) would make it change. */
    @Test
    fun `the version is the same in every process`() {
        assertEquals("\"lib-nPZa_qnrKNfUQlnrs0Dx0Q\"", snapshot.contentEtag())
    }
}
