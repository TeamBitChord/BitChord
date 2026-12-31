package com.music.bitchord.download

internal object SmartRetention {
    const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

    fun remaining(disabledAt: Long, now: Long): Long =
        if (disabledAt <= 0L) 0L else (WEEK_MS - (now - disabledAt)).coerceIn(0L, WEEK_MS)

    fun expired(disabledAt: Long, now: Long) = disabledAt > 0L && remaining(disabledAt, now) == 0L
}
