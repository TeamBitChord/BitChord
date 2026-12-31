package com.music.bitchord.ui.screens

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.music.bitchord.playback.rememberMediaController
import com.music.bitchord.playback.smart.CustomTransition
import com.music.bitchord.playback.smart.CustomTransitions
import com.music.bitchord.playback.smart.MixStyleId

private const val PREFS = "custom_transition"

fun loadCustomTransition(context: Context) {
    val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (!p.contains("name")) return
    fun curve(key: String) = p.getString(key, "").orEmpty().split(",").mapNotNull { it.toFloatOrNull() }
    val d = CustomTransition()
    CustomTransitions.active = CustomTransition(
        name = p.getString("name", d.name)!!,
        preset = MixStyleId.of(p.getString("preset", "")!!) ?: d.preset,
        bars = p.getInt("bars", d.bars),
        outCurve = curve("out").takeIf { it.size == 3 } ?: d.outCurve,
        inCurve = curve("in").takeIf { it.size == 3 } ?: d.inCurve,
        bassAt = p.getFloat("bass", 0.5f),
        midAt = p.getFloat("mid", 0.5f),
        trebleAt = p.getFloat("treble", 0.5f),
        echo = p.getFloat("echo", 0f),
        filter = p.getFloat("filter", 0f),
    )
}

private fun save(context: Context, t: CustomTransition?) {
    CustomTransitions.active = t
    val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear()
    if (t != null) {
        e.putString("name", t.name).putString("preset", t.preset.id).putInt("bars", t.bars)
            .putString("out", t.outCurve.joinToString(",")).putString("in", t.inCurve.joinToString(","))
            .putFloat("bass", t.bassAt).putFloat("mid", t.midAt).putFloat("treble", t.trebleAt)
            .putFloat("echo", t.echo).putFloat("filter", t.filter)
    }
    e.apply()
}

private val presets = listOf(
    "Crossfade" to CustomTransition(),
    "Bass Swap" to CustomTransition(preset = MixStyleId.BASS_SWAP, bars = 16, midAt = 0.7f, trebleAt = 0.3f),
    "Echo Out" to CustomTransition(preset = MixStyleId.ECHO_OUT, bars = 4, echo = 0.7f),
    "Filter Sweep" to CustomTransition(preset = MixStyleId.FILTER_SWEEP, filter = 0.8f),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TransitionEditor(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val controller = rememberMediaController()
    var t by remember { mutableStateOf(CustomTransitions.active ?: CustomTransition()) }

    @Composable
    fun knob(label: String, value: Float, range: ClosedFloatingPointRange<Float>, set: (Float) -> Unit) {
        Text("$label ${(value * 100).toInt()}%")
        Slider(value = value, onValueChange = set, valueRange = range)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Transition editor") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(t.name, { t = t.copy(name = it) }, label = { Text("Name") })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    presets.forEach { (label, p) ->
                        FilterChip(t.preset == p.preset, { t = p.copy(name = t.name) }, { Text(label) })
                    }
                }
                Text("Length in bars")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(4, 8, 16, 32).forEach { n ->
                        FilterChip(t.bars == n, { t = t.copy(bars = n) }, { Text("$n") })
                    }
                }
                Text("Outgoing volume (drag the points)")
                Curve(t.outCurve, 1f, 0f) { i, v -> t = t.copy(outCurve = t.outCurve.toMutableList().also { it[i] = v }) }
                Text("Incoming volume")
                Curve(t.inCurve, 0f, 1f) { i, v -> t = t.copy(inCurve = t.inCurve.toMutableList().also { it[i] = v }) }
                knob("Bass passes at", t.bassAt, 0.1f..0.9f) { t = t.copy(bassAt = it) }
                knob("Mids pass at", t.midAt, 0.1f..0.9f) { t = t.copy(midAt = it) }
                knob("Treble passes at", t.trebleAt, 0.1f..0.9f) { t = t.copy(trebleAt = it) }
                knob("Echo", t.echo, 0f..1f) { t = t.copy(echo = it) }
                knob("Filter", t.filter, 0f..1f) { t = t.copy(filter = it) }
                // Applies the design and jumps close to the end of the song.
                TextButton(
                    enabled = controller != null && controller.hasNextMediaItem() && controller.duration > 90_000,
                    onClick = {
                        save(context, t)
                        controller?.let {
                            it.seekTo(it.duration - 75_000)
                            it.play()
                        }
                        onDismiss()
                    },
                ) { Text("Save and preview") }
                TextButton(onClick = { save(context, null); onDismiss() }) { Text("Use standard Automix") }
            }
        },
        confirmButton = { TextButton(onClick = { save(context, t); onDismiss() }) { Text("Save and use") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Curve(points: List<Float>, start: Float, end: Float, onChange: (Int, Float) -> Unit) {
    val color = MaterialTheme.colorScheme.primary
    val change by rememberUpdatedState(onChange)
    Canvas(
        Modifier.fillMaxWidth().height(100.dp).padding(8.dp).pointerInput(Unit) {
            var index = 0
            detectDragGestures(onDragStart = { index = ((it.x / size.width) * 4 - 0.5f).toInt().coerceIn(0, 2) }) { input, _ ->
                input.consume()
                change(index, (1f - input.position.y / size.height).coerceIn(0f, 1f))
            }
        },
    ) {
        val all = listOf(start) + points + end
        val xy = all.mapIndexed { i, v -> Offset(size.width * i / 4f, size.height * (1f - v)) }
        xy.zipWithNext().forEach { (a, b) -> drawLine(color, a, b, strokeWidth = 4f) }
        xy.subList(1, 4).forEach { drawCircle(color, radius = 14f, center = it) }
    }
}
