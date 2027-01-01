/*
 * Adapted from Myspoti (https://github.com/kota-zo/myspoti) and
 * Revera (https://github.com/caruno-git/Revera), GPL-3.0.
 */
package com.music.bitchord.auth

import java.net.URI

/**
 * Pure login load state machine and URL predicates ported from Revera's `LoginLoad.kt`.
 */
internal enum class SpotifyLoginLoad {
    LOADING,
    SHOWN,
    HANDOFF,
    FAILED;

    enum class Blank { WAIT, RELOAD, FAIL }

    companion object {
        const val TIMEOUT_MS = 25_000L
        const val FIRST_PROBE_MS = 500L
        const val PROBE_EVERY_MS = 1_000L
        const val HANDOFF_TIMEOUT_MS = 30_000L

        private const val RELOAD_AFTER = 6
        private const val FAIL_AFTER = 10

        const val PAINT_JS =
            "(function(){var b=document.body;if(!b)return 0;" +
                "return (b.innerText||'').trim().length+b.querySelectorAll('input,button,a').length})()"

        fun painted(answer: String?): Boolean =
            (answer?.trim()?.trim('"')?.toDoubleOrNull() ?: 0.0) > 0.0

        fun blank(probes: Int, reloaded: Boolean): Blank = when {
            probes < RELOAD_AFTER -> Blank.WAIT
            !reloaded -> Blank.RELOAD
            probes < FAIL_AFTER -> Blank.WAIT
            else -> Blank.FAIL
        }

        fun isSpotifyAccounts(url: String?): Boolean = hostOf(url) == "accounts.spotify.com"

        fun isPlayerUrl(url: String?): Boolean {
            val host = hostOf(url) ?: return false
            if (host != "open.spotify.com") return false
            val path = pathOf(url).orEmpty()
            return !path.contains("/login")
        }

        fun isLoginUrl(url: String?): Boolean {
            val uri = runCatching {
                URI((url ?: return false).substringBefore('#').substringBefore('?'))
            }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            if (host == "accounts.spotify.com" || host == "challenge.spotify.com") return true
            if (uri.path?.contains("/login") == true) return true
            return host == "accounts.google.com" ||
                host == "facebook.com" ||
                host.endsWith(".facebook.com") ||
                host == "appleid.apple.com"
        }

        private fun hostOf(url: String?): String? = runCatching {
            URI((url ?: return null).substringBefore('#').substringBefore('?')).host?.lowercase()
        }.getOrNull()

        private fun pathOf(url: String?): String? = runCatching {
            URI((url ?: return null).substringBefore('#').substringBefore('?')).path
        }.getOrNull()
    }
}
