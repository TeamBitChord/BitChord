package com.music.bitchord.ui.tv

import androidx.media3.session.MediaController
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.listentogether.partyQueueIndexOf
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.BoundedQueuePlanner
import com.music.bitchord.playback.QueueCoordinator
import com.music.bitchord.playback.QueueSource
import com.music.bitchord.playback.playBoundedContext
import com.music.bitchord.playback.playSongs
import com.music.bitchord.playback.toSong

/**
 * Starts [songs] at [index] by the phone's rules: songs queued by hand still come next, and a party
 * gets the one song, ahead of what its members queued. With [loadsRest], an album or playlist that is
 * still loading: the service takes it over, and goes on from [continuation].
 */
internal suspend fun MediaController.playFrom(
    songs: List<Song>,
    index: Int,
    source: QueueSource,
    loadsRest: Boolean = false,
    continuation: String? = null,
) {
    val song = songs.getOrNull(index) ?: return
    val party = ListenTogether.state.value
    if (party.inParty) {
        val now = partyQueueIndexOf(party.queue, party.playback, party.playback.track?.videoId)
        val upcoming = if (now >= 0) party.queue.items.drop(now + 1) else emptyList()
        playSongs(QueueCoordinator.buildPartyPlaybackQueue(song, source, upcoming), 0)
    } else if (loadsRest || songs.size > BoundedQueuePlanner.MAX_PHYSICAL_CONTEXT) {
        playBoundedContext(songs, index, source, continuation)
    } else {
        val queue = QueueCoordinator.buildContextQueue(
            currentTimeline = (0 until mediaItemCount).map { getMediaItemAt(it).toSong() },
            currentIndex = currentMediaItemIndex,
            newContextSongs = songs,
            selectedIndex = index,
            contextSource = source,
        )
        playSongs(queue.timeline, queue.startIndex)
    }
}
