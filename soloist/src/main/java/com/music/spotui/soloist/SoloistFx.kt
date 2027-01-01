// Myspoti / Revera (https://github.com/kota-zo/myspoti), GPL-3.0.
package com.music.spotui.soloist

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.LoudnessProcessor
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.audio.AudioBlock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs on the SoloistAudio reader thread only. No allocation once warmed up. */
@OptIn(UnstableApi::class)
class SoloistFx(
    val spatial: SpatialAudioProcessor = SpatialAudioProcessor(),
    val equalizer: EqualizerProcessor = EqualizerProcessor(),
    val loudness: LoudnessProcessor = LoudnessProcessor(),
) {
    private var block = AudioBlock(channelCount = 2, capacityFrames = 8192)
    private var bytes = ByteArray(0)
    private var view = ByteBuffer.wrap(bytes)
    private var rate = 0
    @Volatile private var flushPending = false
    @Volatile var bypassDsp: Boolean = false
    @Volatile var loudnessEnabled: Boolean = false

    /** Call on seek and skip, from any thread. */
    fun requestFlush() { flushPending = true }

    /** Edits [pcm] in place. Little-endian, float32 or int16. */
    fun process(pcm: ByteArray, length: Int, sampleRate: Int, channels: Int, isFloat: Boolean) {
        if (bypassDsp || channels != 2) return
        val eqActive = equalizer.isShaping
        if (!spatial.enabled && !eqActive && !loudnessEnabled) return
        if (sampleRate != rate) {
            rate = sampleRate
            spatial.configure(sampleRate, 2)
            equalizer.configure(sampleRate, 2)
            loudness.configure(sampleRate, 2)
        }
        if (flushPending) {
            flushPending = false
            @Suppress("DEPRECATION") spatial.flush()
            @Suppress("DEPRECATION") equalizer.flush()
            loudness.flush()
        }
        if (pcm !== bytes) {
            bytes = pcm
            view = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        }
        val width = if (isFloat) 4 else 2
        val frames = length / (width * 2)
        if (frames <= 0) return
        if (frames > block.capacityFrames) block = AudioBlock(2, frames)
        block.setFrameCount(frames)
        val s = block.samples
        for (i in 0 until frames * 2) {
            s[i] = if (isFloat) view.getFloat(i * 4) else view.getShort(i * 2) / 32768f
        }
        // DspChain order: spatial, EQ, loudness (loudness last so its limiter sees the final signal).
        if (spatial.enabled) spatial.process(block)
        if (eqActive) equalizer.process(block)
        if (loudnessEnabled) loudness.process(block)
        // Clamp before writing back to PCM.
        for (i in 0 until frames * 2) {
            val v = s[i].coerceIn(-1f, 1f)
            if (isFloat) view.putFloat(i * 4, v)
            else view.putShort(i * 2, (v * 32767f).toInt().toShort())
        }
    }
}
