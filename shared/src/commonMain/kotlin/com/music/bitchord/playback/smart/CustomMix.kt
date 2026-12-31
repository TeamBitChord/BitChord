package com.music.bitchord.playback.smart

import kotlin.math.pow

/** A listener-designed Automix transition. */
data class CustomTransition(
    val name: String = "My transition",
    val preset: MixStyleId = MixStyleId.CROSSFADE,
    val bars: Int = 8,
    val outCurve: List<Float> = listOf(0.92f, 0.71f, 0.38f),
    val inCurve: List<Float> = listOf(0.38f, 0.71f, 0.92f),
    val bassAt: Float = 0.5f,
    val midAt: Float = 0.5f,
    val trebleAt: Float = 0.5f,
    val echo: Float = 0f,
    val filter: Float = 0f,
)

object CustomTransitions {
    var active: CustomTransition? = null

    /** [base] replaced by the listener's design. Gapless joins are left alone. */
    fun apply(base: MixStyle): MixStyle {
        val c = active ?: return base
        if (base.id == MixStyleId.SEAM) return base
        val preset = MixStyles[c.preset]

        fun volume(start: Double, curve: List<Float>, end: Double) =
            listOf(MixKey(0.0, start)) +
                curve.mapIndexed { i, v -> MixKey((i + 1) * 0.25, v.toDouble()) } +
                MixKey(1.0, end)

        val bands = listOf(MixLane.LOW to c.bassAt, MixLane.MID to c.midAt, MixLane.HIGH to c.trebleAt)
        val out = mutableMapOf(MixLane.GAIN to volume(1.0, c.outCurve, 0.0))
        val into = mutableMapOf(MixLane.GAIN to volume(0.0, c.inCurve, 1.0))
        for ((lane, at) in bands) {
            val a = at - 0.08
            val b = at + 0.08
            out[lane] = listOf(MixKey(a, 0.0), MixKey(b, MixStyles.KILL))
            into[lane] = listOf(MixKey(a, MixStyles.KILL), MixKey(b, 0.0))
        }
        if (c.echo > 0f) {
            out[MixLane.ECHO] = listOf(MixKey(0.3, 0.0), MixKey(0.6, c.echo.toDouble()), MixKey(0.75, 0.0))
        }
        if (c.filter > 0f) {
            val amount = c.filter.toDouble()
            out[MixLane.HP] = listOf(MixKey(0.0, MixStyles.OPEN_LOW), MixKey(1.0, MixStyles.OPEN_LOW * 100.0.pow(amount)))
            into[MixLane.LP] = listOf(MixKey(0.0, MixStyles.OPEN_HIGH / 40.0.pow(amount)), MixKey(0.7, MixStyles.OPEN_HIGH))
        }
        return preset.copy(
            name = c.name,
            onGrid = true,
            bars = c.bars,
            minBars = 4,
            bassSwapAt = c.bassAt.toDouble(),
            out = out,
            into = into,
        )
    }
}
