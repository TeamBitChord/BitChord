package com.music.bitchord.download

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.stats.RankedSong

/** The first limit reached stops the batch. A partial file resumes as one whole song. */
internal data class SmartDownloadPolicy(val songLimit: Int, val byteLimit: Long) {
    fun canAdd(count: Int, used: Long, bytes: Long = 1L): Boolean =
        count < songLimit && bytes > 0 && bytes <= byteLimit - used

    companion object {
        fun due(lastComplete: Long, now: Long, days: Int): Boolean =
            lastComplete <= 0L || now < lastComplete || now - lastComplete >= days * 86_400_000L

        /** Keep Replay order within each period. A repeat keeps its monthly position. */
        fun rankedTracks(month: List<RankedSong>, allTime: List<RankedSong>): List<Song> =
            (month.asSequence() + allTime.asSequence())
                .filter { it.plays > 0 && youtubeId.matches(it.song.videoId) }
                .map { it.song }
                .distinctBy { it.videoId }
                .toList()

        val youtubeId = Regex("[a-zA-Z0-9_-]{11}")
    }
}
