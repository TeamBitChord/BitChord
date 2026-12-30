package com.music.bitchord.ui.player

import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import kotlin.math.min
import kotlin.math.roundToInt

/** Concrete H.264 export parameters negotiated for a single export attempt. */
internal data class LyricsVideoExportProfile(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val bitrate: Int,
)

/** Upper bounds reported by the device's AVC (H.264) encoder, when available. */
internal data class AvcEncoderCaps(
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFrameRate: Int,
    val maxBitrate: Int,
)

/**
 * Picks safe, even-dimension H.264 export tiers for lyrics share videos (#2746).
 *
 * Hardcoding 1080p60 at 10 Mbps fails on many Android 10 and mid-range
 * devices whose hardware H.264 encoders cap out at 30 fps, lower bitrates, or
 * smaller frame sizes. This selector clamps the primary tier to reported
 * encoder capabilities and supplies a deterministic fallback ladder.
 */
internal object LyricsVideoProfileSelector {

    const val PREFERRED_FPS = 60
    const val SAFE_FPS = 30
    const val PREFERRED_BITRATE = 10_000_000
    const val SAFE_BITRATE = 6_000_000
    const val FALLBACK_BITRATE = 3_500_000
    const val FALLBACK_MAX_LONG_EDGE = 1280
    const val FALLBACK_MAX_SHORT_EDGE = 720
    const val MIN_DIMENSION = 16

    fun buildFallbackLadder(
        requestedWidth: Int,
        requestedHeight: Int,
        caps: AvcEncoderCaps? = null,
    ): List<LyricsVideoExportProfile> {
        val baseW = evenAtLeast(requestedWidth, MIN_DIMENSION)
        val baseH = evenAtLeast(requestedHeight, MIN_DIMENSION)
        val capW = caps?.maxWidth?.takeIf { it >= MIN_DIMENSION }
        val capH = caps?.maxHeight?.takeIf { it >= MIN_DIMENSION }
        val capFps = caps?.maxFrameRate?.takeIf { it > 0 } ?: PREFERRED_FPS
        val capBitrate = caps?.maxBitrate?.takeIf { it > 0 } ?: PREFERRED_BITRATE

        val (primaryW, primaryH) = fitWithin(baseW, baseH, capW, capH)
        val primary = LyricsVideoExportProfile(
            width = primaryW,
            height = primaryH,
            frameRate = min(PREFERRED_FPS, capFps),
            bitrate = min(PREFERRED_BITRATE, capBitrate),
        )

        val compat = LyricsVideoExportProfile(
            width = primaryW,
            height = primaryH,
            frameRate = min(SAFE_FPS, capFps),
            bitrate = min(SAFE_BITRATE, capBitrate),
        )

        val maxShort = min(FALLBACK_MAX_SHORT_EDGE, capW?.coerceAtMost(capH ?: capW) ?: FALLBACK_MAX_SHORT_EDGE)
        val maxLong = min(FALLBACK_MAX_LONG_EDGE, maxOf(capW ?: FALLBACK_MAX_LONG_EDGE, capH ?: FALLBACK_MAX_LONG_EDGE))
        val limitW = if (baseW >= baseH) maxLong else maxShort
        val limitH = if (baseW >= baseH) maxShort else maxLong
        val (safeW, safeH) = fitWithin(baseW, baseH, limitW, limitH)
        val fallback = LyricsVideoExportProfile(
            width = safeW,
            height = safeH,
            frameRate = min(SAFE_FPS, capFps),
            bitrate = min(FALLBACK_BITRATE, capBitrate),
        )

        return listOf(primary, compat, fallback).distinct()
    }

    internal fun evenAtLeast(value: Int, min: Int): Int {
        val clamped = value.coerceAtLeast(min)
        val even = clamped and 1.inv()
        return if (even < min) evenAtLeast(min + 1, min) else even
    }

    internal fun fitWithin(
        width: Int,
        height: Int,
        maxWidth: Int?,
        maxHeight: Int?,
    ): Pair<Int, Int> {
        val w = width.coerceAtLeast(MIN_DIMENSION)
        val h = height.coerceAtLeast(MIN_DIMENSION)
        val scaleW = if (maxWidth != null && maxWidth >= MIN_DIMENSION && w > maxWidth) {
            maxWidth.toDouble() / w
        } else 1.0
        val scaleH = if (maxHeight != null && maxHeight >= MIN_DIMENSION && h > maxHeight) {
            maxHeight.toDouble() / h
        } else 1.0
        val scale = min(scaleW, scaleH)
        if (scale >= 1.0) return evenAtLeast(w, MIN_DIMENSION) to evenAtLeast(h, MIN_DIMENSION)
        return evenAtLeast((w * scale).roundToInt(), MIN_DIMENSION) to
            evenAtLeast((h * scale).roundToInt(), MIN_DIMENSION)
    }

    /** Queries the platform's AVC encoder limits, preferring hardware encoders. */
    fun probeAvcEncoderCaps(): AvcEncoderCaps? = runCatching {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } }
        if (codecs.isEmpty()) return null
        val selected = codecs.firstOrNull { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("OMX.google.", ignoreCase = true)
            }
        } ?: codecs.first()
        val videoCaps = selected.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            ?: return null
        val maxW = videoCaps.supportedWidths.upper
        val maxH = videoCaps.supportedHeights.upper
        val maxFps = videoCaps.supportedFrameRates.upper
        val maxBitrate = videoCaps.bitrateRange.upper
        if (maxW < MIN_DIMENSION || maxH < MIN_DIMENSION || maxFps <= 0 || maxBitrate <= 0) null
        else AvcEncoderCaps(maxW, maxH, maxFps, maxBitrate)
    }.getOrNull()
}
