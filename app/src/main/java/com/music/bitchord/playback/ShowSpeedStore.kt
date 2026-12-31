package com.music.bitchord.playback

import android.content.Context
import android.content.SharedPreferences

/** The speed each podcast show was last set to, by [com.music.bitchord.playback.podcast.showKey]. */
object ShowSpeedStore {
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.getSharedPreferences("bitchord_show_speed", Context.MODE_PRIVATE)
    }

    fun get(show: String?): Float? = show?.let { prefs.getFloat(it, 0f) }?.takeIf { it > 0f }

    fun set(show: String, speed: Float) = prefs.edit().putFloat(show, speed).apply()
}
