package dev.steamshelf.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryQueryTest {

    private val now = 1_700_000_000_000L

    private val portal = item(400, "Portal", minutes = 300, deck = 3, tier = ProtonTier.PLATINUM, mainHours = 3.0, tags = listOf(1, 2))
    private val witcher = item(292030, "The Witcher® 3: Wild Hunt", minutes = 0, deck = 3, tier = ProtonTier.GOLD, mainHours = 51.0, tags = listOf(2))
    private val borked = item(10, "Borked Game", minutes = 60, deck = 1, tier = ProtonTier.BORKED, mainHours = null)
    private val native = item(20, "Native Game", minutes = 10_000, deck = 2, tier = null, mainHours = 20.0, linux = true)
    private val all = listOf(portal, witcher, borked, native)

    @Test
    fun `search ignores case and trademark symbols`() {
        assertEquals(listOf(witcher), LibraryQuery.apply(all, LibraryFilter(), "witcher 3", SortOption()))
    }

    @Test
    fun `options in one group are OR-ed, groups are AND-ed`() {
        val filter = LibraryFilter(
            proton = setOf(ProtonFilter.PLATINUM, ProtonFilter.NATIVE),
            playStates = setOf(PlayStateFilter.BEATEN),
        )
        // Portal: 5 h played vs 3 h main -> beaten; Native: 166 h vs 20 h -> beaten. Witcher is Gold.
        assertEquals(listOf("Native Game", "Portal"), names(LibraryQuery.apply(all, filter, "", SortOption())))
    }

    @Test
    fun `length buckets use HLTB time and can select missing data`() {
        assertEquals(listOf("Portal"), names(LibraryQuery.apply(all, LibraryFilter(length = setOf(LengthFilter.SHORT)), "", SortOption())))
        assertEquals(listOf("Borked Game"), names(LibraryQuery.apply(all, LibraryFilter(length = setOf(LengthFilter.UNKNOWN)), "", SortOption())))
    }

    @Test
    fun `tags must all match`() {
        assertEquals(listOf("Portal"), names(LibraryQuery.apply(all, LibraryFilter(tags = setOf(1, 2)), "", SortOption())))
    }

    @Test
    fun `tag options keep repeated or selected tags and break ties alphabetically`() {
        val a = item(1, "A", minutes = 0, deck = 0, tier = null, mainHours = null, tags = listOf(10, 20, 30, 99))
        val b = item(2, "B", minutes = 0, deck = 0, tier = null, mainHours = null, tags = listOf(10, 20))
        val names = mapOf(10 to "Zombies", 20 to "Action", 30 to "Cozy")
        val options = LibraryQuery.tagOptions(listOf(a, b), selected = setOf(30), names = names)
        assertEquals(
            listOf(TagOption(20, "Action", 2), TagOption(10, "Zombies", 2), TagOption(30, "Cozy", 1)),
            options,
        )
    }

    @Test
    fun `filter matches the same games as apply without requiring sorting`() {
        val filter = LibraryFilter(deck = setOf(DeckFilter.VERIFIED))
        assertEquals(
            LibraryQuery.apply(all, filter, "", SortOption()).map(GameItem::appId).toSet(),
            LibraryQuery.filter(all, filter, "").map(GameItem::appId).toSet(),
        )
    }

    @Test
    fun `games without a sort value go last in both directions`() {
        val asc = names(LibraryQuery.apply(all, LibraryFilter(), "", SortOption(SortField.TIME_TO_BEAT, descending = false)))
        val desc = names(LibraryQuery.apply(all, LibraryFilter(), "", SortOption(SortField.TIME_TO_BEAT, descending = true)))
        assertEquals(listOf("Portal", "Native Game", "The Witcher® 3: Wild Hunt", "Borked Game"), asc)
        assertEquals(listOf("The Witcher® 3: Wild Hunt", "Native Game", "Portal", "Borked Game"), desc)
    }

    @Test
    fun `protondb sort ranks native linux first`() {
        val sorted = names(LibraryQuery.apply(all, LibraryFilter(), "", SortOption(SortField.PROTONDB, descending = true)))
        assertEquals(listOf("Native Game", "Portal", "The Witcher® 3: Wild Hunt", "Borked Game"), sorted)
    }

    @Test
    fun `stats sum remaining time only for games with HLTB data`() {
        val stats = LibraryStats.of(all)
        // Portal 0 left (played 5 of 3), Witcher 51, Native 0 (played way more), Borked unknown.
        assertEquals(51.0, stats.remainingHours, 0.001)
        assertEquals(3, stats.withHltb)
        assertEquals(1, stats.unplayed)
    }

    // region HLTB matches that need review

    @Test
    fun `review filter shows only automatic fuzzy matches`() {
        val fuzzy = item(1, "Fuzzy", minutes = 0, deck = 0, tier = null, mainHours = 10.0, similarity = 0.7)
        val confident = item(2, "Confident", minutes = 0, deck = 0, tier = null, mainHours = 10.0, similarity = 0.95)
        val confirmed = item(3, "Confirmed", minutes = 0, deck = 0, tier = null, mainHours = 10.0, similarity = 0.7, manual = true)
        val notFound = GameItem(OwnedGame(4, "Missing"), null, null, HltbInfo(4, now, similarity = 0.0))
        val filter = LibraryFilter(hltbNeedsReview = true)

        assertEquals(listOf("Fuzzy"), names(LibraryQuery.apply(listOf(fuzzy, confident, confirmed, notFound), filter, "", SortOption())))
        assertEquals(1, filter.activeCount)
    }

    @Test
    fun `confirming a match clears the review flag`() {
        val info = HltbInfo(1, now, hltbId = 9, mainSeconds = 3600, similarity = 0.6)
        assertTrue(info.needsReview)
        assertFalse(info.copy(manual = true).needsReview)
    }

    // endregion

    // region the user's own status

    @Test
    fun `finished counts as beaten whatever the playtime and leaves nothing to beat`() {
        val quick = item(1, "Finished fast", minutes = 60, deck = 0, tier = null, mainHours = 20.0, status = PlayStatus.FINISHED)

        assertTrue(PlayStateFilter.BEATEN.matches(quick))
        assertFalse(PlayStateFilter.IN_PROGRESS.matches(quick))
        assertEquals(0.0, quick.remainingHours!!, 0.0)
        assertEquals(1f, quick.progress)
        assertEquals(0.0, LibraryStats.of(listOf(quick)).remainingHours, 0.0)
    }

    @Test
    fun `finished without any playtime isn't "never played"`() {
        val elsewhere = item(1, "Played elsewhere", minutes = 0, deck = 0, tier = null, mainHours = 5.0, status = PlayStatus.FINISHED)
        assertFalse(PlayStateFilter.UNPLAYED.matches(elsewhere))
        assertTrue(PlayStateFilter.BEATEN.matches(elsewhere))
        assertTrue(PlayStateFilter.FINISHED.matches(elsewhere))
    }

    @Test
    fun `finished filter matches only games marked finished and excludes automatic beaten games`() {
        val markedFinished = item(1, "Marked Finished", minutes = 60, deck = 0, tier = null, mainHours = 20.0, status = PlayStatus.FINISHED)
        val beatenByTime = item(2, "Beaten By Time", minutes = 600, deck = 0, tier = null, mainHours = 5.0)
        val dropped = item(3, "Dropped", minutes = 300, deck = 0, tier = null, mainHours = 5.0, status = PlayStatus.DROPPED)
        val unplayed = item(4, "Unplayed", minutes = 0, deck = 0, tier = null, mainHours = 5.0)
        val all = listOf(markedFinished, beatenByTime, dropped, unplayed)

        assertEquals(
            listOf("Marked Finished"),
            names(LibraryQuery.apply(all, LibraryFilter(playStates = setOf(PlayStateFilter.FINISHED)), "", SortOption())),
        )
        assertEquals(
            listOf("Beaten By Time", "Marked Finished"),
            names(LibraryQuery.apply(all, LibraryFilter(playStates = setOf(PlayStateFilter.BEATEN)), "", SortOption())),
        )
    }

    @Test
    fun `dropped is not in progress, not backlog, and has its own filter`() {
        val dropped = item(1, "Dropped", minutes = 300, deck = 0, tier = null, mainHours = 40.0, status = PlayStatus.DROPPED)
        val started = item(2, "Started", minutes = 300, deck = 0, tier = null, mainHours = 40.0)
        val all = listOf(dropped, started)

        assertEquals(listOf("Started"), names(LibraryQuery.apply(all, LibraryFilter(playStates = setOf(PlayStateFilter.IN_PROGRESS)), "", SortOption())))
        assertEquals(listOf("Dropped"), names(LibraryQuery.apply(all, LibraryFilter(playStates = setOf(PlayStateFilter.DROPPED)), "", SortOption())))
        assertFalse(PlayStateFilter.BEATEN.matches(dropped))
        // Only the started game's 35 h count towards "left to beat"; the dropped one sorts last by time left.
        assertEquals(35.0, LibraryStats.of(all).remainingHours, 0.001)
        assertEquals(
            listOf("Started", "Dropped"),
            names(LibraryQuery.apply(all, LibraryFilter(), "", SortOption(SortField.TIME_LEFT))),
        )
    }

    @Test
    fun `hidden games are left out of the list and stats unless shown`() {
        val hidden = item(1, "Soundtrack", minutes = 600, deck = 0, tier = null, mainHours = 2.0, status = PlayStatus.HIDDEN)
        val all = listOf(hidden, portal)

        val visible = LibraryQuery.apply(all, LibraryFilter(), "", SortOption())
        assertEquals(listOf("Portal"), names(visible))
        assertEquals(1, LibraryStats.of(visible).count)
        assertEquals(5.0, LibraryStats.of(visible).playedHours, 0.001)

        val shown = LibraryQuery.apply(all, LibraryFilter(showHidden = true), "", SortOption())
        assertEquals(listOf("Portal", "Soundtrack"), names(shown))
        // Shown hidden games behave as automatic: 10 h played against a 2 h main story is beaten.
        assertTrue(PlayStateFilter.BEATEN.matches(hidden))
    }

    @Test
    fun `automatic status still derives beaten from playtime`() {
        assertTrue(PlayStateFilter.BEATEN.matches(portal))
        assertTrue(PlayStateFilter.IN_PROGRESS.matches(item(5, "Long", minutes = 60, deck = 0, tier = null, mainHours = 10.0)))
    }

    @Test
    fun `playing stays on the backlog even past a typical run and with no recorded playtime`() {
        val current = item(1, "Now playing", minutes = 600, deck = 0, tier = null, mainHours = 5.0, status = PlayStatus.PLAYING)
        val untracked = item(2, "Switch title", minutes = 0, deck = 0, tier = null, mainHours = 12.0, status = PlayStatus.PLAYING)
            .let { it.copy(game = it.game.copy(playtimeKnown = false)) }
        val all = listOf(current, untracked)

        assertFalse(current.beaten)
        assertFalse(PlayStateFilter.BEATEN.matches(current))
        assertTrue(PlayStateFilter.PLAYING.matches(current))
        assertTrue(PlayStateFilter.IN_PROGRESS.matches(current))
        assertTrue(PlayStateFilter.IN_PROGRESS.matches(untracked))
        assertFalse(PlayStateFilter.UNPLAYED.matches(untracked))
        assertEquals(0.0, current.remainingHours!!, 0.001)
        assertEquals(
            listOf("Now playing", "Switch title"),
            names(LibraryQuery.apply(all, LibraryFilter(playStates = setOf(PlayStateFilter.PLAYING)), "", SortOption())),
        )
    }

    @Test
    fun `manual playtime parses hours and minutes`() {
        assertEquals(90, ManualPlaytime.parse("1", "30"))
        assertEquals(0, ManualPlaytime.parse("0", "0"))
        assertEquals(120, ManualPlaytime.parse("2", ""))
        assertEquals(45, ManualPlaytime.parse("", "45"))
        assertEquals(1, ManualPlaytime.hoursPart(90))
        assertEquals(30, ManualPlaytime.minutesPart(90))
    }

    @Test
    fun `matched imported games match ProtonDB and Deck filters while unmatched ones do not`() {
        val matchedImported = GameItem(
            game = OwnedGame(-1, "Far Cry 5", source = LibrarySource.UBISOFT_CONNECT, playtimeKnown = false),
            store = StoreInfo(-1, now, found = true, deckCompat = 2, tagIds = listOf(1), reviewPercent = 81, headerImage = "https://cdn/header.jpg", steamAppId = 552520),
            proton = ProtonInfo(-1, now, tier = ProtonTier.GOLD),
            hltb = HltbInfo(-1, now, hltbId = 50, mainSeconds = 64_800, imageUrl = "https://howlongtobeat.com/games/fc5.jpg"),
        )
        val unmatchedImported = GameItem(
            game = OwnedGame(-2, "Super Mario Odyssey", source = LibrarySource.NINTENDO_SWITCH, playtimeKnown = false),
            store = StoreInfo(-2, now, found = false),
            proton = null,
            hltb = HltbInfo(-2, now, hltbId = 51, mainSeconds = 45_000, releaseYear = 2017, imageUrl = "https://howlongtobeat.com/games/smo.png"),
        )
        val items = listOf(matchedImported, unmatchedImported)

        assertEquals(552520, matchedImported.steamAppId)
        assertEquals(null, unmatchedImported.steamAppId)
        assertEquals(listOf("https://cdn/header.jpg", "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/552520/header.jpg", "https://howlongtobeat.com/games/fc5.jpg"), matchedImported.headerUrls)
        assertEquals(listOf("https://howlongtobeat.com/games/smo.png"), unmatchedImported.headerUrls)
        assertEquals(listOf("https://howlongtobeat.com/games/smo.png"), unmatchedImported.capsuleUrls)
        assertEquals(null, unmatchedImported.releaseYear)

        assertEquals(listOf("Far Cry 5"), names(LibraryQuery.apply(items, LibraryFilter(proton = setOf(ProtonFilter.GOLD)), "", SortOption())))
        assertEquals(listOf("Far Cry 5"), names(LibraryQuery.apply(items, LibraryFilter(deck = setOf(DeckFilter.PLAYABLE)), "", SortOption())))
        assertEquals(emptyList<String>(), names(LibraryQuery.apply(items, LibraryFilter(proton = setOf(ProtonFilter.NO_REPORTS)), "", SortOption())))
        assertEquals(emptyList<String>(), names(LibraryQuery.apply(items, LibraryFilter(deck = setOf(DeckFilter.UNKNOWN)), "", SortOption())))
        assertEquals(listOf("Far Cry 5"), names(LibraryQuery.apply(items, LibraryFilter(minReviewPercent = 80), "", SortOption())))
    }

    @Test
    fun `GameRating validates 1 to 10 in 0_5 steps and formats cleanly`() {
        assertEquals(1.0, GameRating.validate(1.0), 0.0)
        assertEquals(8.5, GameRating.validate(8.5), 0.0)
        assertEquals(10.0, GameRating.validate(10.0), 0.0)
        assertEquals(null, GameRating.parse("  "))
        assertEquals(7.5, GameRating.parse("7.5"))
        assertEquals(7.5, GameRating.parse("7,5"))
        assertEquals("8", GameRating.format(8.0))
        assertEquals("8.5", GameRating.format(8.5))
        assertEquals("10", GameRating.format(10.0))

        for (bad in listOf(0.5, 0.0, 10.5, 7.3, 8.25, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertTrue("Expected $bad to fail", runCatching { GameRating.validate(bad) }.isFailure)
        }
        assertTrue(runCatching { GameRating.parse("abc") }.isFailure)
        assertTrue(runCatching { GameRating.parse("7.2") }.isFailure)
    }

    @Test
    fun `user rating filter and sort handle rated and unrated games`() {
        val high = item(1, "High", minutes = 100, deck = 0, tier = null, mainHours = null, rating = 9.5)
        val mid = item(2, "Mid", minutes = 100, deck = 0, tier = null, mainHours = null, rating = 7.0)
        val low = item(3, "Low", minutes = 100, deck = 0, tier = null, mainHours = null, rating = 4.5)
        val unrated = item(4, "Unrated", minutes = 0, deck = 0, tier = null, mainHours = null)
        val list = listOf(high, mid, low, unrated)

        assertEquals(listOf("High", "Low", "Mid"), names(LibraryQuery.apply(list, LibraryFilter(userRating = UserRatingFilter.RATED), "", SortOption())))
        assertEquals(listOf("Unrated"), names(LibraryQuery.apply(list, LibraryFilter(userRating = UserRatingFilter.UNRATED), "", SortOption())))
        assertEquals(listOf("High"), names(LibraryQuery.apply(list, LibraryFilter(userRating = UserRatingFilter.AT_LEAST_8), "", SortOption())))
        assertEquals(listOf("High", "Mid"), names(LibraryQuery.apply(list, LibraryFilter(userRating = UserRatingFilter.AT_LEAST_7), "", SortOption())))
        assertEquals(1, LibraryFilter(userRating = UserRatingFilter.AT_LEAST_8).activeCount)

        // Unrated games always go last regardless of sort direction.
        assertEquals(listOf("High", "Mid", "Low", "Unrated"), names(LibraryQuery.apply(list, LibraryFilter(), "", SortOption(SortField.USER_RATING, descending = true))))
        assertEquals(listOf("Low", "Mid", "High", "Unrated"), names(LibraryQuery.apply(list, LibraryFilter(), "", SortOption(SortField.USER_RATING, descending = false))))
    }

    @Test
    fun `ThemeMode parses known values case-insensitively and defaults to SYSTEM`() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse(""))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse("unknown"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.parse("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.parse("DARK"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse("System"))
    }

    // endregion

    private fun names(items: List<GameItem>) = items.map { it.name }

    private fun item(
        appId: Int,
        name: String,
        minutes: Int,
        deck: Int,
        tier: ProtonTier?,
        mainHours: Double?,
        tags: List<Int> = emptyList(),
        linux: Boolean = false,
        similarity: Double = 1.0,
        manual: Boolean = false,
        status: PlayStatus? = null,
        rating: Double? = null,
    ) = GameItem(
        game = OwnedGame(appId, name, playtimeForever = minutes),
        store = StoreInfo(appId, now, deckCompat = deck, tagIds = tags, linux = linux),
        proton = ProtonInfo(appId, now, tier = tier),
        hltb = mainHours?.let {
            HltbInfo(appId, now, hltbId = appId, mainSeconds = (it * 3600).toLong(), similarity = similarity, manual = manual)
        },
        status = status,
        rating = rating,
    )
}
