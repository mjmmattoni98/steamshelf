package dev.steamshelf.server

import dev.steamshelf.i18n.SharedStrings
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.model.DeckCompat
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.ProtonTier
import dev.steamshelf.model.RecommendationMode
import dev.steamshelf.model.SortField
import dev.steamshelf.model.SyncPhase
import dev.steamshelf.model.UserRatingFilter
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class TextParityTest {
    private fun androidXml(name: String): Pair<Map<String, String>, Map<String, Map<String, String>>> {
        val candidates = listOf(
            File("../app/src/main/res/$name/strings.xml"),
            File("app/src/main/res/$name/strings.xml"),
        )
        val file = candidates.firstOrNull { it.isFile } ?: error("Cannot locate app strings.xml for $name")
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(file)
        val strings = linkedMapOf<String, String>()
        val nodes = doc.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            strings[el.getAttribute("name")] = unescapeAndroid(el.textContent)
        }
        val plurals = linkedMapOf<String, Map<String, String>>()
        val pNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pNodes.length) {
            val el = pNodes.item(i) as Element
            val items = linkedMapOf<String, String>()
            val children = el.getElementsByTagName("item")
            for (j in 0 until children.length) {
                val item = children.item(j) as Element
                items[item.getAttribute("quantity")] = unescapeAndroid(item.textContent)
            }
            plurals[el.getAttribute("name")] = items
        }
        return strings to plurals
    }

    private fun unescapeAndroid(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '\'', '"', '\\' -> out.append(n)
                    else -> out.append(n)
                }
                i += 2
            } else {
                out.append(raw[i])
                i++
            }
        }
        return out.toString()
    }

    @Test
    fun `every Android string and plural matches shared canonical JSON`() {
        val (en, enP) = androidXml("values")
        val (es, esP) = androidXml("values-es")
        assertEquals(SharedStrings.allStrings(MediaLocale.EN), en)
        assertEquals(SharedStrings.allStrings(MediaLocale.ES), es)
        assertEquals(SharedStrings.allPlurals(MediaLocale.EN), enP)
        assertEquals(SharedStrings.allPlurals(MediaLocale.ES), esP)
    }

    @Test
    fun `server Text labels equal Android strings byte for byte`() {
        val android = androidXml("values").first
        val checks = mapOf(
            android.getValue("sync_phase_library") to SyncPhase.LIBRARY.label,
            android.getValue("status_playing") to PlayStatus.PLAYING.label,
            android.getValue("status_finished") to PlayStatus.FINISHED.label,
            android.getValue("deck_unknown") to DeckCompat.UNKNOWN.label,
            android.getValue("tier_platinum") to ProtonTier.PLATINUM.label,
            android.getValue("tier_pending") to ProtonTier.PENDING.label,
            android.getValue("play_state_unplayed") to PlayStateFilter.UNPLAYED.label,
            android.getValue("proton_filter_native") to ProtonFilter.NATIVE.label,
            android.getValue("proton_filter_no_reports") to ProtonFilter.NO_REPORTS.label,
            android.getValue("deck_playable") to DeckFilter.PLAYABLE.label,
            android.getValue("length_very_long") to LengthFilter.VERY_LONG.label,
            android.getValue("players_split_screen") to PlayerModeFilter.SPLIT_SCREEN.label,
            android.getValue("sort_time_to_beat") to SortField.TIME_TO_BEAT.label,
            android.getValue("filter_rating_6") to UserRatingFilter.AT_LEAST_6.label,
            android.getValue("rec_mode_in_progress") to RecommendationMode.IN_PROGRESS.label,
        )
        for ((expected, actual) in checks) assertEquals(expected, actual)
    }
}
