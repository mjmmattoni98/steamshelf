package dev.steamshelf.i18n

import dev.steamshelf.media.MediaLocale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AndroidStringsParityTest {
    @Test
    fun `Android XML strings are generated from SharedStrings JSON`() {
        val en = read("values").first
        val es = read("values-es").first
        assertEquals(SharedStrings.allStrings(MediaLocale.EN), en)
        assertEquals(SharedStrings.allStrings(MediaLocale.ES), es)
    }

    private fun read(folder: String): Pair<Map<String, String>, Map<String, Map<String, String>>> {
        val file = listOf(File("src/main/res/$folder/strings.xml"), File("app/src/main/res/$folder/strings.xml")).first { it.isFile }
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
            strings[el.getAttribute("name")] = unescape(el.textContent)
        }
        val plurals = linkedMapOf<String, Map<String, String>>()
        val pNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pNodes.length) {
            val el = pNodes.item(i) as Element
            val map = linkedMapOf<String, String>()
            val items = el.getElementsByTagName("item")
            for (j in 0 until items.length) {
                val item = items.item(j) as Element
                map[item.getAttribute("quantity")] = unescape(item.textContent)
            }
            plurals[el.getAttribute("name")] = map
        }
        return strings to plurals
    }

    private fun unescape(raw: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    else -> out.append(n)
                }
                i += 2
            } else {
                out.append(raw[i++])
            }
        }
        return out.toString()
    }
}
