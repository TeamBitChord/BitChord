package com.music.bitchord.ui.lockscreen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityListTest {
    private val app = "com.music.bitchord"
    private val service = "com.music.bitchord.ui.lockscreen.ScreenOffService"

    @Test
    fun findsTheServiceAmongOthers() {
        assertTrue(listsService("other.app/.Service:$app/$service", app, service))
        assertTrue(listsService("$app/.ui.lockscreen.ScreenOffService", app, service))
    }

    @Test
    fun ignoresAnotherPackageOrAnEmptyList() {
        assertFalse(listsService("", app, service))
        assertFalse(listsService("$app.dev/$service", app, service))
        assertFalse(listsService("$app/.Other", app, service))
    }
}
