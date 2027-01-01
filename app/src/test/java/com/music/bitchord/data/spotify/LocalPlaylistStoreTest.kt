package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPlaylistStoreTest {

    @After
    fun tearDown() {
        LocalPlaylistStore.removeAutoSyncedPlaylist()
        LocalPlaylistStore.playlists.value
            .filterNot { LocalPlaylistStore.isAutoSyncedPlaylist(it.id) }
            .forEach { LocalPlaylistStore.deletePlaylist(it.id) }
    }

    @Test
    fun syncLocalPlaylist_upsertsAndDeduplicatesWithoutTouchingUserPlaylists() {
        val userPlaylist = LocalPlaylistStore.savePlaylist(
            title = "Roadtrip",
            songs = listOf(Song(videoId = "yt1", title = "Stream Track", artist = "Artist A", thumbnailUrl = null)),
        )
        val local1 = Song(
            videoId = "content://media/external/audio/media/1",
            title = "Lossless Track",
            artist = "Artist B",
            thumbnailUrl = null,
            localUri = "content://media/external/audio/media/1",
            localPath = "/Music/lossless.flac",
        )
        val local1Dup = local1.copy(title = "Lossless Track Dup")

        LocalPlaylistStore.syncLocalPlaylist("Synced Local Music", listOf(local1, local1Dup))

        val synced = LocalPlaylistStore.getPlaylist(LocalPlaylistStore.SYNCED_LOCAL_BROWSE_ID)
        assertNotNull(synced)
        assertEquals(1, synced!!.songs.size)
        assertEquals("/Music/lossless.flac", synced.songs.first().localPath)
        assertTrue(LocalPlaylistStore.isAutoSyncedPlaylist(synced.id))

        // Auto-synced playlist is protected from manual rename/delete.
        LocalPlaylistStore.renamePlaylist(synced.browseId, "Other")
        LocalPlaylistStore.deletePlaylist(synced.browseId)
        assertEquals("Synced Local Music", LocalPlaylistStore.getPlaylist(synced.id)?.title)

        // Turning off sync removes only the auto-synced playlist.
        LocalPlaylistStore.removeAutoSyncedPlaylist()
        assertNull(LocalPlaylistStore.getPlaylist(LocalPlaylistStore.SYNCED_LOCAL_ID))
        assertNotNull(LocalPlaylistStore.getPlaylist(userPlaylist.id))
    }

    @Test
    fun addSongs_supportsMixedLocalAndStreamingTracksWithDeduplication() {
        val streamSong = Song(videoId = "yt_abc", title = "Online Song", artist = "Band", thumbnailUrl = null)
        val localSong = Song(
            videoId = "content://media/external/audio/media/42",
            title = "Local FLAC",
            artist = "Band",
            thumbnailUrl = null,
            localUri = "content://media/external/audio/media/42",
            localPath = "/Music/track42.flac",
        )

        val playlist = LocalPlaylistStore.savePlaylist("Mixed Mix", listOf(streamSong))
        val firstAdd = LocalPlaylistStore.addSongs(listOf(playlist.id), listOf(localSong, streamSong))
        assertEquals(1, firstAdd.added)
        assertEquals(0, firstAdd.alreadyThere)

        val duplicateAdd = LocalPlaylistStore.addSongs(listOf(playlist.id), listOf(localSong))
        assertEquals(0, duplicateAdd.added)
        assertEquals(1, duplicateAdd.alreadyThere)

        val updated = LocalPlaylistStore.getPlaylist(playlist.id)!!
        assertEquals(2, updated.songs.size)
        assertFalse(LocalPlaylistStore.isAutoSyncedPlaylist(updated.id))
        assertEquals(
            "content://media/external/audio/media/42",
            updated.songs.last().localUri,
        )
    }
}
