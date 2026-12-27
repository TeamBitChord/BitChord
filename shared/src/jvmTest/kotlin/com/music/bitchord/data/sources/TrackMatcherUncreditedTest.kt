package com.music.bitchord.data.sources

import com.music.bitchord.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackMatcherUncreditedTest {
    private fun song(
        title: String,
        artist: String,
        duration: String? = null,
        album: String? = null,
        id: String = "x",
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        albumName = album,
    )

    @Test
    fun refusesUncreditedCandidateForKnownArtistVideoTarget() {
        val uncredited = song("Kings & Queens", "", duration = "2:40", album = "KIZZT", id = "fake")
        val credited = song("Kings & Queens", "Ava Max", duration = "2:43", album = "Heaven & Hell", id = "real")
        val target = TrackMatcher.Target(
            title = "Kings & Queens",
            artist = "Ava Max",
            durationSec = 162,
            isVideo = true,
        )

        assertNull(TrackMatcher.best(listOf(uncredited), target))
        assertNull(TrackMatcher.bestOfficialAudioForVideo(listOf(uncredited), target))
        assertEquals(credited, TrackMatcher.best(listOf(uncredited, credited), target))
        assertEquals(credited, TrackMatcher.bestOfficialAudioForVideo(listOf(uncredited, credited), target))
    }

    @Test
    fun doesNotGrantVideoDriftOrCreditedTierToUncreditedCandidates() {
        val uncreditedWideDrift = song("Kings & Queens", "", duration = "3:27", id = "drift")
        val target = TrackMatcher.Target(
            title = "Kings & Queens",
            artist = "Ava Max",
            durationSec = 162,
        )
        assertNull(TrackMatcher.score(uncreditedWideDrift, target))

        val uncreditedClose = song("Kings & Queens", "", duration = "2:42", id = "uncredited")
        val credited = song("Kings & Queens", "Ava Max", duration = "2:43", id = "credited")
        assertEquals(listOf(credited), TrackMatcher.ranked(listOf(uncreditedClose, credited), target))
    }

    @Test
    fun stillAllowsTitleOnlyFallbackWhenTargetArtistIsBlank() {
        assertTrue(TrackMatcher.matches(song("Clair de Lune", "Debussy"), "Clair de Lune", ""))
        assertFalse(TrackMatcher.matches(song("Reverie", "Debussy"), "Clair de Lune", ""))
    }
}
