package com.music.bitchord

import com.music.bitchord.data.LocalGroup
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.screens.LocalFolderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFolderStateTest {

    @Test
    fun deselectingOneGroupKeepsTheOtherGroupsSharedTracks() {
        val state = LocalFolderState()
        val shared = song("shared")
        val albumOnly = song("album-only")
        val playlistOnly = song("playlist-only")
        val album = group("album", shared, albumOnly)
        val playlist = group("playlist", shared, playlistOnly)

        state.select(album)
        state.toggle(playlist)
        assertEquals(3, state.selectedIds.size)

        state.toggle(album)

        assertEquals(setOf(playlist.browseId), state.selectedGroups)
        assertEquals(setOf(shared.videoId, playlistOnly.videoId), state.selectedIds)
    }

    @Test
    fun sharedOnlyGroupsStayInSelectionModeUntilTheLastGroupIsDeselected() {
        val state = LocalFolderState()
        val shared = song("shared")
        val first = group("first", shared)
        val second = group("second", shared)

        state.select(first)
        state.toggle(second)
        state.toggle(first)

        assertTrue(state.selecting)
        assertEquals(setOf(shared.videoId), state.selectedIds)

        state.toggle(second)

        assertFalse(state.selecting)
        assertTrue(state.selectedGroups.isEmpty())
    }

    @Test
    fun deselectingAGroupRemovesOnlyItsTracks() {
        val state = LocalFolderState()
        val group = group("album", song("album-only"))
        val independent = song("independent")

        state.select(independent)
        state.select(group)
        state.toggle(group)

        assertEquals(setOf(independent.videoId), state.selectedIds)
        assertTrue(state.selectedGroups.isEmpty())
    }

    @Test
    fun deselectingAGroupDoesNotReselectAManuallyDeselectedTrack() {
        val state = LocalFolderState()
        val shared = song("shared")
        val playlistOnly = song("playlist-only")
        val album = group("album", shared, song("album-only"))
        val playlist = group("playlist", shared, playlistOnly)

        state.select(album)
        state.toggle(playlist)
        state.toggle(shared)
        state.toggle(album)

        assertEquals(setOf(playlist.browseId), state.selectedGroups)
        assertEquals(setOf(playlistOnly.videoId), state.selectedIds)
    }

    private fun song(id: String) = Song(videoId = id, title = id, artist = "Artist", thumbnailUrl = null)

    private fun group(id: String, vararg songs: Song) = LocalGroup(
        browseId = id,
        title = id,
        subtitle = "",
        thumbnailUrl = null,
        type = BrowseType.PLAYLIST,
        songs = songs.toList(),
    )
}
