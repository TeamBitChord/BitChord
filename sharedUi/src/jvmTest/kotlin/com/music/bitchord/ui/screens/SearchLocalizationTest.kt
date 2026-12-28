package com.music.bitchord.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
