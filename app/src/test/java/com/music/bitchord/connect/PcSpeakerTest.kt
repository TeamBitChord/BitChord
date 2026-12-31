package com.music.bitchord.connect

import android.content.SharedPreferences
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.cast.CastSink
import com.music.bitchord.playback.queueTier
import com.music.bitchord.playback.toMediaItem
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PcSpeakerTest {
    @Before
    fun setUp() {
        // Shuffle is remembered in the settings, which have nowhere to go here.
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { self, method, _ ->
            self.takeIf { method.returnType == SharedPreferences.Editor::class.java }
        }
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, _, _ -> editor }
        AppSettings::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(AppSettings, prefs)
        QueueShuffle.disableForNextQueue()
        AppSettings.preferMusicOnly.value = false
    }

    /** One track, and the only state that matters here: whether it is meant to play. */
    private fun player(): ExoPlayer {
        val item = MediaItem.Builder().setMediaId("dQw4w9WgXcQ").build()
        var playing = true
        return Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, _ ->
            when (method.name) {
                "getCurrentMediaItem", "getMediaItemAt" -> item
                "getMediaItemCount" -> 1
                "getCurrentMediaItemIndex" -> 0
                "getPlayWhenReady" -> playing
                "getPlaybackState" -> Player.STATE_READY
                "pause" -> { playing = false; null }
                "play" -> { playing = true; null }
                else -> when (method.returnType) {
                    Long::class.javaPrimitiveType -> 0L
                    Int::class.javaPrimitiveType -> 0
                    Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            }
        } as ExoPlayer
    }

    @Test
    fun `music moved from one device to another keeps playing, and paused music stays paused`() {
        val sent = mutableListOf<Pair<String, ConnectMessage>>()
        val local = player()
        val speaker = PcSpeaker({ local }, { peer, message -> sent += peer to message; true }, {}, {}, { true })
        fun loadedOn(peer: String) = sent.last { it.first == peer && it.second is Load }.second as Load

        speaker.start("a")
        speaker.start("b")
        assertEquals(true, loadedOn("b").playing)
        speaker.pause()
        speaker.start("a")
        assertEquals(false, loadedOn("a").playing)
    }

    /** A queue that tells [speaker] of its edits and moves, as the service does. Songs are named by one letter. */
    private class Device(songs: String, private val speaker: () -> PcSpeaker? = { null }) {
        val items = songs.map { track(it).toSong().toMediaItem() }.toMutableList()
        var at = 0
        var playing = true
        /** Whose queue it was when the service heard of it, which is when AutoPlay looks. */
        var theirsOnArrival: Boolean? = null
        /** Songs that have been are dropped beyond this many. */
        var historyKept = Int.MAX_VALUE
        val songs get() = items.joinToString("") { it.mediaId.take(1) }

        fun insert(index: Int, song: Char) {
            items.add(index, track(song).toSong().toMediaItem())
            speaker()?.onLocalQueueChanged()
        }

        @Suppress("UNCHECKED_CAST")
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getCurrentMediaItem" -> items[at]
                "getMediaItemAt" -> items[args[0] as Int]
                "getMediaItemCount" -> items.size
                "getCurrentMediaItemIndex" -> at
                "getPlayWhenReady" -> playing
                "getPlaybackState" -> Player.STATE_READY
                "pause" -> playing = false
                "replaceMediaItem" -> {
                    items[args[0] as Int] = args[1] as MediaItem
                    if (args[0] == at) speaker()?.onLocalTransition(items[at], Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
                }
                "replaceMediaItems" -> {
                    items.subList(args[0] as Int, args[1] as Int).clear()
                    items.addAll(args[0] as Int, args[2] as List<MediaItem>)
                    speaker()?.onLocalQueueChanged()
                }
                "setMediaItems" -> {
                    items.clear()
                    items.addAll(args[0] as List<MediaItem>)
                    at = args[1] as Int
                    theirsOnArrival = speaker()?.holdsPeerQueue
                    speaker()?.onLocalTransition(items[at], Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
                }
                "seekTo" -> if (args.size == 2) {
                    at = args[0] as Int
                    if (at > historyKept) {
                        items.subList(0, at - historyKept).clear()
                        at = historyKept
                        speaker()?.onLocalQueueChanged()
                    }
                    speaker()?.onLocalTransition(items[at], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                }
                else -> when (method.returnType) {
                    Long::class.javaPrimitiveType -> 0L
                    Int::class.javaPrimitiveType -> 0
                    Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private val sent = mutableListOf<ConnectMessage>()
    private lateinit var speaker: PcSpeaker
    private var connected = true

    /** A phone with [songs], whose music has been sent to a TV that now plays the first. */
    private fun phonePlayingOnTv(songs: String, computer: Boolean = false): Device {
        val phone = Device(songs) { speaker }
        speaker = PcSpeaker({ phone.player }, { _, message -> sent += message; true }, {}, {}, { connected && !computer })
        speaker.start("tv")
        speaker.onState(playing(songs[0]))
        speaker.onQueue(queue(songs, 0))
        sent.clear()
        return phone
    }

    @Test
    fun `a song queued on the remote is played by the device that has the sound`() {
        val phone = phonePlayingOnTv("abc")
        val tv = Device("abc")
        phone.insert(1, 'x')
        tv.player.takeUpcoming(sent.single() as Queue)
        assertEquals("axbc", tv.songs)
        // Its next report may have been on its way already, and doesn't take the song out again.
        speaker.onQueue(queue("abc", 0))
        assertEquals("axbc", phone.songs)
    }

    @Test
    fun `more of a long list goes in ahead of what AutoPlay lined up`() {
        val tv = Device("abc")
        tv.player.takeUpcoming(Queue(listOf(track('a'), track('b'), track('c'), track('s').copy(tier = QueueTier.AUTOPLAY)), 0))
        val kept = tv.items.last()
        tv.player.takeUpcoming(Queue(listOf(track('a'), track('b'), track('c'), track('d'), track('s')), 0))
        assertEquals("abcds", tv.songs)
        assertTrue(tv.items.last() === kept)
        assertEquals(QueueTier.AUTOPLAY, kept.queueTier)
    }

    @Test
    fun `an album picked on the device that has the sound is not replaced by the old one`() {
        val phone = phonePlayingOnTv("abc")
        speaker.onState(playing('z'))
        speaker.onQueue(queue("zy", 0))
        assertEquals("zy", phone.songs)
        assertTrue(sent.none { it is Load })
    }

    @Test
    fun `a report from before the listener skipped keeps the queue on the remote`() {
        val phone = phonePlayingOnTv("abc")
        phone.at = 1
        speaker.onQueue(queue("ab", 0))
        assertEquals("abc", phone.songs)
        assertEquals(1, phone.at)
    }

    /** An idle phone that has started to follow a TV playing [songs] of its own. */
    private fun phoneFollowingTv(songs: String, shuffle: Boolean): Device {
        val phone = Device("q") { speaker }
        phone.playing = false
        speaker = PcSpeaker({ phone.player }, { _, message -> sent += message; true }, {}, {}, { true })
        speaker.attach("tv", playing(songs[0]).copy(shuffle = shuffle), queue(songs, 0))
        return phone
    }

    @Test
    fun `a phone that follows a TV never changes the TV's shuffle by itself`() {
        QueueShuffle.setEnabled(true)
        val phone = phoneFollowingTv("abcd", shuffle = false)
        assertEquals(true, phone.theirsOnArrival)
        phone.insert(1, 'x')
        assertEquals(null, (sent.single() as Queue).shuffle)
        sent.clear()
        // Shuffled on the TV.
        speaker.onState(playing('a').copy(shuffle = true))
        speaker.onQueue(queue("adcxb", 0))
        assertEquals("adcxb", phone.songs)
        assertTrue(QueueShuffle.enabled.value)
        assertEquals(emptyList<ConnectMessage>(), sent)
    }

    @Test
    fun `shuffle pressed on a phone that follows a TV is left to the TV`() {
        val phone = phoneFollowingTv("abcd", shuffle = true)
        assertTrue(speaker.toggleShuffle())
        assertEquals("abcd", phone.songs)
        assertEquals(listOf(Control("shuffle", shuffle = false)), sent)
        // Music this phone sent is its own to shuffle.
        phonePlayingOnTv("abc")
        assertFalse(speaker.toggleShuffle())
    }

    @Test
    fun `music sent from this phone is shuffled once, in the phone's order`() {
        val phone = phonePlayingOnTv("abcdefgh")
        QueueShuffle.toggle(phone.player)
        val order = sent.first() as Queue
        assertEquals(phone.songs, order.tracks.joinToString("") { it.title })
        assertEquals(true, order.shuffle)
        assertEquals(listOf(Control("shuffle", shuffle = true)), sent.drop(1))
        QueueShuffle.toggle(phone.player)
        assertEquals("abcdefgh", phone.songs)
    }

    /** What the service does when Shuffle was pressed on the device playing. */
    private fun onShuffleThere(action: () -> Unit) {
        speaker.sink = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CastSink::class.java)) { _, method, _ ->
            if (method.name == "onRemoteShuffle") action()
        } as CastSink
    }

    @Test
    fun `Shuffle pressed on the TV puts this phone's music in the phone's order, and back`() {
        val phone = phonePlayingOnTv("abcdefgh")
        onShuffleThere { QueueShuffle.toggle(phone.player) }
        speaker.onState(playing('a').copy(shuffle = true))
        speaker.onQueue(queue("ahgfedcb", 0))
        assertTrue(QueueShuffle.enabled.value)
        val order = sent.single() as Queue
        assertEquals(phone.songs to true, order.tracks.joinToString("") { it.title } to order.shuffle)
        speaker.onState(playing('a').copy(shuffle = true))
        speaker.onQueue(order)
        assertEquals("the TV has it now", 1, sent.size)

        speaker.onState(playing('a').copy(shuffle = false))
        speaker.onQueue(queue("abdcfehg", 0))
        assertEquals("abcdefgh", phone.songs)
        assertEquals(false, (sent.last() as Queue).shuffle)
    }

    @Test
    fun `Shuffle pressed on the TV is taken back when this phone may not shuffle`() {
        phonePlayingOnTv("abcd")
        onShuffleThere {}
        speaker.onState(playing('a').copy(shuffle = true))
        speaker.onQueue(queue("adcb", 0))
        assertEquals(listOf(Control("shuffle", shuffle = false)), sent)
    }

    @Test
    fun `Shuffle pressed twice on the TV before this phone has answered settles`() {
        val phone = phonePlayingOnTv("abcdefgh")
        var presses = 0
        onShuffleThere { presses++; QueueShuffle.toggle(phone.player) }
        speaker.onState(playing('a').copy(shuffle = true))
        speaker.onQueue(queue("ahgfedcb", 0))
        val order = sent.single() as Queue
        // Off again, sent before that order got there, which then turns it back on.
        speaker.onState(playing('a').copy(shuffle = false))
        speaker.onQueue(queue("abcdefgh", 0))
        speaker.onState(playing('a').copy(shuffle = true))
        speaker.onQueue(order)
        assertEquals(1, presses)
        assertEquals(listOf<ConnectMessage>(order), sent)
        assertEquals(order.tracks.joinToString("") { it.title }, phone.songs)
        // The next press counts.
        speaker.onState(playing('a').copy(shuffle = false))
        speaker.onQueue(queue("abdcfehg", 0))
        assertEquals("abcdefgh", phone.songs)
    }

    @Test
    fun `Shuffle on the TV is not switched off by the phone tidying its history`() {
        val phone = phonePlayingOnTv("abcd")
        phone.historyKept = 1
        // Another list there, shuffled, from a song this phone has.
        speaker.onState(playing('d').copy(shuffle = true))
        assertEquals("cd", phone.songs)
        assertEquals(emptyList<ConnectMessage>(), sent)
        speaker.onQueue(queue("dzyx", 0))
        assertEquals("cdzyx", phone.songs)
        assertTrue(speaker.holdsPeerQueue && QueueShuffle.enabled.value)
    }

    @Test
    fun `a coming video that is replaced with its track keeps its place in the album`() {
        val phone = phonePlayingOnTv("aVc")
        phone.items[1] = QueueShuffle.withQueueMetadata(phone.items[1], newCanonicalIndex = 4)
        speaker.onQueue(queue("avc", 0))
        assertEquals("avc", phone.songs)
        assertEquals(4, QueueShuffle.getCanonicalIndex(phone.items[1]))
        // Not one that is put in ahead of it.
        speaker.onQueue(queue("axvc", 0))
        assertEquals(null, QueueShuffle.getCanonicalIndex(phone.items[1]))
        assertEquals(4, QueueShuffle.getCanonicalIndex(phone.items[2]))
    }

    /** What the service does when the list on the phone gives way to the TV's. */
    private fun listsGivenUp(): () -> Int {
        var given = 0
        speaker.sink = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CastSink::class.java)) { _, method, _ ->
            if (method.name == "onRemoteQueueTaken") given++
        } as CastSink
        return { given }
    }

    @Test
    fun `a list started on the TV from a song the phone has is the TV's own`() {
        val phone = phonePlayingOnTv("abcdef")
        val given = listsGivenUp()
        val playing = phone.items[0]
        for (i in 1..5) phone.items[i] = QueueShuffle.withQueueMetadata(phone.items[i], newCanonicalIndex = 6 - i)
        speaker.onQueue(queue("auvwxyz", 0))
        assertEquals("auvwxyz", phone.songs)
        assertTrue("no places of the old list", phone.items.all { QueueShuffle.getCanonicalIndex(it) == null })
        assertTrue("the song goes on", playing === phone.items[0])
        assertEquals(1, given())
        assertTrue(speaker.holdsPeerQueue)
        assertEquals(emptyList<ConnectMessage>(), sent)

        // Also from one further on, and nothing of the old list is sent in between.
        val other = phonePlayingOnTv("abcdef")
        speaker.onState(playing('c'))
        other.insert(3, 'n')
        assertEquals(emptyList<ConnectMessage>(), sent)
        speaker.onQueue(queue("cxyz", 0))
        assertEquals("abcxyz", other.songs)
        assertTrue(speaker.holdsPeerQueue)
    }

    @Test
    fun `a song's video on the TV takes that song's place in the phone's list`() {
        AppSettings.preferMusicOnly.value = true
        for ((there, at) in listOf("Abcd" to 0, "aBcd" to 1)) {
            val phone = phonePlayingOnTv("abcd")
            val given = listsGivenUp()
            phone.items[at] = QueueShuffle.withQueueMetadata(phone.items[at], newCanonicalIndex = 7)
            val video = track(there[at]).copy(video = true)
            speaker.onState(playing(there[at]).copy(track = video))
            speaker.onQueue(Queue(there.map(::track).toMutableList().also { it[at] = video }, at))
            assertEquals(there to at, phone.songs to phone.at)
            assertEquals(7, QueueShuffle.getCanonicalIndex(phone.items[at]))
            assertEquals(0 to false, given() to speaker.holdsPeerQueue)
            assertTrue("chosen there: this phone doesn't replace it", MusicOnlyPlayback.showsPicture(video.id))
            speaker.onState(playing("abcd"[at]))
            speaker.onQueue(queue("abcd", at))
            assertEquals("abcd", phone.songs)
            assertFalse("switched back there", MusicOnlyPlayback.showsPicture(video.id))
            // What is changed on the phone next still gets there.
            phone.insert(at + 1, 'x')
            assertEquals(phone.songs, (sent.last() as Queue).tracks.joinToString("") { it.title })
            sent.clear()
        }
    }

    @Test
    fun `this phone's music is still its own when the TV comes back`() {
        val phone = phonePlayingOnTv("abcdef")
        val given = listsGivenUp()
        // Nothing is known of a device that is gone.
        connected = false
        speaker.onPeerGone()
        connected = true
        assertFalse(speaker.active)
        speaker.attach("tv", playing('c'), queue("abcdef", 2))
        assertTrue(speaker.active)
        assertEquals("abcdef" to 2, phone.songs to phone.at)
        assertEquals(0 to false, given() to speaker.holdsPeerQueue)
        // The TV has gone on to a list of its own meanwhile.
        speaker.onPeerGone()
        speaker.attach("tv", playing('x'), queue("xyz", 0))
        assertEquals("xyz", phone.songs)
        assertTrue(speaker.holdsPeerQueue)
        // And that one doesn't become this phone's.
        speaker.onPeerGone()
        speaker.attach("tv", playing('y'), queue("xyz", 1))
        assertTrue(speaker.holdsPeerQueue)

        // One song of the phone's, picked there by itself, is not followed by the rest of the phone's list.
        phonePlayingOnTv("abcdef")
        speaker.onPeerGone()
        speaker.attach("tv", playing('c'), queue("c", 0))
        assertTrue(speaker.holdsPeerQueue)
        assertEquals(emptyList<ConnectMessage>(), sent)

        // The last one the TV had of this phone's list is.
        phonePlayingOnTv("abcdef")
        speaker.onPeerGone()
        speaker.attach("tv", playing('c'), queue("abc", 2))
        assertFalse(speaker.holdsPeerQueue)
        assertEquals("def", (sent.last() as Queue).run { tracks.drop(index + 1) }.joinToString("") { it.title })
    }

    @Test
    fun `a computer leaves its queue's order to this phone`() {
        val phone = phonePlayingOnTv("abc", computer = true)
        // Another album picked at the desk.
        speaker.onState(playing('x'))
        speaker.onQueue(queue("xyz", 0))
        assertEquals("xyz", phone.songs)
        assertFalse(speaker.toggleShuffle())
        // Its button is not proof of an order: the phone's setting stands.
        speaker.onState(playing('x').copy(shuffle = true))
        speaker.onQueue(queue("xzy", 0))
        assertFalse(QueueShuffle.enabled.value)
    }

    @Test
    fun `an album started on a phone that follows a TV is played there, also from the song that is on`() {
        val phone = phoneFollowingTv("abc", shuffle = false)
        phone.player.setMediaItems("axy".map { track(it).toSong().toMediaItem() }, 0, 0L)
        assertEquals("axy", (sent.single() as Load).tracks.joinToString("") { it.title })
        assertFalse(speaker.holdsPeerQueue)
    }

    @Test
    fun `a song only the TV can play stays in its queue`() {
        val phone = Device("q") { speaker }
        phone.playing = false
        speaker = PcSpeaker({ phone.player }, { _, message -> sent += message; true }, {}, {}, { true })
        val local = ConnectTrack(id = "local:7", title = "l")
        val theirs = Queue(listOf(track('a'), local, track('c')), 0)
        speaker.attach("tv", playing('a'), theirs)
        speaker.onQueue(theirs)
        assertEquals(emptyList<ConnectMessage>(), sent)
    }

    @Test
    fun `a suggestion chosen on the phone is a chosen one on the TV, and a queued song stays queued`() {
        val tv = Device("abc")
        fun song(name: Char, tier: QueueTier) = track(name).copy(tier = tier)
        tv.player.takeUpcoming(Queue(listOf(track('a'), song('s', QueueTier.AUTOPLAY), song('t', QueueTier.AUTOPLAY)), 0))
        tv.player.takeUpcoming(Queue(listOf(track('a'), song('t', QueueTier.CONTEXT), song('u', QueueTier.USER_QUEUE), song('s', QueueTier.AUTOPLAY)), 0))
        assertEquals("atus", tv.songs)
        assertEquals(listOf(QueueTier.CONTEXT, QueueTier.USER_QUEUE, QueueTier.AUTOPLAY), tv.items.drop(1).map { it.queueTier })
    }

    @Test
    fun `a song played again is the one that is coming, not the one that has been`() {
        val tv = Device("abcad")
        tv.at = 2
        assertEquals(3, tv.player.indexOf(track('a').id))
        assertEquals(1, tv.player.indexOf(track('b').id))
        assertEquals(null, tv.player.indexOf(track('z').id))
    }

    @Test
    fun `another list is told from a changed one`() {
        fun started(theirs: String, ours: String, before: String = "") =
            startedThere(theirs.map { "$it" }, ours.map { "$it" }, before.map { "$it" })
        assertFalse("a song added", started("xbcd", "bcd"))
        assertFalse("half of it removed", started("bc", "bcde"))
        assertFalse("AutoPlay's songs after a short list", started("bstuvw", "b"))
        assertFalse("another part of a long list, which it had until now", started("cdef", "xyzc", before = "cdef"))
        assertTrue("one song in common", started("xyzb", "bcde"))
        assertTrue("cleared", started("", "bcd"))
        assertTrue("after the last song", started("xyz", ""))
    }

    @Test
    fun `only a change made over there is taken`() {
        fun edited(before: String, theirs: String, ours: String) =
            editedThere(before.map { "$it" }, theirs.map { "$it" }, ours.map { "$it" })
        assertFalse("nothing changed", edited("bc", "bc", "bc"))
        assertFalse("it has yet to hear of x", edited("bc", "bc", "xbc"))
        assertFalse("it has heard of x, not of y", edited("", "x", "xy"))
        assertTrue("x was added there", edited("bc", "xbc", "bc"))
        assertTrue("the last song was removed there", edited("bc", "b", "bc"))
        assertTrue("shuffled there", edited("bcd", "dbc", "bcd"))
        val far = List(ConnectProtocol.QUEUE_AHEAD) { "$it" }
        val more = listOf("x") + far + "z"
        assertFalse("it only tells of the first ones", editedThere(far, more.take(far.size), more))
    }
}

private fun track(song: Char) = ConnectTrack(id = song.toString().repeat(11), title = "$song")
private fun playing(song: Char) = State(active = true, playing = true, track = track(song))
private fun queue(songs: String, index: Int) = Queue(songs.map(::track), index)
