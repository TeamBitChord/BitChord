package com.music.bitchord.extensions

import com.music.bitchord.data.model.Song

/**
 * How BitChord talks to an out-of-tree music provider without shipping that
 * provider in core.
 *
 * Core owns: library navigation, playback, local playlists, canvas shell.
 * An extension owns: auth, provider API calls, import/match logic, its own
 * screens. Core discovers extensions through [ExtensionRegistry] only — it
 * never imports a provider package directly.
 */

data class ExtensionPlaylist(
    val id: String,
    val name: String,
    val owner: String?,
    val imageUrl: String?,
)

data class ExtensionTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Int,
    val imageUrl: String?,
)

/** A page id in the detail stack: `ext:<providerId>:<playlistId>`. */
const val EXTERNAL_PAGE_PREFIX = "ext:"

/** An installed library source, e.g. providerId="provider". */
interface LibraryExtension {
    val providerId: String
    val displayName: String
    suspend fun playlists(): List<ExtensionPlaylist>
    suspend fun tracks(playlistId: String, onPage: (List<ExtensionTrack>) -> Unit = {}): List<ExtensionTrack>
    suspend fun cover(playlistId: String): String?
}

/** Turns a provider link into playable songs. */
interface PlaylistImportExtension {
    val providerId: String
    /** Returns a provider playlist id when [input] is one of its links, else null. */
    fun extractPlaylistId(input: String): String?
    suspend fun fetchTracks(playlistId: String): Pair<String, List<ExtensionTrack>>
    suspend fun matchTrack(track: ExtensionTrack): Song?
    suspend fun resolveToSongs(
        tracks: List<ExtensionTrack>,
        language: String? = null,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): Pair<List<Song>, List<ExtensionTrack>>
}

/** An animated-artwork provider that can sit behind the canvas shell. */
data class ExtensionCanvas(
    val url: String,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
)

/** An animated-artwork provider that can sit behind the canvas shell. */
interface CanvasProviderExtension {
    val providerId: String
    suspend fun search(title: String, artist: String, album: String?): ExtensionCanvas?
    suspend fun searchAlbum(name: String, credit: String?): ExtensionCanvas?
}

/**
 * Process-wide registry. The app wires it at startup; extensions register
 * themselves (manually, via a build flavour, or via a future plugin APK).
 * Until one registers, every query reports "no provider installed".
 */
object ExtensionRegistry {
    private val libraries = mutableMapOf<String, LibraryExtension>()
    private val importers = mutableMapOf<String, PlaylistImportExtension>()
    private val canvasProviders = mutableMapOf<String, CanvasProviderExtension>()

    fun registerLibrary(ext: LibraryExtension) { libraries[ext.providerId] = ext }
    fun registerImporter(ext: PlaylistImportExtension) { importers[ext.providerId] = ext }
    fun registerCanvasProvider(ext: CanvasProviderExtension) { canvasProviders[ext.providerId] = ext }

    fun unregister(providerId: String) {
        libraries.remove(providerId)
        importers.remove(providerId)
        canvasProviders.remove(providerId)
    }

    fun clear() {
        libraries.clear(); importers.clear(); canvasProviders.clear()
    }

    fun libraries(): List<LibraryExtension> = libraries.values.toList()
    fun library(providerId: String): LibraryExtension? = libraries[providerId]
    fun importer(providerId: String): PlaylistImportExtension? = importers[providerId]
    fun importerForLink(input: String): Pair<PlaylistImportExtension, String>? {
        for (ext in importers.values) {
            val id = runCatching { ext.extractPlaylistId(input) }.getOrNull()
            if (id != null) return ext to id
        }
        return null
    }
    fun canvasProviders(): List<CanvasProviderExtension> = canvasProviders.values.toList()
    fun hasAny(): Boolean = libraries.isNotEmpty() || importers.isNotEmpty()
}
