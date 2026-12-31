package com.music.bitchord.download

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmartRetentionTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun keepsFilesUntilSevenFullDaysHavePassed() {
        val off = 1_000_000L
        val deadline = off + 604_800_000L
        assertFalse(SmartRetention.expired(off, deadline - 1))
        assertEquals(1L, SmartRetention.remaining(off, deadline - 1))
        assertTrue(SmartRetention.expired(off, deadline))
        assertFalse(SmartRetention.expired(0L, deadline + 1))
    }

    @Test fun extrasFitTheBudgetAndCanBeReadAfterReopening() {
        val dir = root.root
        val assets = SmartExtras.Assets(ByteArray(10), "words".toByteArray())
        SmartExtras.save(dir, "one", assets, 14)
        assertEquals(5L, SmartExtras.size(dir, "one"))
        assertEquals("words", File(dir, "one.lrc").readText())
        SmartExtras.save(dir, "one", assets, 10)
        assertEquals(15L, SmartExtras.size(dir, "one"))
        assertTrue(File(dir, "one.jpg").isFile)
        SmartExtras.delete(dir, "one")
        assertEquals(0L, SmartExtras.size(dir, "one"))
    }
}
