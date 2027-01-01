package com.music.bitchord.data.sources

import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song

/**
 * Anonymous audio fallback source ordered behind user Addons and JioSaavn.
 */
class YouTubeSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.YOUTUBE
    override val displayName: String get() = config.label.ifBlank { SourceKind.YOUTUBE.label }

    override suspend fun health(): SourceHealth = SourceHealth.Ok()

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> =
        runCatching {
            Innertube.ensureVisitorData()
            val response = Innertube.search(query, SearchFilter.SONGS.params, anonymous = true)
            InnertubeParser.parseSearch(response)
                .mapNotNull { row ->
                    when (row) {
                        is SearchResult.TopTrack -> row.song
                        is SearchResult.Track -> row.song
                        is SearchResult.Browse -> null
                    }
                }
                .take(limit)
        }.getOrDefault(emptyList())

    /**
     * [request] is not honoured here, and cannot be.
     *
     * [StreamRequest.Lossless] has no answer on this source — YouTube publishes
     * no lossless rendition of anything, which is why [SourceKind.YOUTUBE]
     * declares `canServeLossless = false` and why [SourceResolver] does not ask
     * this source for one unless it is the last one left. The bitrate ceiling
     * is applied inside [StreamResolver] from the same settings, at the point
     * where the format list is actually in hand.
     */
    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        val url = StreamResolver.resolve(trackId)
        return SourceStream(url = url, format = StreamFormat(codec = "opus"))
    }
}
