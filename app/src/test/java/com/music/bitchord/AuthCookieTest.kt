package com.music.bitchord

import com.music.bitchord.auth.AuthStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Spotify `sp_dc` session extraction and ensures legacy Google
 * cookies or empty/malformed values are never mistaken for a valid Spotify session.
 */
class AuthCookieTest {

    @Test
    fun `raw sp_dc token is accepted`() {
        assertTrue(AuthStore.hasSpotifyToken("AQC1234567890_spotify_session_token"))
        assertEquals("AQC1234567890_spotify_session_token", AuthStore.extractSpDc("  AQC1234567890_spotify_session_token  "))
    }

    @Test
    fun `sp_dc inside a cookie header is extracted`() {
        val header = "sp_t=device123; sp_dc=AQB_real_token; sp_key=xyz"
        assertTrue(AuthStore.hasSpotifyToken(header))
        assertEquals("AQB_real_token", AuthStore.extractSpDc(header))
    }

    @Test
    fun `empty or blank sp_dc is rejected`() {
        assertFalse(AuthStore.hasSpotifyToken(""))
        assertFalse(AuthStore.hasSpotifyToken("   "))
        assertFalse(AuthStore.hasSpotifyToken("sp_t=device123; sp_dc=; sp_key=xyz"))
        assertNull(AuthStore.extractSpDc("sp_dc="))
    }

    @Test
    fun `legacy Google YouTube cookies are rejected`() {
        assertFalse(AuthStore.hasSpotifyToken("SID=abc; SAPISID=secret; HSID=def"))
        assertFalse(AuthStore.hasSpotifyToken("SID=abc; __Secure-3PAPISID=secret"))
        assertFalse(AuthStore.hasSpotifyToken("APISID=secret"))
        assertFalse(AuthStore.hasApiSid("SID=abc; SAPISID=secret; HSID=def"))
    }
}
