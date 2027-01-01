/*
 * Copyright (C) 2026 BitChord Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.music.bitchord.data.spotify

import app.myspoti.api.Album
import app.myspoti.api.Artist
import app.myspoti.api.Device
import app.myspoti.api.HomeFilter
import app.myspoti.api.LibraryFilter
import app.myspoti.api.LibrarySort
import app.myspoti.api.MediaKind
import app.myspoti.api.Playlist
import app.myspoti.api.Track
import app.myspoti.api.canonicalUri
import app.myspoti.host.android.MyspotiRuntime
import com.music.bitchord.data.SongCredit
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeChip
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SongMenu
import com.music.bitchord.data.model.SubscriptionState
import com.music.bitchord.data.model.UserPlaylist
import com.music.bitchord.data.model.LikeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Spotify data repository backed by `:api-spotify` ([MyspotiRuntime.spotify]).
 *
 * Keeps BitChord's UI models ([Song], [ShelfItem], [HomeShelf], [ArtistPage], [LibraryPage])
 * so existing screens work 1:1. `videoId` holds `spotify:track:...` URIs and `browseId` holds
 * album/artist/playlist/collection URIs.
 */
object SpotifyRepository {

    const val LIKED_SONGS_URI = "spotify:collection:tracks"
    const val LIKED_MUSIC = LIKED_SONGS_URI
    const val PLAYLISTS_SHELF = "Playlists"
    const val RECENT_TITLE = "Recently played"
    val HOME_SUPPLEMENT_BROWSE_IDS: List<String> = emptyList()

    private val api get() = MyspotiRuntime.spotify

    val ready: StateFlow<Boolean> get() = api.ready
    val devices: StateFlow<List<Device>> get() = api.devices.devices

    private inline fun <T> runCatchingApi(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private suspend fun <T> call(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        runCatchingApi { block() }
    }

    // ---- Mappers ----

    private fun formatDuration(ms: Long): String? {
        if (ms <= 0L) return null
        val totalSec = ms / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    fun Track.toSong(setUid: String? = uid): Song = Song(
        videoId = uri,
        title = name,
        artist = artists.joinToString(", ") { it.name },
        thumbnailUrl = album?.images?.firstOrNull()?.url,
        durationText = formatDuration(durationMs),
        artistId = artists.firstOrNull()?.uri,
        artists = artists.map { ArtistRef(name = it.name, browseId = it.uri) },
        albumId = album?.uri,
        albumName = album?.name,
        setVideoId = setUid,
    )

    private fun Album.toBrowseItem() = BrowseItem(
        browseId = uri,
        title = name,
        subtitle = artists.joinToString(", ") { it.name },
        thumbnailUrl = images.firstOrNull()?.url,
        type = BrowseType.ALBUM,
    )

    private fun Artist.toBrowseItem() = BrowseItem(
        browseId = uri,
        title = name,
        subtitle = "Artist",
        thumbnailUrl = images.firstOrNull()?.url,
        type = BrowseType.ARTIST,
    )

    private fun Playlist.toBrowseItem() = BrowseItem(
        browseId = canonicalUri(uri),
        title = name,
        subtitle = owner.orEmpty(),
        thumbnailUrl = images.firstOrNull()?.url,
        type = BrowseType.PLAYLIST,
    )

    private fun app.myspoti.api.MediaCard.toShelfItem(): ShelfItem {
        val isTrack = kind == MediaKind.TRACK || uri.startsWith("spotify:track:")
        return ShelfItem(
            title = title,
            subtitle = subtitle.orEmpty(),
            thumbnailUrl = images.firstOrNull()?.url,
            videoId = if (isTrack) uri else null,
            browseId = if (isTrack) null else canonicalUri(uri),
        )
    }

    private fun app.myspoti.api.Shelf.toHomeShelf(): HomeShelf {
        val mapped = items.map { it.toShelfItem() }
        return HomeShelf(
            title = title.orEmpty(),
            items = mapped,
            moreBrowseId = uri,
            layout = if (mapped.firstOrNull()?.videoId != null) ShelfLayout.LIST else ShelfLayout.CARDS,
        )
    }

    // ---- Home & Explore ----

    suspend fun home(chipParams: String? = null): Result<HomeFeed> = call {
        val feed = if (chipParams.isNullOrBlank()) {
            api.home.feed(HomeFilter.ALL)
        } else {
            api.home.feed(chipParams)
        }
        val chips = feed.chips.map { HomeChip(title = it.label, params = it.id) }
        val shelves = feed.shelves.map { it.toHomeShelf() }.filter { it.items.isNotEmpty() }
        HomeFeed(shelves = shelves, continuation = null, chips = chips)
    }

    suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = call {
        val recents = api.recents.recentEntries(limit = 20).items
        if (recents.isEmpty()) return@call null
        val items = recents.map { entry ->
            val item = entry.item
            val isTrack = item.kind == MediaKind.TRACK || item.uri.startsWith("spotify:track:")
            ShelfItem(
                title = item.title,
                subtitle = item.subtitle.orEmpty(),
                thumbnailUrl = item.images.firstOrNull()?.url,
                videoId = if (isTrack) item.uri else null,
                browseId = if (isTrack) null else canonicalUri(item.uri),
            )
        }
        HomeShelf(title = "Recently played", items = items, layout = ShelfLayout.CARDS)
    }

    suspend fun moodAndGenres(): Result<List<MoodGenreSection>> = call {
        val cats = api.home.categories()
        val items = cats.map { cat ->
            MoodGenre(
                title = cat.title,
                browseId = cat.uri,
                params = null,
                thumbnailUrl = cat.images.firstOrNull()?.url,
                stripeColor = cat.color?.removePrefix("#")?.toLongOrNull(16)?.let { 0xFF000000L or it },
            )
        }
        if (items.isEmpty()) emptyList() else listOf(MoodGenreSection(title = "Browse categories", items = items))
    }

    suspend fun moodGenreShelves(browseId: String, params: String? = null): Result<List<HomeShelf>> = call {
        api.home.category(browseId).shelves.map { it.toHomeShelf() }.filter { it.items.isNotEmpty() }
    }

    // ---- Search ----

    suspend fun search(query: String, filter: SearchFilter): Result<List<SearchResult>> =
        searchPage(query, filter).map { it.rows }

    suspend fun searchPage(query: String, filter: SearchFilter, anonymous: Boolean = false): Result<YtMusicRepository.SearchPage> = call {
        when (filter) {
            SearchFilter.ALL -> {
                val res = api.search.all(query)
                val rows = buildList {
                    res.tracks.items.firstOrNull()?.let { add(SearchResult.TopTrack(it.toSong())) }
                    res.tracks.items.drop(1).forEach { add(SearchResult.Track(it.toSong())) }
                    res.artists.items.forEach { add(SearchResult.Browse(it.toBrowseItem())) }
                    res.albums.items.forEach { add(SearchResult.Browse(it.toBrowseItem())) }
                    res.playlists.items.forEach { add(SearchResult.Browse(it.toBrowseItem())) }
                }
                YtMusicRepository.SearchPage(rows = rows, continuation = null)
            }
            SearchFilter.SONGS -> {
                val page = api.search.tracks(query, offset = 0, limit = 30)
                val next = page.nextOffset?.let { "offset:$it" }
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Track(it.toSong()) }, next)
            }
            SearchFilter.ALBUMS -> {
                val page = api.search.albums(query, offset = 0, limit = 30)
                val next = page.nextOffset?.let { "offset:$it" }
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Browse(it.toBrowseItem()) }, next)
            }
            SearchFilter.ARTISTS -> {
                val page = api.search.artists(query, offset = 0, limit = 30)
                val next = page.nextOffset?.let { "offset:$it" }
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Browse(it.toBrowseItem()) }, next)
            }
            SearchFilter.PLAYLISTS -> {
                val page = api.search.playlists(query, offset = 0, limit = 30)
                val next = page.nextOffset?.let { "offset:$it" }
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Browse(it.toBrowseItem()) }, next)
            }
            SearchFilter.VIDEOS -> YtMusicRepository.SearchPage(emptyList(), null)
            SearchFilter.LIBRARY -> {
                val items = api.library.items(limit = 50).items
                    .filter { it.name.contains(query, ignoreCase = true) }
                    .map { lib ->
                        val type = when (lib.kind) {
                            MediaKind.ALBUM -> BrowseType.ALBUM
                            MediaKind.ARTIST -> BrowseType.ARTIST
                            MediaKind.PLAYLIST -> BrowseType.PLAYLIST
                            else -> BrowseType.OTHER
                        }
                        SearchResult.Browse(
                            BrowseItem(
                                browseId = canonicalUri(lib.uri),
                                title = lib.name,
                                subtitle = lib.subtitle.orEmpty(),
                                thumbnailUrl = lib.images.firstOrNull()?.url,
                                type = type,
                            ),
                        )
                    }
                YtMusicRepository.SearchPage(items, null)
            }
        }
    }

    suspend fun searchContinuation(query: String, token: String, filter: SearchFilter): Result<YtMusicRepository.SearchPage> = call {
        val offset = token.removePrefix("offset:").toIntOrNull() ?: 0
        when (filter) {
            SearchFilter.SONGS -> {
                val page = api.search.tracks(query, offset = offset, limit = 30)
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Track(it.toSong()) }, page.nextOffset?.let { "offset:$it" })
            }
            SearchFilter.ALBUMS -> {
                val page = api.search.albums(query, offset = offset, limit = 30)
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Browse(it.toBrowseItem()) }, page.nextOffset?.let { "offset:$it" })
            }
            SearchFilter.ARTISTS -> {
                val page = api.search.artists(query, offset = offset, limit = 30)
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Browse(it.toBrowseItem()) }, page.nextOffset?.let { "offset:$it" })
            }
            SearchFilter.PLAYLISTS -> {
                val page = api.search.playlists(query, offset = offset, limit = 30)
                YtMusicRepository.SearchPage(page.items.map { SearchResult.Browse(it.toBrowseItem()) }, page.nextOffset?.let { "offset:$it" })
            }
            else -> YtMusicRepository.SearchPage(emptyList(), null)
        }
    }

    suspend fun searchSuggestions(input: String): Result<List<String>> = call {
        api.search.suggestions(input)
    }

    // ---- Account & Library ----

    suspend fun account(): Result<Account> = call {
        val me = api.users.me()
        Account(
            name = me.name,
            email = me.username,
            thumbnailUrl = me.images.firstOrNull()?.url,
        )
    }

    suspend fun library(): Result<LibraryPage> = call {
        val likedPage = api.library.likedTracks(offset = 0, limit = 50)
        val likedSongs = likedPage.items.map { it.track.toSong() }
        val likedCont = likedPage.nextOffset?.let { "offset:$it" }

        val playlists = api.library.items(filter = LibraryFilter.PLAYLISTS, sort = LibrarySort.RECENTS, limit = 50).items
            .map { ShelfItem(it.name, it.subtitle.orEmpty(), it.images.firstOrNull()?.url, null, canonicalUri(it.uri)) }
        val albums = api.library.items(filter = LibraryFilter.ALBUMS, sort = LibrarySort.RECENTS, limit = 50).items
            .map { ShelfItem(it.name, it.subtitle.orEmpty(), it.images.firstOrNull()?.url, null, it.uri) }
        val artists = api.library.items(filter = LibraryFilter.ARTISTS, sort = LibrarySort.RECENTS, limit = 50).items
            .map { ShelfItem(it.name, it.subtitle.orEmpty(), it.images.firstOrNull()?.url, null, it.uri) }

        val shelves = buildList {
            if (playlists.isNotEmpty()) add(HomeShelf(PLAYLISTS_SHELF, playlists))
            if (albums.isNotEmpty()) add(HomeShelf("Albums", albums))
            if (artists.isNotEmpty()) add(HomeShelf("Artists", artists))
        }
        LibraryPage(
            likedSongs = likedSongs,
            librarySongs = emptyList(),
            shelves = shelves,
            likedContinuation = likedCont,
        )
    }

    suspend fun history(): Result<List<Song>> = call {
        api.recents.recentEntries(limit = 50).items
            .filter { it.item.kind == MediaKind.TRACK || it.item.uri.startsWith("spotify:track:") }
            .map { entry ->
                val i = entry.item
                Song(
                    videoId = i.uri,
                    title = i.title,
                    artist = i.subtitle.orEmpty(),
                    thumbnailUrl = i.images.firstOrNull()?.url,
                    durationText = formatDuration(i.durationMs),
                )
            }
    }

    // ---- Catalog, Album, Playlist, Artist ----

    suspend fun browseSongs(browseId: String): Result<YtMusicRepository.SongPage> = call {
        val uri = canonicalUri(browseId)
        when {
            uri == LIKED_SONGS_URI -> {
                val page = api.library.likedTracks(offset = 0, limit = 50)
                YtMusicRepository.SongPage(
                    songs = page.items.map { it.track.toSong() },
                    continuation = page.nextOffset?.let { "liked:$it" },
                    library = LibraryState(uri, saved = true),
                )
            }
            uri.startsWith("spotify:album:") -> {
                val tracks = api.catalog.albumTracks(uri, offset = 0, limit = 50)
                val saved = runCatching { api.library.contains(listOf(uri)).firstOrNull() }.getOrNull()
                YtMusicRepository.SongPage(
                    songs = tracks.items.map { it.toSong() },
                    continuation = tracks.nextOffset?.let { "album:$uri:$it" },
                    library = saved?.let { LibraryState(uri, it) },
                )
            }
            uri.startsWith("spotify:playlist:") -> {
                val tracks = api.playlists.tracks(uri, offset = 0, limit = 100)
                val saved = runCatching { api.library.contains(listOf(uri)).firstOrNull() }.getOrNull()
                val recommended = runCatching { api.playlists.recommended(uri, limit = 10) }.getOrDefault(emptyList())
                YtMusicRepository.SongPage(
                    songs = tracks.items.map { it.toSong() },
                    continuation = tracks.nextOffset?.let { "playlist:$uri:$it" },
                    suggested = recommended.map { it.toSong() },
                    library = saved?.let { LibraryState(uri, it) },
                )
            }
            else -> YtMusicRepository.SongPage(emptyList(), null)
        }
    }

    suspend fun moreSongs(token: String): Result<YtMusicRepository.SongPage> = call {
        when {
            token.startsWith("liked:") -> {
                val offset = token.removePrefix("liked:").toIntOrNull() ?: 0
                val page = api.library.likedTracks(offset = offset, limit = 50)
                YtMusicRepository.SongPage(page.items.map { it.track.toSong() }, page.nextOffset?.let { "liked:$it" })
            }
            token.startsWith("album:") -> {
                val rest = token.removePrefix("album:")
                val idx = rest.lastIndexOf(':')
                val uri = rest.substring(0, idx)
                val offset = rest.substring(idx + 1).toIntOrNull() ?: 0
                val page = api.catalog.albumTracks(uri, offset = offset, limit = 50)
                YtMusicRepository.SongPage(page.items.map { it.toSong() }, page.nextOffset?.let { "album:$uri:$it" })
            }
            token.startsWith("playlist:") -> {
                val rest = token.removePrefix("playlist:")
                val idx = rest.lastIndexOf(':')
                val uri = rest.substring(0, idx)
                val offset = rest.substring(idx + 1).toIntOrNull() ?: 0
                val page = api.playlists.tracks(uri, offset = offset, limit = 100)
                YtMusicRepository.SongPage(page.items.map { it.toSong() }, page.nextOffset?.let { "playlist:$uri:$it" })
            }
            else -> YtMusicRepository.SongPage(emptyList(), null)
        }
    }

    suspend fun allSongs(browseId: String): Result<List<Song>> = call {
        val uri = canonicalUri(browseId)
        when {
            uri == LIKED_SONGS_URI -> {
                val all = mutableListOf<Song>()
                var offset = 0
                while (true) {
                    val p = api.library.likedTracks(offset = offset, limit = 50)
                    all += p.items.map { it.track.toSong() }
                    offset = p.nextOffset ?: break
                }
                all
            }
            uri.startsWith("spotify:album:") -> {
                val all = mutableListOf<Song>()
                var offset = 0
                while (true) {
                    val p = api.catalog.albumTracks(uri, offset = offset, limit = 50)
                    all += p.items.map { it.toSong() }
                    offset = p.nextOffset ?: break
                }
                all
            }
            uri.startsWith("spotify:playlist:") -> {
                val all = mutableListOf<Song>()
                var offset = 0
                while (true) {
                    val p = api.playlists.tracks(uri, offset = offset, limit = 100)
                    all += p.items.map { it.toSong() }
                    offset = p.nextOffset ?: break
                }
                all
            }
            uri.startsWith("spotify:artist:") -> api.catalog.artistTopTracks(uri).map { it.toSong() }
            else -> emptyList()
        }
    }

    suspend fun artistPage(browseId: String): Result<ArtistPage> = call {
        val page = api.catalog.artistPage(browseId)
        val followed = runCatching { api.library.contains(listOf(browseId)).firstOrNull() }.getOrNull()
        val sections = buildList {
            if (page.popularReleases.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Releases",
                        items = page.popularReleases.map {
                            ShelfItem(it.name, it.releaseDate.orEmpty(), it.images.firstOrNull()?.url, null, it.uri)
                        },
                    ),
                )
            }
            if (page.appearsOn.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Appears on",
                        items = page.appearsOn.map {
                            ShelfItem(it.name, it.releaseDate.orEmpty(), it.images.firstOrNull()?.url, null, it.uri)
                        },
                    ),
                )
            }
            if (page.related.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Fans also like",
                        items = page.related.map {
                            ShelfItem(it.name, "", it.images.firstOrNull()?.url, null, it.uri)
                        },
                    ),
                )
            }
        }
        ArtistPage(
            songs = page.topTracks.map { it.track.toSong() },
            moreSongsBrowseId = null,
            sections = sections,
            thumbnailUrl = page.headerImages.firstOrNull()?.url ?: page.artist.images.firstOrNull()?.url,
            name = page.artist.name,
            description = page.biography,
            subscriberCountText = page.artist.followers?.let { "$it followers" },
            monthlyListenerCount = page.artist.monthlyListeners?.let { "$it monthly listeners" },
            subscription = followed?.let { SubscriptionState(channelId = browseId, subscribed = it) },
        )
    }

    // ---- Track Actions, Likes, Radio, Playlists ----

    suspend fun rate(videoId: String, status: LikeStatus): Result<Unit> = call {
        val uri = if (videoId.startsWith("spotify:")) videoId else "spotify:track:$videoId"
        when (status) {
            LikeStatus.LIKE -> api.library.add(listOf(uri))
            LikeStatus.INDIFFERENT -> api.library.remove(listOf(uri))
            LikeStatus.DISLIKE -> api.extras.setExcludedFromTaste(uri, true)
        }
    }

    suspend fun banArtist(artistUri: String, banned: Boolean): Result<Unit> = call {
        api.extras.setArtistBanned(artistUri, banned)
    }

    suspend fun setSaved(browseId: String, saved: Boolean): Result<Unit> = call {
        val uri = canonicalUri(browseId)
        if (uri.startsWith("spotify:playlist:")) {
            if (saved) api.playlists.follow(uri) else api.playlists.unfollow(uri)
        } else {
            if (saved) api.library.add(listOf(uri)) else api.library.remove(listOf(uri))
        }
    }

    suspend fun setSubscribed(channelId: String, subscribed: Boolean): Result<Unit> = call {
        if (subscribed) api.library.add(listOf(channelId)) else api.library.remove(listOf(channelId))
    }

    suspend fun radio(seedUri: String): Result<List<Song>> = call {
        val uri = if (seedUri.startsWith("spotify:")) seedUri else "spotify:track:$seedUri"
        val radioPlaylist = api.extras.radio(uri) ?: return@call emptyList()
        api.playlists.tracks(radioPlaylist, offset = 0, limit = 50).items.map { it.toSong() }
    }

    suspend fun songMenu(videoId: String): Result<SongMenu> = call {
        val uri = if (videoId.startsWith("spotify:")) videoId else "spotify:track:$videoId"
        val liked = api.library.contains(listOf(uri)).firstOrNull() ?: false
        SongMenu(
            likeStatus = if (liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT,
            inLibrary = liked,
            addToLibraryToken = null,
            removeFromLibraryToken = null,
        )
    }

    suspend fun userPlaylists(): Result<List<UserPlaylist>> = call {
        api.playlists.editable().map {
            UserPlaylist(
                playlistId = canonicalUri(it.uri),
                title = it.name,
                subtitle = it.owner.orEmpty(),
                thumbnailUrl = it.images.firstOrNull()?.url,
            )
        }
    }

    suspend fun createPlaylist(title: String): Result<String> = call {
        canonicalUri(api.playlists.create(title))
    }

    suspend fun createPlaylist(
        title: String,
        privacy: Any? = null,
        videoIds: List<String> = emptyList(),
    ): Result<String> = call {
        val uri = canonicalUri(api.playlists.create(title))
        if (videoIds.isNotEmpty()) {
            val uris = videoIds.map { if (it.startsWith("spotify:")) it else "spotify:track:$it" }
            api.playlists.addTracks(uri, uris)
        }
        uri
    }

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): Result<Map<String, String>> = call {
        val uris = videoIds.map { if (it.startsWith("spotify:")) it else "spotify:track:$it" }
        api.playlists.addTracks(canonicalUri(playlistId), uris)
        emptyMap()
    }

    suspend fun removeFromPlaylist(playlistId: String, uids: List<String>): Result<Unit> = call {
        api.playlists.removeTracks(canonicalUri(playlistId), uids)
    }

    @JvmName("removeFromPlaylistPairs")
    suspend fun removeFromPlaylist(playlistId: String, entries: List<Pair<String, String>>): Result<Unit> =
        removeFromPlaylist(playlistId, entries.map { it.first })

    suspend fun reorderPlaylist(playlistId: String, uid: String, beforeUid: String?): Result<Unit> = call {
        api.playlists.moveTracks(canonicalUri(playlistId), listOf(uid), beforeUid)
    }

    suspend fun reorderPlaylist(
        playlistId: String,
        current: List<String>,
        target: List<String>,
    ): Result<Unit> = call {
        val uri = canonicalUri(playlistId)
        val movedIdx = target.indices.firstOrNull { i -> target[i] != current.getOrNull(i) } ?: return@call
        val uid = target[movedIdx]
        val beforeUid = target.getOrNull(movedIdx + 1)
        api.playlists.moveTracks(uri, listOf(uid), beforeUid)
    }

    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> = call {
        api.playlists.rename(canonicalUri(playlistId), title)
    }

    suspend fun deletePlaylist(playlistId: String): Result<Unit> = call {
        api.playlists.delete(canonicalUri(playlistId))
    }

    suspend fun trackLinks(videoId: String): Result<Song> = call {
        val uri = if (videoId.startsWith("spotify:")) videoId else "spotify:track:$videoId"
        api.catalog.track(uri).toSong()
    }

    suspend fun credits(videoId: String): List<SongCredit> = runCatching {
        val uri = if (videoId.startsWith("spotify:")) videoId else "spotify:track:$videoId"
        api.extras.credits(uri).roles.map { role ->
            SongCredit(role = role.role, names = role.artists.map { it.name })
        }
    }.getOrDefault(emptyList())

    suspend fun refreshDevices(): Result<List<Device>> = call {
        api.devices.refresh()
        api.devices.devices.value
    }

    suspend fun transferToDevice(deviceId: String): Result<Unit> = call {
        api.devices.transfer(deviceId, play = true)
    }

    fun shareUrlForTrack(videoId: String): String {
        val id = videoId.removePrefix("spotify:track:")
        return "https://open.spotify.com/track/$id"
    }

    fun shareUrlForBrowse(browseId: String): String {
        val uri = canonicalUri(browseId)
        return when {
            uri.startsWith("spotify:album:") -> "https://open.spotify.com/album/${uri.removePrefix("spotify:album:")}"
            uri.startsWith("spotify:artist:") -> "https://open.spotify.com/artist/${uri.removePrefix("spotify:artist:")}"
            uri.startsWith("spotify:playlist:") -> "https://open.spotify.com/playlist/${uri.removePrefix("spotify:playlist:")}"
            else -> "https://open.spotify.com/"
        }
    }

    suspend fun homeSupplement(browseId: String): Result<List<HomeShelf>> = Result.success(emptyList())

    suspend fun moreHome(token: String): Result<HomeFeed> =
        Result.success(HomeFeed(shelves = emptyList(), continuation = null, chips = emptyList()))

    suspend fun mixedForYouKeyed(): Result<List<com.music.bitchord.data.model.KeyedMix>> =
        home().map { feed ->
            feed.shelves
                .filter { it.title.contains("Made for", ignoreCase = true) || it.title.contains("Mix", ignoreCase = true) }
                .flatMap { it.items }
                .map { com.music.bitchord.data.model.KeyedMix(item = it, englishTitle = it.title) }
        }

    suspend fun moodGenreArtwork(browseId: String, params: String?): Result<String?> = Result.success(null)

    suspend fun releaseLibraryState(browseId: String): Result<LibraryState> = call {
        val uri = canonicalUri(browseId)
        val saved = api.library.contains(listOf(uri)).firstOrNull() == true
        LibraryState(uri, saved)
    }

    suspend fun setLibraryStatus(token: String): Result<Unit> = Result.success(Unit)

    suspend fun syncLikedMusic(token: String, fetchNext: suspend (String) -> Any?) {
        // Liked state is already synced via SpotifyRepository.browseSongs / library.contains.
    }

    suspend fun removeFromHistory(token: String): Result<Unit> = Result.success(Unit)

    fun invalidateHistoryCache() {}

    suspend fun searchTypeahead(input: String): Result<YtMusicRepository.SearchPage> =
        searchPage(input, SearchFilter.ALL)

    suspend fun searchContinuation(token: String, filter: SearchFilter): Result<YtMusicRepository.SearchPage> =
        searchContinuation("", token, filter)

    suspend fun playlistEntries(browseId: String): Result<List<Song>> =
        browseSongs(browseId).map { it.songs }

    suspend fun playlistOwned(browseId: String): Result<Boolean> = Result.success(true)

    suspend fun accountChannels(): Result<List<com.music.bitchord.data.model.AccountChannel>> =
        Result.success(emptyList())

    suspend fun libraryPlaylists(): Result<List<ShelfItem>> =
        library().map { page ->
            page.shelves.firstOrNull { it.title == PLAYLISTS_SHELF }?.items.orEmpty()
        }

    suspend fun findArtistPageId(name: String): Result<String?> =
        search(name, SearchFilter.ARTISTS).map { results ->
            results.filterIsInstance<SearchResult.Browse>().firstOrNull()?.item?.browseId
        }

    suspend fun quickPicks(
        excludeSongIds: Set<String> = emptySet(),
        shelves: List<HomeShelf>? = null,
    ): Result<List<Song>> = call {
        val fromHistory = runCatching { history().getOrNull().orEmpty() }.getOrDefault(emptyList())
        val fromShelves = (shelves?.takeIf { it.isNotEmpty() }
            ?: runCatching { home().getOrNull()?.shelves.orEmpty() }.getOrDefault(emptyList()))
            .flatMap { it.items }
            .mapNotNull { item ->
                val uri = item.videoId ?: return@mapNotNull null
                Song(
                    videoId = uri,
                    title = item.title,
                    artist = item.subtitle.orEmpty(),
                    thumbnailUrl = item.thumbnailUrl,
                )
            }
        (fromHistory + fromShelves)
            .distinctBy { it.videoId }
            .filterNot { it.videoId in excludeSongIds }
            .take(30)
    }
}
