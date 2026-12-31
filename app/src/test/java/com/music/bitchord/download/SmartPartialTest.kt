package com.music.bitchord.download

import java.io.FileOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SmartPartialTest {
    @get:Rule val folder = TemporaryFolder()

    private fun write(part: SmartPartial, bytes: ByteArray, id: String = "song", format: String = "opus",
                      total: Long = 6L): Long = FileOutputStream(part.audio, true).use { out ->
        val offset = part.prepare(out, id, format, total)
        out.write(bytes)
        offset
    }

    @Test fun resumeAppendsOnlyMissingBytesAfterReopening() {
        val part = SmartPartial(folder.root)
        assertEquals(0L, write(part, byteArrayOf(1, 2, 3)))
        assertEquals(3L, write(SmartPartial(folder.root), byteArrayOf(4, 5, 6)))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), part.audio.readBytes())
    }

    @Test fun differentTrackFormatOrLengthStartsAtZero() {
        val part = SmartPartial(folder.root)
        write(part, byteArrayOf(1, 2))
        assertEquals(0L, write(part, byteArrayOf(3), id = "other"))
        assertEquals(0L, write(part, byteArrayOf(4), id = "other", format = "aac"))
        assertEquals(0L, write(part, byteArrayOf(5), id = "other", format = "aac", total = 9))
        assertArrayEquals(byteArrayOf(5), part.audio.readBytes())
    }

    @Test fun cancelDiscardsTheCheckpoint() {
        val part = SmartPartial(folder.root)
        write(part, byteArrayOf(1, 2))
        part.clear()
        assertFalse(part.audio.exists())
        assertEquals(0L, write(part, byteArrayOf(3, 4)))
        assertArrayEquals(byteArrayOf(3, 4), part.audio.readBytes())
    }
}
