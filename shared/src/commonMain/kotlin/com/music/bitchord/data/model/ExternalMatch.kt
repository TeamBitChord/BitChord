package com.music.bitchord.data.model

/**
 * An external-provider playlist page lists the provider's tracks first and
 * finds each one's YouTube Music counterpart afterwards. Until then a row
 * carries this prefix on its video id; one with no counterpart carries
 * [EXTERNAL_MISSING_PREFIX]. Neither can be played, and the rows say so
 * rather than failing on tap.
 */
const val EXTERNAL_PENDING_PREFIX = "ext:"
const val EXTERNAL_MISSING_PREFIX = "ext-miss:"

/** Legacy rows written by the old in-tree provider integration. */
const val LEGACY_PENDING_PREFIX = "sp:"
const val LEGACY_MISSING_PREFIX = "sp-miss:"

/** Still looking for the YouTube Music version of this external track. */
val Song.isMatchPending: Boolean get() =
    videoId.startsWith(EXTERNAL_PENDING_PREFIX) || videoId.startsWith(LEGACY_PENDING_PREFIX)

/** Looked, and there is no YouTube Music version to play. */
val Song.isMatchMissing: Boolean get() =
    videoId.startsWith(EXTERNAL_MISSING_PREFIX) || videoId.startsWith(LEGACY_MISSING_PREFIX)

val Song.isUnresolvedExternal: Boolean get() = isMatchPending || isMatchMissing
