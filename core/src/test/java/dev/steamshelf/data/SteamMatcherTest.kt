package dev.steamshelf.data

import dev.steamshelf.data.steam.SteamMatcher
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.model.StoreInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamMatcherTest {

    @Test
    fun `search queries try exact cleaned title before packaging-stripped fallbacks`() {
        assertEquals(
            listOf("The Witcher 3: Wild Hunt - Complete Edition", "The Witcher 3: Wild Hunt"),
            SteamMatcher.searchQueries("The Witcher 3: Wild Hunt - Complete Edition"),
        )
        assertEquals(
            listOf("WATCH_DOGS 2", "WATCH DOGS 2"),
            SteamMatcher.searchQueries("WATCH_DOGS 2"),
        )
        // Version qualifiers that identify separate Steam apps are preserved.
        assertEquals(listOf("Alan Wake Remastered"), SteamMatcher.searchQueries("Alan Wake Remastered"))
        assertEquals(listOf("Grand Theft Auto V Legacy"), SteamMatcher.searchQueries("Grand Theft Auto V Legacy"))
        assertEquals(listOf("Metro Exodus - Enhanced Edition"), SteamMatcher.searchQueries("Metro Exodus - Enhanced Edition"))
        assertEquals(listOf("Hades"), SteamMatcher.searchQueries("Hades™"))
    }

    @Test
    fun `matches trademarks, punctuation, underscores, diacritics and roman numerals`() {
        assertEquals(447040, best("WATCH_DOGS 2", candidate(447040, "Watch_Dogs® 2")))
        assertEquals(447040, best("Watch Dogs 2", candidate(447040, "Watch_Dogs® 2")))
        assertEquals(213670, best("South Park - The Stick of Truth", candidate(213670, "South Park™: The Stick of Truth™")))
        assertEquals(2322010, best("God of War Ragnarok", candidate(2322010, "God of War Ragnarök")))
        assertEquals(33230, best("Assassin's Creed II", candidate(33230, "Assassin's Creed 2")))
        assertEquals(242050, best("Assassin's Creed 4 Black Flag", candidate(242050, "Assassin’s Creed® IV Black Flag™")))
        assertEquals(2552430, best("Kingdom Hearts HD 1.5 + 2.5 ReMIX", candidate(2552430, "KINGDOM HEARTS -HD 1.5+2.5 ReMIX-")))
        assertEquals(292030, best("Witcher 3: Wild Hunt", candidate(292030, "The Witcher 3: Wild Hunt")))
        assertEquals(911400, best("Assassin's Creed III - Remastered", candidate(911400, "Assassin's Creed® III Remastered")))
        assertEquals(1328670, best("Mass Effect Legendary Edition", candidate(1328670, "Mass Effect™ Legendary Edition")))
    }

    @Test
    fun `matches packaging and DLC bundle editions of the same game`() {
        assertEquals(870780, best("Control", candidate(3669870, "CONTROL Resonant"), candidate(870780, "CONTROL Ultimate Edition")))
        assertEquals(22380, best("Fallout: New Vegas Ultimate Edition", candidate(22380, "Fallout: New Vegas")))
        assertEquals(292030, best("The Witcher 3: Wild Hunt - Complete Edition", candidate(292030, "The Witcher 3: Wild Hunt")))
        assertEquals(552520, best("Far Cry 5 Gold Edition", candidate(552520, "Far Cry® 5")))
    }

    @Test
    fun `prefers exact base game over sequel returned first by Steam`() {
        assertEquals(
            365590,
            best(
                "Tom Clancy's The Division",
                candidate(2221490, "Tom Clancy’s The Division® 2"),
                candidate(365590, "Tom Clancy’s The Division™"),
            ),
        )
        assertEquals(
            1145360,
            best("Hades", candidate(1145350, "Hades II"), candidate(1145360, "Hades")),
        )
        assertEquals(
            2000950,
            best(
                "Call of Duty: Modern Warfare",
                candidate(4435490, "Call of Duty®: Modern Warfare® 4"),
                candidate(2000950, "Call of Duty®: Modern Warfare®"),
                candidate(42680, "Call of Duty®: Modern Warfare® 3 (2011)"),
            ),
        )
    }

    @Test
    fun `rejects separate version editions, sequel mismatches and unrelated titles`() {
        assertNull(best("Grand Theft Auto V Legacy", candidate(3240220, "Grand Theft Auto V Enhanced")))
        assertNull(best("Grand Theft Auto V", candidate(3240220, "Grand Theft Auto V Enhanced")))
        assertNull(best("Metro Exodus - Enhanced Edition", candidate(412020, "Metro Exodus")))
        assertNull(best("Alan Wake Remastered", candidate(108710, "Alan Wake")))
        assertNull(best("BioShock", candidate(409710, "BioShock™ Remastered")))
        assertNull(best("Divinity: Original Sin", candidate(373420, "Divinity: Original Sin - Enhanced Edition")))
        assertNull(best("Mafia", candidate(1030840, "Mafia: Definitive Edition")))
        assertNull(best("Death Stranding", candidate(1850570, "DEATH STRANDING DIRECTOR'S CUT")))
        assertNull(best("Alan Wake 2", candidate(108710, "Alan Wake")))
        assertNull(best("Far Cry 4", candidate(552520, "Far Cry® 5")))
        assertNull(best("EA SPORTS FC 25", candidate(3405690, "EA SPORTS FC™ 26")))
        assertNull(best("World In Conflict", candidate(5540250, "Frontlines: World in Conflict")))
        assertNull(best("StarCraft", candidate(3476660, "Star Crafter")))
        assertNull(best("It Takes Two", candidate(2995920, "It Takes Two Friend's Pass")))
        assertNull(best("Tomb Raider: Definitive Edition", candidate(750920, "Shadow of the Tomb Raider: Definitive Edition")))
        assertNull(best("The Legend of Zelda: Breath of the Wild", candidate(3516440, "LEGENDS OF THE WILD")))
        assertTrue(SteamMatcher.score("Tom Clancy's The Division", "Tom Clancy's The Division 2") == 0.0)
    }

    private fun best(imported: String, vararg candidates: SteamStoreMatch): Int? =
        SteamMatcher.bestMatch(imported, candidates.toList())?.appId

    private fun candidate(appId: Int, name: String) =
        SteamStoreMatch(appId = appId, name = name, store = StoreInfo(appId = appId, fetchedAt = 0L))
}
