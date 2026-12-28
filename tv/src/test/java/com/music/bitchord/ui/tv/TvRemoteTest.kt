package com.music.bitchord.ui.tv

import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.tv.components.TvFreshPress
import com.music.bitchord.ui.tv.dialogs.changesPartyServer
import com.music.bitchord.ui.tv.screens.nextCacheLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvRemoteTest {

    /** Holding select opens a menu; the hold's repeats and release must not choose its first row. */
    @Test
    fun `a dialog ignores the press that opened it`() {
        val press = TvFreshPress()
        assertTrue(press.swallows(isDown = true, repeatCount = 12))
        assertTrue(press.swallows(isDown = true, repeatCount = 13))
        assertTrue(press.swallows(isDown = false, repeatCount = 0))

        assertFalse(press.swallows(isDown = true, repeatCount = 0))
        assertFalse(press.swallows(isDown = false, repeatCount = 0))
    }

    @Test
    fun `the cache limit steps through every size and back to the start`() {
        val gb = 1024L * 1024 * 1024
        val steps = generateSequence(AppSettings.DEFAULT_CACHE_LIMIT_BYTES, ::nextCacheLimit).take(7).toList()
        assertEquals(
            listOf(gb / 2, gb, 2 * gb, 5 * gb, 10 * gb, AppSettings.UNLIMITED_CACHE_LIMIT_BYTES, gb / 2),
            steps,
        )
    }

    /** An invite may name any server at all; only one this TV already uses goes unasked. */
    @Test
    fun `an invite to another server asks first`() {
        val official = "https://party.example"
        assertFalse(changesPartyServer(null, official, customServer = ""))
        assertFalse(changesPartyServer("https://PARTY.example/", official, customServer = ""))
        assertTrue(changesPartyServer("https://other.example", official, customServer = ""))
        assertTrue(changesPartyServer(null, "https://mine.example", customServer = "https://mine.example"))
    }
}
