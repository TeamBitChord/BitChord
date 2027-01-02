/*
 * Copyright (C) 2026 BitChord Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.music.bitchord.playback.spotify

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import com.music.spotui.soloist.SoloistAudio
import com.music.spotui.soloist.SoloistEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * [SpotifyTransport] backed by [SoloistEngine] + [SoloistAudio].
 */
class SoloistTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onFallbackNeeded: (String) -> Unit = {},
) : SpotifyTransport {

    private val _state = MutableStateFlow(SpotifySnapshot())
    override val state: StateFlow<SpotifySnapshot> = _state.asStateFlow()

    private val actionSeq = AtomicLong(0L)
    @Volatile private var currentItems: List<MediaItem> = emptyList()
    @Volatile private var currentIndex: Int = 0
    @Volatile private var expectedTrackUri: String? = null
    @Volatile private var leftTrackUri: String? = null
    @Volatile private var lastCommandAtMs: Long = 0L

    init {
        scope.launch {
            SoloistEngine.state.collect { s ->
                val activeUri = s.confirmedTrackUri ?: s.trackUri
                // Ignore late events belonging to a track we already left.
                if (expectedTrackUri != null &&
                    activeUri != null &&
                    activeUri == leftTrackUri &&
                    activeUri != expectedTrackUri &&
                    SystemClock.elapsedRealtime() - lastCommandAtMs < LATE_EVENT_WINDOW_MS
                ) {
                    return@collect
                }
                if (activeUri != null && activeUri == expectedTrackUri) {
                    leftTrackUri = null
                }

                val items = currentItems
                val normalizedActive = activeUri?.let(::normalizeUri)
                val matchedIdx = if (normalizedActive != null) {
                    items.indexOfFirst { normalizeUri(it.mediaId) == normalizedActive }
                } else {
                    -1
                }
                val idx = if (matchedIdx >= 0) matchedIdx else currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
                currentIndex = idx

                val err = s.error?.takeIf { it.isNotBlank() }?.let { msg ->
                    PlaybackException(msg, null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                }

                _state.value = _state.value.copy(
                    queue = items,
                    index = idx,
                    playing = s.playing,
                    buffering = s.status == "loading" || (s.playing && !SoloistAudio.isOutputPlaying && s.durationMs <= 0L),
                    positionMs = s.positionMs.coerceAtLeast(0L),
                    durationMs = if (s.durationMs > 0L) s.durationMs else C.TIME_UNSET,
                    error = err,
                )
            }
        }
    }

    override suspend fun play(items: List<MediaItem>, index: Int, positionMs: Long) {
        actionSeq.incrementAndGet()
        val prev = currentItems.getOrNull(currentIndex)?.mediaId?.let(::normalizeUri)
        val target = items.getOrNull(index)?.mediaId?.let(::normalizeUri)
        leftTrackUri = prev?.takeIf { it != target }
        expectedTrackUri = target
        lastCommandAtMs = SystemClock.elapsedRealtime()

        currentItems = items
        currentIndex = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))

        val uris = items.map { normalizeUri(it.mediaId) }
        val trackUri = uris.getOrNull(currentIndex) ?: return

        if (!SoloistEngine.isReady) {
            SoloistEngine.start(context, warmCache = false)
            if (!SoloistEngine.isReady) {
                onFallbackNeeded("Soloist not ready")
                return
            }
        }

        _state.value = _state.value.copy(
            queue = items,
            index = currentIndex,
            playing = true,
            buffering = true,
            positionMs = positionMs,
            error = null,
        )

        val ok = SoloistEngine.play(
            contextUri = trackUri,
            trackUri = trackUri,
            index = 0,
            positionMs = positionMs,
            order = uris,
            shuffle = false,
            isAutomaticTransition = false,
        )
        if (!ok) {
            onFallbackNeeded(SoloistEngine.state.value.error ?: "Soloist play failed")
        }
    }

    override suspend fun setPlaying(playing: Boolean) {
        actionSeq.incrementAndGet()
        lastCommandAtMs = SystemClock.elapsedRealtime()
        if (playing) SoloistEngine.resume() else SoloistEngine.pause()
        _state.value = _state.value.copy(playing = playing)
    }

    override suspend fun seek(index: Int, positionMs: Long) {
        actionSeq.incrementAndGet()
        lastCommandAtMs = SystemClock.elapsedRealtime()
        val items = currentItems
        val clamped = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        if (clamped != currentIndex) {
            val prev = items.getOrNull(currentIndex)?.mediaId?.let(::normalizeUri)
            val target = items.getOrNull(clamped)?.mediaId?.let(::normalizeUri) ?: return
            leftTrackUri = prev?.takeIf { it != target }
            expectedTrackUri = target
            currentIndex = clamped
            _state.value = _state.value.copy(index = clamped, buffering = true, positionMs = positionMs)
            val ok = SoloistEngine.skipToTrack(target)
            if (!ok) {
                val uris = items.map { normalizeUri(it.mediaId) }
                SoloistEngine.play(
                    contextUri = target,
                    trackUri = target,
                    index = 0,
                    positionMs = positionMs,
                    order = uris,
                    shuffle = false,
                )
            } else if (positionMs > 0L) {
                SoloistEngine.seek(positionMs)
            }
        } else {
            _state.value = _state.value.copy(positionMs = positionMs)
            SoloistEngine.seek(positionMs)
        }
    }

    override suspend fun updateQueue(items: List<MediaItem>, currentIndex: Int) {
        currentItems = items
        this.currentIndex = currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val upcoming = items.drop(this.currentIndex + 1).map { normalizeUri(it.mediaId) }
        SoloistEngine.setUpcomingQueue(upcoming, force = true)
    }

    override suspend fun setRepeatMode(repeatMode: Int) {
        val mode = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> "track"
            Player.REPEAT_MODE_ALL -> "context"
            else -> "off"
        }
        SoloistEngine.setRepeat(mode)
    }

    override suspend fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        SoloistEngine.setShuffleSuspending(shuffleModeEnabled)
    }

    override suspend fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        SoloistAudio.applyPlaybackParams()
    }

    override fun setVolumeFactor(factor: Float) {
        SoloistAudio.setDuck(factor)
    }

    override suspend fun stop() {
        actionSeq.incrementAndGet()
        leftTrackUri = currentItems.getOrNull(currentIndex)?.mediaId?.let(::normalizeUri)
        expectedTrackUri = null
        lastCommandAtMs = SystemClock.elapsedRealtime()
        SoloistEngine.pause()
        _state.value = SpotifySnapshot()
    }

    companion object {
        private const val LATE_EVENT_WINDOW_MS = 4_000L

        fun normalizeUri(id: String): String {
            val clean = id.substringBefore('|').trim()
            return if (clean.startsWith("spotify:")) clean else "spotify:track:$clean"
        }
    }
}
