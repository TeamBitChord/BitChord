package com.music.bitchord

import com.music.bitchord.data.OfflinePlaylists
import com.music.bitchord.data.model.Song
import com.music.bitchord.download.Downloads
import com.music.bitchord.download.SavedSongMetadata
import com.music.bitchord.download.backfillExplicitMetadata
import com.music.bitchord.playback.AudioCache
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Offline explicit-content metadata persistence across Downloads, Cached songs
 * and Offline Playlists (#2678).
 */
class OfflineExplicitMetadataTest {

    private val createdPlaylists = mutableListOf<String>()

    @After
    fun tearDown() {
        createdPlaylists.forEach(OfflinePlaylists::delete)
        createdPlaylists.clear()
    }

    @Test
    fun `saved download metadata round-trips explicit flag and restores it onto Song`() {
        val explicit = SavedSongMetadata(
            videoId = "v1",
            title = "Track One",
            artist = "Artist",
            uri = "file:///music/v1.flac",
            isExplicit = true,
        )
        val clean = SavedSongMetadata(
            videoId = "v2",
            title = "Track Two",
            artist = "Artist",
            uri = "file:///music/v2.flac",
            isExplicit = false,
        )

        val decodedExplicit = Json.decodeFromString<SavedSongMetadata>(Json.encodeToString(explicit))
        val decodedClean = Json.decodeFromString<SavedSongMetadata>(Json.encodeToString(clean))

        assertEquals(true, decodedExplicit.isExplicit)
        assertEquals(true, decodedExplicit.toSong().isExplicit)
        assertEquals(false, decodedClean.isExplicit)
        assertEquals(false, decodedClean.toSong().isExplicit)
    }

    @Test
    fun `legacy download metadata without explicit field still decodes cleanly`() {
        val legacy = Json.decodeFromString<SavedSongMetadata>(
            """{"videoId":"abc","title":"Song","artist":"Artist","uri":"file:///song.webm"}""",
        )

        assertNull(legacy.isExplicit)
        assertNull(legacy.toSong().isExplicit)
    }

    @Test
    fun `backfill populates legacy downloads across shared-file aliases without overwriting known state`() {
        val existing = mapOf(
            "videoId" to SavedSongMetadata(
                videoId = "videoId",
                title = "Video",
                artist = "Artist",
                uri = "file:///music/shared.flac",
                isExplicit = null,
            ),
            "audioId" to SavedSongMetadata(
                videoId = "audioId",
                title = "Audio",
                artist = "Artist",
                uri = "file:///music/shared.flac",
                isExplicit = null,
            ),
            "alreadyKnown" to SavedSongMetadata(
                videoId = "alreadyKnown",
                title = "Known",
                artist = "Artist",
                uri = "file:///music/known.flac",
                isExplicit = false,
            ),
        )

        val updated = backfillExplicitMetadata(
            current = existing,
            songs = listOf(
                Song(videoId = "audioId", title = "Audio", artist = "Artist", thumbnailUrl = null, isExplicit = true),
                Song(videoId = "alreadyKnown", title = "Known", artist = "Artist", thumbnailUrl = null, isExplicit = true),
            ),
        )!!

        assertEquals(true, updated.getValue("videoId").isExplicit)
        assertEquals(true, updated.getValue("audioId").isExplicit)
        assertEquals(false, updated.getValue("alreadyKnown").isExplicit)

        // Running again once already known is a no-op.
        assertNull(
            backfillExplicitMetadata(
                current = updated,
                songs = listOf(
                    Song(videoId = "audioId", title = "Audio", artist = "Artist", thumbnailUrl = null, isExplicit = true),
                ),
            ),
        )
    }

    @Test
    fun `savedExplicitByUri maps only downloads with a known explicit flag`() {
        val metadata = mapOf(
            "a" to SavedSongMetadata("a", "A", "X", uri = "content://media/external/audio/media/1", isExplicit = true),
            "b" to SavedSongMetadata("b", "B", "X", uri = "content://media/external/audio/media/2", isExplicit = false),
            "c" to SavedSongMetadata("c", "C", "X", uri = "content://media/external/audio/media/3", isExplicit = null),
        )

        assertEquals(
            mapOf(
                "content://media/external/audio/media/1" to true,
                "content://media/external/audio/media/2" to false,
            ),
            Downloads.savedExplicitByUri(metadata),
        )
    }

    @Test
    fun `cached song explicit flag parser decodes 1 and 0 and ignores absent values`() {
        assertEquals(true, AudioCache.parseExplicitFlag("1"))
        assertEquals(false, AudioCache.parseExplicitFlag("0"))
        assertNull(AudioCache.parseExplicitFlag(null))
        assertNull(AudioCache.parseExplicitFlag(""))
        assertNull(AudioCache.parseExplicitFlag("unknown"))
    }

    @Test
    fun `offline playlists preserve explicit flag when storing tracks`() {
        val explicitSong = Song(
            videoId = "e1",
            title = "Explicit",
            artist = "Artist",
            thumbnailUrl = null,
            localUri = "file:///music/e1.flac",
            isExplicit = true,
        )
        val cleanSong = Song(
            videoId = "c1",
            title = "Clean",
            artist = "Artist",
            thumbnailUrl = null,
            localUri = "file:///music/c1.flac",
            isExplicit = false,
        )
        val unknownSong = Song(
            videoId = "u1",
            title = "Unknown",
            artist = "Artist",
            thumbnailUrl = null,
            localUri = "file:///music/u1.flac",
            isExplicit = null,
        )

        val playlist = OfflinePlaylists.create("Offline Mix", listOf(explicitSong, cleanSong, unknownSong))
        createdPlaylists += playlist.browseId

        assertEquals(listOf(true, false, null), playlist.songs.map { it.isExplicit })
    }
}
