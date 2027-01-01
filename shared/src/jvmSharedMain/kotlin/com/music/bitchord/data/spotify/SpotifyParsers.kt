package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeChip
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SpotifyIds
import com.music.bitchord.data.model.SubscriptionState
import com.music.bitchord.data.model.UserPlaylist
import com.music.bitchord.data.model.WatchTarget
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale

/**
 * Pure JSON parsers turning Spotify Pathfinder GraphQL and Web API v1 payloads
 * into BitChord's existing domain models.
 */
object SpotifyParsers {

    const val LIKED_COVER = "https://misc.scdn.co/liked-songs/liked-songs-640.png"

    // -------------------------------------------------------------------------
    // Account (/v1/me)
    // -------------------------------------------------------------------------

    fun parseRestAccount(root: JsonObject): Account {
        val displayName = root.str("display_name")?.takeIf { it.isNotBlank() }
            ?: root.str("id")?.takeIf { it.isNotBlank() }
            ?: "Spotify"
        val email = root.str("email")?.takeIf { it.isNotBlank() }
            ?: root.str("id")?.let { "@$it" }
            ?: ""
        val avatar = largestRestImage(root.arr("images"))
        return Account(name = displayName, email = email, thumbnailUrl = avatar)
    }

    fun parseUserId(root: JsonObject): String? = root.str("id")?.takeIf { it.isNotBlank() }

    fun parseGqlAccount(root: JsonObject): Account? {
        val profile = root.obj("data")?.obj("me")?.obj("profile") ?: return null
        val username = profile.str("username")?.takeIf { it.isNotBlank() }
        val displayName = profile.str("name")?.takeIf { it.isNotBlank() }
            ?: username
            ?: return null
        val email = username?.let { "@$it" } ?: ""
        val avatar = largestRestImage(profile.obj("avatar")?.arr("sources"))
        return Account(name = displayName, email = email, thumbnailUrl = avatar)
    }

    fun parseGqlUserId(root: JsonObject): String? =
        root.obj("data")?.obj("me")?.obj("profile")?.str("username")?.takeIf { it.isNotBlank() }
            ?: root.obj("data")?.obj("me")?.obj("profile")?.str("uri")
                ?.substringAfterLast(":")?.takeIf { it.isNotBlank() }

    // -------------------------------------------------------------------------
    // Home Feed (Pathfinder `home` + REST fallback)
    // -------------------------------------------------------------------------

    private val PROMOTION_RE = Regex("Promotion|Sponsor|Advert|(^|[a-z])Ad([A-Z]|$)")

    private fun isPromotion(typename: String?): Boolean =
        typename != null && PROMOTION_RE.containsMatchIn(typename)

    fun parsePathfinderHome(root: JsonObject): HomeFeed {
        val home = root.obj("data")?.obj("home")
            ?: return HomeFeed(emptyList(), null, emptyList())

        val chipItems = home.arr("homeChips") ?: home.obj("homeChips")?.arr("items")
        val chips = chipItems.orEmpty().mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = obj.obj("label")?.str("transformedLabel")
                ?: obj.str("label")
                ?: return@mapNotNull null
            HomeChip(title = label, params = id)
        }

        val sections = home.obj("sectionContainer")?.obj("sections")?.arr("items").orEmpty()
        val shelves = parsePathfinderSections(sections)

        return HomeFeed(shelves = shelves, continuation = null, chips = chips)
    }

    private fun parsePathfinderSections(sections: List<kotlinx.serialization.json.JsonElement>): List<HomeShelf> =
        sections.mapNotNull { sectionEl ->
            val section = sectionEl.asObj() ?: return@mapNotNull null
            if (isPromotion(section.str("__typename")) || isPromotion(section.obj("data")?.str("__typename"))) {
                return@mapNotNull null
            }
            val title = section.obj("data")?.obj("title")?.str("transformedLabel")
                ?: section.obj("data")?.obj("title")?.str("text")
                ?: return@mapNotNull null
            val items = section.obj("sectionItems")?.arr("items").orEmpty().mapNotNull { itemEl ->
                parsePathfinderHomeItem(itemEl.asObj())
            }
            if (items.isEmpty()) return@mapNotNull null
            val layout = if (items.all { it.videoId != null && it.browseId == null }) {
                ShelfLayout.LIST
            } else {
                ShelfLayout.CARDS
            }
            HomeShelf(title = title, items = items, layout = layout)
        }

    private fun parsePathfinderHomeItem(item: JsonObject?): ShelfItem? {
        val content = item?.obj("content") ?: return null
        if (isPromotion(content.str("__typename")) || isPromotion(content.obj("data")?.str("__typename"))) {
            return null
        }
        val outerData = content.obj("data") ?: return null
        val data = outerData.obj("data") ?: outerData
        val typename = data.str("__typename").orEmpty()
        if (typename == "GenericError" || typename == "NotFound" || typename == "RestrictedContent") {
            return null
        }
        val uri = data.str("uri") ?: outerData.str("uri") ?: item.str("uri") ?: return null

        return when {
            typename.contains("Playlist", ignoreCase = true) || uri.startsWith("spotify:playlist:") -> {
                val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return null
                val desc = stripHtml(data.str("description").orEmpty())
                val owner = data.obj("ownerV2")?.obj("data")?.str("name").orEmpty()
                ShelfItem(
                    title = name,
                    subtitle = desc.ifBlank { owner },
                    thumbnailUrl = largestPathfinderImages(data.obj("images")),
                    videoId = null,
                    browseId = SpotifyIds.playlist(uri),
                )
            }
            typename.contains("Album", ignoreCase = true) || uri.startsWith("spotify:album:") -> {
                val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return null
                val artists = parsePathfinderArtistNames(data.obj("artists"))
                ShelfItem(
                    title = name,
                    subtitle = artists,
                    thumbnailUrl = largestSources(data.obj("coverArt")?.arr("sources")),
                    videoId = null,
                    browseId = SpotifyIds.album(uri),
                )
            }
            typename.contains("Artist", ignoreCase = true) || uri.startsWith("spotify:artist:") -> {
                val name = data.obj("profile")?.str("name")?.takeIf { it.isNotBlank() }
                    ?: data.str("name")?.takeIf { it.isNotBlank() }
                    ?: return null
                val avatar = largestSources(data.obj("visuals")?.obj("avatarImage")?.arr("sources"))
                ShelfItem(
                    title = name,
                    subtitle = "Artist",
                    thumbnailUrl = avatar,
                    videoId = null,
                    browseId = SpotifyIds.artist(uri),
                )
            }
            typename.contains("Track", ignoreCase = true) || uri.startsWith("spotify:track:") -> {
                val song = parsePathfinderTrack(data, uri) ?: return null
                ShelfItem(
                    title = song.title,
                    subtitle = song.artist,
                    thumbnailUrl = song.thumbnailUrl,
                    videoId = song.videoId,
                    browseId = null,
                )
            }
            else -> null
        }
    }

    fun parsePathfinderBrowseAll(root: JsonObject): List<MoodGenreSection> {
        val sections = root.obj("data")?.obj("browseStart")?.obj("sections")?.arr("items").orEmpty()
        val items = sections.flatMap { secEl ->
            secEl.asObj()?.obj("sectionItems")?.arr("items").orEmpty()
        }.mapNotNull { itemEl ->
            val obj = itemEl.asObj() ?: return@mapNotNull null
            val uri = obj.str("uri")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val contentData = obj.obj("content")?.obj("data") ?: return@mapNotNull null
            val card = contentData.obj("data")?.obj("cardRepresentation")
                ?: contentData.obj("cardRepresentation")
                ?: return@mapNotNull null
            val title = card.obj("title")?.str("transformedLabel")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val hex = card.obj("backgroundColor")?.str("hex")
            val color = hex?.removePrefix("#")?.toLongOrNull(16)?.let { 0xFF000000L or it }
            val thumb = largestSources(card.obj("artwork")?.arr("sources"))
            MoodGenre(
                title = title,
                browseId = uri,
                params = uri,
                stripeColor = color,
                thumbnailUrl = thumb,
            )
        }
        if (items.isEmpty()) return emptyList()
        return listOf(MoodGenreSection(title = "Browse all", items = items))
    }

    fun parsePathfinderBrowsePage(root: JsonObject): List<HomeShelf> {
        val sections = root.obj("data")?.obj("browse")?.obj("sections")?.arr("items").orEmpty()
        return parsePathfinderSections(sections)
    }

    fun parsePathfinderRecents(root: JsonObject): List<Song> {
        val list = root.obj("data")?.arr("lists")?.firstOrNull()?.asObj() ?: return emptyList()
        val rows = list.obj("items")?.arr("items").orEmpty()
        return rows.mapNotNull { rowEl ->
            val row = rowEl.asObj() ?: return@mapNotNull null
            val entity = row.obj("entity") ?: return@mapNotNull null
            val data = entity.obj("data") ?: entity
            val uri = data.str("uri") ?: entity.str("_uri") ?: return@mapNotNull null
            if (!uri.startsWith("spotify:track:")) return@mapNotNull null
            val identity = data.obj("identityTrait")
            val title = identity?.str("name")?.takeIf { it.isNotBlank() }
                ?: data.str("name")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val contributors = identity?.obj("contributors")?.arr("items").orEmpty().mapNotNull { c ->
                val co = c.asObj() ?: return@mapNotNull null
                val name = co.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ArtistRef(name = name, browseId = co.str("uri")?.let(SpotifyIds::artist))
            }
            val square = data.obj("visualIdentityTrait")
                ?.obj("squareCoverImage")?.obj("image")?.obj("data")?.arr("sources")
            val fallbackImg = data.obj("visualIdentityTrait")
                ?.obj("image")?.obj("data")?.arr("sources")
            val thumb = largestSources(square) ?: largestSources(fallbackImg)
            val durationSec = data.obj("consumptionExperienceTrait")?.obj("duration")?.int("seconds") ?: 0
            Song(
                videoId = SpotifyIds.track(uri),
                title = title,
                artist = contributors.joinToString(", ") { it.name },
                thumbnailUrl = thumb,
                durationText = formatDurationMs(durationSec * 1000),
                artistId = contributors.firstOrNull()?.browseId,
                artists = contributors,
            )
        }
    }

    fun parsePathfinderWhatsNew(root: JsonObject): List<ShelfItem> {
        val items = root.obj("data")?.obj("whatsNewFeedItems")?.arr("items").orEmpty()
        return items.mapNotNull { el ->
            val data = el.asObj()?.obj("content")?.obj("data") ?: return@mapNotNull null
            val uri = data.str("uri")?.takeIf { it.startsWith("spotify:album:") } ?: return@mapNotNull null
            val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val artists = parsePathfinderArtistNames(data.obj("artists"))
            val thumb = largestSources(data.obj("coverArt")?.arr("sources"))
            ShelfItem(
                title = name,
                subtitle = artists,
                thumbnailUrl = thumb,
                videoId = null,
                browseId = SpotifyIds.album(uri),
            )
        }
    }

    fun parsePathfinderTrackUnion(root: JsonObject): Song? =
        parsePathfinderTrack(root.obj("data")?.obj("trackUnion"))

    // -------------------------------------------------------------------------
    // Search (Pathfinder `searchDesktop` / `searchTracks` + REST `/v1/search`)
    // -------------------------------------------------------------------------

    fun parsePathfinderSearchDesktop(
        root: JsonObject,
        includeTracks: Boolean = true,
        includeAlbums: Boolean = true,
        includeArtists: Boolean = true,
        includePlaylists: Boolean = true,
    ): List<SearchResult> {
        val searchV2 = root.obj("data")?.obj("searchV2") ?: return emptyList()
        val out = mutableListOf<SearchResult>()

        // Top result (promoted card at the head of an unfiltered search).
        if (includeTracks && includeAlbums && includeArtists && includePlaylists) {
            val topItem = searchV2.obj("topResultsV2")?.arr("itemsV2")?.firstOrNull()?.asObj()
                ?.obj("item")?.obj("data")
            if (topItem != null) {
                val type = topItem.str("__typename").orEmpty()
                when {
                    type.contains("Track", true) -> parsePathfinderTrack(topItem)?.let {
                        out += SearchResult.TopTrack(it)
                    }
                    type.contains("Artist", true) -> parsePathfinderArtistBrowse(topItem)?.let {
                        out += SearchResult.Browse(it)
                    }
                    type.contains("Album", true) -> parsePathfinderAlbumBrowse(topItem)?.let {
                        out += SearchResult.Browse(it)
                    }
                    type.contains("Playlist", true) -> parsePathfinderPlaylistBrowse(topItem)?.let {
                        out += SearchResult.Browse(it)
                    }
                }
            }
        }

        if (includeTracks) {
            val trackItems = searchV2.obj("tracksV2")?.arr("items").orEmpty()
            for (el in trackItems) {
                val data = el.asObj()?.obj("item")?.obj("data") ?: continue
                val song = parsePathfinderTrack(data) ?: continue
                if (out.none { it is SearchResult.TopTrack && it.song.videoId == song.videoId }) {
                    out += SearchResult.Track(song)
                }
            }
        }

        if (includeArtists) {
            val artistItems = searchV2.obj("artists")?.arr("items").orEmpty()
            for (el in artistItems) {
                val data = el.asObj()?.obj("data") ?: continue
                val browse = parsePathfinderArtistBrowse(data) ?: continue
                if (out.none { it is SearchResult.Browse && it.item.browseId == browse.browseId }) {
                    out += SearchResult.Browse(browse)
                }
            }
        }

        if (includeAlbums) {
            val albumItems = searchV2.obj("albumsV2")?.arr("items").orEmpty()
            for (el in albumItems) {
                val data = el.asObj()?.obj("data") ?: continue
                val browse = parsePathfinderAlbumBrowse(data) ?: continue
                if (out.none { it is SearchResult.Browse && it.item.browseId == browse.browseId }) {
                    out += SearchResult.Browse(browse)
                }
            }
        }

        if (includePlaylists) {
            val playlistItems = searchV2.obj("playlists")?.arr("items").orEmpty()
            for (el in playlistItems) {
                val data = el.asObj()?.obj("data") ?: continue
                val browse = parsePathfinderPlaylistBrowse(data) ?: continue
                if (out.none { it is SearchResult.Browse && it.item.browseId == browse.browseId }) {
                    out += SearchResult.Browse(browse)
                }
            }
        }

        return out
    }

    fun parseRestSearch(
        root: JsonObject,
        promoteTopTrack: Boolean = false,
    ): Pair<List<SearchResult>, Int> {
        val out = mutableListOf<SearchResult>()
        var total = 0

        val tracksObj = root.obj("tracks")
        if (tracksObj != null) {
            total = maxOf(total, tracksObj.int("total") ?: 0)
            val songs = tracksObj.arr("items").orEmpty().mapNotNull { parseRestTrack(it.asObj()) }
            songs.forEachIndexed { idx, song ->
                if (promoteTopTrack && idx == 0) {
                    out += SearchResult.TopTrack(song)
                } else {
                    out += SearchResult.Track(song)
                }
            }
        }

        val artistsObj = root.obj("artists")
        if (artistsObj != null) {
            total = maxOf(total, artistsObj.int("total") ?: 0)
            artistsObj.arr("items").orEmpty().mapNotNull { parseRestArtistBrowse(it.asObj()) }
                .forEach { out += SearchResult.Browse(it) }
        }

        val albumsObj = root.obj("albums")
        if (albumsObj != null) {
            total = maxOf(total, albumsObj.int("total") ?: 0)
            albumsObj.arr("items").orEmpty().mapNotNull { parseRestAlbumBrowse(it.asObj()) }
                .forEach { out += SearchResult.Browse(it) }
        }

        val playlistsObj = root.obj("playlists")
        if (playlistsObj != null) {
            total = maxOf(total, playlistsObj.int("total") ?: 0)
            playlistsObj.arr("items").orEmpty().mapNotNull { parseRestPlaylistBrowse(it.asObj()) }
                .forEach { out += SearchResult.Browse(it) }
        }

        return out to total
    }

    // -------------------------------------------------------------------------
    // Tracks (Pathfinder & REST)
    // -------------------------------------------------------------------------

    fun parsePathfinderTrack(data: JsonObject?, fallbackUri: String? = null, slotId: String? = null): Song? {
        data ?: return null
        val title = data.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val uri = data.str("uri") ?: data.str("_uri") ?: fallbackUri ?: return null
        val trackId = SpotifyIds.track(uri)

        val artistRefs = data.obj("artists")?.arr("items").orEmpty().mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.obj("profile")?.str("name")?.takeIf { it.isNotBlank() }
                ?: obj.str("name")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val artistUri = obj.str("uri")
            ArtistRef(name = name, browseId = artistUri?.let(SpotifyIds::artist))
        }
        val artistText = artistRefs.joinToString(", ") { it.name }
        val albumObj = data.obj("albumOfTrack")
        val albumUri = albumObj?.str("uri")
        val albumName = albumObj?.str("name")?.takeIf { it.isNotBlank() }
        val thumb = largestSources(albumObj?.obj("coverArt")?.arr("sources"))
        val durationMs = (data.obj("duration") ?: data.obj("trackDuration"))?.int("totalMilliseconds") ?: 0
        val explicit = data.obj("contentRating")?.str("label")?.equals("EXPLICIT", ignoreCase = true)
        val trackNum = data.int("trackNumber")

        return Song(
            videoId = trackId,
            title = title,
            artist = artistText,
            thumbnailUrl = thumb,
            durationText = formatDurationMs(durationMs),
            artistId = artistRefs.firstOrNull()?.browseId,
            artists = artistRefs,
            albumId = albumUri?.let(SpotifyIds::album),
            albumName = albumName,
            setVideoId = slotId,
            trackNumber = trackNum,
            isExplicit = explicit,
        )
    }

    fun parseRestTrack(
        track: JsonObject?,
        albumOverride: AlbumMeta? = null,
        slotId: String? = null,
    ): Song? {
        track ?: return null
        if (track.bool("is_local") == true) return null
        val id = track.str("id")?.takeIf { it.isNotBlank() }
            ?: track.str("uri")?.let(SpotifyIds::raw)?.takeIf { it.isNotBlank() }
            ?: return null
        val title = track.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val artistRefs = track.arr("artists").orEmpty().mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val aid = obj.str("id")?.takeIf { it.isNotBlank() }?.let(SpotifyIds::artist)
            ArtistRef(name = name, browseId = aid)
        }
        val artistText = artistRefs.joinToString(", ") { it.name }
        val albumObj = track.obj("album")
        val albumId = albumOverride?.browseId ?: albumObj?.str("id")?.let(SpotifyIds::album)
        val albumName = albumOverride?.name ?: albumObj?.str("name")?.takeIf { it.isNotBlank() }
        val thumb = largestRestImage(albumObj?.arr("images")) ?: albumOverride?.thumbnailUrl
        val durationMs = track.int("duration_ms") ?: 0
        val explicit = track.bool("explicit")
        val trackNumber = track.int("track_number")

        return Song(
            videoId = SpotifyIds.track(id),
            title = title,
            artist = artistText,
            thumbnailUrl = thumb,
            durationText = formatDurationMs(durationMs),
            artistId = artistRefs.firstOrNull()?.browseId,
            artists = artistRefs,
            albumId = albumId,
            albumName = albumName,
            setVideoId = slotId,
            trackNumber = trackNumber,
            isExplicit = explicit,
        )
    }

    data class AlbumMeta(
        val browseId: String,
        val name: String,
        val thumbnailUrl: String?,
        val subtitle: String,
        val releaseYear: String?,
    )

    // -------------------------------------------------------------------------
    // Album (Pathfinder `getAlbum` + REST `/v1/albums/{id}`)
    // -------------------------------------------------------------------------

    data class ParsedAlbumPage(
        val songs: List<Song>,
        val title: String?,
        val subtitle: String?,
        val thumbnailUrl: String?,
        val description: String?,
        val totalTracks: Int,
        val saved: Boolean?,
    )

    fun parsePathfinderAlbum(root: JsonObject): ParsedAlbumPage? {
        val album = root.obj("data")?.obj("albumUnion") ?: return null
        val uri = album.str("uri") ?: return null
        val albumBrowseId = SpotifyIds.album(uri)
        val albumName = album.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val cover = largestSources(album.obj("coverArt")?.arr("sources"))
        val albumArtists = parsePathfinderArtistNames(album.obj("artists"))
        val year = album.obj("date")?.str("isoString")?.take(4)
        val subtitle = listOfNotNull(albumArtists.takeIf { it.isNotBlank() }, year).joinToString(" • ")
        val saved = album.bool("saved")
        val tracksContainer = album.obj("tracksV2") ?: album.obj("tracks")
        val total = tracksContainer?.int("totalCount") ?: 0

        val songs = tracksContainer?.arr("items").orEmpty().mapNotNull { el ->
            val t = el.asObj()?.obj("track") ?: return@mapNotNull null
            val song = parsePathfinderTrack(t) ?: return@mapNotNull null
            song.copy(
                albumId = song.albumId ?: albumBrowseId,
                albumName = song.albumName ?: albumName,
                thumbnailUrl = song.thumbnailUrl ?: cover,
            )
        }
        return ParsedAlbumPage(
            songs = songs,
            title = albumName,
            subtitle = subtitle,
            thumbnailUrl = cover,
            description = album.obj("copyright")?.arr("items")?.firstOrNull()?.asObj()?.str("text"),
            totalTracks = total.coerceAtLeast(songs.size),
            saved = saved,
        )
    }

    fun parseRestAlbum(root: JsonObject): ParsedAlbumPage? {
        val id = root.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val albumBrowseId = SpotifyIds.album(id)
        val name = root.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val cover = largestRestImage(root.arr("images"))
        val artistNames = root.arr("artists").orEmpty().mapNotNull { it.asObj()?.str("name") }.joinToString(", ")
        val year = root.str("release_date")?.take(4)
        val subtitle = listOfNotNull(artistNames.takeIf { it.isNotBlank() }, year).joinToString(" • ")
        val meta = AlbumMeta(albumBrowseId, name, cover, subtitle, year)
        val tracksObj = root.obj("tracks")
        val total = tracksObj?.int("total") ?: root.int("total_tracks") ?: 0
        val songs = tracksObj?.arr("items").orEmpty().mapNotNull { parseRestTrack(it.asObj(), meta) }
        val desc = root.arr("copyrights")?.firstOrNull()?.asObj()?.str("text")

        return ParsedAlbumPage(
            songs = songs,
            title = name,
            subtitle = subtitle,
            thumbnailUrl = cover,
            description = desc,
            totalTracks = total.coerceAtLeast(songs.size),
            saved = null,
        )
    }

    // -------------------------------------------------------------------------
    // Playlist & Liked Songs (Pathfinder + REST)
    // -------------------------------------------------------------------------

    data class ParsedPlaylistPage(
        val songs: List<Song>,
        val total: Int,
        val rawCount: Int,
        val title: String? = null,
        val subtitle: String? = null,
        val thumbnailUrl: String? = null,
        val description: String? = null,
        val ownerId: String? = null,
    )

    fun parsePathfinderPlaylistPage(root: JsonObject, offset: Int): ParsedPlaylistPage {
        val playlist = root.obj("data")?.obj("playlistV2")
            ?: throw IllegalStateException("Spotify playlist response was empty")
        val content = playlist.obj("content")
            ?: throw IllegalStateException("Spotify playlist content was empty")
        val rawItems = content.arr("items").orEmpty()
        val songs = rawItems.mapIndexedNotNull { idx, element ->
            val obj = element.asObj() ?: return@mapIndexedNotNull null
            val data = obj.obj("itemV2")?.obj("data") ?: return@mapIndexedNotNull null
            val uid = obj.str("uid") ?: "${offset + idx}"
            parsePathfinderTrack(data, slotId = uid)
        }
        val ownerData = playlist.obj("ownerV2")?.obj("data")
        val ownerName = ownerData?.str("name")
        val ownerUri = ownerData?.str("uri")
        val ownerId = ownerUri?.substringAfterLast(':') ?: ownerData?.str("username")
        return ParsedPlaylistPage(
            songs = songs,
            total = content.int("totalCount") ?: (offset + rawItems.size),
            rawCount = rawItems.size,
            title = playlist.str("name"),
            subtitle = ownerName,
            thumbnailUrl = largestPathfinderImages(playlist.obj("images")),
            description = stripHtml(playlist.str("description").orEmpty()).takeIf { it.isNotBlank() },
            ownerId = ownerId,
        )
    }

    fun parseRestPlaylistMeta(root: JsonObject): ParsedPlaylistPage {
        val tracksObj = root.obj("tracks")
        val rawItems = tracksObj?.arr("items").orEmpty()
        val songs = rawItems.mapIndexedNotNull { idx, el ->
            val trackObj = el.asObj()?.obj("track") ?: return@mapIndexedNotNull null
            parseRestTrack(trackObj, slotId = idx.toString())
        }
        val owner = root.obj("owner")
        return ParsedPlaylistPage(
            songs = songs,
            total = tracksObj?.int("total") ?: songs.size,
            rawCount = rawItems.size,
            title = root.str("name"),
            subtitle = owner?.str("display_name") ?: owner?.str("id"),
            thumbnailUrl = largestRestImage(root.arr("images")),
            description = stripHtml(root.str("description").orEmpty()).takeIf { it.isNotBlank() },
            ownerId = owner?.str("id"),
        )
    }

    fun parseRestPlaylistTracksPage(root: JsonObject, offset: Int): ParsedPlaylistPage {
        val rawItems = root.arr("items").orEmpty()
        val songs = rawItems.mapIndexedNotNull { idx, el ->
            val trackObj = el.asObj()?.obj("track") ?: return@mapIndexedNotNull null
            parseRestTrack(trackObj, slotId = (offset + idx).toString())
        }
        return ParsedPlaylistPage(
            songs = songs,
            total = root.int("total") ?: (offset + rawItems.size),
            rawCount = rawItems.size,
        )
    }

    fun parsePathfinderLikedTracksPage(root: JsonObject, offset: Int): ParsedPlaylistPage {
        val tracks = root.obj("data")?.obj("me")?.obj("library")?.obj("tracks")
            ?: throw IllegalStateException("Spotify liked songs response was empty")
        val rawItems = tracks.arr("items").orEmpty()
        val songs = rawItems.mapIndexedNotNull { idx, el ->
            val wrapper = el.asObj()?.obj("track") ?: return@mapIndexedNotNull null
            val data = wrapper.obj("data") ?: return@mapIndexedNotNull null
            val uri = wrapper.str("_uri") ?: data.str("uri")
            parsePathfinderTrack(data, fallbackUri = uri, slotId = (offset + idx).toString())
        }
        return ParsedPlaylistPage(
            songs = songs,
            total = tracks.int("totalCount") ?: (offset + rawItems.size),
            rawCount = rawItems.size,
            title = "Liked Songs",
            thumbnailUrl = LIKED_COVER,
        )
    }

    fun parseRestLikedTracksPage(root: JsonObject, offset: Int): ParsedPlaylistPage {
        val rawItems = root.arr("items").orEmpty()
        val songs = rawItems.mapIndexedNotNull { idx, el ->
            val trackObj = el.asObj()?.obj("track") ?: return@mapIndexedNotNull null
            parseRestTrack(trackObj, slotId = (offset + idx).toString())
        }
        return ParsedPlaylistPage(
            songs = songs,
            total = root.int("total") ?: (offset + rawItems.size),
            rawCount = rawItems.size,
            title = "Liked Songs",
            thumbnailUrl = LIKED_COVER,
        )
    }

    // -------------------------------------------------------------------------
    // Library (Playlists, Albums, Followed Artists)
    // -------------------------------------------------------------------------

    fun parsePathfinderLibraryPlaylists(root: JsonObject): Triple<List<UserPlaylist>, Int, Int> {
        val library = root.obj("data")?.obj("me")?.obj("libraryV3")
            ?: throw IllegalStateException("Spotify library response was empty")
        val rawItems = library.arr("items").orEmpty()
        val playlists = rawItems.mapNotNull { el ->
            val wrapper = el.asObj()?.obj("item") ?: return@mapNotNull null
            val typeName = wrapper.str("__typename").orEmpty()
            if (!typeName.contains("Playlist", ignoreCase = true)) return@mapNotNull null
            val data = wrapper.obj("data") ?: return@mapNotNull null
            val uri = wrapper.str("_uri") ?: data.str("uri") ?: return@mapNotNull null
            val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            UserPlaylist(
                playlistId = SpotifyIds.raw(uri),
                title = name,
                subtitle = data.obj("ownerV2")?.obj("data")?.str("name").orEmpty(),
                thumbnailUrl = largestPathfinderImages(data.obj("images")),
            )
        }
        return Triple(playlists, library.int("totalCount") ?: rawItems.size, rawItems.size)
    }

    fun parsePathfinderLibraryAlbums(root: JsonObject): List<ShelfItem> {
        val library = root.obj("data")?.obj("me")?.obj("libraryV3") ?: return emptyList()
        return library.arr("items").orEmpty().mapNotNull { el ->
            val wrapper = el.asObj()?.obj("item") ?: return@mapNotNull null
            val typeName = wrapper.str("__typename").orEmpty()
            if (!typeName.contains("Album", ignoreCase = true)) return@mapNotNull null
            val data = wrapper.obj("data") ?: return@mapNotNull null
            val uri = wrapper.str("_uri") ?: data.str("uri") ?: return@mapNotNull null
            val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val artists = parsePathfinderArtistNames(data.obj("artists"))
            val cover = largestSources(data.obj("coverArt")?.arr("sources"))
            ShelfItem(
                title = name,
                subtitle = artists.ifBlank { "Album" },
                thumbnailUrl = cover,
                videoId = null,
                browseId = SpotifyIds.album(uri),
            )
        }
    }

    fun parsePathfinderLibraryArtists(root: JsonObject): List<ShelfItem> {
        val library = root.obj("data")?.obj("me")?.obj("libraryV3") ?: return emptyList()
        return library.arr("items").orEmpty().mapNotNull { el ->
            val wrapper = el.asObj()?.obj("item") ?: return@mapNotNull null
            val typeName = wrapper.str("__typename").orEmpty()
            if (!typeName.contains("Artist", ignoreCase = true)) return@mapNotNull null
            val data = wrapper.obj("data") ?: return@mapNotNull null
            val uri = wrapper.str("_uri") ?: data.str("uri") ?: return@mapNotNull null
            val name = data.obj("profile")?.str("name")?.takeIf { it.isNotBlank() }
                ?: data.str("name")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val avatar = largestSources(data.obj("visuals")?.obj("avatarImage")?.arr("sources"))
            ShelfItem(
                title = name,
                subtitle = "Artist",
                thumbnailUrl = avatar,
                videoId = null,
                browseId = SpotifyIds.artist(uri),
            )
        }
    }

    fun parseRestUserPlaylists(root: JsonObject): Triple<List<UserPlaylist>, Int, Int> {
        val rawItems = root.arr("items").orEmpty()
        val playlists = rawItems.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val owner = obj.obj("owner")?.str("display_name") ?: obj.obj("owner")?.str("id").orEmpty()
            UserPlaylist(
                playlistId = id,
                title = name,
                subtitle = owner,
                thumbnailUrl = largestRestImage(obj.arr("images")),
            )
        }
        return Triple(playlists, root.int("total") ?: rawItems.size, rawItems.size)
    }

    fun parseRestSavedAlbums(root: JsonObject): List<ShelfItem> =
        root.arr("items").orEmpty().mapNotNull { el ->
            val album = el.asObj()?.obj("album") ?: return@mapNotNull null
            val browse = parseRestAlbumBrowse(album) ?: return@mapNotNull null
            ShelfItem(
                title = browse.title,
                subtitle = browse.subtitle,
                thumbnailUrl = browse.thumbnailUrl,
                videoId = null,
                browseId = browse.browseId,
            )
        }

    fun parseRestFollowedArtists(root: JsonObject): List<ShelfItem> =
        root.obj("artists")?.arr("items").orEmpty().mapNotNull { el ->
            val browse = parseRestArtistBrowse(el.asObj()) ?: return@mapNotNull null
            ShelfItem(
                title = browse.title,
                subtitle = browse.subtitle,
                thumbnailUrl = browse.thumbnailUrl,
                videoId = null,
                browseId = browse.browseId,
            )
        }

    // -------------------------------------------------------------------------
    // Artist Page (Pathfinder `queryArtistOverview` + REST)
    // -------------------------------------------------------------------------

    fun parsePathfinderArtist(root: JsonObject, artistBrowseId: String): ArtistPage? {
        val artist = root.obj("data")?.obj("artistUnion") ?: return null
        val profile = artist.obj("profile")
        val name = profile?.str("name")?.takeIf { it.isNotBlank() }
        val bio = stripHtml(profile?.obj("biography")?.str("text").orEmpty()).takeIf { it.isNotBlank() }
        val visuals = artist.obj("visuals")
        val avatar = largestSources(visuals?.obj("headerImage")?.arr("sources"))
            ?: largestSources(visuals?.obj("avatarImage")?.arr("sources"))
        val stats = artist.obj("stats")
        val monthly = stats?.long("monthlyListeners")?.takeIf { it > 0 }?.let { "${formatCompact(it)} monthly listeners" }
        val followers = stats?.long("followers")?.takeIf { it > 0 }?.let { "${formatCompact(it)} followers" }
        val saved = artist.bool("saved")
        val subscription = saved?.let { SubscriptionState(channelId = artistBrowseId, subscribed = it) }

        val discography = artist.obj("discography")
        val topSongs = discography?.obj("topTracks")?.arr("items").orEmpty().mapNotNull { el ->
            val track = el.asObj()?.obj("track") ?: return@mapNotNull null
            parsePathfinderTrack(track)?.let { song ->
                if (song.artistId == null) song.copy(artistId = artistBrowseId) else song
            }
        }

        val sections = mutableListOf<HomeShelf>()
        fun addReleaseShelf(title: String, container: JsonObject?) {
            val items = container?.arr("items").orEmpty().flatMap { group ->
                group.asObj()?.obj("releases")?.arr("items").orEmpty().mapNotNull { relEl ->
                    val rel = relEl.asObj() ?: return@mapNotNull null
                    val relUri = rel.str("uri") ?: return@mapNotNull null
                    val relName = rel.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val year = rel.obj("date")?.int("year")?.toString()
                    val type = rel.str("type")?.lowercase(Locale.US)?.replaceFirstChar { it.uppercase() }
                    ShelfItem(
                        title = relName,
                        subtitle = listOfNotNull(type, year).joinToString(" • "),
                        thumbnailUrl = largestSources(rel.obj("coverArt")?.arr("sources")),
                        videoId = null,
                        browseId = SpotifyIds.album(relUri),
                    )
                }
            }
            if (items.isNotEmpty()) sections += HomeShelf(title = title, items = items)
        }

        addReleaseShelf("Albums", discography?.obj("albums"))
        addReleaseShelf("Singles & EPs", discography?.obj("singles"))
        addReleaseShelf("Compilations", discography?.obj("compilations"))

        val related = artist.obj("relatedContent")?.obj("relatedArtists")?.arr("items").orEmpty()
            .mapNotNull { el ->
                val obj = el.asObj() ?: return@mapNotNull null
                val browse = parsePathfinderArtistBrowse(obj) ?: return@mapNotNull null
                ShelfItem(
                    title = browse.title,
                    subtitle = browse.subtitle,
                    thumbnailUrl = browse.thumbnailUrl,
                    videoId = null,
                    browseId = browse.browseId,
                )
            }
        if (related.isNotEmpty()) {
            sections += HomeShelf(title = "Fans also like", items = related)
        }

        val rawArtistId = SpotifyIds.raw(artistBrowseId)
        return ArtistPage(
            songs = topSongs,
            moreSongsBrowseId = null,
            sections = sections,
            thumbnailUrl = avatar,
            name = name,
            description = bio,
            subscriberCountText = followers,
            monthlyListenerCount = monthly,
            subscription = subscription,
            radio = WatchTarget(playlistId = "spotify:radio:artist:$rawArtistId"),
            shuffle = WatchTarget(playlistId = "spotify:shuffle:artist:$rawArtistId"),
        )
    }

    fun parseRestArtist(
        artistObj: JsonObject,
        topTracksObj: JsonObject?,
        albumsObj: JsonObject?,
        relatedObj: JsonObject?,
        following: Boolean?,
    ): ArtistPage {
        val rawId = artistObj.str("id").orEmpty()
        val browseId = SpotifyIds.artist(rawId)
        val name = artistObj.str("name")?.takeIf { it.isNotBlank() }
        val avatar = largestRestImage(artistObj.arr("images"))
        val followers = artistObj.obj("followers")?.long("total")?.takeIf { it > 0 }
            ?.let { "${formatCompact(it)} followers" }
        val genres = artistObj.arr("genres").orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }
            .take(4)
            .joinToString(", ")
            .takeIf { it.isNotBlank() }

        val topSongs = topTracksObj?.arr("tracks").orEmpty().mapNotNull { el ->
            parseRestTrack(el.asObj())
        }

        val allAlbums = albumsObj?.arr("items").orEmpty().mapNotNull { it.asObj() }
        val albumItems = allAlbums
            .filter { it.str("album_type").equals("album", ignoreCase = true) }
            .distinctBy { it.str("name")?.lowercase(Locale.US) }
            .mapNotNull { parseRestAlbumBrowse(it) }
            .map { ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId) }
        val singleItems = allAlbums
            .filter { it.str("album_type").equals("single", ignoreCase = true) }
            .distinctBy { it.str("name")?.lowercase(Locale.US) }
            .mapNotNull { parseRestAlbumBrowse(it) }
            .map { ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId) }
        val relatedItems = relatedObj?.arr("artists").orEmpty()
            .mapNotNull { parseRestArtistBrowse(it.asObj()) }
            .map { ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId) }

        val sections = buildList {
            if (albumItems.isNotEmpty()) add(HomeShelf(title = "Albums", items = albumItems))
            if (singleItems.isNotEmpty()) add(HomeShelf(title = "Singles & EPs", items = singleItems))
            if (relatedItems.isNotEmpty()) add(HomeShelf(title = "Fans also like", items = relatedItems))
        }

        return ArtistPage(
            songs = topSongs,
            moreSongsBrowseId = null,
            sections = sections,
            thumbnailUrl = avatar,
            name = name,
            description = genres,
            subscriberCountText = followers,
            monthlyListenerCount = null,
            subscription = following?.let { SubscriptionState(channelId = browseId, subscribed = it) },
            radio = WatchTarget(playlistId = "spotify:radio:artist:$rawId"),
            shuffle = WatchTarget(playlistId = "spotify:shuffle:artist:$rawId"),
        )
    }

    // -------------------------------------------------------------------------
    // Recently Played & Moods/Genres
    // -------------------------------------------------------------------------

    fun parseRestRecentlyPlayed(root: JsonObject): List<Song> =
        root.arr("items").orEmpty().mapNotNull { el ->
            val track = el.asObj()?.obj("track") ?: return@mapNotNull null
            parseRestTrack(track)
        }.distinctBy { it.videoId }

    fun parseRestTopTracks(root: JsonObject): List<Song> =
        root.arr("items").orEmpty().mapNotNull { el ->
            parseRestTrack(el.asObj())
        }.distinctBy { it.videoId }

    fun parseRestTopArtists(root: JsonObject): List<ShelfItem> =
        root.arr("items").orEmpty().mapNotNull { el ->
            val browse = parseRestArtistBrowse(el.asObj()) ?: return@mapNotNull null
            ShelfItem(browse.title, browse.subtitle, browse.thumbnailUrl, null, browse.browseId)
        }

    fun parseRestNewReleases(root: JsonObject): List<ShelfItem> =
        root.obj("albums")?.arr("items").orEmpty().mapNotNull { el ->
            val browse = parseRestAlbumBrowse(el.asObj()) ?: return@mapNotNull null
            ShelfItem(browse.title, browse.subtitle, browse.thumbnailUrl, null, browse.browseId)
        }

    fun parseRestCategories(root: JsonObject): List<MoodGenreSection> {
        val items = root.obj("categories")?.arr("items").orEmpty().mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val icon = largestRestImage(obj.arr("icons"))
            MoodGenre(
                title = name,
                browseId = SpotifyIds.category(id),
                params = id,
                thumbnailUrl = icon,
            )
        }
        return if (items.isEmpty()) emptyList() else listOf(MoodGenreSection("Genres & Moods", items))
    }

    fun parseRestCategoryPlaylists(root: JsonObject, title: String): List<HomeShelf> {
        val items = root.obj("playlists")?.arr("items").orEmpty().mapNotNull { el ->
            val browse = parseRestPlaylistBrowse(el.asObj()) ?: return@mapNotNull null
            ShelfItem(browse.title, browse.subtitle, browse.thumbnailUrl, null, browse.browseId)
        }
        return if (items.isEmpty()) emptyList() else listOf(HomeShelf(title = title, items = items))
    }

    // -------------------------------------------------------------------------
    // Browse Item Helpers
    // -------------------------------------------------------------------------

    private fun parsePathfinderArtistBrowse(data: JsonObject?): BrowseItem? {
        data ?: return null
        val uri = data.str("uri") ?: return null
        val name = data.obj("profile")?.str("name")?.takeIf { it.isNotBlank() }
            ?: data.str("name")?.takeIf { it.isNotBlank() }
            ?: return null
        val thumb = largestSources(data.obj("visuals")?.obj("avatarImage")?.arr("sources"))
        return BrowseItem(
            browseId = SpotifyIds.artist(uri),
            title = name,
            subtitle = "Artist",
            thumbnailUrl = thumb,
            type = BrowseType.ARTIST,
        )
    }

    private fun parsePathfinderAlbumBrowse(data: JsonObject?): BrowseItem? {
        data ?: return null
        val uri = data.str("uri") ?: return null
        val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val artists = parsePathfinderArtistNames(data.obj("artists"))
        val year = data.obj("date")?.int("year")?.toString()
        val thumb = largestSources(data.obj("coverArt")?.arr("sources"))
        return BrowseItem(
            browseId = SpotifyIds.album(uri),
            title = name,
            subtitle = listOfNotNull(artists.takeIf { it.isNotBlank() }, year).joinToString(" • "),
            thumbnailUrl = thumb,
            type = BrowseType.ALBUM,
        )
    }

    private fun parsePathfinderPlaylistBrowse(data: JsonObject?): BrowseItem? {
        data ?: return null
        val uri = data.str("uri") ?: return null
        val name = data.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val owner = data.obj("ownerV2")?.obj("data")?.str("name").orEmpty()
        return BrowseItem(
            browseId = SpotifyIds.playlist(uri),
            title = name,
            subtitle = owner.ifBlank { "Playlist" },
            thumbnailUrl = largestPathfinderImages(data.obj("images")),
            type = BrowseType.PLAYLIST,
        )
    }

    private fun parseRestArtistBrowse(obj: JsonObject?): BrowseItem? {
        obj ?: return null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return null
        return BrowseItem(
            browseId = SpotifyIds.artist(id),
            title = name,
            subtitle = "Artist",
            thumbnailUrl = largestRestImage(obj.arr("images")),
            type = BrowseType.ARTIST,
        )
    }

    private fun parseRestAlbumBrowse(obj: JsonObject?): BrowseItem? {
        obj ?: return null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val artists = obj.arr("artists").orEmpty().mapNotNull { it.asObj()?.str("name") }.joinToString(", ")
        val year = obj.str("release_date")?.take(4)
        return BrowseItem(
            browseId = SpotifyIds.album(id),
            title = name,
            subtitle = listOfNotNull(artists.takeIf { it.isNotBlank() }, year).joinToString(" • "),
            thumbnailUrl = largestRestImage(obj.arr("images")),
            type = BrowseType.ALBUM,
        )
    }

    private fun parseRestPlaylistBrowse(obj: JsonObject?): BrowseItem? {
        obj ?: return null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val owner = obj.obj("owner")?.str("display_name") ?: obj.obj("owner")?.str("id").orEmpty()
        return BrowseItem(
            browseId = SpotifyIds.playlist(id),
            title = name,
            subtitle = owner.ifBlank { "Playlist" },
            thumbnailUrl = largestRestImage(obj.arr("images")),
            type = BrowseType.PLAYLIST,
        )
    }

    // -------------------------------------------------------------------------
    // Utility Helpers
    // -------------------------------------------------------------------------

    fun formatDurationMs(ms: Int): String? {
        if (ms <= 0) return null
        val totalSec = ms / 1000
        val hours = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    private fun formatCompact(n: Long): String = when {
        n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
        n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0)
        else -> n.toString()
    }

    private fun stripHtml(raw: String): String =
        raw.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").trim()

    private fun parsePathfinderArtistNames(artists: JsonObject?): String =
        artists?.arr("items").orEmpty().mapNotNull { el ->
            el.asObj()?.obj("profile")?.str("name")?.takeIf { it.isNotBlank() }
                ?: el.asObj()?.str("name")?.takeIf { it.isNotBlank() }
        }.joinToString(", ")

    private fun largestPathfinderImages(images: JsonObject?): String? =
        largestSources(images?.arr("items")?.firstOrNull()?.asObj()?.arr("sources"))

    private fun largestSources(sources: JsonArray?): String? =
        sources?.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val url = obj.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            url to (obj.int("width") ?: 0)
        }?.maxByOrNull { it.second }?.first

    private fun largestRestImage(images: JsonArray?): String? =
        images?.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val url = obj.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            url to (obj.int("width") ?: 0)
        }?.maxByOrNull { it.second }?.first
}

private fun JsonElement.asObj(): JsonObject? =
    takeIf { it !is JsonNull }?.let { runCatching { it.jsonObject }.getOrNull() }

private fun JsonObject.obj(key: String): JsonObject? = this[key]?.asObj()

private fun JsonObject.arr(key: String): JsonArray? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonArray }.getOrNull() }

private fun JsonObject.str(key: String): String? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

private fun JsonObject.int(key: String): Int? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }

private fun JsonObject.long(key: String): Long? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }

private fun JsonObject.bool(key: String): Boolean? =
    this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
