package com.music.bitchord.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class UserActivityTest {

    private fun waited(quietMs: Long, atMostMs: Long): Long = runBlocking {
        val start = MonotonicClock.nowMs()
        UserActivity.awaitQuiet(quietMs, atMostMs)
        MonotonicClock.nowMs() - start
    }

    @Test
    fun `waits out the quiet period after the last press`() {
        UserActivity.touched()
        assertTrue(waited(quietMs = 200, atMostMs = 5_000) in 190..2_000)
    }

    @Test
    fun `a press while waiting starts the quiet period again`() = runBlocking {
        UserActivity.touched()
        val start = MonotonicClock.nowMs()
        launch { delay(150); UserActivity.touched() }
        UserActivity.awaitQuiet(quietMs = 300, atMostMs = 5_000)
        assertTrue(MonotonicClock.nowMs() - start >= 440)
    }

    @Test
    fun `presses that never stop only hold it up to the limit`() = runBlocking {
        val start = MonotonicClock.nowMs()
        val presses = launch { while (true) { UserActivity.touched(); delay(20) } }
        UserActivity.awaitQuiet(quietMs = 60_000, atMostMs = 300)
        presses.cancel()
        assertTrue(MonotonicClock.nowMs() - start in 290..5_000)
    }
}
