package com.music.bitchord.ui.tv

import com.music.bitchord.ui.tv.player.lyricFadeUnderControls
import com.music.bitchord.ui.tv.screens.nextLyricsTiming
import org.junit.Assert.assertEquals
import org.junit.Test

class TvLyricsTest {
    @Test
    fun `lines fade out above the transport and only while it is up`() {
        assertEquals(1f, lyricFadeUnderControls(y = 0.9f, underControls = 0f), 0f)
        assertEquals(1f, lyricFadeUnderControls(y = 0.5f, underControls = 1f), 0f)
        assertEquals(0.5f, lyricFadeUnderControls(y = 0.65f, underControls = 1f), 0.001f)
        assertEquals(0f, lyricFadeUnderControls(y = 0.9f, underControls = 1f), 0f)
    }

    @Test
    fun `lyrics timing steps through every setting and back to in step`() {
        val steps = generateSequence(0, ::nextLyricsTiming).drop(1).takeWhile { it != 0 }.toList()
        assertEquals(listOf(-100, -200, -300, -400, -500, 300, 200, 100), steps)
        // Set to something else on a phone and restored here from a backup.
        assertEquals(0, nextLyricsTiming(1_500))
    }
}
