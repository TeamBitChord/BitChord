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
import app.myspoti.engine.EngineEvent
import app.myspoti.engine.Http
import app.myspoti.engine.HttpRequest
import app.myspoti.engine.HttpResponse
import app.myspoti.engine.NativeEngine
import app.myspoti.engine.android.AndroidEnvironment
import app.myspoti.engine.android.ChromiumHttp
import app.myspoti.engine.android.Media3DrmPlayer
import app.myspoti.engine.android.OkHttpWebSockets
import app.myspoti.host.android.AppLog
import app.myspoti.host.android.MyspotiRuntime
import app.myspoti.host.android.NativeTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * [SpotifyTransport] backed by Revera's native Kotlin engine (:engine + :engine-android).
 */
class NativeEngineTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val audioProcessorsProvider: () -> Array<androidx.media3.common.audio.AudioProcessor> = { emptyArray() },
) : SpotifyTransport {

    private val _state = MutableStateFlow(SpotifySnapshot())
    override val state: StateFlow<SpotifySnapshot> = _state.asStateFlow()

    private val lock = Mutex()
    private val actionSeq = AtomicLong(0L)
    @Volatile private var engine: NativeEngine? = null
    @Volatile private var drmPlayer: Media3DrmPlayer? = null
    @Volatile private var http: ChromiumHttp? = null
    @Volatile private var nowJob: Job? = null
    @Volatile private var eventJob: Job? = null

    @Volatile private var currentItems: List<MediaItem> = emptyList()
    @Volatile private var currentIndex: Int = 0
    @Volatile private var expectedTrackUri: String? = null
    @Volatile private var leftTrackUri: String? = null
    @Volatile private var lastCommandAtMs: Long = 0L

    private suspend fun ensureStarted(): NativeEngine = lock.withLock {
        engine?.let { return it }
        val spotify = MyspotiRuntime.spotify
        val chromium = ChromiumHttp(context).also { http = it }
        val loggedHttp = object : Http {
            override suspend fun request(request: HttpRequest): HttpResponse = chromium.request(request)
        }
        val player = Media3DrmPlayer(
            context = context,
            http = chromium,
            log = { AppLog.d("native: $it") },
            forceL3 = false,
            relaxAudioFocus = { false },
            audioProcessors = audioProcessorsProvider,
        ).also { drmPlayer = it }

        val config = NativeTokens.config(spotify.http)
        val created = NativeEngine(
            http = loggedHttp,
            tokens = NativeTokens(spotify.http),
            sockets = OkHttpWebSockets(MyspotiRuntime.apiHttp),
            player = player,
            env = AndroidEnvironment,
            config = config,
            scope = scope,
        )
        engine = created
        player.onPlayerPause = {
            scope.launch { runCatching { created.pause() } }
        }

        nowJob?.cancel()
        nowJob = scope.launch {
            created.now.collect { now ->
                if (now == null) return@collect
                if (expectedTrackUri != null &&
                    now.uri == leftTrackUri &&
                    now.uri != expectedTrackUri &&
                    SystemClock.elapsedRealtime() - lastCommandAtMs < LATE_EVENT_WINDOW_MS
                ) {
                    return@collect
                }
                if (now.uri == expectedTrackUri) {
                    leftTrackUri = null
                }

                val items = currentItems
                val normalizedNow = SoloistTransport.normalizeUri(now.uri)
                val matchedIdx = items.indexOfFirst {
                    SoloistTransport.normalizeUri(it.mediaId) == normalizedNow
                }
                val idx = if (matchedIdx >= 0) matchedIdx else currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
                currentIndex = idx

                _state.value = _state.value.copy(
                    queue = items,
                    index = idx,
                    playing = now.playing,
                    buffering = now.buffering,
                    positionMs = now.positionMs.coerceAtLeast(0L),
                    durationMs = if (now.durationMs > 0L) now.durationMs else C.TIME_UNSET,
                    error = null,
                )
            }
        }

        eventJob?.cancel()
        eventJob = scope.launch {
            created.events.collect { ev ->
                when (ev) {
                    is EngineEvent.Failure -> _state.value = _state.value.copy(
                        error = PlaybackException(ev.message, null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
                    )
                    is EngineEvent.Unauthorized -> _state.value = _state.value.copy(
                        error = PlaybackException("Spotify session unauthorized", null, PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED),
                    )
                    else -> Unit
                }
            }
        }

        created.start()
        created
    }

    override suspend fun play(items: List<MediaItem>, index: Int, positionMs: Long) {
        actionSeq.incrementAndGet()
        val prev = currentItems.getOrNull(currentIndex)?.mediaId?.let(SoloistTransport::normalizeUri)
        val target = items.getOrNull(index)?.mediaId?.let(SoloistTransport::normalizeUri)
        leftTrackUri = prev?.takeIf { it != target }
        expectedTrackUri = target
        lastCommandAtMs = SystemClock.elapsedRealtime()

        currentItems = items
        currentIndex = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))

        val uris = items.map { SoloistTransport.normalizeUri(it.mediaId) }
        val trackUri = uris.getOrNull(currentIndex) ?: return

        _state.value = _state.value.copy(
            queue = items,
            index = currentIndex,
            playing = true,
            buffering = true,
            positionMs = positionMs,
            error = null,
        )

        val e = runCatching { ensureStarted() }.getOrElse { err ->
            _state.value = _state.value.copy(
                playing = false,
                buffering = false,
                error = PlaybackException(err.message ?: "Native engine start failed", err, PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
            )
            return
        }
        val since = e.clockMs()
        e.play(
            contextUri = trackUri,
            trackUri = trackUri,
            trackIndex = 0,
            order = uris,
            shuffle = false,
        )
        if (positionMs > 0L && e.awaitLoaded(trackUri, since, LOAD_WAIT_MS)) {
            e.seekTo(positionMs)
        }
    }

    override suspend fun setPlaying(playing: Boolean) {
        actionSeq.incrementAndGet()
        lastCommandAtMs = SystemClock.elapsedRealtime()
        val e = engine ?: if (playing) ensureStarted() else return
        if (playing) e.resume() else e.pause()
        _state.value = _state.value.copy(playing = playing)
    }

    override suspend fun seek(index: Int, positionMs: Long) {
        actionSeq.incrementAndGet()
        lastCommandAtMs = SystemClock.elapsedRealtime()
        val e = engine ?: return
        val items = currentItems
        val clamped = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        if (clamped != currentIndex) {
            val prev = items.getOrNull(currentIndex)?.mediaId?.let(SoloistTransport::normalizeUri)
            val target = items.getOrNull(clamped)?.mediaId?.let(SoloistTransport::normalizeUri) ?: return
            leftTrackUri = prev?.takeIf { it != target }
            expectedTrackUri = target
            currentIndex = clamped
            _state.value = _state.value.copy(index = clamped, buffering = true, positionMs = positionMs)
            val since = e.clockMs()
            e.play(
                contextUri = target,
                trackUri = target,
                trackIndex = 0,
                order = items.map { SoloistTransport.normalizeUri(it.mediaId) },
                shuffle = false,
            )
            if (positionMs > 0L && e.awaitLoaded(target, since, LOAD_WAIT_MS)) {
                e.seekTo(positionMs)
            }
        } else {
            _state.value = _state.value.copy(positionMs = positionMs)
            e.seekTo(positionMs)
        }
    }

    override suspend fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        engine?.setSpeed(playbackParameters.speed.toDouble())
        _state.value = _state.value.copy(playbackParameters = playbackParameters)
    }

    override fun setVolumeFactor(factor: Float) {
        val pct = (factor.coerceIn(0f, 1f) * 100f).toInt()
        drmPlayer?.setVolume(pct)
    }

    override suspend fun stop() {
        actionSeq.incrementAndGet()
        leftTrackUri = currentItems.getOrNull(currentIndex)?.mediaId?.let(SoloistTransport::normalizeUri)
        expectedTrackUri = null
        lastCommandAtMs = SystemClock.elapsedRealtime()
        runCatching { engine?.pause() }
        _state.value = SpotifySnapshot()
    }

    suspend fun shutdown() = lock.withLock {
        nowJob?.cancel()
        eventJob?.cancel()
        nowJob = null
        eventJob = null
        runCatching { engine?.close() }
        engine = null
        drmPlayer = null
        http = null
    }

    companion object {
        private const val LATE_EVENT_WINDOW_MS = 4_000L
        private const val LOAD_WAIT_MS = 6_000L
    }
}
