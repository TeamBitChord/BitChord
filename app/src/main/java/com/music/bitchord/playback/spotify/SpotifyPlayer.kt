/*
 * Copyright (C) 2026 BitChord Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.music.bitchord.playback.spotify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.playback.queueTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class SpotifySnapshot(
    val queue: List<MediaItem> = emptyList(),
    val index: Int = 0,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = C.TIME_UNSET,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffleModeEnabled: Boolean = false,
    val playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT,
    val error: PlaybackException? = null,
)

/** Implemented twice: Soloist, and the native engine. */
interface SpotifyTransport {
    val state: StateFlow<SpotifySnapshot>
    suspend fun play(items: List<MediaItem>, index: Int, positionMs: Long)
    suspend fun setPlaying(playing: Boolean)
    suspend fun seek(index: Int, positionMs: Long)
    suspend fun stop()
    suspend fun updateQueue(items: List<MediaItem>, currentIndex: Int) {}
    suspend fun setRepeatMode(repeatMode: Int) {}
    suspend fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {}
    suspend fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
    fun setVolumeFactor(factor: Float) {}
}

@OptIn(UnstableApi::class)
class SpotifyPlayer(
    private val context: Context,
    looper: Looper,
    private val scope: CoroutineScope, // Dispatchers.Main.immediate
    private val transport: () -> SpotifyTransport,
    private val onNonSpotifyItems: ((List<MediaItem>, Int, Long) -> Unit)? = null,
) : SimpleBasePlayer(looper) {

    private var snapshot = SpotifySnapshot()
    private var snapshotJob: Job? = null

    // Authoritative queue owned by BitChord; transports follow this.
    private var authoritativeQueue: MutableList<MediaItem> = mutableListOf()
    private var authoritativeQueueSnapshot: List<MediaItem> = emptyList()
    private var authoritativeIndex: Int = 0
    private var authoritativeRepeatMode: Int = Player.REPEAT_MODE_OFF
    private var authoritativeShuffle: Boolean = false
    private var unshuffledContextOrder: List<MediaItem> = emptyList()

    // Cached playlist MediaItemData list so position-only ticks do not rebuild every item.
    private var cachedPlaylistQueue: List<MediaItem> = emptyList()
    private var cachedPlaylistIndex: Int = -1
    private var cachedPlaylistDurationMs: Long = C.TIME_UNSET
    private var cachedPlaylist: List<MediaItemData> = emptyList()

    private var lastLockTrackId: String? = null
    private var lastLockPlaying: Boolean? = null
    private var lastLockBuffering: Boolean? = null

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var pausedByTransientFocusLoss = false
    private var noisyReceiverRegistered = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && snapshot.playing) {
                act { setPlaying(false) }
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                transport().setVolumeFactor(1.0f)
                if (pausedByTransientFocusLoss) {
                    pausedByTransientFocusLoss = false
                    act { setPlaying(true) }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                pausedByTransientFocusLoss = false
                abandonAudioFocus()
                act { setPlaying(false) }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (snapshot.playing) {
                    pausedByTransientFocusLoss = true
                    act { setPlaying(false) }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                transport().setVolumeFactor(0.2f)
            }
        }
    }

    fun startCollecting(flow: StateFlow<SpotifySnapshot>) {
        snapshotJob?.cancel()
        snapshotJob = scope.launch {
            flow.collect { next -> onSnapshot(next) }
        }
    }

    fun onSnapshot(next: SpotifySnapshot) {
        val mergedQueue = if (authoritativeQueueSnapshot.isNotEmpty()) authoritativeQueueSnapshot else next.queue
        val mergedIndex = if (mergedQueue.isNotEmpty()) {
            val activeId = next.queue.getOrNull(next.index)?.mediaId
            val matchedIdx = activeId?.let { id -> mergedQueue.indexOfFirst { it.mediaId == id } }
            if (matchedIdx != null && matchedIdx >= 0) matchedIdx else next.index.coerceIn(mergedQueue.indices)
        } else {
            0
        }
        authoritativeIndex = mergedIndex
        val updated = next.copy(
            queue = mergedQueue,
            index = mergedIndex,
            repeatMode = authoritativeRepeatMode,
            shuffleModeEnabled = authoritativeShuffle,
        )
        snapshot = updated
        if (updated.playing) {
            requestAudioFocusIfNeeded()
            registerNoisyReceiver()
        } else {
            unregisterNoisyReceiver()
        }
        val currentId = updated.queue.getOrNull(updated.index)?.mediaId
        if (currentId != lastLockTrackId ||
            updated.playing != lastLockPlaying ||
            updated.buffering != lastLockBuffering
        ) {
            lastLockTrackId = currentId
            lastLockPlaying = updated.playing
            lastLockBuffering = updated.buffering
            ThermalAndPowerManager.updateLocks(
                state = currentId?.let {
                    app.myspoti.host.android.PlaybackLocks.LockState(
                        id = it,
                        playing = updated.playing,
                        buffering = updated.buffering,
                        streamed = true,
                        positionMs = updated.positionMs,
                    )
                },
                sounding = updated.playing || updated.buffering,
                remote = false,
            )
        }
        invalidateState()
    }

    override fun getState(): State {
        val s = snapshot
        val builder = State.Builder()
            .setAvailableCommands(AVAILABLE_COMMANDS)
            .setPlayWhenReady(s.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setRepeatMode(s.repeatMode)
            .setShuffleModeEnabled(s.shuffleModeEnabled)
            .setPlaybackParameters(s.playbackParameters)

        s.error?.let { builder.setPlayerError(it) }

        if (s.queue.isEmpty()) {
            return builder.setPlaybackState(Player.STATE_IDLE).build()
        }

        val currentIdx = s.index.coerceIn(s.queue.indices)
        val playlist = if (
            s.queue === cachedPlaylistQueue &&
            currentIdx == cachedPlaylistIndex &&
            s.durationMs == cachedPlaylistDurationMs
        ) {
            cachedPlaylist
        } else {
            s.queue.mapIndexed { i, item ->
                MediaItemData.Builder("$i:${item.mediaId}")
                    .setMediaItem(item)
                    .setDurationUs(
                        if (i == currentIdx && s.durationMs != C.TIME_UNSET && s.durationMs > 0L) {
                            s.durationMs * 1000L
                        } else {
                            C.TIME_UNSET
                        },
                    )
                    .build()
            }.also {
                cachedPlaylistQueue = s.queue
                cachedPlaylistIndex = currentIdx
                cachedPlaylistDurationMs = s.durationMs
                cachedPlaylist = it
            }
        }
        val speed = s.playbackParameters.speed.takeIf { it > 0f } ?: 1f
        return builder
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(currentIdx)
            .setPlaybackState(if (s.buffering) Player.STATE_BUFFERING else Player.STATE_READY)
            .setContentPositionMs(
                if (s.playing && !s.buffering) {
                    PositionSupplier.getExtrapolating(s.positionMs, speed)
                } else {
                    PositionSupplier.getConstant(s.positionMs)
                },
            )
            .build()
    }

    private fun act(block: suspend SpotifyTransport.() -> Unit): ListenableFuture<*> {
        scope.launch { transport().block() }
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady && !requestAudioFocusIfNeeded()) {
            return Futures.immediateVoidFuture()
        }
        if (!playWhenReady) {
            pausedByTransientFocusLoss = false
            unregisterNoisyReceiver()
        } else {
            registerNoisyReceiver()
        }
        return act { setPlaying(playWhenReady) }
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val targetIndex = if (mediaItemIndex == C.INDEX_UNSET) authoritativeIndex else mediaItemIndex.coerceIn(
            0,
            (authoritativeQueue.size - 1).coerceAtLeast(0),
        )
        authoritativeIndex = targetIndex
        val pos = positionMs.takeIf { it != C.TIME_UNSET } ?: 0L
        return act { seek(targetIndex, pos) }
    }

    override fun handleSetMediaItems(
        items: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        val idx = startIndex.takeIf { it != C.INDEX_UNSET && it in items.indices } ?: 0
        val pos = startPositionMs.takeIf { it != C.TIME_UNSET } ?: 0L
        val target = items.getOrNull(idx)
        if (target != null && !SpotifyPlaybackManager.isSpotifyItem(target) && onNonSpotifyItems != null) {
            scope.launch { transport().stop() }
            onNonSpotifyItems.invoke(items, idx, pos)
            return Futures.immediateVoidFuture()
        }
        authoritativeQueue = items.toMutableList()
        authoritativeQueueSnapshot = authoritativeQueue.toList()
        authoritativeIndex = idx
        unshuffledContextOrder = items.filter { it.queueTier == QueueTier.CONTEXT }
        if (items.isNotEmpty()) requestAudioFocusIfNeeded()
        return act { play(items, idx, pos) }
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        if (mediaItems.isEmpty()) return Futures.immediateVoidFuture()
        val insertAt = index.coerceIn(0, authoritativeQueue.size)
        authoritativeQueue.addAll(insertAt, mediaItems)
        if (insertAt <= authoritativeIndex && authoritativeQueue.size > mediaItems.size) {
            authoritativeIndex += mediaItems.size
        }
        val q = authoritativeQueue.toList().also { authoritativeQueueSnapshot = it }
        snapshot = snapshot.copy(queue = q, index = authoritativeIndex)
        invalidateState()
        val idx = authoritativeIndex
        return act { updateQueue(q, idx) }
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        if (fromIndex !in authoritativeQueue.indices || toIndex !in (fromIndex + 1)..authoritativeQueue.size) {
            return Futures.immediateVoidFuture()
        }
        val moved = authoritativeQueue.subList(fromIndex, toIndex).toList()
        authoritativeQueue.subList(fromIndex, toIndex).clear()
        val dest = newIndex.coerceIn(0, authoritativeQueue.size)
        authoritativeQueue.addAll(dest, moved)
        val currentId = snapshot.queue.getOrNull(authoritativeIndex)?.mediaId
        if (currentId != null) {
            val found = authoritativeQueue.indexOfFirst { it.mediaId == currentId }
            if (found >= 0) authoritativeIndex = found
        }
        val q = authoritativeQueue.toList().also { authoritativeQueueSnapshot = it }
        snapshot = snapshot.copy(queue = q, index = authoritativeIndex)
        invalidateState()
        val idx = authoritativeIndex
        return act { updateQueue(q, idx) }
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        if (fromIndex !in authoritativeQueue.indices || toIndex !in (fromIndex + 1)..authoritativeQueue.size) {
            return Futures.immediateVoidFuture()
        }
        authoritativeQueue.subList(fromIndex, toIndex).clear()
        if (authoritativeQueue.isEmpty()) {
            authoritativeIndex = 0
        } else if (authoritativeIndex >= toIndex) {
            authoritativeIndex = (authoritativeIndex - (toIndex - fromIndex)).coerceAtLeast(0)
        } else if (authoritativeIndex >= fromIndex) {
            authoritativeIndex = fromIndex.coerceAtMost(authoritativeQueue.lastIndex)
        }
        val q = authoritativeQueue.toList().also { authoritativeQueueSnapshot = it }
        snapshot = snapshot.copy(queue = q, index = authoritativeIndex)
        invalidateState()
        val idx = authoritativeIndex
        return act { updateQueue(q, idx) }
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        authoritativeRepeatMode = repeatMode
        snapshot = snapshot.copy(repeatMode = repeatMode)
        invalidateState()
        return act { setRepeatMode(repeatMode) }
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        authoritativeShuffle = shuffleModeEnabled
        if (authoritativeQueue.isNotEmpty() && authoritativeIndex in authoritativeQueue.indices) {
            val head = authoritativeQueue.subList(0, authoritativeIndex + 1).toList()
            val upcoming = authoritativeQueue.drop(authoritativeIndex + 1)
            val userQueue = upcoming.filter { it.queueTier == QueueTier.USER_QUEUE }
            val context = upcoming.filter { it.queueTier == QueueTier.CONTEXT }
            val autoplay = upcoming.filter { it.queueTier == QueueTier.AUTOPLAY }
            val reorderedContext = if (shuffleModeEnabled) {
                if (unshuffledContextOrder.isEmpty()) unshuffledContextOrder = context
                context.shuffled()
            } else if (unshuffledContextOrder.isNotEmpty()) {
                val remainingSet = context.mapTo(HashSet(context.size)) { it.mediaId }
                val restored = unshuffledContextOrder.filter { it.mediaId in remainingSet }
                val restoredIds = restored.mapTo(HashSet(restored.size)) { it.mediaId }
                val extras = context.filter { it.mediaId !in restoredIds }
                restored + extras
            } else {
                context
            }
            // User-queued items stay ahead of context and are never reordered by shuffle.
            authoritativeQueue = (head + userQueue + reorderedContext + autoplay).toMutableList()
        }
        val q = authoritativeQueue.toList().also { authoritativeQueueSnapshot = it }
        snapshot = snapshot.copy(
            queue = q,
            shuffleModeEnabled = shuffleModeEnabled,
        )
        invalidateState()
        val idx = authoritativeIndex
        return act {
            setShuffleModeEnabled(shuffleModeEnabled)
            updateQueue(q, idx)
        }
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        snapshot = snapshot.copy(playbackParameters = playbackParameters)
        invalidateState()
        return act { setPlaybackParameters(playbackParameters) }
    }

    override fun handleStop(): ListenableFuture<*> {
        pausedByTransientFocusLoss = false
        unregisterNoisyReceiver()
        abandonAudioFocus()
        ThermalAndPowerManager.releaseLocks()
        return act { stop() }
    }

    override fun handleRelease(): ListenableFuture<*> {
        snapshotJob?.cancel()
        snapshotJob = null
        unregisterNoisyReceiver()
        abandonAudioFocus()
        ThermalAndPowerManager.releaseLocks()
        return Futures.immediateVoidFuture()
    }

    private fun requestAudioFocusIfNeeded(): Boolean {
        if (hasAudioFocus) return true
        val am = audioManager ?: return true
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
            .also { focusRequest = it }
        val result = am.requestAudioFocus(req)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        val req = focusRequest ?: return
        audioManager?.abandonAudioFocusRequest(req)
        hasAudioFocus = false
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        noisyReceiverRegistered = true
        ContextCompat.registerReceiver(
            context.applicationContext,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        noisyReceiverRegistered = false
        runCatching { context.applicationContext.unregisterReceiver(noisyReceiver) }
    }

    private companion object {
        val AVAILABLE_COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_SET_SPEED_AND_PITCH,
        ).build()
    }
}
