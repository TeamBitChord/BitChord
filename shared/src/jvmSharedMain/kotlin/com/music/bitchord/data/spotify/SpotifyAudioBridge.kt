package com.music.bitchord.data.spotify

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.SpotifyRepository
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SpotifyIds
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Resolves a Spotify track id (`spotify:track:<id>`) to an anonymous YouTube
 * audio video id on demand, strictly for the fallback audio-stream layer
 * behind user Addons and JioSaavn.
 *
 * No Google/YouTube user session is ever used here; every lookup runs
 * anonymously so both Spotify Free and Premium accounts play seamlessly.
 */
object SpotifyAudioBridge {

    private const val TAG = "SpotifyAudioBridge"
    private const val MAX_META_ENTRIES = 6_000
    private const val MAX_VIDEO_CACHE = 4_000

    private val trackMetadata = ConcurrentHashMap<String, TrackMatcher.Target>()
    private val resolvedVideoIds = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saveScheduled = AtomicBoolean(false)
    private val persistJson = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var cacheFile: File? = null

    /** Loads persisted `spotify:track:<id> -> youtubeVideoId` mappings so replays resolve in 0ms. */
    fun init(filesDir: File) {
        val file = File(filesDir, "spotify/audio-bridge-cache.json")
        cacheFile = file
        runCatching {
            if (!file.isFile) return@runCatching
            val root = persistJson.parseToJsonElement(file.readText()).jsonObject
            var loaded = 0
            for ((k, v) in root) {
                val vid = runCatching { v.jsonPrimitive.content }.getOrNull() ?: continue
                if (SpotifyIds.isTrack(k) && VIDEO_ID_REGEX.matches(vid)) {
                    resolvedVideoIds.putIfAbsent(k, vid)
                    loaded++
                }
            }
            if (loaded > 0) Log.d(TAG, "loaded $loaded cached Spotify audio mappings from disk")
        }
    }

    private fun schedulePersist() {
        val file = cacheFile ?: return
        if (!saveScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                kotlinx.coroutines.delay(1_500L)
                val snapshot = resolvedVideoIds.entries.take(MAX_VIDEO_CACHE)
                val payload = buildJsonObject {
                    for ((k, v) in snapshot) put(k, v)
                }.toString()
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(payload)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload)
                    tmp.delete()
                }
            } catch (_: Throwable) {
            } finally {
                saveScheduled.set(false)
            }
        }
    }

    /** Records a Spotify track's metadata so stream/read-ahead callers with only an id can resolve it. */
    fun remember(song: Song) {
        if (!SpotifyIds.isTrack(song.videoId) || song.title.isBlank()) return
        if (trackMetadata.size > MAX_META_ENTRIES) trackMetadata.clear()
        val durationSec = (song.durationMillis() / 1000L).toInt().takeIf { it > 0 }
        trackMetadata[song.videoId] = TrackMatcher.Target(
            title = song.title,
            artist = song.artist,
            durationSec = durationSec,
            album = song.albumName,
            isExplicit = song.isExplicit,
            isVideo = false,
        )
    }

    fun rememberAll(songs: Collection<Song>) {
        songs.forEach(::remember)
    }

    /** Pre-resolves up to [limit] upcoming Spotify tracks in background for instant next-track playback. */
    fun prefetch(songs: Collection<Song>, limit: Int = 2) {
        if (songs.isEmpty()) return
        val pending = songs
            .asSequence()
            .filter { SpotifyIds.isTrack(it.videoId) && it.title.isNotBlank() }
            .onEach(::remember)
            .filter { !resolvedVideoIds.containsKey(it.videoId) && !inFlight.containsKey(it.videoId) }
            .take(limit)
            .toList()
        if (pending.isEmpty()) return
        scope.launch {
            for (song in pending) {
                runCatching { resolveAudioVideoId(song.videoId) }
            }
        }
    }

    fun cachedTarget(mediaId: String): TrackMatcher.Target? = trackMetadata[mediaId]

    fun cachedAudioVideoId(mediaId: String): String? = resolvedVideoIds[mediaId]

    fun clear() {
        resolvedVideoIds.clear()
        cacheFile?.let { runCatching { it.delete() } }
    }

    /**
     * Returns an audio stream video id for [mediaId]:
     * - Non-Spotify ids pass straight through unchanged.
     * - Spotify track ids are matched anonymously once and cached in memory + disk.
     */
    suspend fun resolveAudioVideoId(
        mediaId: String,
        targetHint: TrackMatcher.Target? = null,
    ): String? {
        if (!SpotifyIds.isTrack(mediaId)) return mediaId
        resolvedVideoIds[mediaId]?.let { return it }

        val target = targetHint?.takeIf { it.title.isNotBlank() }
            ?: trackMetadata[mediaId]
            ?: SpotifyRepository.trackLinks(mediaId).getOrNull()?.also(::remember)?.let {
                trackMetadata[mediaId]
            }
            ?: return null

        val created = CompletableDeferred<String?>()
        val existing = inFlight.putIfAbsent(mediaId, created)
        if (existing != null) return existing.await()

        return try {
            val matched = findAnonymousAudioMatch(target)
            if (matched != null) {
                if (resolvedVideoIds.size > MAX_VIDEO_CACHE) resolvedVideoIds.clear()
                resolvedVideoIds[mediaId] = matched
                schedulePersist()
                Log.d(TAG, "matched '$mediaId' (${target.title}) -> $matched")
            } else {
                Log.w(TAG, "no anonymous audio match for '$mediaId' (${target.title} - ${target.artist})")
            }
            created.complete(matched)
            matched
        } catch (e: CancellationException) {
            created.cancel(e)
            throw e
        } catch (e: Throwable) {
            created.complete(null)
            Log.w(TAG, "audio bridge lookup failed for $mediaId: ${e.message}")
            null
        } finally {
            inFlight.remove(mediaId, created)
        }
    }

    private suspend fun findAnonymousAudioMatch(target: TrackMatcher.Target): String? =
        withContext(Dispatchers.IO) {
            val queries = TrackMatcher.queries(target).ifEmpty {
                listOf(listOf(target.title, target.artist).filter { it.isNotBlank() }.joinToString(" "))
            }
            val primaryQuery = queries.firstOrNull { it.isNotBlank() }
                ?: listOf(target.title, target.artist).filter { it.isNotBlank() }.joinToString(" ")
            var fallbackCandidate: Song? = null

            // 1. Fast path: plain www.youtube.com WEB search ("<title> <artist> audio") first.
            // Single ~250ms request, works globally, and returns Official Audio tracks immediately.
            val webQueries = listOf("$primaryQuery audio", primaryQuery).distinct().filter { it.isNotBlank() }
            for (query in webQueries) {
                val webCandidates = searchYouTubeWebCandidates(query)
                if (webCandidates.isEmpty()) continue
                if (fallbackCandidate == null) fallbackCandidate = webCandidates.first()
                TrackMatcher.best(webCandidates, target)?.let { return@withContext it.videoId }
            }

            // 2. Secondary fallback: single unfiltered YouTube Music anonymous search,
            // parsing music-only rows first and video rows second from the SAME response (no duplicate RTT).
            if (primaryQuery.isNotBlank()) {
                val response = runCatching {
                    Innertube.search(primaryQuery, null, anonymous = true)
                }.getOrNull()
                if (response != null) {
                    val musicCandidates = extractSongs(response, includeVideos = false)
                        .ifEmpty { extractSongs(response, includeVideos = true) }
                    if (musicCandidates.isNotEmpty()) {
                        if (fallbackCandidate == null) fallbackCandidate = musicCandidates.first()
                        TrackMatcher.best(musicCandidates, target)?.let { return@withContext it.videoId }
                    }
                }
            }

            fallbackCandidate?.videoId
        }

    private fun extractSongs(response: kotlinx.serialization.json.JsonObject, includeVideos: Boolean): List<Song> =
        InnertubeParser.parseSearchPage(response, includeVideos = includeVideos).rows.mapNotNull { row ->
            when (row) {
                is SearchResult.TopTrack -> row.song
                is SearchResult.Track -> row.song
                is SearchResult.Browse -> null
            }
        }

    private suspend fun searchYouTubeWebCandidates(query: String): List<Song> {
        val response = runCatching {
            Innertube.searchYouTubeWeb(query)
        }.getOrNull() ?: return emptyList()
        return parseYouTubeWebSearch(response)
    }

    /** Extracts playable video candidates from `www.youtube.com/youtubei/v1/search` (`videoRenderer` nodes). */
    internal fun parseYouTubeWebSearch(root: kotlinx.serialization.json.JsonObject): List<Song> {
        val renderers = mutableListOf<kotlinx.serialization.json.JsonObject>()
        collectVideoRenderers(root, renderers)
        val seen = HashSet<String>()
        return renderers.mapNotNull { vr ->
            val videoId = vr["videoId"]?.asStringOrNull()?.takeIf { VIDEO_ID_REGEX.matches(it) }
                ?: return@mapNotNull null
            if (!seen.add(videoId)) return@mapNotNull null
            val title = readRunsText(vr["title"])?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val channel = readRunsText(vr["ownerText"])
                ?: readRunsText(vr["longBylineText"])
                ?: readRunsText(vr["shortBylineText"])
                ?: ""
            val durationText = (vr["lengthText"] as? kotlinx.serialization.json.JsonObject)
                ?.get("simpleText")?.asStringOrNull()
                ?: readRunsText(vr["lengthText"])
            val thumb = (vr["thumbnail"] as? kotlinx.serialization.json.JsonObject)
                ?.get("thumbnails")?.let { it as? kotlinx.serialization.json.JsonArray }
                ?.lastOrNull()?.let { it as? kotlinx.serialization.json.JsonObject }
                ?.get("url")?.asStringOrNull()
            Song(
                videoId = videoId,
                title = title,
                artist = channel.removeSuffix(" - Topic").trim(),
                thumbnailUrl = thumb,
                durationText = durationText,
                isVideo = false,
            )
        }
    }

    private fun collectVideoRenderers(
        node: kotlinx.serialization.json.JsonElement,
        out: MutableList<kotlinx.serialization.json.JsonObject>,
    ) {
        if (out.size >= 25) return
        when (node) {
            is kotlinx.serialization.json.JsonObject -> {
                (node["videoRenderer"] as? kotlinx.serialization.json.JsonObject)?.let { out += it }
                for (v in node.values) {
                    if (out.size >= 25) return
                    collectVideoRenderers(v, out)
                }
            }
            is kotlinx.serialization.json.JsonArray -> {
                for (el in node) {
                    if (out.size >= 25) return
                    collectVideoRenderers(el, out)
                }
            }
            else -> Unit
        }
    }

    private fun readRunsText(node: kotlinx.serialization.json.JsonElement?): String? {
        val obj = node as? kotlinx.serialization.json.JsonObject ?: return null
        obj["simpleText"]?.asStringOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj["runs"] as? kotlinx.serialization.json.JsonArray ?: return null
        return runs.mapNotNull { (it as? kotlinx.serialization.json.JsonObject)?.get("text")?.asStringOrNull() }
            .joinToString("")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun kotlinx.serialization.json.JsonElement.asStringOrNull(): String? =
        (this as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            ?.content

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
}
