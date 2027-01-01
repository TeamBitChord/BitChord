package com.music.bitchord

import com.music.bitchord.auth.SpotifyBrowserFingerprint
import com.music.bitchord.auth.SpotifyLoginLoad
import com.music.bitchord.auth.SpotifyLoginTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyReveraAuthTest {

    @Test
    fun `fingerprint brands match Chromium GREASE output`() {
        val real = mapOf(
            116 to "\"Chromium\";v=\"116\", \"Not)A;Brand\";v=\"24\", \"Google Chrome\";v=\"116\"",
            120 to "\"Not_A Brand\";v=\"8\", \"Chromium\";v=\"120\", \"Google Chrome\";v=\"120\"",
            124 to "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\", \"Not-A.Brand\";v=\"99\"",
            131 to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        )
        real.forEach { (major, header) ->
            assertEquals(header, SpotifyBrowserFingerprint(major, 1, 1, "6.8.0").secChUa)
        }
    }

    @Test
    fun `fingerprint reduces user agent and resolves WebView version`() {
        val f = SpotifyBrowserFingerprint.resolve(
            "143.0.7499.34",
            SpotifyBrowserFingerprint.Draw(lag = 0, patch = 10, kernel = "6.8.0"),
        )
        assertEquals(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36",
            f.userAgent,
        )
        assertEquals("143.0.7499.34", f.fullVersion)
        assertNull(SpotifyBrowserFingerprint.parseEngine("143.0"))
    }

    @Test
    fun `login transport only relays code endpoints on exact accounts host`() {
        assertTrue(SpotifyLoginTransport.allowed("POST", "https://accounts.spotify.com/login/code/send?flow=x"))
        assertTrue(SpotifyLoginTransport.allowed("POST", "https://accounts.spotify.com/login/code/verify"))
        assertFalse(SpotifyLoginTransport.allowed("GET", "https://accounts.spotify.com/login/code/send"))
        assertFalse(SpotifyLoginTransport.allowed("POST", "http://accounts.spotify.com/login/code/send"))
        assertFalse(SpotifyLoginTransport.allowed("POST", "https://accounts.spotify.com.evil.test/login/code/send"))
        assertFalse(SpotifyLoginTransport.allowed("POST", "https://accounts.spotify.com/login/password"))
    }

    @Test
    fun `login load distinguishes player urls from login urls even with login in query`() {
        assertTrue(SpotifyLoginLoad.isLoginUrl("https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"))
        assertTrue(SpotifyLoginLoad.isLoginUrl("https://challenge.spotify.com/c/123"))
        assertTrue(SpotifyLoginLoad.isLoginUrl("https://accounts.google.com/o/oauth2/v2/auth"))
        assertFalse(SpotifyLoginLoad.isLoginUrl("https://open.spotify.com/?continue=/login"))
        assertTrue(SpotifyLoginLoad.isPlayerUrl("https://open.spotify.com/"))
        assertTrue(SpotifyLoginLoad.isPlayerUrl("https://open.spotify.com/intl-fa/?continue=/login"))
        assertFalse(SpotifyLoginLoad.isPlayerUrl("https://open.spotify.com/login"))
        assertTrue(SpotifyLoginLoad.painted("42"))
        assertFalse(SpotifyLoginLoad.painted("0"))
        assertFalse(SpotifyLoginLoad.painted("null"))
        assertEquals(SpotifyLoginLoad.Blank.WAIT, SpotifyLoginLoad.blank(1, reloaded = false))
        assertEquals(SpotifyLoginLoad.Blank.RELOAD, SpotifyLoginLoad.blank(6, reloaded = false))
        assertEquals(SpotifyLoginLoad.Blank.FAIL, SpotifyLoginLoad.blank(10, reloaded = true))
    }
}
