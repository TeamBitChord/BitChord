package com.music.bitchord.data

import kotlinx.coroutines.delay

/** When the listener last pressed or touched something, for heavy work that can wait until they pause. */
object UserActivity {

    @Volatile
    private var lastMs = 0L

    fun touched() {
        lastMs = MonotonicClock.nowMs()
    }

    /** Returns once nothing has been pressed for [quietMs], or after [atMostMs] regardless. */
    suspend fun awaitQuiet(quietMs: Long, atMostMs: Long) {
        val deadline = MonotonicClock.nowMs() + atMostMs
        while (true) {
            val wait = minOf(lastMs + quietMs, deadline) - MonotonicClock.nowMs()
            if (wait <= 0) return
            delay(wait)
        }
    }
}
