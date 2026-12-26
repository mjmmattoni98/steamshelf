package dev.steamshelf.data

import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.model.OwnedGame
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SteamApiTest {
    private val server = MockWebServer()
    private lateinit var api: SteamApi

    @Before
    fun setUp() {
        server.start()
        api = SteamApi(OkHttpClient(), testJson, server.baseUrl)
    }

    @After
    fun tearDown() = server.close()

    @Test
    fun `parses a recorded owned games response`() = runTest {
        server.enqueue(jsonResponse(fixture("steam/owned_games.json")))

        val games = api.getOwnedGames("KEY", "76561197960287930", includeFreeGames = false)

        assertEquals(
            listOf(
                OwnedGame(367520, "Hollow Knight", playtimeForever = 2710, lastPlayed = 1718000000, playtimeLinux = 2590, playtimeDeck = 1800),
                OwnedGame(620, "Portal 2", playtimeForever = 610, playtime2Weeks = 95, lastPlayed = 1731000000),
                // Steam sometimes leaves out the name of delisted apps.
                OwnedGame(1245620, "App 1245620"),
            ),
            games,
        )
        val request = server.takeRequest()
        assertEquals("/IPlayerService/GetOwnedGames/v1/", request.url.encodedPath)
        assertEquals("KEY", request.url.queryParameter("key"))
        assertEquals("1", request.url.queryParameter("include_appinfo"))
        assertEquals("0", request.url.queryParameter("include_played_free_games"))
    }

    @Test
    fun `a truncated library is refused when game_count does not match`() {
        server.enqueue(jsonResponse("""{"response":{"game_count":4,"games":[{"appid":620,"name":"Portal 2"}]}}"""))
        val error = assertThrows(SteamApiException::class.java) {
            runBlocking { api.getOwnedGames("KEY", "76561197960287930", includeFreeGames = true) }
        }
        assertTrue(error.message!!.contains("4"))
    }

    @Test
    fun `offline disconnected minutes are added to forever playtime`() = runTest {
        server.enqueue(
            jsonResponse(
                """{"response":{"game_count":1,"games":[{"appid":620,"name":"Portal 2","playtime_forever":100,"playtime_disconnected":25}]}}""",
            ),
        )
        val game = api.getOwnedGames("KEY", "76561197960287930", includeFreeGames = true).single()
        assertEquals(125, game.playtimeForever)
        assertEquals(25, game.playtimeDisconnected)
    }

    @Test
    fun `a response without games means the profile is private`() {
        server.enqueue(jsonResponse(fixture("steam/owned_games_private.json")))

        val error = assertThrows(SteamApiException::class.java) {
            runBlocking { api.getOwnedGames("KEY", "76561197960287930", includeFreeGames = true) }
        }
        assertTrue(error.message!!.contains("Game details"))
    }

    @Test
    fun `a rejected key is reported as such`() {
        server.enqueue(MockResponse(code = 403))

        val error = assertThrows(SteamApiException::class.java) {
            runBlocking { api.getOwnedGames("KEY", "76561197960287930", includeFreeGames = true) }
        }
        assertTrue(error.message!!.contains("API key"))
    }

    @Test
    fun `reads the Steam Family library with a sign-in token, leaving out games the account owns`() = runTest {
        val me = "76561197960287930"
        val token = testSignInToken(me)
        server.enqueue(jsonResponse("""{"response":{"family_groupid":"4242","is_not_member_of_any_group":false}}"""))
        server.enqueue(
            jsonResponse(
                """{"response":{"apps":[
                    {"appid":2483190,"owner_steamids":["76561198000000001"],"name":"Forza Horizon 6","rt_playtime":95,"rt_last_played":1764000000,"exclude_reason":0},
                    {"appid":620,"owner_steamids":["76561198000000001","$me"],"name":"Portal 2","exclude_reason":0},
                    {"appid":730,"owner_steamids":["76561198000000001"],"name":"Not shareable","exclude_reason":3}
                ],"owner_steamid":"$me"}}""",
            ),
        )

        val games = api.getFamilySharedGames(token, me)

        assertEquals(
            listOf(OwnedGame(2483190, "Forza Horizon 6", playtimeForever = 95, lastPlayed = 1764000000, familyShared = true)),
            games,
        )
        val groupRequest = server.takeRequest()
        assertEquals("/IFamilyGroupsService/GetFamilyGroupForUser/v1/", groupRequest.url.encodedPath)
        assertEquals(token, groupRequest.url.queryParameter("access_token"))
        val appsRequest = server.takeRequest()
        assertEquals("/IFamilyGroupsService/GetSharedLibraryApps/v1/", appsRequest.url.encodedPath)
        assertEquals("4242", appsRequest.url.queryParameter("family_groupid"))
        assertEquals("false", appsRequest.url.queryParameter("include_own"))
    }

    @Test
    fun `a sign-in token for another account is refused without asking Steam`() {
        val error = assertThrows(SteamApiException::class.java) {
            runBlocking { api.getFamilySharedGames(testSignInToken("76561198000000001"), "76561197960287930") }
        }
        assertEquals(SteamApiException.Reason.FAMILY_WRONG_ACCOUNT, error.reason)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an account outside any family is reported as such`() {
        server.enqueue(jsonResponse("""{"response":{"is_not_member_of_any_group":true}}"""))
        val error = assertThrows(SteamApiException::class.java) {
            runBlocking { api.getFamilySharedGames(testSignInToken("76561197960287930"), "76561197960287930") }
        }
        assertEquals(SteamApiException.Reason.FAMILY_NOT_MEMBER, error.reason)
    }

    @Test
    fun `reads the token from the store page only when signed in`() {
        assertEquals("abc.def.ghi", SteamApi.parseStoreToken("""{"success":1,"data":{"webapi_token":"abc.def.ghi","points":0}}"""))
        assertEquals(null, SteamApi.parseStoreToken("""{"success":1,"data":{}}"""))
        assertEquals(null, SteamApi.parseStoreToken("<html>Sign in</html>"))
        assertEquals("76561197960287930", SteamApi.tokenSteamId(testSignInToken("76561197960287930")))
        assertEquals(null, SteamApi.tokenSteamId("not-a-token"))
    }

    @Test
    fun `parses recorded store items, including an app the store doesn't know`() = runTest {
        server.enqueue(jsonResponse(fixture("steam/get_items.json")))

        val items = api.getStoreItems(listOf(367520, 999999999), "DE", now = 42, language = "german")

        assertEquals(listOf(367520, 999999999), items.map { it.appId })
        val hollowKnight = items[0]
        assertTrue(hollowKnight.found)
        assertEquals(42L, hollowKnight.fetchedAt)
        assertTrue(hollowKnight.linux && hollowKnight.windows)
        assertEquals(3, hollowKnight.deckCompat)
        assertTrue(hollowKnight.tagIds.isNotEmpty())
        assertTrue(2 in hollowKnight.playerCategoryIds)
        assertNotNull(hollowKnight.releaseDate)
        assertNotNull(hollowKnight.reviewPercent)
        assertTrue(hollowKnight.headerImage!!.startsWith("https://shared.akamai.steamstatic.com/store_item_assets/"))
        assertEquals("german", hollowKnight.language)

        val unknown = items[1]
        assertFalse(unknown.found)
        assertEquals(999999999, unknown.appId)

        val input = server.takeRequest().url.queryParameter("input_json")!!
        assertTrue(input.contains("\"language\":\"german\""))
        assertTrue(input.contains("\"country_code\":\"DE\""))
    }

    @Test
    fun `tag names are requested in the given language`() = runTest {
        server.enqueue(jsonResponse("""{"response":{"version_hash":"1","tags":[{"tagid":19,"name":"Action"},{"tagid":492,"name":"Indie"}]}}"""))

        assertEquals(mapOf(19 to "Action", 492 to "Indie"), api.getTagNames("french"))
        assertEquals("french", server.takeRequest().url.queryParameter("language"))
    }

    @Test
    fun `store search filters to base games and parses full store metadata`() = runTest {
        server.enqueue(
            jsonResponse(
                """{"response":{"store_items":[
                    {"item_type":0,"id":552520,"appid":552520,"name":"Far Cry® 5","type":0,"success":1,
                     "tagids":[1695],"platforms":{"windows":true,"steam_deck_compat_category":2},
                     "reviews":{"summary_filtered":{"review_count":1000,"percent_positive":81,"review_score_label":"Very Positive"}},
                     "assets":{"asset_url_format":"steam/apps/552520/${'$'}{FILENAME}","header":"header.jpg","library_capsule":"capsule.jpg"}},
                    {"item_type":0,"id":763820,"appid":763820,"name":"Far Cry® 5 - Season Pass","type":4,"success":1},
                    {"item_type":0,"id":999,"appid":999,"name":"Failed","type":0,"success":15}
                ]}}""",
            ),
        )

        val results = api.searchStore("Far Cry 5", "US", now = 99, language = "spanish")

        assertEquals(1, results.size)
        val match = results.single()
        assertEquals(552520, match.appId)
        assertEquals("Far Cry® 5", match.name)
        assertEquals(2, match.store.deckCompat)
        assertEquals(81, match.store.reviewPercent)
        assertEquals("spanish", match.store.language)
        assertEquals("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/552520/header.jpg", match.store.headerImage)
        assertEquals("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/552520/capsule.jpg", match.store.capsuleImage)

        val request = server.takeRequest()
        assertEquals("/IStoreQueryService/SearchSuggestions/v1/", request.url.encodedPath)
        val input = request.url.queryParameter("input_json")!!
        assertTrue(input.contains("\"search_term\":\"Far Cry 5\""))
        assertTrue(input.contains("\"include_games\":true"))
        assertTrue(input.contains("\"language\":\"spanish\""))
    }
}
