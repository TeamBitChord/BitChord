package com.music.bitchord.data.model

/** Canonical URI prefixes for Spotify catalogue entities. */
const val SPOTIFY_TRACK_PREFIX = "spotify:track:"
const val SPOTIFY_ALBUM_PREFIX = "spotify:album:"
const val SPOTIFY_ARTIST_PREFIX = "spotify:artist:"
const val SPOTIFY_PLAYLIST_PREFIX = "spotify:playlist:"
const val SPOTIFY_CATEGORY_PREFIX = "spotify:category:"
const val SPOTIFY_EPISODE_PREFIX = "spotify:episode:"
const val SPOTIFY_SHOW_PREFIX = "spotify:show:"
const val SPOTIFY_LIKED_BROWSE_ID = "spotify:playlist:liked"
const val SPOTIFY_NEW_RELEASES_BROWSE_ID = "spotify:browse:new-releases"
const val SPOTIFY_FEATURED_BROWSE_ID = "spotify:browse:featured"

object SpotifyIds {
    fun track(rawId: String): String =
        if (rawId.startsWith(SPOTIFY_TRACK_PREFIX)) rawId
        else SPOTIFY_TRACK_PREFIX + raw(rawId)

    fun album(rawId: String): String =
        if (rawId.startsWith(SPOTIFY_ALBUM_PREFIX)) rawId
        else SPOTIFY_ALBUM_PREFIX + raw(rawId)

    fun artist(rawId: String): String =
        if (rawId.startsWith(SPOTIFY_ARTIST_PREFIX)) rawId
        else SPOTIFY_ARTIST_PREFIX + raw(rawId)

    fun playlist(rawId: String): String {
        val cleaned = raw(rawId)
        return if (cleaned == "liked" || rawId == "VLLM" || rawId == "LM") {
            SPOTIFY_LIKED_BROWSE_ID
        } else {
            SPOTIFY_PLAYLIST_PREFIX + cleaned
        }
    }

    fun category(rawId: String): String =
        if (rawId.startsWith(SPOTIFY_CATEGORY_PREFIX)) rawId
        else SPOTIFY_CATEGORY_PREFIX + raw(rawId)

    fun episode(rawId: String): String =
        if (rawId.startsWith(SPOTIFY_EPISODE_PREFIX)) rawId
        else SPOTIFY_EPISODE_PREFIX + raw(rawId)

    fun show(rawId: String): String =
        if (rawId.startsWith(SPOTIFY_SHOW_PREFIX)) rawId
        else SPOTIFY_SHOW_PREFIX + raw(rawId)

    /** Strips any `spotify:<type>:` or legacy `VL` prefix down to the bare Spotify base-62 id. */
    fun raw(uriOrId: String): String = when {
        uriOrId.startsWith("spotify:") -> uriOrId.substringAfterLast(':')
        uriOrId.startsWith("VL") && uriOrId.length > 2 -> uriOrId.removePrefix("VL")
        else -> uriOrId
    }

    fun isTrack(id: String?): Boolean =
        id != null && (id.startsWith(SPOTIFY_TRACK_PREFIX) || id.startsWith(SPOTIFY_EPISODE_PREFIX))

    fun isAlbum(id: String?): Boolean =
        id != null && (id.startsWith(SPOTIFY_ALBUM_PREFIX) || id.startsWith("MPRE"))

    fun isArtist(id: String?): Boolean =
        id != null && (id.startsWith(SPOTIFY_ARTIST_PREFIX) || id.startsWith("UC"))

    fun isPlaylist(id: String?): Boolean =
        id != null && (
            id.startsWith(SPOTIFY_PLAYLIST_PREFIX) ||
                id.startsWith(SPOTIFY_SHOW_PREFIX) ||
                id.startsWith("VL") ||
                id.startsWith("PL") ||
                id == "LM"
            )

    fun isCategory(id: String?): Boolean =
        id != null && id.startsWith(SPOTIFY_CATEGORY_PREFIX)

    fun isLiked(id: String?): Boolean =
        id == SPOTIFY_LIKED_BROWSE_ID || id == "VLLM" || id == "LM" || id == "liked"
}
