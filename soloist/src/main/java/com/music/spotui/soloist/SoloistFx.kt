// Myspoti / Revera (https://github.com/kota-zo/myspoti), GPL-3.0.
package com.music.spotui.soloist

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.LoudnessProcessor
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.audio.AudioBlock

/** Runs on the SoloistAudio reader thread only. No allocation once warmed up. */
@OptIn(UnstableApi::class)
class SoloistFx(
    val spatial: SpatialAudioProcessor = SpatialAudioProcessor(),
    val equalizer: EqualizerProcessor = EqualizerProcessor(),
    val loudness: LoudnessProcessor = LoudnessProcessor(),
) {
    private var block = AudioBlock(channelCount = 2, capacityFrames = 8192)
    private var rate = 0
    @Volatile private var flushPending = false
    @Volatile var bypassDsp: Boolean = false
    @Volatile var loudnessEnabled: Boolean = false

    /** Call on seek and skip, from any thread. */
    fun requestFlush() { flushPending = true }

    /** Edits [pcm] in place. Little-endian, float32 or int16. */
    fun process(pcm: ByteArray, length: Int, sampleRate: Int, channels: Int, isFloat: Boolean) {
        if (bypassDsp || channels != 2) return
        val spatialOn = spatial.enabled
        val eqActive = equalizer.isShaping
        val loudnessOn = loudnessEnabled
        if (!spatialOn && !eqActive && !loudnessOn) return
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
        val frames = length / (if (isFloat) 8 else 4)
        if (frames <= 0) return
        if (frames > block.capacityFrames) block = AudioBlock(2, frames)
        block.setFrameCount(frames)
        val s = block.samples
        val sampleCount = frames * 2
        if (isFloat) {
            var b = 0
            for (i in 0 until sampleCount) {
                val bits = (pcm[b].toInt() and 0xFF) or
                    ((pcm[b + 1].toInt() and 0xFF) shl 8) or
                    ((pcm[b + 2].toInt() and 0xFF) shl 16) or
                    (pcm[b + 3].toInt() shl 24)
                s[i] = Float.fromBits(bits)
                b += 4
            }
        } else {
            var b = 0
            for (i in 0 until sampleCount) {
                val v = ((pcm[b].toInt() and 0xFF) or (pcm[b + 1].toInt() shl 8)).toShort()
                s[i] = v * INV_INT16
                b += 2
            }
        }
        // DspChain order: spatial, EQ, loudness (loudness last so its limiter sees the final signal).
        if (spatialOn) spatial.process(block)
        if (eqActive) equalizer.process(block)
        if (loudnessOn) loudness.process(block)
        // Clamp before writing back to PCM.
        if (isFloat) {
            var b = 0
            for (i in 0 until sampleCount) {
                val bits = s[i].coerceIn(-1f, 1f).toRawBits()
                pcm[b] = bits.toByte()
                pcm[b + 1] = (bits ushr 8).toByte()
                pcm[b + 2] = (bits ushr 16).toByte()
                pcm[b + 3] = (bits ushr 24).toByte()
                b += 4
            }
        } else {
            var b = 0
            for (i in 0 until sampleCount) {
                val q = (s[i].coerceIn(-1f, 1f) * 32767f).toInt()
                pcm[b] = q.toByte()
                pcm[b + 1] = (q ushr 8).toByte()
                b += 2
            }
        }
    }

    private companion object {
        const val INV_INT16 = 1f / 32768f
    }
}
