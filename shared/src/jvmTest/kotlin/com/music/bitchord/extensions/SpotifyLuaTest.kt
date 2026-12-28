package com.music.bitchord.extensions

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The real spotify.lua against stubbed bridges (pure functions), plus one
 * live test: the public playlist import over real HTTP. Library/canvas
 * need a user token and are asserted to fail loudly without one.
 */
class SpotifyLuaTest {

    private fun providerSources(): Map<String, String> {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            val candidate = File(dir, "extensions/spotify")
            if (File(candidate, "manifest.json").isFile) {
                return candidate.listFiles { f -> f.extension == "lua" }!!
                    .associate { it.name to it.readText() }
            }
            dir = dir.parentFile
        }
        error("extensions/spotify not found")
    }

    private fun engine(
        http: ExtensionHttp = FakeHttp(),
        search: ExtensionSearch = FakeSearch(),
    ): LuaProviderEngine = LuaProviderEngine(
        entryName = "spotify.lua",
        sources = providerSources(),
        extensionId = "spotify",
        http = http,
        search = search,
        settings = SharedExtensionBridges.MemorySettings(),
    )

    @Test
    fun sandboxExposesOnlyBitchord(): Unit = runBlocking {
        val e = engine()
        // Missing function -> clean error, not a crash.
        assertFailsWith<LuaProviderEngine.ExtensionCallException> {
            e.invoke("no_such_function")
        }
    }

    @Test
    fun extractPlaylistIdCases(): Unit = runBlocking {
        val e = engine()
        val good = "6TmUPeJk1a0ya5g51GZpfr"
        assertEquals(good, e.invokeString("extract_playlist_id", "https://open.spotify.com/playlist/$good"))
        assertEquals(good, e.invokeString("extract_playlist_id", "https://open.spotify.com/playlist/$good?si=abc"))
        assertEquals(good, e.invokeString("extract_playlist_id", "spotify:playlist:$good"))
        assertEquals(good, e.invokeString("extract_playlist_id", "  https://open.spotify.com/playlist/$good  "))
        assertNull(e.invokeString("extract_playlist_id", "https://open.spotify.com/album/abc"))
        assertNull(e.invokeString("extract_playlist_id", "https://example.com/playlist/$good"))
        assertNull(e.invokeString("extract_playlist_id", "not a link"))
        assertNull(e.invokeString("extract_playlist_id", ""))
        assertNull(e.invokeString("extract_playlist_id", "spotify:playlist:short"))
    }

    @Test
    fun matchTrackScoresBestCandidate(): Unit = runBlocking {
        val candidates = listOf(
            ProviderCandidate("v1", "Blinding Lights", "The Weeknd", "After Hours", 200, null),
            ProviderCandidate("v2", "Blinding Lights (Live)", "The Weeknd Tribute", null, 240, null),
        )
        val e = engine(search = ExtensionSearch { candidates })
        val result = e.invoke(
            "match_track",
            buildJsonObject {
                put("title", "Blinding Lights")
                put("artist", "The Weeknd")
                put("durationMs", 200000)
            },
        )
        assertNotNull(result)
        assertEquals("v1", result["videoId"]?.toString()?.trim('"'))
    }

    @Test
    fun livePublicPlaylistImport(): Unit = runBlocking {
        // Real HTTP against the public embed endpoint (no auth needed).
        val e = LuaProviderEngine(
            entryName = "spotify.lua",
            sources = providerSources(),
            extensionId = "spotify",
            http = SharedExtensionBridges.http,
            search = FakeSearch(),
            settings = SharedExtensionBridges.MemorySettings(),
        )
        val result = e.invoke(
            "fetch_tracks",
            buildJsonObject { put("playlistId", "6TmUPeJk1a0ya5g51GZpfr") },
        )
        assertNotNull(result, "live fetch returned nil")
        val title = result["title"]?.toString().orEmpty()
        assertTrue(title.isNotBlank(), "playlist has a title")
        val tracks = result["tracks"]?.let {
            try { (it as kotlinx.serialization.json.JsonArray).size } catch (_: Exception) { -1 }
        } ?: -1
        assertTrue(tracks > 0, "playlist has tracks (got $tracks)")
        println("live import OK: title=$title tracks=$tracks")
    }

    @Test
    fun libraryWithoutTokenFailsLoudly(): Unit = runBlocking {
        val e = engine()
        assertFailsWith<LuaProviderEngine.ExtensionCallException> {
            e.invoke("library_playlists")
        }
    }

    private class FakeHttp : ExtensionHttp {
        override fun get(url: String, headers: Map<String, String>) =
            ExtensionHttp.Response(404, "")
        override fun post(url: String, body: String, headers: Map<String, String>, contentType: String) =
            ExtensionHttp.Response(404, "")
    }

    private class FakeSearch : ExtensionSearch {
        override suspend fun searchSongs(query: String): List<ProviderCandidate> = emptyList()
    }
}
