package com.music.bitchord.download

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.stats.RankedSong
import org.junit.Assert.*
import org.junit.Test

class SmartDownloadPolicyTest {
    private val policy = SmartDownloadPolicy(songLimit = 150, byteLimit = 1000L)

    @Test fun incompleteOrExpiredRunsResumeOnOpen() {
        val start = 100_000L
        for (days in listOf(1, 2, 7)) {
            val deadline = start + days * 86_400_000L
            assertTrue(SmartDownloadPolicy.due(0L, start, days))
            assertFalse(SmartDownloadPolicy.due(start, deadline - 1, days))
            assertTrue(SmartDownloadPolicy.due(start, deadline, days))
            assertTrue(SmartDownloadPolicy.due(start, start - 1, days))
        }
    }

    private fun ranked(id: String, plays: Int = 1) =
        RankedSong(Song(id, "Track", "Artist", null), ms = 90_000L, plays = plays)

    @Test fun monthlySongsComeFirstAndDuplicatesKeepTheirFirstPosition() {
        val songs = SmartDownloadPolicy.rankedTracks(
            month = listOf(ranked("aaaaaaaaaaa"), ranked("bbbbbbbbbbb")),
            allTime = listOf(ranked("ccccccccccc", 100), ranked("aaaaaaaaaaa", 50)),
        )
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc"), songs.map { it.videoId })
    }

    @Test fun skipsUnplayedAndLocalTracksButAllowsEarlierQualifyingPlays() {
        val songs = SmartDownloadPolicy.rankedTracks(
            month = listOf(ranked("aaaaaaaaaaa", 0), ranked("file:///abc"), ranked("bbbbbbbbbbb", 0)),
            allTime = listOf(ranked("bbbbbbbbbbb", 3)),
        )
        assertEquals(listOf("bbbbbbbbbbb"), songs.map { it.videoId })
    }

    @Test fun stopsAtSongLimitEvenWithStorageLeft() {
        assertTrue(policy.canAdd(149, 400, 20))
        assertFalse(policy.canAdd(150, 420))
        assertFalse(policy.canAdd(151, 440))
    }

    @Test fun stopsBeforeOverflowAndAllowsExactFit() {
        assertTrue(policy.canAdd(2, 900, 100))
        assertFalse(policy.canAdd(2, 900, 101))
        assertFalse(policy.canAdd(3, 1000))
        assertFalse(policy.canAdd(2, 900, 0))
    }

    @Test fun bothLimitsCanBeReachedTogether() {
        assertTrue(policy.canAdd(149, 990, 10))
        assertFalse(policy.canAdd(150, 1000))
    }

    @Test fun customizedLimitsSupportMoreThanTwoGigabytes() {
        val big = SmartDownloadPolicy(25, 10_000_000_000L)
        assertTrue(big.canAdd(24, 0, 10_000_000_000L))
        assertFalse(big.canAdd(24, 0, 10_000_000_001L))
        assertFalse(big.canAdd(25, 0, 1))
    }

    @Test fun rejectsPathsAndNonYoutubeSources() {
        assertTrue(SmartDownloadPolicy.youtubeId.matches("aB_0123-xyz"))
        assertFalse(SmartDownloadPolicy.youtubeId.matches("../12345678"))
        assertFalse(SmartDownloadPolicy.youtubeId.matches("file:///abc"))
    }
}
