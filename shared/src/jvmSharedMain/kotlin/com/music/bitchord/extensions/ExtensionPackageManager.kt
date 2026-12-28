package com.music.bitchord.extensions

import com.music.bitchord.data.model.Song
import java.io.File

/**
 * Loads installed `.bit-extension` packages into the [ExtensionRegistry].
 *
 * The install directory holds the opaque packages (`<id>.bit-extension`);
 * sources are parsed fresh on every load, so updating is replacing one
 * file. [refresh] unregisters everything this manager installed and loads
 * again — call it at startup and after every install/uninstall. Packages
 * that fail verification are skipped with a report entry, never half
 * registered.
 */
class ExtensionPackageManager(
    private val installDir: File,
    private val http: ExtensionHttp,
    private val searchSongs: suspend (String) -> List<Song>,
    private val settings: ExtensionSettings,
    private val log: (tag: String, message: String) -> Unit = { _, _ -> },
) {
    data class Loaded(val manifest: ExtensionManifest, val adapters: LuaProviderAdapters)
    data class Report(val loaded: List<String>, val skipped: Map<String, String>)

    private val loaded = mutableMapOf<String, Loaded>()

    fun installDir(): File = installDir

    fun installedPackages(): List<File> =
        installDir.listFiles { file -> file.isFile && file.name.endsWith(".bit-extension") }
            ?.sortedBy { it.name }.orEmpty()

    @Synchronized
    fun refresh(): Report {
        for ((id, entry) in loaded) {
            ExtensionRegistry.unregister(id)
            log("extensions", "unloaded ${entry.manifest.name}")
        }
        loaded.clear()
        ExtensionHost.refresh()
        val ok = mutableListOf<String>()
        val skipped = mutableMapOf<String, String>()
        for (file in installedPackages()) {
            val id = file.nameWithoutExtension
            val openedResult = BitExtensionPackage.open(file.readBytes())
            if (openedResult.isFailure) {
                val reason = openedResult.exceptionOrNull()?.message ?: "unreadable package"
                skipped[id] = reason
                log("extensions", "skipped $id: $reason")
                continue
            }
            val opened = openedResult.getOrThrow()
            if (opened.manifest.id != id) {
                val reason = "manifest id '${opened.manifest.id}' does not match file name"
                skipped[id] = reason
                log("extensions", "skipped $id: $reason")
                continue
            }
            try {
                val engine = LuaProviderEngine(
                    entryName = opened.manifest.entry,
                    sources = opened.sources,
                    extensionId = opened.manifest.id,
                    http = http,
                    search = CandidateSearch(),
                    settings = settings,
                    log = log,
                )
                val adapters = LuaProviderAdapters(
                    manifest = opened.manifest,
                    engine = engine,
                    searchSongs = searchSongs,
                )
                adapters.library?.let { ExtensionRegistry.registerLibrary(it) }
                adapters.importer?.let { ExtensionRegistry.registerImporter(it) }
                adapters.canvas?.let { ExtensionRegistry.registerCanvasProvider(it) }
                loaded[id] = Loaded(opened.manifest, adapters)
                ok += id
                log("extensions", "loaded ${opened.manifest.name} ${opened.manifest.version}")
            } catch (e: Exception) {
                ExtensionRegistry.unregister(id)
                val reason = e.message ?: "load failed"
                skipped[id] = reason
                log("extensions", "skipped $id: $reason")
            }
        }
        ExtensionHost.refresh()
        return Report(ok, skipped)
    }

    fun loadedManifests(): List<ExtensionManifest> = loaded.values.map { it.manifest }

    private inner class CandidateSearch : ExtensionSearch {
        override suspend fun searchSongs(query: String): List<ProviderCandidate> =
            this@ExtensionPackageManager.searchSongs(query).map { song ->
                ProviderCandidate(
                    videoId = song.videoId,
                    title = song.title,
                    artist = song.artist,
                    album = song.albumName,
                    durationSec = song.durationText?.toDurationSec(),
                    imageUrl = song.thumbnailUrl,
                )
            }
    }

    private fun String.toDurationSec(): Int? {
        val parts = split(":").mapNotNull { it.toIntOrNull() }
        if (parts.isEmpty()) return null
        return parts.fold(0) { acc, part -> acc * 60 + part }
    }
}
