package com.music.bitchord.ui.lockscreen

import androidx.compose.animation.core.CubicBezierEasing

/** Fast off the mark and a long, slowing settle, as Apple's springs land. */
internal val ClockEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

internal fun smooth(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * The blur follows the speed of the motion. The curve leaves at full speed, so
 * it is let in gradually, and it is gone before the pieces settle.
 */
internal fun clockSpeed(t: Float): Float {
    val before = (t - 0.01f).coerceAtLeast(0f)
    val after = (t + 0.01f).coerceAtMost(1f)
    val speed = (ClockEasing.transform(after) - ClockEasing.transform(before)) / (after - before)
    return speed * smooth(0.02f, 0.26f, t) * (1f - smooth(0.5f, 0.72f, t))
}

internal val CLOCK_TOP_SPEED = (0..100).maxOf { clockSpeed(it / 100f) }
