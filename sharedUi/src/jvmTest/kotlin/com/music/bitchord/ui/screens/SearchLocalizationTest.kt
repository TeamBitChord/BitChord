package com.music.bitchord.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SearchLocalizationTest {
    @Test
    fun missingArtistUsesTheLocalizedFallback() {
        assertEquals("알 수 없는 아티스트", localizeSearchArtist("", "알 수 없는 아티스트"))
        assertEquals("알 수 없는 아티스트", localizeSearchArtist("Unknown artist", "알 수 없는 아티스트"))
        assertEquals("Unknown Artist", localizeSearchArtist("Unknown Artist", "알 수 없는 아티스트"))
    }

    @Test
    fun browseSubtitleLocalizesTheTypeAndPreservesMetadata() {
        assertEquals("앨범", localizeSearchBrowseSubtitle("", "ALBUM", "앨범"))
        assertEquals("앨범", localizeSearchBrowseSubtitle("Album", "ALBUM", "앨범"))
        assertEquals("앨범 • IU • 2021", localizeSearchBrowseSubtitle("Album • IU • 2021", "ALBUM", "앨범"))
        assertEquals("아티스트 · 1M subscribers", localizeSearchBrowseSubtitle("Artist · 1M subscribers", "ARTIST", "아티스트"))
        assertEquals("Album Leaf • 2021", localizeSearchBrowseSubtitle("Album Leaf • 2021", "ALBUM", "앨범"))
    }

    @Test
    fun searchLabelsExistInEveryLocale() {
        val fromRoot = File("sharedUi/src/commonMain/composeResources")
        val resources = if (fromRoot.isDirectory) fromRoot else File("src/commonMain/composeResources")
        val keys = setOf(
            "search_top_result", "search_filter_all", "search_filter_songs", "search_filter_videos",
            "search_more_results", "search_type_album", "search_type_artist", "search_type_other",
            "search_type_query", "search_type_track", "unknown_artist",
        )
        val locales = resources.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values-") }
        assertTrue("Locale directories must exist", locales.isNotEmpty())
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        for (locale in locales) {
            val strings = builder.parse(File(locale, "strings.xml")).getElementsByTagName("string")
            for (key in keys) {
                val matches = (0 until strings.length).asSequence().map(strings::item)
                    .filter { it.attributes.getNamedItem("name")?.nodeValue == key }.toList()
                assertEquals("${locale.name}/$key", 1, matches.size)
                assertTrue("${locale.name}/$key must have text", matches.single().textContent.isNotBlank())
            }
        }
    }
}
