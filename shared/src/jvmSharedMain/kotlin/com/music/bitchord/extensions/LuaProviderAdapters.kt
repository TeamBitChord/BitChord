package com.music.bitchord.extensions

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The registry interfaces ([LibraryExtension], [PlaylistImportExtension],
 * [CanvasProviderExtension]) implemented by one loaded Lua module.
 *
 * Call convention per function (tables in, tables out):
 * - `extract_playlist_id(input: string) -> id: string | nil`
 * - `fetch_tracks(id: string) -> {title, description, thumbnail, tracks:[{title,artist,album,durationMs,image}]} | nil`
 * - `match_track({title,artist,album,durationMs}) -> {videoId,...} | nil`
 * - `library_playlists() -> [{id,name,owner,image}]`
 * - `library_tracks(id) -> [{id,title,artist,album,durationMs,image}]`
 * - `library_cover(id) -> url: string | nil`
 * - `canvas_search({title,artist,album}) -> {url,...} | nil`
 * - `canvas_search_album({name,credit}) -> {url,...} | nil`
 *
 * Matching keeps the proven shape of the old in-tree importer: bounded
 * concurrency, per-track fallback to missing, progress callbacks.
 */
class LuaProviderAdapters(
    val manifest: ExtensionManifest,
    private val engine: LuaProviderEngine,
    private val searchSongs: suspend (String) -> List<Song>,
) {
    private val providerId: String get() = manifest.id

    val library: LibraryExtension? =
        if (manifest.capabilities.contains("library")) LuaLibrary() else null
    val importer: PlaylistImportExtension? =
        if (manifest.capabilities.contains("import")) LuaImporter() else null
    val canvas: CanvasProviderExtension? =
        if (manifest.capabilities.contains("canvas")) LuaCanvas() else null

    private inner class LuaLibrary : LibraryExtension {
        override val providerId: String get() = this@LuaProviderAdapters.providerId
        override val displayName: String get() = manifest.name

        override suspend fun playlists(): List<ExtensionPlaylist> {
            val result = engine.invoke("library_playlists")
                ?: error("provider library failed")
            return result["items"]?.jsonArray.orEmpty().map { it.jsonObject.toPlaylist() }
        }

        override suspend fun tracks(
            playlistId: String,
            onPage: (List<ExtensionTrack>) -> Unit,
        ): List<ExtensionTrack> {
            val result = engine.invoke(
                "library_tracks",
                buildJsonObject { put("playlistId", playlistId) },
            ) ?: error("provider library failed")
            val tracks = result["items"]?.jsonArray.orEmpty().map { it.jsonObject.toTrack() }
            onPage(tracks)
            return tracks
        }

        override suspend fun cover(playlistId: String): String? =
            engine.invokeString("library_cover", playlistId)
    }

    private inner class LuaImporter : PlaylistImportExtension {
        override val providerId: String get() = this@LuaProviderAdapters.providerId

        override fun extractPlaylistId(input: String): String? =
            // Sync interface, IO work: blocking here is brief (pure parsing,
            // no network) and never touches the caller's thread.
            runCatching {
                runBlocking(Dispatchers.IO) { engine.invokeString("extract_playlist_id", input) }
            }.getOrNull()

        override suspend fun fetchTracks(playlistId: String): Pair<String, List<ExtensionTrack>> {
            val result = engine.invoke(
                "fetch_tracks",
                buildJsonObject { put("playlistId", playlistId) },
            ) ?: error("provider fetch failed")
            val title = result["title"]?.jsonPrimitive?.contentOrNull ?: "Imported playlist"
            val tracks = result["tracks"]?.jsonArray.orEmpty().map { it.jsonObject.toTrack() }
            return title to tracks
        }

        override suspend fun matchTrack(track: ExtensionTrack): Song? {
            val result = engine.invoke("match_track", track.toJson())
                ?: return null
            val videoId = result["videoId"]?.jsonPrimitive?.contentOrNull ?: return null
            // Resolve against a fresh search so the returned Song is complete.
            val query = listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" ")
            return searchSongs(query).firstOrNull { it.videoId == videoId }
        }

        override suspend fun resolveToSongs(
            tracks: List<ExtensionTrack>,
            language: String?,
            onProgress: (completed: Int, total: Int) -> Unit,
        ): Pair<List<Song>, List<ExtensionTrack>> = coroutineScope {
            val total = tracks.size
            var completed = 0
            val semaphore = Semaphore(4)
            val deferred = tracks.map { track ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val query = listOfNotNull(
                            "${track.title} ${track.artist}".trim().takeIf { it.isNotEmpty() },
                            language?.trim()?.takeIf {
                                it.isNotEmpty() && !it.equals("No Preference", ignoreCase = true)
                            },
                        ).joinToString(" ")
                        val candidates = searchSongs(query)
                        val langOk = candidates.filter { candidate ->
                            language == null || matchLanguage(candidate, language)
                        }
                        val best = matchTrack(track)
                            ?: langOk.firstOrNull()
                            ?: candidates.firstOrNull()
                        synchronized(this@coroutineScope) {
                            completed++
                            onProgress(completed, total)
                        }
                        if (best != null) best to null
                        else null to track
                    }
                }
            }
            val results = deferred.awaitAll()
            results.mapNotNull { it.first } to results.mapNotNull { it.second }
        }

        private fun matchLanguage(song: Song, language: String): Boolean {
            val meta = "${song.title} ${song.artist} ${song.albumName.orEmpty()}".lowercase()
            return !meta.contains("${language.lowercase()} version") &&
                !meta.contains("(${language.lowercase()})")
        }
    }

    private inner class LuaCanvas : CanvasProviderExtension {
        override val providerId: String get() = this@LuaProviderAdapters.providerId

        override suspend fun search(title: String, artist: String, album: String?): ExtensionCanvas? {
            val result = engine.invoke(
                "canvas_search",
                buildJsonObject {
                    put("title", title)
                    put("artist", artist)
                    album?.let { put("album", it) }
                },
            ) ?: return null
            return result.toCanvas()
        }

        override suspend fun searchAlbum(name: String, credit: String?): ExtensionCanvas? {
            val result = engine.invoke(
                "canvas_search_album",
                buildJsonObject {
                    put("name", name)
                    credit?.let { put("credit", it) }
                },
            ) ?: return null
            return result.toCanvas()
        }
    }

    private fun JsonObject.toTrack() = ExtensionTrack(
        id = get("id")?.jsonPrimitive?.contentOrNull.orEmpty(),
        title = get("title")?.jsonPrimitive?.contentOrNull.orEmpty(),
        artist = get("artist")?.jsonPrimitive?.contentOrNull.orEmpty(),
        album = get("album")?.jsonPrimitive?.contentOrNull,
        durationMs = get("durationMs")?.jsonPrimitive?.intOrNull ?: 0,
        imageUrl = get("image")?.jsonPrimitive?.contentOrNull
            ?: get("imageUrl")?.jsonPrimitive?.contentOrNull,
    )

    private fun JsonObject.toPlaylist() = ExtensionPlaylist(
        id = get("id")?.jsonPrimitive?.contentOrNull.orEmpty(),
        name = get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
        owner = get("owner")?.jsonPrimitive?.contentOrNull,
        imageUrl = get("image")?.jsonPrimitive?.contentOrNull
            ?: get("imageUrl")?.jsonPrimitive?.contentOrNull,
    )

    private fun JsonObject.toCanvas(): ExtensionCanvas? {
        val url = get("url")?.jsonPrimitive?.contentOrNull ?: return null
        return ExtensionCanvas(
            url = url,
            title = get("title")?.jsonPrimitive?.contentOrNull,
            artist = get("artist")?.jsonPrimitive?.contentOrNull,
            album = get("album")?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun ExtensionTrack.toJson() = buildJsonObject {
        put("title", title)
        put("artist", artist)
        album?.let { put("album", it) }
        put("durationMs", durationMs)
        imageUrl?.let { put("image", it) }
    }
}
