package com.music.bitchord.data

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.AccountChannel
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.PlaylistPrivacy
import com.music.bitchord.data.model.SPOTIFY_LIKED_BROWSE_ID
import com.music.bitchord.data.model.SPOTIFY_NEW_RELEASES_BROWSE_ID
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SongMenu
import com.music.bitchord.data.model.SpotifyIds
import com.music.bitchord.data.model.UserPlaylist
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.data.model.WatchTarget
import com.music.bitchord.data.model.isExactArtistMatch
import com.music.bitchord.data.model.normalizedArtistName
import com.music.bitchord.data.spotify.SpotifyApi
import com.music.bitchord.data.spotify.SpotifyAudioBridge
import com.music.bitchord.data.spotify.SpotifyHashes
import com.music.bitchord.data.spotify.SpotifyParsers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Full Spotify catalogue, account, library, search, and recommendation repository.
 *
 * Uses Spotify's Web Player Pathfinder GraphQL API paired with Spotify Web API v1
 * fallbacks so every screen — Home, Search, Library, Playlists, Albums, Artists,
 * Recents, Moods & Genres, Top Picks, and AutoPlay Radio — runs natively off Spotify.
 */
object SpotifyRepository {

    private const val TAG = "BitChord"

    const val RECENT_TITLE = "Recents"
    const val MAX_PAGES = 10
    const val LIKED_MUSIC = SPOTIFY_LIKED_BROWSE_ID
    const val PLAYLISTS_SHELF = "Playlists"

    private const val RECENT_LIMIT = 20
    private const val MIN_QUICK_PICKS = 5
    private const val SEARCH_PAGE_SIZE = 20
    private const val TRACK_PAGE_SIZE = 100
    private const val HISTORY_SHARE_MS = 5_000L
    private const val HISTORY_MEMO_MS = 120_000L

    val HOME_SUPPLEMENT_BROWSE_IDS = listOf(
        SPOTIFY_NEW_RELEASES_BROWSE_ID,
    )

    private val moodGenreShelfCache = ConcurrentHashMap<String, List<HomeShelf>>()
    private val audioVersionCache = ConcurrentHashMap<String, Song>()
    private val videoVersionCache = ConcurrentHashMap<String, Song?>()
    private val versionTimeMaps = ConcurrentHashMap<Pair<String, String>, VersionTimeMap>()
    private val historyLock = Mutex()

    @Volatile
    private var cachedUserId: String? = null

    private class HistoryMemo(val signedIn: Boolean, val at: Long, val songs: List<Song>)

    @Volatile
    private var historyMemo: HistoryMemo? = null

    data class BrowseHeader(
        val title: String,
        val subtitle: String,
        val thumbnailUrl: String?,
    )

    data class SearchPage(
        val rows: List<SearchResult>,
        val continuation: String?,
    )

    data class SongPage(
        val songs: List<Song>,
        val continuation: String?,
        val suggested: List<Song> = emptyList(),
        val library: LibraryState? = null,
        val owned: Boolean? = null,
        val header: BrowseHeader? = null,
        val description: String? = null,
    )

    fun cachedAudioVersion(videoId: String): Song? = audioVersionCache[videoId]
    fun cachedVideoVersion(videoId: String): Song? = videoVersionCache[videoId]
    fun rememberAudioVersion(videoId: String, audio: Song) { audioVersionCache[videoId] = audio }
    fun rememberVideoVersion(audioId: String, video: Song) { videoVersionCache[audioId] = video }
    fun versionTimeMap(fromId: String, toId: String): VersionTimeMap? = versionTimeMaps[fromId to toId]

    /** Opaque identity of the signed-in Spotify session, or null when signed out. */
    val sessionIdentity: String?
        get() = SpotifyApi.sessionIdentity

    private class CachedEntry<T>(val value: T, val at: Long)

    private const val PAGE_CACHE_TTL_MS = 120_000L
    private const val MAX_CACHED_PAGES = 40
    private val browsePageCache = ConcurrentHashMap<String, CachedEntry<SongPage>>()
    private val artistPageCache = ConcurrentHashMap<String, CachedEntry<ArtistPage>>()

    private fun invalidatePageCaches(browseId: String? = null) {
        if (browseId == null) {
            browsePageCache.clear()
            artistPageCache.clear()
        } else {
            browsePageCache.remove(browseId)
            browsePageCache.remove(SpotifyIds.playlist(browseId))
            browsePageCache.remove(SpotifyIds.album(browseId))
            artistPageCache.remove(browseId)
            artistPageCache.remove(SpotifyIds.artist(browseId))
        }
    }

    /** Clears in-memory session state when switching or signing out of a Spotify account. */
    fun onSessionChanged() {
        cachedUserId = null
        historyMemo = null
        moodGenreShelfCache.clear()
        invalidatePageCaches()
        SpotifyApi.clearSessionCaches()
    }

    // -------------------------------------------------------------------------
    // Home Feed & Recommendations
    // -------------------------------------------------------------------------

    suspend fun home(chipParams: String? = null): Result<HomeFeed> =
        call(if (chipParams == null) "spotify:home" else "spotify:home:chip") {
            val pathfinder = runCatching { fetchPathfinderHome(chipParams) }.getOrNull()
            if (pathfinder != null && pathfinder.shelves.isNotEmpty()) {
                rememberShelfTracks(pathfinder.shelves)
                return@call pathfinder
            }
            synthesizeRestHome(chipParams).also { rememberShelfTracks(it.shelves) }
        }

    private suspend fun fetchPathfinderHome(chipParams: String?): HomeFeed {
        val variables = buildJsonObject {
            put("timeZone", TimeZone.getDefault().id)
            put("sp_t", "")
            put("facet", chipParams.orEmpty())
            put("sectionItemsLimit", 20)
            put("homeEndUserIntegration", "INTEGRATION_WEB_PLAYER")
            put("includeEpisodeContentRatingsV2", true)
            put("includeHomeChapterVideoCards", false)
        }
        val root = SpotifyApi.gql("home", SpotifyHashes.HOME, variables, requireUser = false)
        return SpotifyParsers.parsePathfinderHome(root)
    }

    private suspend fun synthesizeRestHome(chipParams: String?): HomeFeed = coroutineScope {
        val market = SpotifyApi.currentMarket
        val signedIn = SpotifyApi.isSignedIn

        val topTracksAsync = if (signedIn) {
            async {
                runCatching {
                    SpotifyParsers.parseRestTopTracks(
                        SpotifyApi.restGet("me/top/tracks", mapOf("limit" to "20", "time_range" to "short_term"), requireUser = true),
                    )
                }.getOrDefault(emptyList())
            }
        } else null

        val topArtistsAsync = if (signedIn) {
            async {
                runCatching {
                    SpotifyParsers.parseRestTopArtists(
                        SpotifyApi.restGet("me/top/artists", mapOf("limit" to "15", "time_range" to "medium_term"), requireUser = true),
                    )
                }.getOrDefault(emptyList())
            }
        } else null

        val playlistsAsync = if (signedIn) {
            async { runCatching { fetchAllUserPlaylists(limitPages = 1) }.getOrDefault(emptyList()) }
        } else null

        val newReleasesAsync = async {
            runCatching {
                SpotifyParsers.parseRestNewReleases(
                    SpotifyApi.restGet("browse/new-releases", mapOf("limit" to "20", "country" to market)),
                )
            }.getOrDefault(emptyList())
        }

        val featuredAsync = async {
            runCatching {
                val searchTerm = when (chipParams?.lowercase(Locale.US)) {
                    "podcasts" -> "podcast"
                    else -> "Top Hits"
                }
                val (rows, _) = SpotifyParsers.parseRestSearch(
                    SpotifyApi.restGet(
                        "search",
                        mapOf("q" to searchTerm, "type" to "playlist", "limit" to "15", "market" to market),
                    ),
                )
                rows.filterIsInstance<SearchResult.Browse>().map {
                    ShelfItem(it.item.title, it.item.subtitle, it.item.thumbnailUrl, null, it.item.browseId)
                }
            }.getOrDefault(emptyList())
        }

        val shelves = mutableListOf<HomeShelf>()

        val topTracks = topTracksAsync?.await().orEmpty()
        if (topTracks.isNotEmpty()) {
            SpotifyAudioBridge.rememberAll(topTracks)
            shelves += HomeShelf(
                title = "Listen again",
                items = topTracks.map { it.asShelfItem() },
                layout = ShelfLayout.LIST,
            )
        }

        val userPlaylists = playlistsAsync?.await().orEmpty()
        val madeForYou = userPlaylists.filter {
            it.subtitle.equals("Spotify", ignoreCase = true) ||
                it.title.contains("Mix", ignoreCase = true) ||
                it.title.contains("Discover Weekly", ignoreCase = true) ||
                it.title.contains("Release Radar", ignoreCase = true)
        }
        if (madeForYou.isNotEmpty()) {
            shelves += HomeShelf(
                title = "Made for you",
                items = madeForYou.map {
                    ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId)
                },
            )
        }

        val topArtists = topArtistsAsync?.await().orEmpty()
        if (topArtists.isNotEmpty()) {
            shelves += HomeShelf(title = "Your favorite artists", items = topArtists)
        }

        val newReleases = newReleasesAsync.await()
        if (newReleases.isNotEmpty()) {
            shelves += HomeShelf(title = "New releases", items = newReleases)
        }

        val featured = featuredAsync.await()
        if (featured.isNotEmpty()) {
            shelves += HomeShelf(title = "Featured playlists", items = featured)
        }

        HomeFeed(shelves = shelves, continuation = null, chips = emptyList())
    }

    suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = call("spotify:home:recent") {
        if (!SpotifyApi.isSignedIn) return@call null
        val songs = runCatching { fetchHistory() }.getOrDefault(emptyList())
            .distinctBy { it.videoId }
            .take(RECENT_LIMIT)
        if (songs.isEmpty()) return@call null
        HomeShelf(
            title = RECENT_TITLE,
            items = songs.map { it.asShelfItem() },
            layout = ShelfLayout.LIST,
        )
    }

    suspend fun homeSupplement(browseId: String): Result<List<HomeShelf>> = call("spotify:home:$browseId") {
        when (browseId) {
            SPOTIFY_NEW_RELEASES_BROWSE_ID -> {
                val gqlItems = if (SpotifyApi.isSignedIn) {
                    runCatching {
                        val vars = buildJsonObject {
                            put("offset", 0)
                            put("limit", 20)
                            put("onlyUnPlayedItems", false)
                        }
                        SpotifyParsers.parsePathfinderWhatsNew(
                            SpotifyApi.gql("queryWhatsNewFeed", SpotifyHashes.QUERY_WHATS_NEW_FEED, vars, requireUser = true),
                        )
                    }.getOrDefault(emptyList())
                } else emptyList()
                val items = gqlItems.ifEmpty {
                    runCatching {
                        SpotifyParsers.parseRestNewReleases(
                            SpotifyApi.restGet("browse/new-releases", mapOf("limit" to "20", "country" to SpotifyApi.currentMarket)),
                        )
                    }.getOrDefault(emptyList())
                }
                if (items.isEmpty()) emptyList() else listOf(HomeShelf(title = "New releases", items = items))
            }
            else -> emptyList()
        }
    }

    suspend fun moreHome(token: String): Result<HomeFeed> =
        Result.success(HomeFeed(emptyList(), null))

    // -------------------------------------------------------------------------
    // History & Recents
    // -------------------------------------------------------------------------

    private suspend fun fetchHistory(): List<Song> = historyLock.withLock {
        val signedIn = SpotifyApi.isSignedIn
        if (!signedIn) return@withLock emptyList()
        historyMemo?.takeIf { it.signedIn == signedIn && System.currentTimeMillis() - it.at < HISTORY_SHARE_MS }
            ?.let { return@withLock it.songs }
        val gqlSongs = runCatching {
            val vars = buildJsonObject {
                putJsonArray("uris") { add("spotify:list:recents:page") }
                put("offset", 0)
                put("limit", 50)
            }
            SpotifyParsers.parsePathfinderRecents(
                SpotifyApi.gql("recents", SpotifyHashes.RECENTS, vars, requireUser = true),
            )
        }.getOrDefault(emptyList())
        val songs = gqlSongs.ifEmpty {
            val root = SpotifyApi.restGet("me/player/recently-played", mapOf("limit" to "50"), requireUser = true)
            SpotifyParsers.parseRestRecentlyPlayed(root)
        }
        SpotifyAudioBridge.rememberAll(songs)
        historyMemo = HistoryMemo(signedIn, System.currentTimeMillis(), songs)
        songs
    }

    suspend fun history(): Result<List<Song>> = call("spotify:history") { fetchHistory() }

    suspend fun recents(): Result<List<Song>> = call("spotify:recents") {
        if (!SpotifyApi.isSignedIn) return@call emptyList()
        runCatching { fetchHistory() }.getOrDefault(emptyList())
    }

    suspend fun recentHistory(): Result<List<Song>> = call("spotify:history:recent") {
        if (!SpotifyApi.isSignedIn) return@call emptyList()
        val memo = historyMemo
        if (memo != null && memo.signedIn && System.currentTimeMillis() - memo.at < HISTORY_MEMO_MS) {
            memo.songs
        } else {
            fetchHistory()
        }
    }

    suspend fun removeFromHistory(token: String): Result<Unit> = Result.success(Unit)

    fun invalidateHistoryCache() {
        historyMemo = null
    }

    // -------------------------------------------------------------------------
    // Quick Picks & Moods / Genres
    // -------------------------------------------------------------------------

    internal fun quickPicksFromHome(shelves: List<HomeShelf>, excludeSongIds: Set<String>): List<Song> {
        val qpShelf = shelves.firstOrNull {
            it.title.contains("quick", ignoreCase = true) ||
                it.title.contains("pick", ignoreCase = true) ||
                it.title.contains("mix", ignoreCase = true) ||
                it.title.contains("recommend", ignoreCase = true) ||
                it.title.contains("listen again", ignoreCase = true)
        }
        val qpSongs = qpShelf?.items?.mapNotNull { item ->
            item.videoId?.takeUnless { it in excludeSongIds }?.let { vid ->
                Song(videoId = vid, title = item.title, artist = item.subtitle, thumbnailUrl = item.thumbnailUrl)
            }
        }.orEmpty()
        if (qpSongs.size >= MIN_QUICK_PICKS) return qpSongs

        val otherSongs = shelves
            .filterNot { it === qpShelf || it.title.equals(RECENT_TITLE, ignoreCase = true) }
            .flatMap { shelf ->
                shelf.items.mapNotNull { item ->
                    item.videoId?.takeUnless { it in excludeSongIds }?.let { vid ->
                        Song(videoId = vid, title = item.title, artist = item.subtitle, thumbnailUrl = item.thumbnailUrl)
                    }
                }
            }
        return (qpSongs + otherSongs).distinctBy { it.videoId }
    }

    suspend fun quickPicks(
        excludeSongIds: Set<String> = emptySet(),
        shelves: List<HomeShelf>? = null,
    ): Result<List<Song>> = call("spotify:quickPicks") {
        val homeShelves = shelves ?: home().getOrNull()?.shelves.orEmpty()
        val fromHome = quickPicksFromHome(homeShelves, excludeSongIds)
        if (fromHome.size >= MIN_QUICK_PICKS) {
            SpotifyAudioBridge.rememberAll(fromHome)
            return@call fromHome
        }
        if (SpotifyApi.isSignedIn) {
            val top = runCatching {
                SpotifyParsers.parseRestTopTracks(
                    SpotifyApi.restGet("me/top/tracks", mapOf("limit" to "25", "time_range" to "short_term"), requireUser = true),
                )
            }.getOrDefault(emptyList())
            val combined = (fromHome + top.filterNot { it.videoId in excludeSongIds }).distinctBy { it.videoId }
            if (combined.isNotEmpty()) {
                SpotifyAudioBridge.rememberAll(combined)
                return@call combined
            }
        }
        fromHome
    }

    suspend fun moodAndGenres(): Result<List<MoodGenreSection>> = call("spotify:moods") {
        val gqlSections = runCatching {
            val vars = buildJsonObject {
                putJsonObject("pagePagination") {
                    put("offset", 0)
                    put("limit", 10)
                }
                putJsonObject("sectionPagination") {
                    put("offset", 0)
                    put("limit", 99)
                }
                put("browseEndUserIntegration", "INTEGRATION_WEB_PLAYER")
            }
            SpotifyParsers.parsePathfinderBrowseAll(
                SpotifyApi.gql("browseAll", SpotifyHashes.BROWSE_ALL, vars, requireUser = false),
            )
        }.getOrDefault(emptyList())
        if (gqlSections.isNotEmpty()) return@call gqlSections

        val root = SpotifyApi.restGet(
            "browse/categories",
            mapOf("limit" to "40", "country" to SpotifyApi.currentMarket),
        )
        SpotifyParsers.parseRestCategories(root)
    }

    suspend fun moodGenreShelves(browseId: String, params: String?): Result<List<HomeShelf>> {
        val key = "$browseId:${params.orEmpty()}"
        moodGenreShelfCache[key]?.let { return Result.success(it) }
        return call("spotify:mood:$browseId") {
            val targetUri = params?.takeIf { it.startsWith("spotify:") }
                ?: browseId.takeIf { it.startsWith("spotify:page:") || it.startsWith("spotify:section:") }
            if (targetUri != null) {
                val gqlShelves = runCatching {
                    val vars = buildJsonObject {
                        put("uri", targetUri)
                        putJsonObject("pagePagination") {
                            put("offset", 0)
                            put("limit", 10)
                        }
                        putJsonObject("sectionPagination") {
                            put("offset", 0)
                            put("limit", 20)
                        }
                        put("browseEndUserIntegration", "INTEGRATION_WEB_PLAYER")
                        put("includeEpisodeContentRatingsV2", true)
                    }
                    SpotifyParsers.parsePathfinderBrowsePage(
                        SpotifyApi.gql("browsePage", SpotifyHashes.BROWSE_PAGE, vars, requireUser = false),
                    )
                }.getOrDefault(emptyList())
                if (gqlShelves.isNotEmpty()) {
                    rememberShelfTracks(gqlShelves)
                    return@call gqlShelves
                }
            }

            val categoryId = params?.takeIf { it.isNotBlank() } ?: SpotifyIds.raw(browseId)
            val fromCategory = runCatching {
                val root = SpotifyApi.restGet(
                    "browse/categories/$categoryId/playlists",
                    mapOf("limit" to "20", "country" to SpotifyApi.currentMarket),
                )
                SpotifyParsers.parseRestCategoryPlaylists(root, categoryId.replaceFirstChar { it.uppercase() })
            }.getOrDefault(emptyList())

            if (fromCategory.isNotEmpty()) return@call fromCategory

            // Pathfinder playlist search fallback (avoids REST /v1/search 429).
            val searchQuery = categoryId.substringAfterLast(':').replace('_', ' ').replace('-', ' ')
            val rows = runCatching {
                executeSearch(searchQuery, SearchFilter.PLAYLISTS, offset = 0).rows
            }.getOrDefault(emptyList())
            val items = rows.filterIsInstance<SearchResult.Browse>().map {
                ShelfItem(it.item.title, it.item.subtitle, it.item.thumbnailUrl, null, it.item.browseId)
            }
            if (items.isEmpty()) emptyList() else listOf(HomeShelf(title = searchQuery.replaceFirstChar { it.uppercase() }, items = items))
        }.also { result -> result.getOrNull()?.takeIf { it.isNotEmpty() }?.let { moodGenreShelfCache.putIfAbsent(key, it) } }
    }

    suspend fun moodGenreArtwork(browseId: String, params: String?): Result<String?> =
        moodGenreShelves(browseId, params).map { shelves ->
            shelves.asSequence().flatMap { it.items.asSequence() }
                .mapNotNull(ShelfItem::thumbnailUrl)
                .firstOrNull()
        }

    // -------------------------------------------------------------------------
    // Search & Typeahead
    // -------------------------------------------------------------------------

    suspend fun searchPage(
        query: String,
        filter: SearchFilter,
        anonymous: Boolean = true,
    ): Result<SearchPage> = call("spotify:search:${filter.name}") {
        if (query.isBlank()) return@call SearchPage(emptyList(), null)
        if (filter == SearchFilter.LIBRARY) {
            return@call searchInUserLibrary(query)
        }
        executeSearch(query, filter, offset = 0)
    }

    suspend fun searchContinuation(token: String, filter: SearchFilter): Result<SearchPage> =
        call("spotify:search:more") {
            val parsed = parseSearchToken(token) ?: return@call SearchPage(emptyList(), null)
            executeSearch(parsed.first, parsed.second, offset = parsed.third)
        }

    suspend fun search(query: String, filter: SearchFilter): Result<List<SearchResult>> =
        searchPage(query, filter).map { it.rows }

    private fun searchTabVariables(query: String, offset: Int): JsonObject = buildJsonObject {
        put("searchTerm", query)
        put("offset", offset)
        put("limit", SEARCH_PAGE_SIZE)
        put("numberOfTopResults", SEARCH_PAGE_SIZE)
        put("includeAudiobooks", false)
        put("includeAuthors", true)
        put("includePreReleases", false)
        put("includeAlbumPreReleases", false)
        put("includeEpisodeContentRatingsV2", true)
    }

    private suspend fun executeSearch(query: String, filter: SearchFilter, offset: Int): SearchPage {
        // Pathfinder first (never hits Web API /v1/search 429s under WebPlayer tokens).
        val pathfinderRows = runCatching {
            val (opName, opHash, variables) = when (filter) {
                SearchFilter.SONGS, SearchFilter.VIDEOS -> Triple(
                    "searchTracks",
                    SpotifyHashes.SEARCH_TRACKS,
                    searchTabVariables(query, offset),
                )
                SearchFilter.ARTISTS -> Triple(
                    "searchArtists",
                    SpotifyHashes.SEARCH_ARTISTS,
                    searchTabVariables(query, offset),
                )
                SearchFilter.ALBUMS -> Triple(
                    "searchAlbums",
                    SpotifyHashes.SEARCH_ALBUMS,
                    searchTabVariables(query, offset),
                )
                SearchFilter.PLAYLISTS -> Triple(
                    "searchPlaylists",
                    SpotifyHashes.SEARCH_PLAYLISTS,
                    searchTabVariables(query, offset),
                )
                else -> Triple(
                    "searchDesktop",
                    SpotifyHashes.SEARCH_DESKTOP,
                    buildJsonObject {
                        put("searchTerm", query)
                        put("offset", offset)
                        put("limit", SEARCH_PAGE_SIZE)
                        put("numberOfTopResults", if (offset == 0) 5 else 0)
                        put("includeAudiobooks", false)
                    },
                )
            }
            val root = SpotifyApi.gql(opName, opHash, variables, requireUser = false)
            SpotifyParsers.parsePathfinderSearchDesktop(
                root,
                includeTracks = filter == SearchFilter.ALL || filter == SearchFilter.SONGS || filter == SearchFilter.VIDEOS,
                includeAlbums = filter == SearchFilter.ALL || filter == SearchFilter.ALBUMS,
                includeArtists = filter == SearchFilter.ALL || filter == SearchFilter.ARTISTS,
                includePlaylists = filter == SearchFilter.ALL || filter == SearchFilter.PLAYLISTS,
            )
        }.getOrNull()

        if (!pathfinderRows.isNullOrEmpty()) {
            rememberSearchResults(pathfinderRows)
            val deduped = pathfinderRows.distinctBy { it.identityKey() }
            val next = if (deduped.size >= SEARCH_PAGE_SIZE / 2) {
                buildSearchToken(query, filter, offset + SEARCH_PAGE_SIZE)
            } else null
            return SearchPage(deduped, next)
        }

        // REST /v1/search fallback
        val types = when (filter) {
            SearchFilter.ALL -> "track,artist,album,playlist"
            SearchFilter.SONGS, SearchFilter.VIDEOS -> "track"
            SearchFilter.ALBUMS -> "album"
            SearchFilter.ARTISTS -> "artist"
            SearchFilter.PLAYLISTS -> "playlist"
            SearchFilter.LIBRARY -> "track,album,playlist"
        }
        val root = SpotifyApi.restGet(
            "search",
            mapOf(
                "q" to query,
                "type" to types,
                "limit" to SEARCH_PAGE_SIZE.toString(),
                "offset" to offset.toString(),
                "market" to SpotifyApi.currentMarket,
            ),
        )
        val (rows, total) = SpotifyParsers.parseRestSearch(root, promoteTopTrack = filter == SearchFilter.ALL && offset == 0)
        rememberSearchResults(rows)
        val deduped = rows.distinctBy { it.identityKey() }
        val nextOffset = offset + SEARCH_PAGE_SIZE
        val continuation = if (nextOffset < total && deduped.isNotEmpty()) {
            buildSearchToken(query, filter, nextOffset)
        } else null
        return SearchPage(deduped, continuation)
    }

    private suspend fun searchInUserLibrary(query: String): SearchPage {
        val needle = query.trim().lowercase(Locale.US)
        val lib = library().getOrNull() ?: return SearchPage(emptyList(), null)
        val tracks = lib.likedSongs
            .filter { it.title.lowercase(Locale.US).contains(needle) || it.artist.lowercase(Locale.US).contains(needle) }
            .map { SearchResult.Track(it) }
        val collections = lib.shelves.flatMap { it.items }
            .filter { it.browseId != null && (it.title.lowercase(Locale.US).contains(needle) || it.subtitle.lowercase(Locale.US).contains(needle)) }
            .map {
                val id = it.browseId!!
                val type = when {
                    SpotifyIds.isArtist(id) -> BrowseType.ARTIST
                    SpotifyIds.isAlbum(id) -> BrowseType.ALBUM
                    else -> BrowseType.PLAYLIST
                }
                SearchResult.Browse(
                    com.music.bitchord.data.model.BrowseItem(id, it.title, it.subtitle, it.thumbnailUrl, type),
                )
            }
        return SearchPage((tracks + collections).distinctBy { it.identityKey() }, null)
    }

    suspend fun searchSuggestions(input: String): Result<List<String>> = call("spotify:suggest") {
        if (input.isBlank()) return@call emptyList()
        val fast = runCatching {
            val vars = buildJsonObject {
                put("query", input)
                put("limit", 8)
                put("numberOfTopResults", 8)
                put("offset", 0)
                put("includeAuthors", true)
                put("includeAlbumPreReleases", false)
                put("includeEpisodeContentRatingsV2", true)
            }
            val root = SpotifyApi.gql("searchSuggestions", SpotifyHashes.SEARCH_SUGGESTIONS, vars, requireUser = false)
            root["data"]?.jsonObject
                ?.get("searchV2")?.jsonObject
                ?.get("topResultsV2")?.jsonObject
                ?.get("itemsV2")?.jsonArray
                ?.mapNotNull { hit ->
                    val item = hit.jsonObject["item"]?.jsonObject ?: return@mapNotNull null
                    item["text"]?.jsonPrimitive?.contentOrNull
                        ?: item["data"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                        ?: item["data"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                }
                ?.distinct()
                ?.take(8)
        }.getOrNull()
        if (!fast.isNullOrEmpty()) return@call fast

        val page = executeSearch(input, SearchFilter.ALL, offset = 0)
        page.rows.mapNotNull { row ->
            when (row) {
                is SearchResult.TopTrack -> row.song.title
                is SearchResult.Track -> row.song.title
                is SearchResult.Browse -> row.item.title
            }
        }.distinct().take(8)
    }

    suspend fun searchTypeahead(input: String): Result<SearchPage> = call("spotify:typeahead") {
        if (input.isBlank()) return@call SearchPage(emptyList(), null)
        val page = executeSearch(input, SearchFilter.ALL, offset = 0)
        SearchPage(page.rows.take(10), null)
    }

    private fun SearchResult.identityKey(): String = when (this) {
        is SearchResult.TopTrack -> "v:${song.videoId}"
        is SearchResult.Track -> "v:${song.videoId}"
        is SearchResult.Browse -> "b:${item.browseId}"
    }

    // -------------------------------------------------------------------------
    // Video / Audio Version Compatibility (No-op on Spotify: tracks are audio)
    // -------------------------------------------------------------------------

    suspend fun resolveAudio(song: Song): Song = song
    suspend fun resolveVideo(song: Song): Song? = null

    // -------------------------------------------------------------------------
    // Account & Library
    // -------------------------------------------------------------------------

    suspend fun account(): Result<Account> = call("spotify:account") {
        val gql = runCatching {
            val gqlRoot = SpotifyApi.gql(
                operation = "profileAttributes",
                hash = SpotifyHashes.PROFILE_ATTRIBUTES,
                variables = buildJsonObject {},
                requireUser = true,
            )
            SpotifyParsers.parseGqlUserId(gqlRoot)?.let { cachedUserId = it }
            SpotifyParsers.parseGqlAccount(gqlRoot)
        }.getOrNull()
        if (gql != null) return@call gql

        val root = SpotifyApi.restGet("me", requireUser = true)
        SpotifyParsers.parseUserId(root)?.let { cachedUserId = it }
        SpotifyParsers.parseRestAccount(root)
    }

    suspend fun accountChannels(): Result<List<AccountChannel>> = Result.success(emptyList())

    private suspend fun ensureUserId(): String {
        cachedUserId?.let { return it }
        val gqlId = runCatching {
            val gqlRoot = SpotifyApi.gql(
                operation = "profileAttributes",
                hash = SpotifyHashes.PROFILE_ATTRIBUTES,
                variables = buildJsonObject {},
                requireUser = true,
            )
            SpotifyParsers.parseGqlUserId(gqlRoot)
        }.getOrNull()
        if (gqlId != null) {
            cachedUserId = gqlId
            return gqlId
        }
        val id = SpotifyParsers.parseUserId(SpotifyApi.restGet("me", requireUser = true))
            ?: error("Could not resolve Spotify user id")
        cachedUserId = id
        return id
    }

    suspend fun library(): Result<LibraryPage> = call("spotify:library") {
        if (!SpotifyApi.isSignedIn) {
            return@call LibraryPage(emptyList(), emptyList(), emptyList(), null)
        }
        coroutineScope {
            val likedAsync = async { runCatching { fetchLikedPage(offset = 0) }.getOrNull() }
            val playlistsAsync = async { runCatching { fetchAllUserPlaylists(limitPages = 6) }.getOrDefault(emptyList()) }
            val albumsAsync = async {
                runCatching {
                    val vars = libraryV3Vars(filter = "Albums", limit = 50, offset = 0)
                    SpotifyParsers.parsePathfinderLibraryAlbums(
                        SpotifyApi.gql("libraryV3", SpotifyHashes.LIBRARY_V3, vars, requireUser = true),
                    )
                }.getOrElse {
                    runCatching {
                        SpotifyParsers.parseRestSavedAlbums(
                            SpotifyApi.restGet("me/albums", mapOf("limit" to "50"), requireUser = true),
                        )
                    }.getOrDefault(emptyList())
                }
            }
            val artistsAsync = async {
                runCatching {
                    val vars = libraryV3Vars(filter = "Artists", limit = 50, offset = 0)
                    SpotifyParsers.parsePathfinderLibraryArtists(
                        SpotifyApi.gql("libraryV3", SpotifyHashes.LIBRARY_V3, vars, requireUser = true),
                    )
                }.getOrElse {
                    runCatching {
                        SpotifyParsers.parseRestFollowedArtists(
                            SpotifyApi.restGet("me/following", mapOf("type" to "artist", "limit" to "50"), requireUser = true),
                        )
                    }.getOrDefault(emptyList())
                }
            }

            val likedPage = likedAsync.await()
            val likedSongs = likedPage?.songs.orEmpty()
            SpotifyAudioBridge.rememberAll(likedSongs)
            if (likedSongs.isNotEmpty()) {
                LikeState.seedLiked(likedSongs.mapTo(HashSet()) { it.videoId })
            }
            val likedNextOffset = likedPage?.rawCount ?: 0
            val likedContinuation = if (likedPage != null && likedNextOffset > 0 && likedNextOffset < likedPage.total) {
                "sp:liked:$likedNextOffset"
            } else null

            val playlistItems = playlistsAsync.await().map {
                ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId)
            }
            val albumItems = albumsAsync.await()
            val artistItems = artistsAsync.await()

            val shelves = buildList {
                if (playlistItems.isNotEmpty()) add(HomeShelf(PLAYLISTS_SHELF, playlistItems))
                if (albumItems.isNotEmpty()) add(HomeShelf("Albums", albumItems))
                if (artistItems.isNotEmpty()) add(HomeShelf("Artists", artistItems))
            }

            LibraryPage(
                likedSongs = likedSongs,
                librarySongs = likedSongs,
                shelves = shelves,
                likedContinuation = likedContinuation,
            )
        }
    }

    suspend fun syncLikedMusic(
        firstToken: String?,
        loadNext: suspend (String) -> SongPage? = { moreSongs(it).getOrNull() },
    ) {
        if (firstToken == null) return
        val seen = HashSet<String>()
        var next: String? = firstToken
        while (next != null && seen.add(next)) {
            val page = loadNext(next) ?: return
            LikeState.seedLiked(page.songs.mapTo(HashSet()) { it.videoId })
            next = page.continuation
        }
    }

    // -------------------------------------------------------------------------
    // Browse: Playlists, Liked Songs, Albums, Artists
    // -------------------------------------------------------------------------

    suspend fun browseSongs(browseId: String): Result<SongPage> = call("spotify:browse:$browseId") {
        if (!SpotifyIds.isLiked(browseId)) {
            val cached = browsePageCache[browseId]
            if (cached != null && System.currentTimeMillis() - cached.at < PAGE_CACHE_TTL_MS) {
                SpotifyAudioBridge.rememberAll(cached.value.songs)
                return@call cached.value
            }
        }
        val page = when {
            SpotifyIds.isLiked(browseId) -> {
                val parsed = fetchLikedPage(offset = 0)
                SpotifyAudioBridge.rememberAll(parsed.songs)
                val next = if (parsed.rawCount > 0 && parsed.rawCount < parsed.total) {
                    "sp:liked:${parsed.rawCount}"
                } else null
                SongPage(
                    songs = parsed.songs,
                    continuation = next,
                    owned = true,
                    header = BrowseHeader("Liked Songs", "${parsed.total} songs", SpotifyParsers.LIKED_COVER),
                )
            }
            SpotifyIds.isAlbum(browseId) -> fetchAlbumPage(browseId, offset = 0)
            else -> fetchPlaylistSongPage(browseId, offset = 0)
        }
        if (!SpotifyIds.isLiked(browseId) && page.songs.isNotEmpty()) {
            if (browsePageCache.size > MAX_CACHED_PAGES) browsePageCache.clear()
            browsePageCache[browseId] = CachedEntry(page, System.currentTimeMillis())
        }
        page
    }

    suspend fun moreSongs(token: String): Result<SongPage> = call("spotify:browse:more") {
        when {
            token.startsWith("sp:liked:") -> {
                val offset = token.removePrefix("sp:liked:").toIntOrNull() ?: return@call SongPage(emptyList(), null)
                val parsed = fetchLikedPage(offset)
                SpotifyAudioBridge.rememberAll(parsed.songs)
                val nextOffset = offset + parsed.rawCount
                val next = if (parsed.rawCount > 0 && nextOffset < parsed.total) "sp:liked:$nextOffset" else null
                SongPage(songs = parsed.songs, continuation = next)
            }
            token.startsWith("sp:playlist:") -> {
                val rest = token.removePrefix("sp:playlist:")
                val rawId = rest.substringBefore(':')
                val offset = rest.substringAfter(':', "").toIntOrNull() ?: return@call SongPage(emptyList(), null)
                fetchPlaylistSongPage(SpotifyIds.playlist(rawId), offset = offset, includeMeta = false)
            }
            token.startsWith("sp:album:") -> {
                val rest = token.removePrefix("sp:album:")
                val rawId = rest.substringBefore(':')
                val offset = rest.substringAfter(':', "").toIntOrNull() ?: return@call SongPage(emptyList(), null)
                fetchAlbumTracksContinuation(rawId, offset)
            }
            else -> SongPage(emptyList(), null)
        }
    }

    suspend fun allSongs(browseId: String): Result<List<Song>> = call("spotify:all:$browseId") {
        val out = mutableListOf<Song>()
        var page = browseSongs(browseId).getOrThrow()
        out += page.songs
        var pages = 1
        while (page.continuation != null && pages++ < MAX_PAGES) {
            page = moreSongs(page.continuation!!).getOrNull() ?: break
            out += page.songs
        }
        out
    }

    suspend fun playlistOwned(browseId: String): Result<Boolean?> = call("spotify:owner:$browseId") {
        if (SpotifyIds.isLiked(browseId)) return@call true
        if (!SpotifyApi.isSignedIn || !SpotifyIds.isPlaylist(browseId)) return@call null
        val me = runCatching { ensureUserId() }.getOrNull() ?: return@call null
        val rawId = SpotifyIds.raw(browseId)
        val ownerId = runCatching {
            val vars = buildJsonObject {
                put("uri", "spotify:playlist:$rawId")
                put("offset", 0)
                put("limit", 1)
                put("enableWatchFeedEntrypoint", false)
            }
            SpotifyParsers.parsePathfinderPlaylistPage(
                SpotifyApi.gql("fetchPlaylist", SpotifyHashes.FETCH_PLAYLIST, vars),
                offset = 0,
            ).ownerId
        }.getOrNull() ?: runCatching {
            SpotifyApi.restGet("playlists/$rawId", mapOf("fields" to "owner(id)"))["owner"]
                ?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        ownerId?.let { it.equals(me, ignoreCase = true) }
    }

    private suspend fun fetchLikedPage(offset: Int): SpotifyParsers.ParsedPlaylistPage {
        var gqlError: Throwable? = null
        val gql = runCatching {
            val vars = buildJsonObject {
                put("offset", offset)
                put("limit", 50)
            }
            SpotifyParsers.parsePathfinderLikedTracksPage(
                SpotifyApi.gql("fetchLibraryTracks", SpotifyHashes.FETCH_LIBRARY_TRACKS, vars, requireUser = true),
                offset = offset,
            )
        }.onFailure { err ->
            if (err is CancellationException) throw err
            gqlError = err
            Log.w(TAG, "fetchLibraryTracks GQL failed: ${err.message}")
        }.getOrNull()
        if (gql != null) return gql

        return try {
            val root = SpotifyApi.restGet(
                "me/tracks",
                mapOf("limit" to "50", "offset" to offset.toString(), "market" to SpotifyApi.currentMarket),
                requireUser = true,
            )
            SpotifyParsers.parseRestLikedTracksPage(root, offset)
        } catch (restErr: Throwable) {
            if (restErr is CancellationException) throw restErr
            throw gqlError ?: restErr
        }
    }

    private suspend fun fetchPlaylistSongPage(
        browseId: String,
        offset: Int,
        includeMeta: Boolean = true,
    ): SongPage {
        val rawId = SpotifyIds.raw(browseId)
        val requireUser = SpotifyApi.isSignedIn
        var gqlError: Throwable? = null
        val parsed = runCatching {
            val vars = buildJsonObject {
                put("uri", "spotify:playlist:$rawId")
                put("offset", offset)
                put("limit", 50)
                put("enableWatchFeedEntrypoint", false)
                put("includeEpisodeContentRatingsV2", true)
            }
            SpotifyParsers.parsePathfinderPlaylistPage(
                SpotifyApi.gql("fetchPlaylist", SpotifyHashes.FETCH_PLAYLIST, vars, requireUser = requireUser),
                offset = offset,
            )
        }.recoverCatching { firstErr ->
            if (firstErr is CancellationException) throw firstErr
            gqlError = firstErr
            Log.w(TAG, "fetchPlaylist primary GQL failed for $rawId: ${firstErr.message}; trying legacy hash")
            val legacyVars = buildJsonObject {
                put("uri", "spotify:playlist:$rawId")
                put("offset", offset)
                put("limit", 50)
                put("enableWatchFeedEntrypoint", false)
            }
            SpotifyParsers.parsePathfinderPlaylistPage(
                SpotifyApi.gql("fetchPlaylist", SpotifyHashes.FETCH_PLAYLIST_LEGACY, legacyVars, requireUser = requireUser),
                offset = offset,
            )
        }.getOrElse { secondErr ->
            if (secondErr is CancellationException) throw secondErr
            val primaryErr = gqlError ?: secondErr
            try {
                if (offset == 0 && includeMeta) {
                    SpotifyParsers.parseRestPlaylistMeta(
                        SpotifyApi.restGet(
                            "playlists/$rawId",
                            mapOf("market" to SpotifyApi.currentMarket),
                            requireUser = requireUser,
                        ),
                    )
                } else {
                    SpotifyParsers.parseRestPlaylistTracksPage(
                        SpotifyApi.restGet(
                            "playlists/$rawId/tracks",
                            mapOf("limit" to "50", "offset" to offset.toString(), "market" to SpotifyApi.currentMarket),
                            requireUser = requireUser,
                        ),
                        offset = offset,
                    )
                }
            } catch (restErr: Throwable) {
                if (restErr is CancellationException) throw restErr
                throw primaryErr
            }
        }
        SpotifyAudioBridge.rememberAll(parsed.songs)
        val nextOffset = offset + parsed.rawCount
        val next = if (parsed.rawCount > 0 && nextOffset < parsed.total) "sp:playlist:$rawId:$nextOffset" else null
        if (!includeMeta) return SongPage(songs = parsed.songs, continuation = next)

        val me = cachedUserId ?: if (SpotifyApi.isSignedIn) runCatching { ensureUserId() }.getOrNull() else null
        val owned = if (me != null && parsed.ownerId != null) parsed.ownerId.equals(me, ignoreCase = true) else null

        return SongPage(
            songs = parsed.songs,
            continuation = next,
            library = null,
            owned = owned,
            header = parsed.title?.let { BrowseHeader(it, parsed.subtitle.orEmpty(), parsed.thumbnailUrl) },
            description = parsed.description,
        )
    }

    private suspend fun fetchAlbumPage(browseId: String, offset: Int): SongPage {
        val rawId = SpotifyIds.raw(browseId)
        val parsed = runCatching {
            val vars = buildJsonObject {
                put("uri", "spotify:album:$rawId")
                put("locale", "")
                put("offset", offset)
                put("limit", TRACK_PAGE_SIZE)
            }
            SpotifyParsers.parsePathfinderAlbum(
                SpotifyApi.gql("getAlbum", SpotifyHashes.GET_ALBUM, vars),
            )
        }.getOrNull() ?: SpotifyParsers.parseRestAlbum(
            SpotifyApi.restGet("albums/$rawId", mapOf("market" to SpotifyApi.currentMarket)),
        ) ?: error("Album $browseId not found")

        SpotifyAudioBridge.rememberAll(parsed.songs)
        val saved = parsed.saved ?: if (SpotifyApi.isSignedIn) {
            runCatching { checkAlbumSaved(rawId) }.getOrNull()
        } else null
        val next = if (parsed.songs.size in 1 until parsed.totalTracks) {
            "sp:album:$rawId:${parsed.songs.size}"
        } else null

        return SongPage(
            songs = parsed.songs,
            continuation = next,
            library = saved?.let { LibraryState(playlistId = SpotifyIds.album(rawId), saved = it) },
            header = parsed.title?.let { BrowseHeader(it, parsed.subtitle.orEmpty(), parsed.thumbnailUrl) },
            description = parsed.description,
        )
    }

    private suspend fun fetchAlbumTracksContinuation(rawId: String, offset: Int): SongPage {
        val root = SpotifyApi.restGet(
            "albums/$rawId/tracks",
            mapOf("limit" to "50", "offset" to offset.toString(), "market" to SpotifyApi.currentMarket),
        )
        val rawItems = root["items"]?.jsonArray.orEmpty()
        val songs = rawItems.mapNotNull { el ->
            SpotifyParsers.parseRestTrack(runCatching { el.jsonObject }.getOrNull())
                ?.copy(albumId = SpotifyIds.album(rawId))
        }
        SpotifyAudioBridge.rememberAll(songs)
        val total = root["total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: (offset + rawItems.size)
        val nextOffset = offset + rawItems.size
        val next = if (rawItems.isNotEmpty() && nextOffset < total) "sp:album:$rawId:$nextOffset" else null
        return SongPage(songs = songs, continuation = next)
    }

    suspend fun artistPage(browseId: String): Result<ArtistPage> = call("spotify:artist:$browseId") {
        val rawId = SpotifyIds.raw(browseId)
        val artistBrowseId = SpotifyIds.artist(rawId)
        val cached = artistPageCache[artistBrowseId]
        if (cached != null && System.currentTimeMillis() - cached.at < PAGE_CACHE_TTL_MS) {
            SpotifyAudioBridge.rememberAll(cached.value.songs)
            return@call cached.value
        }
        val gql = runCatching {
            val vars = buildJsonObject {
                put("uri", artistBrowseId)
                put("locale", "")
                put("preReleaseV2", false)
            }
            SpotifyParsers.parsePathfinderArtist(
                SpotifyApi.gql("queryArtistOverview", SpotifyHashes.QUERY_ARTIST_OVERVIEW, vars),
                artistBrowseId,
            )
        }.getOrNull()
        if (gql != null) {
            SpotifyAudioBridge.rememberAll(gql.songs)
            if (artistPageCache.size > MAX_CACHED_PAGES) artistPageCache.clear()
            artistPageCache[artistBrowseId] = CachedEntry(gql, System.currentTimeMillis())
            return@call gql
        }

        coroutineScope {
            val market = SpotifyApi.currentMarket
            val artistAsync = async { SpotifyApi.restGet("artists/$rawId") }
            val topAsync = async {
                runCatching { SpotifyApi.restGet("artists/$rawId/top-tracks", mapOf("market" to market)) }.getOrNull()
            }
            val albumsAsync = async {
                runCatching {
                    SpotifyApi.restGet(
                        "artists/$rawId/albums",
                        mapOf("include_groups" to "album,single", "limit" to "30", "market" to market),
                    )
                }.getOrNull()
            }
            val relatedAsync = async {
                runCatching { SpotifyApi.restGet("artists/$rawId/related-artists") }.getOrNull()
            }
            val followingAsync = if (SpotifyApi.isSignedIn) {
                async { runCatching { checkArtistFollowed(rawId) }.getOrNull() }
            } else null

            SpotifyParsers.parseRestArtist(
                artistObj = artistAsync.await(),
                topTracksObj = topAsync.await(),
                albumsObj = albumsAsync.await(),
                relatedObj = relatedAsync.await(),
                following = followingAsync?.await(),
            ).also { SpotifyAudioBridge.rememberAll(it.songs) }
        }
    }

    suspend fun artistLanding(browseId: String): Result<ArtistPage> = artistPage(browseId)

    suspend fun findArtistPageId(name: String): Result<String?> = call("spotify:artistByName:$name") {
        if (normalizedArtistName(name).isEmpty()) return@call null
        searchPage(name, SearchFilter.ARTISTS).getOrNull()?.rows.orEmpty()
            .filterIsInstance<SearchResult.Browse>()
            .map { it.item }
            .firstOrNull { it.type == BrowseType.ARTIST && isExactArtistMatch(it.title, name) }
            ?.browseId
    }

    // -------------------------------------------------------------------------
    // Track Links, Menu, Rating, Saves & Follows
    // -------------------------------------------------------------------------

    suspend fun trackLinks(videoId: String): Result<Song> = call("spotify:track:$videoId") {
        val rawId = SpotifyIds.raw(videoId)
        val gqlSong = runCatching {
            val vars = buildJsonObject {
                put("uri", "spotify:track:$rawId")
                put("includeVideoAssociationItems", false)
            }
            SpotifyParsers.parsePathfinderTrackUnion(
                SpotifyApi.gql("getTrack", SpotifyHashes.GET_TRACK, vars),
            )
        }.getOrNull()
        val song = gqlSong ?: run {
            val root = SpotifyApi.restGet("tracks/$rawId", mapOf("market" to SpotifyApi.currentMarket))
            SpotifyParsers.parseRestTrack(root) ?: error("Spotify track not found: $videoId")
        }
        SpotifyAudioBridge.remember(song)
        song
    }

    suspend fun songMenu(videoId: String): Result<SongMenu> = call("spotify:menu:$videoId") {
        val rawId = SpotifyIds.raw(videoId)
        val cachedLiked = LikeState.overrides.value[videoId] == LikeStatus.LIKE
        val liked = if (SpotifyApi.isSignedIn && SpotifyIds.isTrack(videoId)) {
            runCatching { checkTrackSaved(rawId) }.getOrNull() ?: cachedLiked
        } else {
            cachedLiked
        }
        SongMenu(
            likeStatus = if (liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT,
            inLibrary = liked,
            addToLibraryToken = "sp:like:add:$videoId",
            removeFromLibraryToken = "sp:like:remove:$videoId",
        )
    }

    suspend fun rate(videoId: String, status: LikeStatus): Result<Unit> = call("spotify:rate:$videoId") {
        val trackUri = SpotifyIds.track(videoId)
        val rawId = SpotifyIds.raw(videoId)
        val add = status == LikeStatus.LIKE
        mutateLibraryItem(
            uri = trackUri,
            add = add,
            restFallback = {
                val method = if (add) "PUT" else "DELETE"
                SpotifyApi.restSend(method, "me/tracks", query = mapOf("ids" to rawId), requireUser = true)
            },
        )
    }

    suspend fun setLibraryStatus(token: String): Result<Unit> = call("spotify:library:status") {
        when {
            token.startsWith("sp:like:add:") -> rate(token.removePrefix("sp:like:add:"), LikeStatus.LIKE).getOrThrow()
            token.startsWith("sp:like:remove:") -> rate(token.removePrefix("sp:like:remove:"), LikeStatus.INDIFFERENT).getOrThrow()
        }
    }

    suspend fun releaseLibraryState(browseId: String): Result<LibraryState?> = call("spotify:libraryState:$browseId") {
        if (!SpotifyApi.isSignedIn) return@call null
        val rawId = SpotifyIds.raw(browseId)
        when {
            SpotifyIds.isAlbum(browseId) -> LibraryState(SpotifyIds.album(rawId), checkAlbumSaved(rawId))
            SpotifyIds.isPlaylist(browseId) && !SpotifyIds.isLiked(browseId) -> {
                val me = ensureUserId()
                LibraryState(SpotifyIds.playlist(rawId), checkPlaylistFollowed(rawId, me))
            }
            else -> null
        }
    }

    suspend fun setSaved(playlistId: String, saved: Boolean): Result<Unit> = call("spotify:save:$playlistId") {
        val rawId = SpotifyIds.raw(playlistId)
        val method = if (saved) "PUT" else "DELETE"
        if (SpotifyIds.isAlbum(playlistId)) {
            mutateLibraryItem(
                uri = SpotifyIds.album(rawId),
                add = saved,
                restFallback = {
                    SpotifyApi.restSend(method, "me/albums", query = mapOf("ids" to rawId), requireUser = true)
                },
            )
        } else {
            SpotifyApi.restSend(method, "playlists/$rawId/followers", requireUser = true)
        }
        invalidatePageCaches(playlistId)
        Unit
    }

    suspend fun setSubscribed(channelId: String, subscribed: Boolean): Result<Unit> =
        call("spotify:follow:$channelId") {
            val rawId = SpotifyIds.raw(channelId)
            val method = if (subscribed) "PUT" else "DELETE"
            mutateLibraryItem(
                uri = SpotifyIds.artist(rawId),
                add = subscribed,
                restFallback = {
                    SpotifyApi.restSend(
                        method,
                        "me/following",
                        query = mapOf("type" to "artist", "ids" to rawId),
                        requireUser = true,
                    )
                },
            )
            invalidatePageCaches(channelId)
            Unit
        }

    private suspend fun mutateLibraryItem(
        uri: String,
        add: Boolean,
        restFallback: suspend () -> Unit,
    ) {
        val op = if (add) "addToLibrary" else "removeFromLibrary"
        val hash = if (add) SpotifyHashes.ADD_TO_LIBRARY else SpotifyHashes.REMOVE_FROM_LIBRARY
        val vars = buildJsonObject {
            putJsonArray("libraryItemUris") { add(uri) }
            if (add) put("interactionId", java.util.UUID.randomUUID().toString())
        }
        var gqlErr: Throwable? = null
        val ok = runCatching {
            SpotifyApi.gql(op, hash, vars, requireUser = true)
            true
        }.onFailure { err ->
            if (err is CancellationException) throw err
            gqlErr = err
            Log.w(TAG, "$op failed for $uri: ${err.message}")
        }.getOrDefault(false)
        if (ok) return

        try {
            restFallback()
        } catch (restErr: Throwable) {
            if (restErr is CancellationException) throw restErr
            throw gqlErr ?: restErr
        }
    }

    // -------------------------------------------------------------------------
    // Playlists CRUD
    // -------------------------------------------------------------------------

    suspend fun userPlaylists(): Result<List<UserPlaylist>> = call("spotify:playlists") {
        if (!SpotifyApi.isSignedIn) return@call emptyList()
        fetchAllUserPlaylists(limitPages = 10)
    }

    suspend fun libraryPlaylists(): Result<List<ShelfItem>> = call("spotify:libraryPlaylists") {
        if (!SpotifyApi.isSignedIn) return@call emptyList()
        val playlists = fetchAllUserPlaylists(limitPages = 4)
        listOf(
            ShelfItem(
                title = "Liked Songs",
                subtitle = "Spotify",
                thumbnailUrl = SpotifyParsers.LIKED_COVER,
                videoId = null,
                browseId = LIKED_MUSIC,
            ),
        ) + playlists.map { ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId) }
    }

    private fun libraryV3Vars(filter: String, limit: Int, offset: Int): JsonObject = buildJsonObject {
        putJsonArray("filters") { add(filter) }
        put("order", null as String?)
        put("textFilter", "")
        putJsonArray("features") {
            add("LIKED_SONGS")
            add("YOUR_EPISODES_V2")
            add("PRERELEASES")
            add("PRERELEASES_V2")
            add("CLIPS")
            add("EVENTS")
        }
        put("limit", limit)
        put("offset", offset)
        put("flatten", false)
        putJsonArray("expandedFolders") {}
        put("folderUri", null as String?)
        put("includeFoldersWhenFlattening", true)
    }

    private suspend fun fetchAllUserPlaylists(limitPages: Int): List<UserPlaylist> {
        val out = mutableListOf<UserPlaylist>()
        var offset = 0
        var pages = 0
        while (pages++ < limitPages) {
            var gqlErr: Throwable? = null
            val (items, total, raw) = runCatching {
                val vars = libraryV3Vars(filter = "Playlists", limit = 50, offset = offset)
                SpotifyParsers.parsePathfinderLibraryPlaylists(
                    SpotifyApi.gql("libraryV3", SpotifyHashes.LIBRARY_V3, vars, requireUser = true),
                )
            }.onFailure { err ->
                if (err is CancellationException) throw err
                gqlErr = err
                Log.w(TAG, "libraryV3 playlists failed: ${err.message}")
            }.getOrElse {
                try {
                    SpotifyParsers.parseRestUserPlaylists(
                        SpotifyApi.restGet("me/playlists", mapOf("limit" to "50", "offset" to offset.toString()), requireUser = true),
                    )
                } catch (restErr: Throwable) {
                    if (restErr is CancellationException) throw restErr
                    throw gqlErr ?: restErr
                }
            }
            out += items
            offset += raw
            if (raw == 0 || offset >= total) break
        }
        return out
    }

    suspend fun createPlaylist(
        title: String,
        privacy: PlaylistPrivacy,
        videoIds: List<String> = emptyList(),
    ): Result<String> = call("spotify:playlist:create") {
        val userId = ensureUserId()
        val body = buildJsonObject {
            put("name", title)
            put("public", privacy == PlaylistPrivacy.PUBLIC)
        }
        val created = SpotifyApi.restSend("POST", "users/$userId/playlists", body = body, requireUser = true)
            ?: error("Spotify did not return the new playlist")
        val playlistId = created["id"]?.jsonPrimitive?.contentOrNull
            ?: error("Spotify new playlist had no id")
        if (videoIds.isNotEmpty()) {
            addToPlaylist(playlistId, videoIds).getOrThrow()
        }
        playlistId
    }

    suspend fun addToPlaylist(
        playlistId: String,
        videoIds: List<String>,
    ): Result<Map<String, String>> = call("spotify:playlist:add") {
        val rawPlaylistId = SpotifyIds.raw(playlistId)
        val uris = videoIds.map { SpotifyIds.track(it) }
        uris.chunked(100).forEach { batch ->
            val body = buildJsonObject {
                putJsonArray("uris") { batch.forEach { add(it) } }
            }
            SpotifyApi.restSend("POST", "playlists/$rawPlaylistId/tracks", body = body, requireUser = true)
        }
        invalidatePageCaches(playlistId)
        videoIds.associateWith { it }
    }

    suspend fun removeFromPlaylist(
        playlistId: String,
        entries: List<Pair<String, String>>,
    ): Result<Unit> = call("spotify:playlist:remove") {
        val rawPlaylistId = SpotifyIds.raw(playlistId)
        entries.chunked(100).forEach { batch ->
            val body = buildJsonObject {
                putJsonArray("tracks") {
                    batch.forEach { (_, trackId) ->
                        addJsonObject { put("uri", SpotifyIds.track(trackId)) }
                    }
                }
            }
            SpotifyApi.restSend("DELETE", "playlists/$rawPlaylistId/tracks", body = body, requireUser = true)
        }
        invalidatePageCaches(playlistId)
        Unit
    }

    suspend fun playlistEntries(browseId: String): Result<List<Song>> = allSongs(browseId)

    suspend fun reorderPlaylist(
        playlistId: String,
        current: List<String>,
        target: List<String>,
    ): Result<Unit> = call("spotify:playlist:reorder") {
        val rawPlaylistId = SpotifyIds.raw(playlistId)
        val working = current.toMutableList()
        for (targetIndex in target.indices) {
            val wantedId = target[targetIndex]
            val currentIndex = working.indexOf(wantedId)
            if (currentIndex == -1 || currentIndex == targetIndex) continue
            val insertBefore = if (targetIndex > currentIndex) targetIndex + 1 else targetIndex
            val body = buildJsonObject {
                put("range_start", currentIndex)
                put("insert_before", insertBefore)
                put("range_length", 1)
            }
            SpotifyApi.restSend("PUT", "playlists/$rawPlaylistId/tracks", body = body, requireUser = true)
            val moved = working.removeAt(currentIndex)
            working.add(targetIndex, moved)
        }
        invalidatePageCaches(playlistId)
        Unit
    }

    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> =
        call("spotify:playlist:rename") {
            val rawId = SpotifyIds.raw(playlistId)
            val body = buildJsonObject { put("name", title) }
            SpotifyApi.restSend("PUT", "playlists/$rawId", body = body, requireUser = true)
            invalidatePageCaches(playlistId)
            Unit
        }

    suspend fun deletePlaylist(playlistId: String): Result<Unit> =
        call("spotify:playlist:delete") {
            val rawId = SpotifyIds.raw(playlistId)
            SpotifyApi.restSend("DELETE", "playlists/$rawId/followers", requireUser = true)
            invalidatePageCaches(playlistId)
            Unit
        }

    // -------------------------------------------------------------------------
    // Radio, Watch Queues & Made-For-You Mixes
    // -------------------------------------------------------------------------

    suspend fun radio(videoId: String, preferVideo: Boolean = false): Result<List<Song>> =
        call("spotify:radio:$videoId") {
            val seedUri = when {
                videoId.startsWith("spotify:artist:") -> videoId
                else -> SpotifyIds.track(videoId)
            }

            // 1. Spotify's own track/artist radio station via spclient inspiredby-mix.
            val stationUri = runCatching {
                val root = SpotifyApi.spclientGet(
                    "inspiredby-mix/v2/seed_to_playlist/$seedUri",
                    mapOf("response-format" to "json"),
                )
                root["mediaItems"]?.jsonArray?.firstOrNull()?.jsonObject?.get("uri")?.jsonPrimitive?.contentOrNull
            }.getOrNull()

            if (!stationUri.isNullOrBlank()) {
                val songs = runCatching { browseSongs(SpotifyIds.playlist(stationUri)).getOrNull()?.songs }
                    .getOrNull().orEmpty()
                if (songs.isNotEmpty()) {
                    SpotifyAudioBridge.rememberAll(songs)
                    return@call songs
                }
            }

            // 2. Fallback: seed artist's top tracks + related artists' top tracks.
            val artistId = if (seedUri.startsWith("spotify:artist:")) {
                seedUri
            } else {
                trackLinks(seedUri).getOrNull()?.artistId
            } ?: return@call emptyList()

            val artistData = artistPage(artistId).getOrNull() ?: return@call emptyList()
            val relatedArtistIds = artistData.sections
                .firstOrNull { it.title.contains("Fans also like", ignoreCase = true) }
                ?.items
                ?.mapNotNull { it.browseId }
                ?.take(3)
                .orEmpty()

            val relatedTracks = coroutineScope {
                relatedArtistIds.map { relId ->
                    async {
                        runCatching { artistPage(relId).getOrNull()?.songs.orEmpty() }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }

            val combined = (artistData.songs + relatedTracks)
                .distinctBy { it.videoId }
                .filterNot { it.videoId == seedUri }
                .shuffled()
            SpotifyAudioBridge.rememberAll(combined)
            combined
        }

    suspend fun watchQueue(target: WatchTarget): Result<List<Song>> = call("spotify:watch:${target.playlistId}") {
        val pid = target.playlistId
        when {
            pid.startsWith("spotify:radio:artist:") -> {
                val artistId = SpotifyIds.artist(pid.removePrefix("spotify:radio:artist:"))
                radio(artistId).getOrThrow()
            }
            pid.startsWith("spotify:shuffle:artist:") -> {
                val artistId = SpotifyIds.artist(pid.removePrefix("spotify:shuffle:artist:"))
                artistPage(artistId).getOrThrow().songs.shuffled()
            }
            pid.startsWith("RDAMVM") && target.videoId != null -> {
                radio(target.videoId).getOrThrow()
            }
            else -> allSongs(SpotifyIds.playlist(pid)).getOrThrow()
        }
    }

    suspend fun playlistAsAudio(playlistId: String): Result<List<Song>> =
        allSongs(SpotifyIds.playlist(playlistId))

    suspend fun mixedForYou(): Result<List<ShelfItem>> = call("spotify:mixedForYou") {
        if (!SpotifyApi.isSignedIn) return@call emptyList()
        val fromHome = runCatching { home().getOrNull()?.shelves.orEmpty() }.getOrDefault(emptyList())
            .filter {
                it.title.contains("Made for", ignoreCase = true) ||
                    it.title.contains("Mix", ignoreCase = true)
            }
            .flatMap { it.items }
            .filter { it.browseId != null }
        if (fromHome.isNotEmpty()) return@call fromHome.distinctBy { it.browseId }

        fetchAllUserPlaylists(limitPages = 2)
            .filter {
                it.subtitle.equals("Spotify", ignoreCase = true) ||
                    it.title.contains("Mix", ignoreCase = true) ||
                    it.title.contains("Discover Weekly", ignoreCase = true) ||
                    it.title.contains("Release Radar", ignoreCase = true)
            }
            .map { ShelfItem(it.title, it.subtitle, it.thumbnailUrl, null, it.browseId) }
    }

    suspend fun mixedForYouKeyed(): Result<List<KeyedMix>> =
        mixedForYou().map { items -> items.map { KeyedMix(it, it.title) } }

    // -------------------------------------------------------------------------
    // Membership Check Helpers
    // -------------------------------------------------------------------------

    private suspend fun checkEntityInLibrary(uri: String): Boolean? = runCatching {
        val vars = buildJsonObject {
            putJsonArray("uris") { add(uri) }
        }
        val root = SpotifyApi.gql(
            operation = "areEntitiesInLibrary",
            hash = SpotifyHashes.ARE_ENTITIES_IN_LIBRARY,
            variables = vars,
            requireUser = true,
        )
        root["data"]?.jsonObject
            ?.get("lookup")?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("data")?.jsonObject
            ?.get("saved")?.jsonPrimitive?.booleanOrNull
    }.getOrNull()

    private suspend fun checkTrackSaved(rawTrackId: String): Boolean =
        checkEntityInLibrary(SpotifyIds.track(rawTrackId))
            ?: booleanArrayFirst("me/tracks/contains", mapOf("ids" to rawTrackId))

    private suspend fun checkAlbumSaved(rawAlbumId: String): Boolean =
        checkEntityInLibrary(SpotifyIds.album(rawAlbumId))
            ?: booleanArrayFirst("me/albums/contains", mapOf("ids" to rawAlbumId))

    private suspend fun checkArtistFollowed(rawArtistId: String): Boolean =
        checkEntityInLibrary(SpotifyIds.artist(rawArtistId))
            ?: booleanArrayFirst("me/following/contains", mapOf("type" to "artist", "ids" to rawArtistId))

    private suspend fun checkPlaylistFollowed(rawPlaylistId: String, userId: String): Boolean =
        booleanArrayFirst("playlists/$rawPlaylistId/followers/contains", mapOf("ids" to userId))

    private suspend fun booleanArrayFirst(path: String, query: Map<String, String>): Boolean =
        withContext(Dispatchers.IO) {
            val tokens = SpotifyApi.resolveTokens(requireUser = true)
            val url = okhttp3.HttpUrl.Builder()
                .scheme("https")
                .host("api.spotify.com")
                .addPathSegment("v1")
                .apply {
                    path.split('/').filter { it.isNotEmpty() }.forEach { addPathSegment(it) }
                    query.forEach { (k, v) -> addQueryParameter(k, v) }
                }
                .build()
            val req = okhttp3.Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${tokens.bearer}")
                .header("Accept", "application/json")
                .apply { tokens.clientToken?.let { header("Client-Token", it) } }
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val text = resp.body?.string().orEmpty()
                runCatching {
                    SpotifyApi.json.parseToJsonElement(text).jsonArray.firstOrNull()?.jsonPrimitive?.booleanOrNull == true
                }.getOrDefault(false)
            }
        }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    private fun Song.asShelfItem() = ShelfItem(
        title = title,
        subtitle = artist,
        thumbnailUrl = thumbnailUrl,
        videoId = videoId,
        browseId = null,
    )

    private fun rememberShelfTracks(shelves: List<HomeShelf>) {
        shelves.forEach { shelf ->
            shelf.items.forEach { item ->
                val vid = item.videoId ?: return@forEach
                if (SpotifyIds.isTrack(vid)) {
                    SpotifyAudioBridge.remember(
                        Song(videoId = vid, title = item.title, artist = item.subtitle, thumbnailUrl = item.thumbnailUrl),
                    )
                }
            }
        }
    }

    private fun rememberSearchResults(rows: List<SearchResult>) {
        rows.forEach { row ->
            when (row) {
                is SearchResult.TopTrack -> SpotifyAudioBridge.remember(row.song)
                is SearchResult.Track -> SpotifyAudioBridge.remember(row.song)
                is SearchResult.Browse -> Unit
            }
        }
    }

    private fun buildSearchToken(query: String, filter: SearchFilter, offset: Int): String =
        "sp:search:${filter.name}:$offset:$query"

    private fun parseSearchToken(token: String): Triple<String, SearchFilter, Int>? {
        if (!token.startsWith("sp:search:")) return null
        val rest = token.removePrefix("sp:search:")
        val firstColon = rest.indexOf(':')
        if (firstColon <= 0) return null
        val filterName = rest.substring(0, firstColon)
        val afterFilter = rest.substring(firstColon + 1)
        val secondColon = afterFilter.indexOf(':')
        if (secondColon <= 0) return null
        val offset = afterFilter.substring(0, secondColon).toIntOrNull() ?: return null
        val query = afterFilter.substring(secondColon + 1)
        val filter = SearchFilter.entries.firstOrNull { it.name == filterName } ?: SearchFilter.ALL
        return Triple(query, filter, offset)
    }

    private suspend fun <T> call(label: String, block: suspend () -> T): Result<T> =
        withContext(Dispatchers.IO) {
            runCatching { block() }
                .onFailure { if (it is CancellationException) throw it }
                .onSuccess { Log.d(TAG, "$label ok") }
                .onFailure { Log.w(TAG, "$label failed: ${it.message}") }
        }
}
