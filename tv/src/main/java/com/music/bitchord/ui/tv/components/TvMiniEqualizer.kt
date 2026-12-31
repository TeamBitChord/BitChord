package com.music.bitchord.ui.tv.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.delay

/**
 * Animated mini 3-bar equalizer indicator that displays next to the active playing song title,
 * 1:1 matching Apple Music TV / BitChord player styling.
 */
@Composable
fun TvMiniEqualizer(
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    barColor: Color = Color.White,
    maxHeight: Dp = 10.dp,
    barWidth: Dp = 2.dp,
    barSpacing: Dp = 2.dp,
) {
    // Often the only thing moving on the page, and every step redraws it: about
    // 15 a second look the same on bars this small, and stop with the screen off.
    var time by remember { mutableLongStateOf(0L) }
    LaunchedEffect(isPlaying) {
        // Still where the TV's animations are turned off.
        if (!isPlaying || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) return@LaunchedEffect
        while (true) {
            withFrameMillis { time = it }
            delay(50)
        }
    }
    // Read while drawing, so the bars recompose nothing as they move.
    Canvas(modifier = modifier.size(width = barWidth * 3 + barSpacing * 2, height = maxHeight)) {
        PausedBars.forEachIndexed { i, paused ->
            val height = size.height * if (isPlaying) PlayingBars[i].let { (from, to, millis) ->
                val step = time % (millis * 2) / millis.toFloat()
                lerp(from, to, if (step < 1f) step else 2f - step)
            } else paused
            drawRoundRect(
                color = barColor,
                topLeft = Offset(i * (barWidth + barSpacing).toPx(), size.height - height),
                size = Size(barWidth.toPx(), height),
                cornerRadius = CornerRadius(1.5.dp.toPx()),
            )
        }
    }
}

/** Each bar's low, high and time between them. */
private val PlayingBars = listOf(Triple(0.35f, 0.95f, 420), Triple(0.85f, 0.25f, 350), Triple(0.40f, 1.0f, 480))
private val PausedBars = listOf(0.40f, 0.70f, 0.40f)
