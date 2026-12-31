package com.music.bitchord.download

import java.io.File
import java.io.FileOutputStream

/** One in-flight track, outside the directory scanned for playable songs. */
internal class SmartPartial(root: File) {
    val audio = File(root, "smart-transfer.part")
    private val description = File(root, "smart-transfer.info")

    fun clear() {
        audio.delete()
        description.delete()
    }

    // A newly resolved URL may use a different rendition. Never splice the two.
    fun prepare(output: FileOutputStream, id: String, format: String, total: Long): Long {
        val key = "$id|$format|$total"
        val length = audio.length()
        if (length in 1..total && description.isFile && description.readText() == key) return length
        output.channel.truncate(0)
        description.writeText(key)
        return 0L
    }
}
