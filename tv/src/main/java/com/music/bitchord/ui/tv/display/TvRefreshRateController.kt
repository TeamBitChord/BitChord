package com.music.bitchord.ui.tv.display

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.music.bitchord.data.settings.TvSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object TvRefreshRateController {

    private const val TAG = "TvRefreshRateController"

    private val _capabilities = MutableStateFlow(TvDisplayCapabilities())
    val capabilities: StateFlow<TvDisplayCapabilities> = _capabilities.asStateFlow()

    private val _preference = MutableStateFlow(TvRefreshRatePreference.SYSTEM_AUTO)
    val preference: StateFlow<TvRefreshRatePreference> = _preference.asStateFlow()

    /** Follows [activity]'s display until the returned function is called. */
    fun attach(activity: Activity): () -> Unit {
        val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        }

        updateCapabilities(display)

        // Read stored preference
        val stored = TvSettings.tvRefreshRate.value
        val pref = TvRefreshRatePreference.fromString(stored)
        _preference.value = pref
        applyToWindow(activity, pref)

        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == display?.displayId) {
                    updateCapabilities(display)
                    applyToWindow(activity, _preference.value)
                }
            }
        }
        dm?.registerDisplayListener(listener, null)
        return { dm?.unregisterDisplayListener(listener) }
    }

    fun updateCapabilities(display: Display?) {
        val caps = TvDisplayCapabilitiesReader.readCapabilities(display)
        _capabilities.value = caps
        Log.d(TAG, "Active TV Display: ${caps.currentPhysicalWidth}x${caps.currentPhysicalHeight} @ ${caps.actualRefreshRateHz} Hz (120Hz Supported: ${caps.is120HzSupported})")
    }

    fun setPreference(activity: Activity, preference: TvRefreshRatePreference) {
        _preference.value = preference
        TvSettings.setTvRefreshRate(preference.name)
        applyToWindow(activity, preference)
    }

    private fun applyToWindow(activity: Activity, pref: TvRefreshRatePreference) {
        try {
            val window = activity.window ?: return
            val lp = window.attributes ?: WindowManager.LayoutParams()
            val caps = _capabilities.value

            // Find best matching mode or scan all supported modes for >=119Hz
            val targetModeId = when (pref) {
                TvRefreshRatePreference.SYSTEM_AUTO -> 0
                TvRefreshRatePreference.SMOOTH_60 -> caps.compatible60ModeId ?: 0
                TvRefreshRatePreference.ULTRA_120 -> {
                    caps.compatible120ModeId
                        ?: caps.supportedModes.firstOrNull { it.refreshRate >= 119.0f }?.id
                        ?: 0
                }
            }

            lp.preferredDisplayModeId = targetModeId

            lp.preferredRefreshRate = when (pref) {
                TvRefreshRatePreference.ULTRA_120 -> 120f
                TvRefreshRatePreference.SMOOTH_60 -> 60f
                TvRefreshRatePreference.SYSTEM_AUTO -> 0f
            }

            window.attributes = lp

            Log.d(TAG, "Applied display settings: preferredDisplayModeId=$targetModeId, pref=$pref")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to apply display mode to window", e)
        }
    }
}
