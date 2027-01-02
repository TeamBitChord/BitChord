package com.music.bitchord.data

import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.WatchTarget

/**
 * Bridge from `shared` data helpers ([SongInfoRepository], [TopPicks]) to the
 * active catalog implementation in `app` ([SpotifyRepository]).
 */
interface CatalogBridge {
    suspend fun songInfo(song: Song): SongInfo? = null
    suspend fun trackLinks(videoId: String): Result<Song>
    suspend fun recentHistory(): Result<List<Song>>
    suspend fun artistLanding(browseId: String): Result<ArtistPage>
    suspend fun watchQueue(target: WatchTarget): Result<List<Song>>
    suspend fun mixedForYou(): Result<List<ShelfItem>>
    suspend fun moodGenreShelves(browseId: String, params: String?): Result<List<HomeShelf>>
    suspend fun playlistAsAudio(playlistId: String): Result<List<Song>>
    suspend fun browseSongs(browseId: String): Result<List<Song>>

    companion object {
        @Volatile
        var impl: CatalogBridge? = null
    }
}
