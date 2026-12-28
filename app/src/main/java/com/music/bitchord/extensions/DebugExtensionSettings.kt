package com.music.bitchord.extensions

import android.content.Intent
import android.util.Log
import com.music.bitchord.BuildConfig
import org.json.JSONObject

/**
 * Debug-only loader: `adb shell am start -n <pkg>/com.music.bitchord.MainActivity
 * --es bitchord_ext_settings '{"spotify":{"bearer":"...","client_token":"..."}}'`
 *
 * Typing 400-character tokens on glass is nobody's idea of a good time, and
 * the values live in encrypted storage no shell can forge — so dev builds
 * accept them once via intent and write them through the normal encrypted
 * settings bridge. Release builds ignore the extra entirely.
 */
object DebugExtensionSettings {
    const val EXTRA = "bitchord_ext_settings"

    fun consume(intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val raw = intent.getStringExtra(EXTRA) ?: return
        intent.removeExtra(EXTRA)
        try {
            val ids = JSONObject(raw)
            var written = 0
            for (id in ids.keys()) {
                val settings = ids.getJSONObject(id)
                for (key in settings.keys()) {
                    InstalledExtensions.settings.set(id, key, settings.getString(key))
                    written++
                }
            }
            Log.i("BitChord-extensions", "debug settings loaded ($written values)")
        } catch (e: Exception) {
            Log.w("BitChord-extensions", "debug settings rejected: ${e.message}")
        }
    }
}
