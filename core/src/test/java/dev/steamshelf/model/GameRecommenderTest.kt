package dev.steamshelf.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameRecommenderTest {

    private val now = 1_700_000_000_000L
    private val tagNames = mapOf(
        1 to "Metroidvania",
        2 to "Atmospheric",
        3 to "Platformer",
        4 to "Story Rich",
        5 to "Racing",
        6 to "Sports",
        7 to "Horror",
        8 to "Action",
        9 to "RPG",
        10 to "Roguelike",
    )

    @Test
    fun `high ratings boost matching tags, studios and similar games while low ratings penalize them`() {
        val hollowKnight = game(
            appId = 1, name = "Hollow Knight", minutes = 2400, status = PlayStatus.FINISHED, rating = 9.5,
            tags = listOf(1, 2, 3), developers = listOf("Team Cherry"), reviews = 97, reviewCount = 200_000, mainHours = 27.0,
        )
        val racingDisliked = game(
            appId = 2, name = "Generic Racer", minutes = 180, status = PlayStatus.DROPPED, rating = 2.5,
            tags = listOf(5, 6), developers = listOf("Speed Co"), reviews = 85, reviewCount = 5_000, mainHours = 12.0,
        )
        val silksong = game(
            appId = 3, name = "Ori and the Will of the Wisps", minutes = 0,
            tags = listOf(1, 2, 3), developers = listOf("Team Cherry"), reviews = 95, reviewCount = 80_000, mainHours = 15.0,
        )
        val otherRacer = game(
            appId = 4, name = "Another Racer", minutes = 0,
            tags = listOf(5, 6), developers = listOf("Speed Co"), reviews = 88, reviewCount = 10_000, mainHours = 14.0,
        )
        val unrelated = game(
            appId = 5, name = "Average RPG", minutes = 0,
            tags = listOf(9, 8), developers = listOf("Other Studio"), reviews = 80, reviewCount = 2_000, mainHours = 50.0,
        )

        val result = GameRecommender.recommend(
            items = listOf(hollowKnight, racingDisliked, silksong, otherRacer, unrelated),
            tagNames = tagNames,
        )

        assertTrue(result.profile.usesRatings)
        assertEquals(2, result.profile.ratedCount)
        assertEquals(3, result.recommendations.size)
        assertEquals("Ori and the Will of the Wisps", result.recommendations.first().item.name)
        assertEquals("Another Racer", result.recommendations.last().item.name)
        assertTrue(result.recommendations.first().matchPercent > result.recommendations.last().matchPercent)
        assertTrue(result.recommendations.first().reasons.any { it is RecommendationReason.SimilarGames || it is RecommendationReason.FavoriteDeveloper })
    }

    @Test
    fun `same series sequels to highly rated games get strong boost and series explanation`() {
        val alanWake = game(
            appId = 10, name = "Alan Wake", minutes = 700, status = PlayStatus.FINISHED, rating = 9.0,
            tags = listOf(4, 7, 2), developers = listOf("Remedy Entertainment"), reviews = 90, reviewCount = 40_000, mainHours = 11.0,
        )
        val alanWake2 = game(
            appId = -11, name = "Alan Wake 2", minutes = 0, source = LibrarySource.EPIC_GAMES, playtimeKnown = false,
            tags = listOf(4, 7, 2), developers = listOf("Remedy Entertainment"), reviews = 90, reviewCount = 10_000, mainHours = 19.0,
        )
        val randomAction = game(
            appId = 12, name = "Random Shooter", minutes = 0,
            tags = listOf(8), developers = listOf("Unknown"), reviews = 90, reviewCount = 10_000, mainHours = 10.0,
        )

        val result = GameRecommender.recommend(listOf(alanWake, alanWake2, randomAction), tagNames)

        assertEquals("Alan Wake 2", result.recommendations.first().item.name)
        assertTrue(
            result.recommendations.first().reasons.any {
                it is RecommendationReason.SameSeries && it.referenceName == "Alan Wake" && it.referenceRating == 9.0
            },
        )
    }

    @Test
    fun `cross-platform duplicate of a finished game is not recommended`() {
        val plagueSteam = game(
            appId = 752590, name = "A Plague Tale: Innocence", minutes = 0, status = PlayStatus.FINISHED, rating = 8.5,
            tags = listOf(4, 2), developers = listOf("Asobo Studio"), mainHours = 11.0,
        )
        val plagueGog = game(
            appId = -5, name = "A Plague Tale: Innocence", minutes = 0, source = LibrarySource.GOG, playtimeKnown = false,
            steamAppId = 752590, tags = listOf(4, 2), developers = listOf("Asobo Studio"), mainHours = 11.0,
        )
        val plagueRequiemEpic = game(
            appId = -6, name = "A Plague Tale: Requiem", minutes = 0, source = LibrarySource.EPIC_GAMES, playtimeKnown = false,
            tags = listOf(4, 2), developers = listOf("Asobo Studio"), mainHours = 17.0,
        )

        val result = GameRecommender.recommend(listOf(plagueSteam, plagueGog, plagueRequiemEpic), tagNames)

        assertEquals(listOf("A Plague Tale: Requiem"), result.recommendations.map { it.item.name })
    }

    @Test
    fun `unplayed duplicate across platforms is recommended once preferring own Steam copy`() {
        val steamCopy = game(appId = 100, name = "Hades", minutes = 0, tags = listOf(8, 10), reviews = 98, reviewCount = 250_000)
        val epicCopy = game(appId = -100, name = "Hades", minutes = 0, source = LibrarySource.EPIC_GAMES, playtimeKnown = false, steamAppId = 100, tags = listOf(8, 10), reviews = 98, reviewCount = 250_000)

        val result = GameRecommender.recommend(listOf(epicCopy, steamCopy), tagNames)

        assertEquals(1, result.recommendations.size)
        assertEquals(100, result.recommendations.single().item.appId)
        assertEquals(LibrarySource.STEAM, result.recommendations.single().item.source)
    }

    @Test
    fun `falls back gracefully to playtime, lists, Deck history and reviews when no ratings exist`() {
        val finished = game(
            appId = 1, name = "Celeste", minutes = 900, playtimeDeck = 600, status = PlayStatus.FINISHED,
            tags = listOf(3, 4), deck = 3, reviews = 97, reviewCount = 90_000, mainHours = 8.0,
        )
        val listPick = game(
            appId = 2, name = "Gris", minutes = 0,
            tags = listOf(3, 4), deck = 3, reviews = 96, reviewCount = 60_000, mainHours = 4.0,
        )
        val unsupported = game(
            appId = 3, name = "Broken Sim", minutes = 0,
            tags = listOf(5), deck = 1, protonTier = ProtonTier.BORKED, reviews = 60, reviewCount = 500, mainHours = 60.0,
        )
        val lists = listOf(GameList("l1", "Play next", listOf(2)))

        val result = GameRecommender.recommend(listOf(finished, listPick, unsupported), tagNames, lists)

        assertFalse(result.profile.usesRatings)
        assertTrue(result.profile.usesPlaytimeFallback)
        assertTrue(result.profile.playsOnDeck)
        assertEquals("Gris", result.recommendations.first().item.name)
        assertTrue(result.recommendations.first().reasons.any { it is RecommendationReason.InCustomList && it.listName == "Play next" && it.rank == 1 })
        assertEquals(listOf("Celeste"), result.quickRateCandidates.map { it.name })
    }

    @Test
    fun `mode, length, source, compatibility and family options filter candidates cleanly`() {
        val unplayedShort = game(appId = 1, name = "Short Steam", minutes = 0, mainHours = 3.0, deck = 3, reviews = 90, reviewCount = 1000)
        val startedLong = game(appId = 2, name = "Started Epic", minutes = 600, source = LibrarySource.EPIC_GAMES, mainHours = 30.0, deck = 1, reviews = 92, reviewCount = 1000)
        val familyGame = game(appId = 3, name = "Family Game", minutes = 0, familyShared = true, mainHours = 4.0, deck = 3, reviews = 95, reviewCount = 1000)
        val hiddenGame = game(appId = 4, name = "Hidden Tool", minutes = 0, status = PlayStatus.HIDDEN, mainHours = 2.0, deck = 3)
        val all = listOf(unplayedShort, startedLong, familyGame, hiddenGame)

        assertEquals(
            listOf("Started Epic"),
            GameRecommender.recommend(all, options = RecommendationOptions(mode = RecommendationMode.IN_PROGRESS)).recommendations.map { it.item.name },
        )
        assertEquals(
            setOf("Short Steam", "Family Game"),
            GameRecommender.recommend(all, options = RecommendationOptions(mode = RecommendationMode.UNPLAYED)).recommendations.map { it.item.name }.toSet(),
        )
        assertEquals(
            listOf("Short Steam"),
            GameRecommender.recommend(all, options = RecommendationOptions(length = LengthFilter.SHORT, includeFamily = false)).recommendations.map { it.item.name },
        )
        assertEquals(
            listOf("Started Epic"),
            GameRecommender.recommend(all, options = RecommendationOptions(source = LibrarySource.EPIC_GAMES)).recommendations.map { it.item.name },
        )
        assertTrue(
            GameRecommender.recommend(all, options = RecommendationOptions(source = LibrarySource.EPIC_GAMES, linuxOrDeckFriendly = true)).recommendations.isEmpty(),
        )
    }

    @Test
    fun `extractSeriesKey handles subtitles, editions and sequel markers cleanly`() {
        assertEquals("a plague tale", GameRecommender.extractSeriesKey("A Plague Tale: Innocence"))
        assertEquals("a plague tale", GameRecommender.extractSeriesKey("A Plague Tale: Requiem"))
        assertEquals("alan wake", GameRecommender.extractSeriesKey("Alan Wake"))
        assertEquals("alan wake", GameRecommender.extractSeriesKey("Alan Wake 2"))
        assertEquals("alan wake", GameRecommender.extractSeriesKey("Alan Wake Remastered"))
        assertEquals("portal", GameRecommender.extractSeriesKey("Portal 2"))
        assertNotNull(GameRecommender.extractSeriesKey("Resident Evil Village"))
        assertEquals(
            GameRecommender.extractSeriesKey("Resident Evil 2"),
            GameRecommender.extractSeriesKey("Resident Evil Village"),
        )
    }

    @Test
    fun `unplayed mode requires known zero playtime while backlog keeps unknown-playtime imports`() {
        val knownUnplayed = game(appId = 1, name = "Known Unplayed", minutes = 0, playtimeKnown = true)
        val unknownImport = game(appId = -2, name = "Switch Title", minutes = 0, source = LibrarySource.NINTENDO_SWITCH, playtimeKnown = false)
        val all = listOf(knownUnplayed, unknownImport)

        assertEquals(
            setOf("Known Unplayed", "Switch Title"),
            GameRecommender.recommend(all, options = RecommendationOptions(mode = RecommendationMode.BACKLOG)).recommendations.map { it.item.name }.toSet(),
        )
        assertEquals(
            listOf("Known Unplayed"),
            GameRecommender.recommend(all, options = RecommendationOptions(mode = RecommendationMode.UNPLAYED)).recommendations.map { it.item.name },
        )
    }

    @Test
    fun `filters apply to copies before picking a representative and exclude console copies from Deck or Linux compatibility`() {
        val steamWithoutHltb = game(appId = 100, name = "Hades", minutes = 0, deck = 0, mainHours = null)
        val epicWithHltbAndCompat = game(
            appId = -100, name = "Hades", minutes = 0, source = LibrarySource.EPIC_GAMES, playtimeKnown = false,
            steamAppId = 100, deck = 3, protonTier = ProtonTier.PLATINUM, mainHours = 22.0,
        )
        val switchMatched = game(
            appId = -200, name = "Celeste", minutes = 0, source = LibrarySource.NINTENDO_SWITCH, playtimeKnown = false,
            steamAppId = 504230, deck = 3, linux = true, protonTier = ProtonTier.PLATINUM, mainHours = 8.0,
        )
        val deckHistory = game(appId = 1, name = "Played Deck", minutes = 300, playtimeDeck = 300, status = PlayStatus.FINISHED)

        val filtered = GameRecommender.recommend(
            listOf(steamWithoutHltb, epicWithHltbAndCompat, switchMatched, deckHistory),
            options = RecommendationOptions(length = LengthFilter.LONG, linuxOrDeckFriendly = true),
        )
        assertEquals(listOf(-100), filtered.recommendations.map { it.item.appId })

        val compatOnly = GameRecommender.recommend(
            listOf(switchMatched, deckHistory),
            options = RecommendationOptions(linuxOrDeckFriendly = true),
        )
        assertTrue(compatOnly.recommendations.isEmpty())

        val backlogSwitch = GameRecommender.recommend(listOf(switchMatched, deckHistory))
        assertFalse(backlogSwitch.recommendations.single().reasons.any { it is RecommendationReason.GreatCompatibility })
    }

    @Test
    fun `recently played game without HLTB data does not fabricate completion percent even with an unplayed HLTB duplicate`() {
        val recentNoHltb = game(
            appId = 1, name = "Endless Sandbox", minutes = 180, playtime2Weeks = 120, mainHours = null,
        )
        val unplayedDuplicateWithHltb = game(
            appId = -1, name = "Endless Sandbox", minutes = 0, source = LibrarySource.GOG,
            playtimeKnown = true, steamAppId = 1, mainHours = 20.0,
        )
        val result = GameRecommender.recommend(
            listOf(recentNoHltb, unplayedDuplicateWithHltb),
            options = RecommendationOptions(mode = RecommendationMode.IN_PROGRESS),
        )
        assertEquals(listOf(1), result.recommendations.map { it.item.appId })
        assertFalse(result.recommendations.single().reasons.any { it is RecommendationReason.CloseToFinishing })
    }

    @Test
    fun `candidate length scoring and explanation use the selected copy rather than a rejected duplicate`() {
        val shortFav1 = game(appId = 1, name = "Short Gem 1", minutes = 120, status = PlayStatus.FINISHED, rating = 9.5, mainHours = 2.0)
        val shortFav2 = game(appId = 2, name = "Short Gem 2", minutes = 150, status = PlayStatus.FINISHED, rating = 9.0, mainHours = 2.5)
        val shortCopy = game(appId = 100, name = "Multi Copy", minutes = 0, mainHours = 2.0)
        val longCopy = game(
            appId = -100, name = "Multi Copy", minutes = 0, source = LibrarySource.GOG,
            playtimeKnown = true, steamAppId = 100, mainHours = 22.0,
        )

        val shortPrefResult = GameRecommender.recommend(
            listOf(shortFav1, shortFav2, shortCopy, longCopy),
            options = RecommendationOptions(length = LengthFilter.LONG),
        )
        val recShortPref = shortPrefResult.recommendations.single()
        assertEquals(-100, recShortPref.item.appId)
        assertFalse(recShortPref.reasons.any { it is RecommendationReason.PreferredLength })

        val longFav1 = game(appId = 3, name = "Long Gem 1", minutes = 1200, status = PlayStatus.FINISHED, rating = 9.5, mainHours = 20.0)
        val longFav2 = game(appId = 4, name = "Long Gem 2", minutes = 1400, status = PlayStatus.FINISHED, rating = 9.0, mainHours = 24.0)
        val longPrefResult = GameRecommender.recommend(
            listOf(longFav1, longFav2, shortCopy, longCopy),
            options = RecommendationOptions(length = LengthFilter.LONG),
        )
        val recLongPref = longPrefResult.recommendations.single()
        assertEquals(-100, recLongPref.item.appId)
        val lengthReason = recLongPref.reasons.filterIsInstance<RecommendationReason.PreferredLength>().singleOrNull()
        assertNotNull(lengthReason)
        assertEquals(22.0, lengthReason!!.hours, 0.01)
    }

    @Test
    fun `diversity reranking penalizes near-duplicate tag vectors and handles Int MAX_VALUE limit`() {
        val lovedA = game(
            appId = 1, name = "Anchor Alpha", minutes = 1200, status = PlayStatus.FINISHED, rating = 9.5,
            tags = listOf(1, 2), developers = listOf("Studio Anchor A"), reviews = 95, reviewCount = 20_000, mainHours = 15.0,
        )
        val lovedB = game(
            appId = 2, name = "Anchor Beta", minutes = 1200, status = PlayStatus.FINISHED, rating = 9.5,
            tags = listOf(4, 7), developers = listOf("Studio Anchor B"), reviews = 95, reviewCount = 20_000, mainHours = 15.0,
        )
        val topA = game(
            appId = 10, name = "Top Alpha", minutes = 0,
            tags = listOf(1, 2), developers = listOf("Studio 1"), reviews = 96, reviewCount = 20_000, mainHours = 15.0,
        )
        val nearDupA = game(
            appId = 11, name = "Near Duplicate Alpha", minutes = 0,
            tags = listOf(1, 2), developers = listOf("Studio 2"), reviews = 95, reviewCount = 20_000, mainHours = 15.0,
        )
        val distinctB = game(
            appId = 12, name = "Distinct Beta", minutes = 0,
            tags = listOf(4, 7), developers = listOf("Studio 3"), reviews = 94, reviewCount = 20_000, mainHours = 15.0,
        )

        val result = GameRecommender.recommend(
            items = listOf(lovedA, lovedB, topA, nearDupA, distinctB),
            tagNames = tagNames,
            options = RecommendationOptions(limit = Int.MAX_VALUE),
        )

        assertEquals(listOf(10, 12, 11), result.recommendations.map { it.item.appId })
        assertTrue(
            "Near-duplicate A had a higher raw score than Distinct B, proving tag-overlap diversity reranked them",
            result.recommendations[2].score > result.recommendations[1].score,
        )
    }

    @Test
    fun `untagged mode similarity, duplicate studio casing, and cached model option toggles work cleanly`() {
        val lovedUntagged = GameItem(
            game = OwnedGame(appId = 1, name = "Loved Co-op Untagged", playtimeForever = 1200),
            store = StoreInfo(
                appId = 1,
                fetchedAt = now,
                found = true,
                developers = listOf("Valve", "valve", "Side Studio"),
                playerCategoryIds = listOf(1, 9), // Multi-player + Co-op, NO Steam tags
                reviewPercent = 92,
                reviewCount = 5000,
            ),
            proton = null,
            hltb = HltbInfo(1, now, hltbId = 1, mainSeconds = 10 * 3600),
            status = PlayStatus.FINISHED,
            rating = 9.5,
        )
        val candMatchingMode = GameItem(
            game = OwnedGame(appId = 2, name = "Candidate Co-op Untagged", playtimeForever = 0),
            store = StoreInfo(
                appId = 2,
                fetchedAt = now,
                found = true,
                developers = listOf("Other Studio"),
                playerCategoryIds = listOf(1, 9), // modeSim == 1.0 -> 0.20 >= 0.16 threshold
                reviewPercent = 80,
                reviewCount = 500,
                linux = true,
            ),
            proton = null,
            hltb = HltbInfo(2, now, hltbId = 2, mainSeconds = 8 * 3600),
        )
        val candNoMode = GameItem(
            game = OwnedGame(appId = 3, name = "Candidate Solo Untagged", playtimeForever = 0),
            store = StoreInfo(
                appId = 3,
                fetchedAt = now,
                found = true,
                developers = listOf("Another Studio"),
                playerCategoryIds = listOf(2), // Single-player only -> modeSim == 0.0
                reviewPercent = 80,
                reviewCount = 500,
                linux = false,
            ),
            proton = null,
            hltb = HltbInfo(3, now, hltbId = 3, mainSeconds = 8 * 3600),
        )
        val items = listOf(lovedUntagged, candMatchingMode, candNoMode)

        val backlog = GameRecommender.recommend(items, tagNames = tagNames, options = RecommendationOptions(mode = RecommendationMode.BACKLOG))
        assertEquals(listOf(2, 3), backlog.recommendations.map { it.item.appId })
        assertTrue(backlog.recommendations[0].score > backlog.recommendations[1].score)
        assertTrue(backlog.profile.topDevelopers.any { it.name == "Valve" })

        // Toggling options reuses cached LibraryModel while applying the new filter accurately.
        val linuxOnly = GameRecommender.recommend(
            items,
            tagNames = tagNames,
            options = RecommendationOptions(mode = RecommendationMode.UNPLAYED, linuxOrDeckFriendly = true),
        )
        assertEquals(listOf(2), linuxOnly.recommendations.map { it.item.appId })
    }

    private fun game(
        appId: Int,
        name: String,
        minutes: Int = 0,
        playtime2Weeks: Int = 0,
        playtimeDeck: Int = 0,
        playtimeLinux: Int = 0,
        source: LibrarySource = LibrarySource.STEAM,
        playtimeKnown: Boolean = true,
        familyShared: Boolean = false,
        steamAppId: Int? = null,
        status: PlayStatus? = null,
        rating: Double? = null,
        tags: List<Int> = emptyList(),
        developers: List<String> = emptyList(),
        publishers: List<String> = emptyList(),
        deck: Int = 0,
        linux: Boolean = false,
        protonTier: ProtonTier? = null,
        reviews: Int? = null,
        reviewCount: Int? = null,
        mainHours: Double? = null,
    ) = GameItem(
        game = OwnedGame(
            appId = appId,
            name = name,
            playtimeForever = minutes,
            playtime2Weeks = playtime2Weeks,
            playtimeDeck = playtimeDeck,
            playtimeLinux = playtimeLinux,
            source = source,
            playtimeKnown = playtimeKnown,
            familyShared = familyShared,
        ),
        store = StoreInfo(
            appId = appId,
            fetchedAt = now,
            found = true,
            developers = developers,
            publishers = publishers,
            linux = linux,
            deckCompat = deck,
            tagIds = tags,
            reviewPercent = reviews,
            reviewCount = reviewCount,
            steamAppId = steamAppId,
        ),
        proton = protonTier?.let { ProtonInfo(appId, now, tier = it) },
        hltb = mainHours?.let { HltbInfo(appId, now, hltbId = appId, mainSeconds = (it * 3600).toLong()) },
        status = status,
        rating = rating,
    )
}
