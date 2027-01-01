// Myspoti / Revera (https://github.com/kota-zo/myspoti), GPL-3.0.
package com.music.spotui.soloist

import android.content.Context
import okhttp3.OkHttpClient

/**
 * Host callbacks supplied by BitChord so `:soloist` stays decoupled from app classes.
 */
interface SoloistHost {
    val speed: Float get() = 1f
    val pitch: Float get() = 1f
    val crossfadeSeconds: Int get() = 0
    val effectiveCrossfadeSeconds: Int get() = crossfadeSeconds
    val spotifyFadeSeconds: Int get() = 0
    val autoMixOn: Boolean get() = false
    val isInOrderAlbumPlaying: Boolean get() = false
    val isSingleTrackRepeating: Boolean get() = false
    val isShuffleOn: Boolean get() = false
    val outputLagMs: Long get() = 0L
    val dataSaverActive: Boolean get() = false
    val cacheTracksEnabled: Boolean get() = true
    val mediaCacheMb: Int get() = 512
    val bitPerfect: Boolean get() = false

    fun newHttpClientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
    fun leaveNativeAudioForRemoteDevice(connectName: String) {}
    fun isAppShuffleActiveFor(contextUri: String): Boolean = false
    fun engineQueuedUris(): List<Pair<String, String?>> = emptyList()
    fun preservedSongsFor(contextUri: String): List<String> = emptyList()
    fun onTrackChanged(prevUri: String?, newUri: String?) {}
    fun ensurePlaybackServiceStarted(context: Context) {}
}

object SoloistHostRegistry {
    @Volatile
    var host: SoloistHost = object : SoloistHost {}
}
