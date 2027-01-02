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
import android.content.Intent
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.myspoti.host.android.MyspotiRuntime
import com.music.bitchord.data.Http
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.PlaybackService
import com.music.spotui.soloist.SoloistAudio
import com.music.spotui.soloist.SoloistEngine
import com.music.spotui.soloist.SoloistHost
import com.music.spotui.soloist.SoloistHostRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Coordinates BitChord's Spotify playback transports ([SoloistTransport] and [NativeEngineTransport])
 * behind a single [SpotifyPlayer] that plugs into [com.music.bitchord.playback.StableSessionPlayer].
 */
@OptIn(UnstableApi::class)
object SpotifyPlaybackManager {

    enum class ActiveEngine {
        NONE,
        SOLOIST,
        NATIVE,
        EXOPLAYER,
    }

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var initialized = false
    @Volatile private var useSoloist = true

    private var soloistTransport: SoloistTransport? = null
    private var nativeTransport: NativeEngineTransport? = null
    private var _spotifyPlayer: SpotifyPlayer? = null

    private val _activeEngine = MutableStateFlow(ActiveEngine.NONE)
    val activeEngine: StateFlow<ActiveEngine> = _activeEngine.asStateFlow()

    private val nativeSpatial = com.music.bitchord.playback.SpatialAudioProcessor()
    private val nativeEqualizer = com.music.bitchord.playback.EqualizerProcessor()
    private val nativeLoudness = com.music.bitchord.playback.LoudnessAudioProcessor()

    @Volatile var audioProcessorsProvider: () -> Array<AudioProcessor> = {
        arrayOf(nativeSpatial, nativeEqualizer, nativeLoudness)
    }

    val spotifyPlayer: SpotifyPlayer? get() = _spotifyPlayer

    fun isSpotifyMediaId(mediaId: String?): Boolean {
        if (mediaId.isNullOrBlank()) return false
        return mediaId.startsWith("spotify:")
    }

    fun isSpotifyItem(item: MediaItem?): Boolean {
        if (item == null) return false
        return isSpotifyMediaId(item.mediaId) || item.localConfiguration?.uri?.scheme == "spotify"
    }

    @Volatile private var appCtx: Context? = null

    fun init(
        context: Context,
        onNonSpotifyItems: ((List<MediaItem>, Int, Long) -> Unit)? = null,
    ) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val ctx = context.applicationContext
            appCtx = ctx
            MyspotiRuntime.start(ctx)

            SoloistHostRegistry.host = object : SoloistHost {
                override val speed: Float get() = AppSettings.playbackSpeed.value
                override val pitch: Float get() = 1.0f
                override val crossfadeSeconds: Int get() = AppSettings.crossfadeSeconds.value
                override val effectiveCrossfadeSeconds: Int get() = AppSettings.crossfadeSeconds.value
                override val autoMixOn: Boolean get() = AppSettings.smartFadeEnabled.value
                override val isSingleTrackRepeating: Boolean
                    get() = AppSettings.repeatMode.value == Player.REPEAT_MODE_ONE
                override val isShuffleOn: Boolean get() = AppSettings.shuffleEnabled.value
                override val cacheTracksEnabled: Boolean get() = false
                override val mediaCacheMb: Int get() = 0
                override val bitPerfect: Boolean
                    get() = com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput.status.value.active

                override fun newHttpClientBuilder(): OkHttpClient.Builder = Http.client.newBuilder()

                override fun ensurePlaybackServiceStarted(context: Context) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            context,
                            Intent(context, PlaybackService::class.java),
                        )
                    }
                }
            }

            val native = NativeEngineTransport(
                context = ctx,
                scope = ioScope,
                audioProcessorsProvider = { audioProcessorsProvider() },
            )
            val soloist = SoloistTransport(
                context = ctx,
                scope = ioScope,
                onFallbackNeeded = { reason ->
                    android.util.Log.w("SpotifyPlaybackManager", "Soloist fallback to native engine: $reason")
                    useSoloist = false
                    _activeEngine.value = ActiveEngine.NATIVE
                    _spotifyPlayer?.startCollecting(native.state)
                },
            )
            nativeTransport = native
            soloistTransport = soloist

            val player = SpotifyPlayer(
                context = ctx,
                looper = Looper.getMainLooper(),
                scope = mainScope,
                transport = ::currentTransport,
                onNonSpotifyItems = onNonSpotifyItems,
            )
            player.startCollecting(currentTransport().state)
            _spotifyPlayer = player

            SoloistEngine.autoStartIfConfigured(ctx)
            ThermalAndPowerManager.install(ctx)
            observeSettings()
            initialized = true
        }
    }

    fun onThermalThrottledChanged(throttled: Boolean) {
        val spatialOn = AppSettings.spatialAudio.value && !throttled
        SoloistAudio.fx.spatial.enabled = spatialOn
        nativeSpatial.enabled = spatialOn
    }

    private fun applyEqToSpotify() {
        val enabled = AppSettings.equalizerEnabled.value
        val curve = com.music.bitchord.playback.manualCurve(AppSettings.equalizerBands.value)
        val balance = AppSettings.equalizerBalance.value
        SoloistAudio.fx.equalizer.setTuning(enabled, curve, balance)
        nativeEqualizer.setTuning(enabled, curve, balance)
    }

    private fun observeSettings() {
        ioScope.launch {
            kotlinx.coroutines.flow.merge(
                AppSettings.crossfadeSeconds,
                AppSettings.smartFadeEnabled,
            ).collect { onCrossfadeChanged() }
        }
        ioScope.launch {
            AppSettings.playbackSpeed.collect { onSpeedOrPitchChanged() }
        }
        ioScope.launch {
            AppSettings.spatialAudio.collect { enabled ->
                val active = enabled && !ThermalAndPowerManager.thermalThrottled.value
                SoloistAudio.fx.spatial.enabled = active
                nativeSpatial.enabled = active
            }
        }
        ioScope.launch {
            kotlinx.coroutines.flow.merge(
                AppSettings.equalizerEnabled,
                AppSettings.equalizerBands,
                AppSettings.equalizerBalance,
            ).collect { applyEqToSpotify() }
        }
        ioScope.launch {
            AppSettings.loudnessNormalization.collect { enabled ->
                val bitPerfect = com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput.status.value.active
                SoloistAudio.fx.loudnessEnabled = enabled
                nativeLoudness.enabled = enabled && !bitPerfect
            }
        }
        ioScope.launch {
            com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput.status.collect { status ->
                SoloistAudio.fx.bypassDsp = status.active
                nativeSpatial.enabled = AppSettings.spatialAudio.value && !ThermalAndPowerManager.thermalThrottled.value && !status.active
                nativeLoudness.enabled = AppSettings.loudnessNormalization.value && !status.active
                onSpeedOrPitchChanged()
            }
        }
        ioScope.launch {
            _activeEngine.collect { engine ->
                ThermalAndPowerManager.record("engine", "active=$engine")
                if (engine == ActiveEngine.SOLOIST && MyspotiRuntime.isStarted) {
                    // Let the hidden WebView sleep while Soloist plays unless a command is in flight.
                    MyspotiRuntime.host.setUseful(false)
                }
            }
        }
    }

    fun currentTransport(): SpotifyTransport {
        val soloist = soloistTransport
        val native = nativeTransport
        val ctx = appCtx
        return if (useSoloist && soloist != null && ctx != null && SoloistEngine.supported(ctx)) {
            _activeEngine.value = ActiveEngine.SOLOIST
            soloist
        } else {
            _activeEngine.value = ActiveEngine.NATIVE
            requireNotNull(native) { "SpotifyPlaybackManager not initialized" }
        }
    }

    fun onCrossfadeChanged() {
        SoloistEngine.syncCrossfadeConfig(
            seconds = AppSettings.crossfadeSeconds.value,
            autoMixOn = AppSettings.smartFadeEnabled.value,
        )
    }

    fun onSpeedOrPitchChanged() {
        SoloistAudio.applyPlaybackParams()
        if (_activeEngine.value != ActiveEngine.NATIVE) return
        val spd = if (com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput.status.value.active) 1f
        else AppSettings.playbackSpeed.value
        ioScope.launch {
            nativeTransport?.setPlaybackParameters(androidx.media3.common.PlaybackParameters(spd))
        }
    }

    fun stopAllSpotify() {
        ioScope.launch {
            runCatching { soloistTransport?.stop() }
            runCatching { nativeTransport?.stop() }
        }
    }

    fun release() {
        ioScope.launch {
            runCatching { soloistTransport?.stop() }
            runCatching { nativeTransport?.shutdown() }
        }
    }
}
