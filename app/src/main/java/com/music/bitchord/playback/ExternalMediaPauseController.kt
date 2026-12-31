package com.music.bitchord.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Snapshot of active non-BitChord audio state reported by Android's [AudioManager].
 * Game and notification streams are counted separately so neither pauses music.
 */
data class ExternalAudioSnapshot(
    val usageMediaCount: Int = 0,
    val usageCommunicationCount: Int = 0,
    val notificationOrAlarmCount: Int = 0,
    val gameCount: Int = 0,
    val inCallAudioMode: Boolean = false,
) {
    /**
     * Number of active external media or communication streams competing with BitChord,
     * excluding BitChord's own currently audible media players (`ownMediaStreams`),
     * games, and notifications.
     */
    fun externalInterruptingStreams(ownMediaStreams: Int): Int {
        val externalMedia = (usageMediaCount - ownMediaStreams.coerceAtLeast(0)).coerceAtLeast(0)
        val communication = if (inCallAudioMode) {
            maxOf(usageCommunicationCount, 1)
        } else {
            usageCommunicationCount
        }
        return externalMedia + communication
    }

    companion object {
        fun from(
            configs: List<AudioPlaybackConfiguration>,
            audioMode: Int,
        ): ExternalAudioSnapshot {
            var media = 0
            var comm = 0
            var notify = 0
            var games = 0
            for (cfg in configs) {
                when (cfg.audioAttributes.usage) {
                    AudioAttributes.USAGE_MEDIA -> media++
                    AudioAttributes.USAGE_VOICE_COMMUNICATION,
                    AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
                    -> comm++
                    AudioAttributes.USAGE_GAME -> games++
                    AudioAttributes.USAGE_NOTIFICATION,
                    AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                    AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST,
                    AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
                    AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
                    AudioAttributes.USAGE_NOTIFICATION_EVENT,
                    AudioAttributes.USAGE_ALARM,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                    AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                    -> notify++
                }
            }
            val inCall = isCallAudioMode(audioMode)
            return ExternalAudioSnapshot(
                usageMediaCount = media,
                usageCommunicationCount = comm,
                notificationOrAlarmCount = notify,
                gameCount = games,
                inCallAudioMode = inCall,
            )
        }

        fun isCallAudioMode(mode: Int): Boolean =
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING)
    }
}

enum class FocusGrantResult {
    GRANTED,
    DELAYED,
    FAILED,
}

/**
 * Coordinates Apple Music / Spotify style audio interruptions alongside
 * Android [AudioPlaybackConfiguration] monitoring:
 *
 * - Notifications and [AudioAttributes.USAGE_GAME] never pause playback.
 * - External [AudioAttributes.USAGE_MEDIA] / communication apps (YouTube, Reels, Shorts,
 *   WhatsApp audio/video, calls) pause playback cleanly.
 * - Automatically resumes once the external media finishes, up to [AUTO_RESUME_WINDOW_MS] (5 min),
 *   unless the user manually intervened or headphones disconnected.
 */
internal class ExternalMediaPauseEngine(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val currentSnapshot: () -> ExternalAudioSnapshot,
    private val ownMediaStreams: () -> Int,
    private val isPlaybackActive: () -> Boolean,
    private val canAutoResume: () -> Boolean,
    private val onPauseForInterruption: () -> Unit,
    private val onResumePlayback: () -> Unit,
    private val onSetDuckVolume: (Float) -> Unit,
    private val onRestoreVolume: () -> Unit,
    private val onRequestFocus: () -> FocusGrantResult,
    private val onAbandonFocus: () -> Unit,
) {
    companion object {
        const val EXTERNAL_MEDIA_START_DEBOUNCE_MS = 250L
        const val EXTERNAL_MEDIA_END_DEBOUNCE_MS = 1_800L
        const val DUCK_PROMOTE_CHECK_MS = 200L
        const val SELF_SETTLE_GUARD_MS = 400L
        const val POST_PAUSE_SETTLE_MS = 300L
        const val MANUAL_OVERRIDE_GRACE_MS = 1_500L
        const val AUTO_RESUME_WINDOW_MS = 5 * 60_000L
        const val DUCK_VOLUME = 0.25f
    }

    var enabled: Boolean = true
        private set

    var pausedByExternalMedia: Boolean = false
        private set

    private var pausedByPermanentFocusLoss: Boolean = false
    private var sawExternalStreamDuringPause: Boolean = false
    private var pausedAtElapsedMs: Long = 0L
    private var awaitingDelayedFocus: Boolean = false
    private var ducked: Boolean = false
    private var hasAudioFocus: Boolean = false
    private var ignoreExternalUntilElapsedMs: Long = 0L

    private var startPauseJob: Job? = null
    private var resumeJob: Job? = null
    private var duckPromoteJob: Job? = null
    private var expiryJob: Job? = null

    fun setEnabled(enable: Boolean) {
        if (enabled == enable) return
        enabled = enable
        if (!enable) {
            resetAndAbandon()
        } else if (isPlaybackActive()) {
            onPlaybackStarting()
        }
    }

    /**
     * Ensures BitChord holds [AudioManager.AUDIOFOCUS_GAIN] when local playback is starting.
     * Returns `true` if playback can proceed immediately.
     */
    fun onPlaybackStarting(): Boolean {
        if (!enabled) return true
        if (awaitingDelayedFocus) return false
        val now = clockMs()
        cancelInterruptionState()
        ignoreExternalUntilElapsedMs = maxOf(ignoreExternalUntilElapsedMs, now + SELF_SETTLE_GUARD_MS)
        if (hasAudioFocus) return true

        return when (onRequestFocus()) {
            FocusGrantResult.GRANTED -> {
                hasAudioFocus = true
                true
            }
            FocusGrantResult.DELAYED -> {
                hasAudioFocus = false
                awaitingDelayedFocus = true
                false
            }
            FocusGrantResult.FAILED -> {
                hasAudioFocus = false
                false
            }
        }
    }

    fun onManualPlay() {
        val now = clockMs()
        ignoreExternalUntilElapsedMs = now + MANUAL_OVERRIDE_GRACE_MS
        cancelInterruptionState()
        if (enabled && !hasAudioFocus) {
            when (onRequestFocus()) {
                FocusGrantResult.GRANTED -> hasAudioFocus = true
                FocusGrantResult.DELAYED -> awaitingDelayedFocus = true
                FocusGrantResult.FAILED -> Unit
            }
        }
    }

    fun onManualPauseOrStop() {
        cancelInterruptionState()
        restoreVolumeIfDucked()
        if (hasAudioFocus) {
            hasAudioFocus = false
            onAbandonFocus()
        }
    }

    fun onBecomingNoisy() {
        cancelInterruptionState()
        restoreVolumeIfDucked()
        if (hasAudioFocus) {
            hasAudioFocus = false
            onAbandonFocus()
        }
    }

    fun onPlaybackEnded() {
        cancelInterruptionState()
        restoreVolumeIfDucked()
        if (hasAudioFocus) {
            hasAudioFocus = false
            onAbandonFocus()
        }
    }

    fun onAudioFocusChanged(focusChange: Int) {
        if (!enabled) return
        val now = clockMs()
        val snapshot = currentSnapshot()

        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                restoreVolumeIfDucked()
                duckPromoteJob?.cancel()
                duckPromoteJob = null

                val shouldResume = (awaitingDelayedFocus || (pausedByExternalMedia && !isResumeWindowExpired(now))) &&
                    canAutoResume() &&
                    !snapshot.inCallAudioMode

                awaitingDelayedFocus = false
                if (shouldResume) {
                    triggerResume(now)
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                awaitingDelayedFocus = false
                restoreVolumeIfDucked()
                duckPromoteJob?.cancel()
                if (isPlaybackActive()) {
                    enterInterruptedPause(
                        now = now,
                        permanent = false,
                        sawExternal = snapshot.externalInterruptingStreams(ownMediaStreams()) > 0,
                    )
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (!isPlaybackActive()) return
                val external = snapshot.externalInterruptingStreams(ownMediaStreams())
                if (external > 0 && snapshot.notificationOrAlarmCount == 0) {
                    restoreVolumeIfDucked()
                    enterInterruptedPause(
                        now = now,
                        permanent = false,
                        sawExternal = true,
                    )
                } else {
                    // Brief notification chimes send DUCK with notification streams (or zero
                    // external MEDIA streams); soften gently instead of pausing, and promote only
                    // if a non-notification media stream finishes starting right afterward.
                    ducked = true
                    onSetDuckVolume(DUCK_VOLUME)
                    duckPromoteJob?.cancel()
                    duckPromoteJob = scope.launch {
                        delay(DUCK_PROMOTE_CHECK_MS)
                        if (!enabled || !ducked || !isPlaybackActive()) return@launch
                        val later = currentSnapshot()
                        if (later.notificationOrAlarmCount == 0 &&
                            later.externalInterruptingStreams(ownMediaStreams()) > 0
                        ) {
                            restoreVolumeIfDucked()
                            enterInterruptedPause(
                                now = clockMs(),
                                permanent = false,
                                sawExternal = true,
                            )
                        }
                    }
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                awaitingDelayedFocus = false
                restoreVolumeIfDucked()
                duckPromoteJob?.cancel()
                onAbandonFocus()
                if (isPlaybackActive()) {
                    enterInterruptedPause(
                        now = now,
                        permanent = true,
                        sawExternal = snapshot.externalInterruptingStreams(ownMediaStreams()) > 0,
                    )
                } else {
                    cancelInterruptionState()
                }
            }
        }
    }

    fun onAudioEnvironmentChanged(snapshot: ExternalAudioSnapshot = currentSnapshot()) {
        if (!enabled) return
        val now = clockMs()

        if (pausedByExternalMedia) {
            if (isResumeWindowExpired(now)) {
                cancelInterruptionState()
                return
            }
            val external = snapshot.externalInterruptingStreams(ownMediaStreams = 0)
            if (external > 0) {
                sawExternalStreamDuringPause = true
                resumeJob?.cancel()
                resumeJob = null
                return
            }

            // Wait for our own dying AudioTrack to settle AND ensure we don't hijack focus
            // while another media app (like YouTube on slow data) is still buffering after
            // stealing AUDIOFOCUS_LOSS.
            if (pausedByPermanentFocusLoss && !sawExternalStreamDuringPause) return
            if (now - pausedAtElapsedMs < POST_PAUSE_SETTLE_MS) return

            if (resumeJob?.isActive == true) return
            resumeJob = scope.launch {
                delay(EXTERNAL_MEDIA_END_DEBOUNCE_MS)
                if (!enabled || !pausedByExternalMedia) return@launch
                val currentNow = clockMs()
                if (isResumeWindowExpired(currentNow) || !canAutoResume()) {
                    if (isResumeWindowExpired(currentNow)) cancelInterruptionState()
                    return@launch
                }
                val latestExternal = currentSnapshot().externalInterruptingStreams(ownMediaStreams = 0)
                if (latestExternal == 0) {
                    attemptAutoResume(currentNow)
                }
            }
            return
        }

        if (!isPlaybackActive() || now < ignoreExternalUntilElapsedMs) {
            startPauseJob?.cancel()
            startPauseJob = null
            return
        }

        // Only pause unsolicitedly from environment changes for active phone/voice calls.
        // Feed players (such as Reddit muted/paused autoplay) register USAGE_MEDIA AudioTracks
        // without requesting audio focus; Spotify/Apple Music ignore those until unmuted.
        if (snapshot.inCallAudioMode) {
            if (startPauseJob?.isActive == true) return
            startPauseJob = scope.launch {
                delay(EXTERNAL_MEDIA_START_DEBOUNCE_MS)
                val checkNow = clockMs()
                if (!enabled || pausedByExternalMedia || !isPlaybackActive() || checkNow < ignoreExternalUntilElapsedMs) {
                    return@launch
                }
                if (currentSnapshot().inCallAudioMode) {
                    restoreVolumeIfDucked()
                    enterInterruptedPause(
                        now = checkNow,
                        permanent = false,
                        sawExternal = true,
                    )
                }
            }
        } else {
            startPauseJob?.cancel()
            startPauseJob = null
        }
    }

    fun release() {
        resetAndAbandon()
    }

    private fun enterInterruptedPause(
        now: Long,
        permanent: Boolean,
        sawExternal: Boolean,
    ) {
        startPauseJob?.cancel()
        startPauseJob = null
        resumeJob?.cancel()
        resumeJob = null
        pausedByExternalMedia = true
        pausedByPermanentFocusLoss = pausedByPermanentFocusLoss || permanent
        sawExternalStreamDuringPause = sawExternalStreamDuringPause || sawExternal
        pausedAtElapsedMs = now
        scheduleExpiry()
        onPauseForInterruption()
    }

    private fun attemptAutoResume(now: Long) {
        if (!hasAudioFocus) {
            when (onRequestFocus()) {
                FocusGrantResult.GRANTED -> {
                    hasAudioFocus = true
                    triggerResume(now)
                }
                FocusGrantResult.DELAYED -> {
                    hasAudioFocus = false
                    awaitingDelayedFocus = true
                }
                FocusGrantResult.FAILED -> {
                    hasAudioFocus = false
                }
            }
        } else {
            triggerResume(now)
        }
    }

    private fun triggerResume(now: Long) {
        cancelInterruptionState()
        ignoreExternalUntilElapsedMs = maxOf(ignoreExternalUntilElapsedMs, now + SELF_SETTLE_GUARD_MS)
        onResumePlayback()
    }

    private fun scheduleExpiry() {
        expiryJob?.cancel()
        expiryJob = scope.launch {
            delay(AUTO_RESUME_WINDOW_MS)
            if (pausedByExternalMedia && isResumeWindowExpired(clockMs())) {
                cancelInterruptionState()
            }
        }
    }

    private fun isResumeWindowExpired(now: Long): Boolean =
        pausedByExternalMedia && (now - pausedAtElapsedMs >= AUTO_RESUME_WINDOW_MS)

    private fun restoreVolumeIfDucked() {
        if (ducked) {
            ducked = false
            onRestoreVolume()
        }
    }

    private fun cancelInterruptionState() {
        pausedByExternalMedia = false
        pausedByPermanentFocusLoss = false
        sawExternalStreamDuringPause = false
        awaitingDelayedFocus = false
        pausedAtElapsedMs = 0L
        startPauseJob?.cancel()
        startPauseJob = null
        resumeJob?.cancel()
        resumeJob = null
        duckPromoteJob?.cancel()
        duckPromoteJob = null
        expiryJob?.cancel()
        expiryJob = null
    }

    private fun resetAndAbandon() {
        cancelInterruptionState()
        restoreVolumeIfDucked()
        if (hasAudioFocus) {
            hasAudioFocus = false
            onAbandonFocus()
        }
    }
}

/**
 * Android lifecycle host bridging [AudioManager] playback callbacks, audio focus,
 * call mode changes, and becoming-noisy broadcasts into [ExternalMediaPauseEngine].
 */
internal class ExternalMediaPauseController(
    private val context: Context,
    private val audioManager: AudioManager?,
    scope: CoroutineScope,
    private val ownMediaStreams: () -> Int,
    private val isPlaybackActive: () -> Boolean,
    private val canAutoResume: () -> Boolean,
    private val onPauseForInterruption: () -> Unit,
    private val onResumePlayback: () -> Unit,
    private val onSetDuckVolume: (Float) -> Unit,
    private val onRestoreVolume: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var started = false

    private val focusAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        mainHandler.post {
            engine.onAudioFocusChanged(focusChange)
        }
    }

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(focusAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()

    private val engine = ExternalMediaPauseEngine(
        scope = scope,
        currentSnapshot = ::readSnapshot,
        ownMediaStreams = ownMediaStreams,
        isPlaybackActive = isPlaybackActive,
        canAutoResume = canAutoResume,
        onPauseForInterruption = onPauseForInterruption,
        onResumePlayback = onResumePlayback,
        onSetDuckVolume = onSetDuckVolume,
        onRestoreVolume = onRestoreVolume,
        onRequestFocus = {
            val mgr = audioManager ?: return@ExternalMediaPauseEngine FocusGrantResult.GRANTED
            when (mgr.requestAudioFocus(focusRequest)) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> FocusGrantResult.GRANTED
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> FocusGrantResult.DELAYED
                else -> FocusGrantResult.FAILED
            }
        },
        onAbandonFocus = {
            audioManager?.abandonAudioFocusRequest(focusRequest)
        },
    )

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
            val snapshot = ExternalAudioSnapshot.from(configs, mode)
            engine.onAudioEnvironmentChanged(snapshot)
        }
    }

    private val audioModeListener: Any? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioManager.OnModeChangedListener { _ ->
                engine.onAudioEnvironmentChanged(readSnapshot())
            }
        } else {
            null
        }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                engine.onBecomingNoisy()
            }
        }
    }

    fun start(enabled: Boolean) {
        engine.setEnabled(enabled)
        if (started) return
        started = true
        audioManager?.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (audioModeListener as? AudioManager.OnModeChangedListener)?.let { listener ->
                runCatching { audioManager?.addOnModeChangedListener(mainHandler::post, listener) }
            }
        }
        ContextCompat.registerReceiver(
            context,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun setEnabled(enabled: Boolean) = engine.setEnabled(enabled)

    fun onPlaybackStarting(): Boolean = engine.onPlaybackStarting()

    fun onManualPlay() = engine.onManualPlay()

    fun onManualPauseOrStop() = engine.onManualPauseOrStop()

    fun onBecomingNoisy() = engine.onBecomingNoisy()

    fun onPlaybackEnded() = engine.onPlaybackEnded()

    fun stop() {
        if (started) {
            started = false
            audioManager?.unregisterAudioPlaybackCallback(playbackCallback)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (audioModeListener as? AudioManager.OnModeChangedListener)?.let { listener ->
                    runCatching { audioManager?.removeOnModeChangedListener(listener) }
                }
            }
            runCatching { context.unregisterReceiver(becomingNoisyReceiver) }
        }
        engine.release()
    }

    private fun readSnapshot(): ExternalAudioSnapshot {
        val mgr = audioManager ?: return ExternalAudioSnapshot()
        val configs = runCatching { mgr.activePlaybackConfigurations }.getOrElse { emptyList() }
        return ExternalAudioSnapshot.from(configs, mgr.mode)
    }
}
