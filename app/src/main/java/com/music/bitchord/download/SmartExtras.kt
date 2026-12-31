package com.music.bitchord.download

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Private sidecars leave the audio byte count and range-resume offsets untouched. */
internal object SmartExtras {
    private fun cover(dir: File, id: String) = File(dir, "$id.jpg")
    private fun lyrics(dir: File, id: String) = File(dir, "$id.lrc")
    private val wantsLyrics get() = AppSettings.syncedLyrics.value && AppSettings.lyricsSources.value.isNotEmpty()

    fun size(dir: File, id: String) = cover(dir, id).length() + lyrics(dir, id).length()
    fun coverUri(dir: File, id: String) =
        cover(dir, id).takeIf { it.length() > 0 }?.let { Uri.fromFile(it).toString() }

    fun delete(dir: File, id: String) {
        cover(dir, id).delete()
        lyrics(dir, id).delete()
        File(dir, "$id.miss").delete()
    }

    // Do not let an unavailable provider consume every worker retry on the same songs.
    fun needsFetch(dir: File, id: String): Boolean {
        if (cover(dir, id).isFile && (!wantsLyrics || lyrics(dir, id).isFile)) return false
        val attempted = File(dir, "$id.miss").lastModified()
        return System.currentTimeMillis() - attempted !in 0L until 6 * 60 * 60_000L
    }

    data class Assets(val art: ByteArray?, val words: ByteArray?)

    private suspend fun optional(block: suspend () -> ByteArray?): ByteArray? = try {
        withTimeoutOrNull(20_000L) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun fetch(context: Context, dir: File, song: Song): Assets = coroutineScope {
        val id = song.videoId
        val image = async {
            if (cover(dir, id).isFile) return@async null
            optional {
                val track = song.takeIf { it.thumbnailUrl?.startsWith("https://") == true }
                    ?: song.copy(thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg")
                MediaTagger.artworkFor(context, track)?.bytes
            }
        }
        val words = optional {
            if (!wantsLyrics || lyrics(dir, id).isFile) return@optional null
            val duration = runCatching {
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(context, Uri.parse(requireNotNull(song.localUri)))
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally {
                    reader.release()
                }
            }.getOrNull()
            val track = if (duration != null && duration > 0L) {
                val seconds = duration / 1000
                song.copy(durationText = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
            } else song
            LyricsTag.forTrack(track)?.let { (it.enhanced ?: it.plain).toByteArray() }
        }
        Assets(image.await(), words)
    }

    fun save(dir: File, id: String, assets: Assets, available: Long) {
        var remaining = available
        fun write(file: File, data: ByteArray?) {
            if (data == null || data.isEmpty() || data.size > remaining || file.exists()) return
            val tmp = File(dir, "${file.name}.tmp")
            try {
                tmp.writeBytes(data)
                if (tmp.renameTo(file)) remaining -= data.size
            } catch (_: IOException) {
                // Missing extras can be fetched again without replacing the audio.
            } finally {
                tmp.delete()
            }
        }
        write(lyrics(dir, id), assets.words)
        write(cover(dir, id), assets.art)
        val missed = File(dir, "$id.miss")
        if (!cover(dir, id).isFile || (wantsLyrics && !lyrics(dir, id).isFile)) {
            runCatching { missed.writeText("") }
        } else {
            missed.delete()
        }
    }
}
