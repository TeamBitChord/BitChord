package com.music.bitchord.extensions

import com.music.bitchord.data.model.Song
import com.music.bitchord.extensions.CanvasProviderExtension
import com.music.bitchord.extensions.ExtensionPlaylist
import com.music.bitchord.extensions.ExtensionRegistry
import com.music.bitchord.extensions.ExtensionTrack
import com.music.bitchord.extensions.LibraryExtension
import com.music.bitchord.extensions.PlaylistImportExtension
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Android entry point for out-of-tree providers.
 *
 * Core UI observes [installedProviders] to decide whether to show an
 * "Extensions" row. A provider registers three capabilities
 * here (library + import + canvas) and ships its own login WebView and
 * screens — core never references provider classes directly.
 *
 * Until an extension registers, library/import/canvas calls throw
 * [ExtensionMissingException] so UI can prompt to install one.
 */
class ExtensionMissingException(provider: String = "music provider") :
    IllegalStateException("No $provider extension installed")

object ExtensionHost {
    private val _installedProviders = MutableStateFlow<List<String>>(emptyList())
    val installedProviders: StateFlow<List<String>> = _installedProviders.asStateFlow()

    fun refresh() {
        _installedProviders.value = buildSet {
            addAll(ExtensionRegistry.libraries().map { it.providerId })
            addAll(ExtensionRegistry.canvasProviders().map { it.providerId })
        }.toList()
    }

    fun registerLibrary(ext: LibraryExtension) {
        ExtensionRegistry.registerLibrary(ext); refresh()
    }

    fun registerImporter(ext: PlaylistImportExtension) {
        ExtensionRegistry.registerImporter(ext); refresh()
    }

    fun registerCanvasProvider(ext: CanvasProviderExtension) {
        ExtensionRegistry.registerCanvasProvider(ext); refresh()
    }

    /** Named pick from Settings → Canvas source first (stable order otherwise).
    A stored id whose extension is gone simply never answers. */
    private fun orderedCanvasProviders(preferredProviderId: String?): List<CanvasProviderExtension> {
        val providers = ExtensionRegistry.canvasProviders()
        if (preferredProviderId == null) return providers
        return providers.sortedBy { if (it.providerId == preferredProviderId) 0 else 1 }
    }

    suspend fun canvasSearch(title: String, artist: String, album: String?, preferredProviderId: String? = null): com.music.bitchord.data.canvas.CanvasArtwork? {
        for (provider in orderedCanvasProviders(preferredProviderId)) {
            val hit = runCatching { provider.search(title, artist, album) }.getOrNull() ?: continue
            return com.music.bitchord.data.canvas.CanvasArtwork(
                url = hit.url, title = hit.title, artist = hit.artist, album = hit.album,
                source = com.music.bitchord.data.canvas.CanvasSource.PROVIDER,
            )
        }
        return null
    }

    suspend fun canvasSearchAlbum(name: String, credit: String?, preferredProviderId: String? = null): com.music.bitchord.data.canvas.CanvasArtwork? {
        for (provider in orderedCanvasProviders(preferredProviderId)) {
            val hit = runCatching { provider.searchAlbum(name, credit) }.getOrNull() ?: continue
            return com.music.bitchord.data.canvas.CanvasArtwork(
                url = hit.url, title = hit.title, artist = hit.artist, album = hit.album,
                source = com.music.bitchord.data.canvas.CanvasSource.PROVIDER,
            )
        }
        return null
    }

    fun toPendingSong(track: ExtensionTrack): Song = Song(
        videoId = com.music.bitchord.data.model.EXTERNAL_PENDING_PREFIX + track.id,
        title = track.title,
        artist = track.artist,
        thumbnailUrl = track.imageUrl,
    )
}
