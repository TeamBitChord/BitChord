package com.music.bitchord.ui.lockscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LockClockMotionTest {
    @Test
    fun blurStartsAfterTheMotionAndEndsBeforeIt() {
        assertEquals(0f, clockSpeed(0f), 0f)
        assertTrue(clockSpeed(0.2f) > 0f)
        for (t in listOf(0.73f, 0.85f, 1f)) assertEquals(0f, clockSpeed(t), 0f)
    }

    @Test
    fun blurNeverExceedsItsPeak() {
        for (step in 0..100) assertTrue(clockSpeed(step / 100f) <= CLOCK_TOP_SPEED)
    }
}
