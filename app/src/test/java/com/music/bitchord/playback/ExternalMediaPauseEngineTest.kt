package com.music.bitchord.playback

import android.media.AudioManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalMediaPauseEngineTest {

    private class Harness(val scope: TestScope) {
        var playing = true
        var ownStreams = 1
        var canResume = true
        var focusGrantResult = FocusGrantResult.GRANTED
        var snapshot = ExternalAudioSnapshot(usageMediaCount = 1)
        var duckVolume = 1f
        var pauseCount = 0
        var resumeCount = 0
        var focusRequests = 0
        var focusAbandons = 0

        val engine = ExternalMediaPauseEngine(
            scope = scope.backgroundScope,
            clockMs = { scope.testScheduler.currentTime },
            currentSnapshot = { snapshot },
            ownMediaStreams = { ownStreams },
            isPlaybackActive = { playing },
            canAutoResume = { canResume },
            onPauseForInterruption = {
                pauseCount++
                playing = false
                ownStreams = 0
            },
            onResumePlayback = {
                resumeCount++
                playing = true
                ownStreams = 1
                snapshot = snapshot.copy(usageMediaCount = snapshot.usageMediaCount + 1)
            },
            onSetDuckVolume = { duckVolume = it },
            onRestoreVolume = { duckVolume = 1f },
            onRequestFocus = {
                focusRequests++
                focusGrantResult
            },
            onAbandonFocus = { focusAbandons++ },
        )

        fun startOwnPlayback() {
            assertTrue(engine.onPlaybackStarting())
            scope.advanceTimeBy(ExternalMediaPauseEngine.SELF_SETTLE_GUARD_MS + 10L)
            scope.runCurrent()
        }
    }

    @Test
    fun gamesAndNotificationsDoNotInterruptPlayback() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        h.snapshot = ExternalAudioSnapshot(
            usageMediaCount = 1,
            gameCount = 2,
            notificationOrAlarmCount = 1,
        )
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(0, h.pauseCount)
        assertTrue(h.playing)

        // Notification chime requests transient duck without external MEDIA stream.
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(0, h.pauseCount)
        assertEquals(ExternalMediaPauseEngine.DUCK_VOLUME, h.duckVolume, 0.001f)

        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, h.duckVolume, 0.001f)
        assertEquals(0, h.pauseCount)
    }

    @Test
    fun duckingFromWhatsAppAudioPromotesToPauseAndResumes() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        // WhatsApp takes duckable focus right before its AudioTrack registers.
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0, h.pauseCount)

        advanceTimeBy(100L)
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 2) // BitChord + WhatsApp
        advanceTimeBy(ExternalMediaPauseEngine.DUCK_PROMOTE_CHECK_MS)
        runCurrent()

        assertEquals(1, h.pauseCount)
        assertFalse(h.playing)
        assertEquals(1f, h.duckVolume, 0.001f)
        assertTrue(h.engine.pausedByExternalMedia)

        // WhatsApp voice note ends -> only 0 USAGE_MEDIA streams left.
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 0)
        advanceTimeBy(ExternalMediaPauseEngine.POST_PAUSE_SETTLE_MS)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(ExternalMediaPauseEngine.EXTERNAL_MEDIA_END_DEBOUNCE_MS)
        runCurrent()

        assertEquals(1, h.resumeCount)
        assertTrue(h.playing)
        assertFalse(h.engine.pausedByExternalMedia)
    }

    @Test
    fun permanentLossForYouTubeWaitsThroughSlowBufferingAndResumesWhenDone() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        // YouTube takes permanent focus while still buffering (usageMediaCount temporarily 0 after pause).
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 0)
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS)
        runCurrent()

        assertEquals(1, h.pauseCount)
        assertEquals(1, h.focusAbandons)
        assertTrue(h.engine.pausedByExternalMedia)

        // Even after settle + debounce while YouTube buffers for 2s, do NOT hijack focus prematurely.
        advanceTimeBy(2_000L)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(ExternalMediaPauseEngine.EXTERNAL_MEDIA_END_DEBOUNCE_MS + 100L)
        runCurrent()
        assertEquals(0, h.resumeCount)

        // YouTube starts audible playback.
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 1)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        runCurrent()
        assertEquals(0, h.resumeCount)

        // User closes YouTube 30s later -> BitChord re-requests focus and resumes.
        advanceTimeBy(30_000L)
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 0)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(ExternalMediaPauseEngine.EXTERNAL_MEDIA_END_DEBOUNCE_MS)
        runCurrent()

        assertEquals(1, h.resumeCount)
        assertEquals(2, h.focusRequests)
        assertTrue(h.playing)
    }

    @Test
    fun mutedOrPausedFeedVideosWithoutFocusDoNotInterruptPlayback() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        // Reddit feed keeps muted/paused USAGE_MEDIA AudioTracks active without requesting focus.
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 2)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(0, h.pauseCount)
        assertTrue(h.playing)

        // A notification chime arrives while muted Reddit track is in activePlaybackConfigurations.
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 2, notificationOrAlarmCount = 1)
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        advanceTimeBy(ExternalMediaPauseEngine.DUCK_PROMOTE_CHECK_MS + 100L)
        runCurrent()
        assertEquals(0, h.pauseCount)
        assertEquals(ExternalMediaPauseEngine.DUCK_VOLUME, h.duckVolume, 0.001f)

        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, h.duckVolume, 0.001f)
        assertEquals(0, h.pauseCount)
    }

    @Test
    fun swipeBetweenReelsDoesNotFlickerPlayback() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        // Unmuted Instagram Reel takes permanent focus -> pauses BitChord.
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 2)
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS)
        runCurrent()
        assertEquals(1, h.pauseCount)

        // User scrolls past a static image ad for 1.0s (< 1.8s debounce) before next Reel starts.
        advanceTimeBy(ExternalMediaPauseEngine.POST_PAUSE_SETTLE_MS)
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 0)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(1_000L)
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 1)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(0, h.resumeCount)
        assertFalse(h.playing)
    }

    @Test
    fun crossfadeWithTwoOwnStreamsDoesNotSelfPause() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        h.ownStreams = 2
        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 2)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(500L)
        runCurrent()

        assertEquals(0, h.pauseCount)
        assertTrue(h.playing)
    }

    @Test
    fun autoResumeExpiresAfterFiveMinutes() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 1)
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS)
        runCurrent()
        assertTrue(h.engine.pausedByExternalMedia)

        advanceTimeBy(ExternalMediaPauseEngine.AUTO_RESUME_WINDOW_MS + 1_000L)
        runCurrent()
        assertFalse(h.engine.pausedByExternalMedia)

        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 0)
        h.engine.onAudioEnvironmentChanged(h.snapshot)
        advanceTimeBy(ExternalMediaPauseEngine.EXTERNAL_MEDIA_END_DEBOUNCE_MS + 200L)
        runCurrent()

        assertEquals(0, h.resumeCount)
        assertFalse(h.playing)
    }

    @Test
    fun becomingNoisyAndManualPauseCancelAutoResume() = runTest {
        val h = Harness(this)
        h.startOwnPlayback()

        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 1)
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        runCurrent()
        assertTrue(h.engine.pausedByExternalMedia)

        h.engine.onBecomingNoisy()
        assertFalse(h.engine.pausedByExternalMedia)

        h.snapshot = ExternalAudioSnapshot(usageMediaCount = 0)
        h.engine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(0, h.resumeCount)
        assertFalse(h.playing)
    }
}
