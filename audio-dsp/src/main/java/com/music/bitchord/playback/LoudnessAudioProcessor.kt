package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 [BaseAudioProcessor] wrapper around [LoudnessProcessor] for the native
 * Spotify engine's 16-bit PCM pipeline.
 */
@UnstableApi
class LoudnessAudioProcessor(
    val processor: LoudnessProcessor = LoudnessProcessor(),
) : BaseAudioProcessor() {

    @Volatile
    var enabled: Boolean = false

    private var block = AudioBlock(channelCount = 2, capacityFrames = 4096)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount != 2) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        processor.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val remaining = inputBuffer.remaining()
        if (!enabled) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }
        val frames = remaining / 4
        if (frames <= 0) return
        if (frames > block.capacityFrames) block = AudioBlock(2, frames)
        block.setFrameCount(frames)
        val inOrder = inputBuffer.order()
        if (inOrder != ByteOrder.LITTLE_ENDIAN) inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val s = block.samples
        val sampleCount = frames * 2
        for (i in 0 until sampleCount) {
            s[i] = inputBuffer.short * INV_INT16
        }
        if (inOrder != ByteOrder.LITTLE_ENDIAN) inputBuffer.order(inOrder)
        processor.process(block)
        val out = replaceOutputBuffer(frames * 4)
        out.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val v = s[i].coerceIn(-1f, 1f)
            out.putShort((v * 32767f).toInt().toShort())
        }
        out.flip()
    }

    override fun onFlush() {
        processor.flush()
    }

    override fun onReset() {
        processor.reset()
    }

    private companion object {
        const val INV_INT16 = 1f / 32768f
    }
}
