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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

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

    fun cachedTarget(mediaId: String): TrackMatcher.Target? = trackMetadata[mediaId]

    fun cachedAudioVideoId(mediaId: String): String? = resolvedVideoIds[mediaId]

    fun clear() {
        resolvedVideoIds.clear()
    }

    /**
     * Returns an audio stream video id for [mediaId]:
     * - Non-Spotify ids pass straight through unchanged.
     * - Spotify track ids are matched anonymously once and cached in memory.
     */
    suspend fun resolveAudioVideoId(
        mediaId: String,
        targetHint: TrackMatcher.Target? = null,
    ): String? {
        if (!SpotifyIds.isTrack(mediaId)) return mediaId
        resolvedVideoIds[mediaId]?.let { return it }

        val target = targetHint?.takeIf { it.title.isNotBlank() }
            ?: trackMetadata[mediaId]
            ?: SpotifyRepository.trackLinks(mediaId).getOrNull()?.also(::remember)?.let { song ->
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
            // Anonymous YouTube Music search and playback require a live visitorData;
            // without it Google rejects or throttles streams ("loads forever").
            runCatching { Innertube.ensureVisitorData() }

            val queries = TrackMatcher.queries(target).ifEmpty {
                listOf(listOf(target.title, target.artist).filter { it.isNotBlank() }.joinToString(" "))
            }
            var fallbackCandidate: Song? = null
            for (query in queries) {
                if (query.isBlank()) continue
                val candidates = searchAnonymousCandidates(query, SearchFilter.SONGS.params)
                    .ifEmpty { searchAnonymousCandidates(query, null) }
                if (candidates.isEmpty()) continue
                if (fallbackCandidate == null) fallbackCandidate = candidates.first()
                TrackMatcher.best(candidates, target)?.let { return@withContext it.videoId }
            }
            fallbackCandidate?.videoId
        }

    private suspend fun searchAnonymousCandidates(query: String, params: String?): List<Song> {
        val response = runCatching {
            Innertube.search(query, params, anonymous = true)
        }.getOrNull() ?: return emptyList()
        return InnertubeParser.parseSearch(response).mapNotNull { row ->
            when (row) {
                is SearchResult.TopTrack -> row.song
                is SearchResult.Track -> row.song
                is SearchResult.Browse -> null
            }
        }
    }
}
