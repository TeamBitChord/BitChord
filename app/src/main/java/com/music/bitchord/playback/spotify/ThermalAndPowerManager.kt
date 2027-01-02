/*
 * Copyright (C) 2026 BitChord Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.music.bitchord.playback.spotify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.myspoti.host.android.PlaybackLocks
import com.music.spotui.soloist.SoloistEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 3 reliability coordinator:
 * - Monitors [PowerManager] thermal status (`THERMAL_STATUS_MODERATE` or worse) to disable
 *   Canvas, blur, prefetch, spatial audio, and cap Soloist to Very High from the next track.
 * - Tracks screen-off / Android Auto state to suppress UI animation work.
 * - Manages CPU wake lock and Wi-Fi lock via [PlaybackLocks] instead of long holds.
 * - Records a bounded debug log of thermal transitions, active engine changes, restarts, and stalls.
 */
object ThermalAndPowerManager {

    private const val MAX_LOG_ENTRIES = 200
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _thermalStatus = MutableStateFlow(PowerManager.THERMAL_STATUS_NONE)
    val thermalStatus: StateFlow<Int> = _thermalStatus.asStateFlow()

    private val _thermalThrottled = MutableStateFlow(false)
    val thermalThrottled: StateFlow<Boolean> = _thermalThrottled.asStateFlow()

    private val _screenOff = MutableStateFlow(false)
    val screenOff: StateFlow<Boolean> = _screenOff.asStateFlow()

    private val _inAndroidAuto = MutableStateFlow(false)
    val inAndroidAuto: StateFlow<Boolean> = _inAndroidAuto.asStateFlow()

    val suppressUiAnimations: Boolean
        get() = _screenOff.value || _inAndroidAuto.value || _thermalThrottled.value

    val lyricsTargetFrameMs: Long
        get() = if (_thermalThrottled.value) 33L else 16L // 30 fps when hot

    private var appContext: Context? = null
    private var powerManager: PowerManager? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val playbackLocks = PlaybackLocks()
    private val recheckRunnable = Runnable { evaluateLocks(lastLockState, lastSounding, lastRemote) }
    @Volatile private var lastLockState: PlaybackLocks.LockState? = null
    @Volatile private var lastSounding: Boolean = false
    @Volatile private var lastRemote: Boolean = false

    private val logEntries = ArrayDeque<String>(MAX_LOG_ENTRIES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val ctx = context.applicationContext
        appContext = ctx
        val pm = ctx.getSystemService(PowerManager::class.java)
        powerManager = pm
        if (pm != null) {
            updateThermal(pm.currentThermalStatus, ctx)
            pm.addThermalStatusListener { status ->
                updateThermal(status, ctx)
            }
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            ctx,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    _screenOff.value = intent?.action == Intent.ACTION_SCREEN_OFF
                }
            },
            screenFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun setInAndroidAuto(inCar: Boolean) {
        if (_inAndroidAuto.value != inCar) {
            _inAndroidAuto.value = inCar
            record("car", "androidAuto=$inCar")
        }
    }

    private fun updateThermal(status: Int, ctx: Context) {
        _thermalStatus.value = status
        val throttled = status >= PowerManager.THERMAL_STATUS_MODERATE
        if (_thermalThrottled.value != throttled) {
            _thermalThrottled.value = throttled
            SoloistEngine.setThermalCap(ctx, throttled)
            SpotifyPlaybackManager.onThermalThrottledChanged(throttled)
        }
        record("thermal", "status=${thermalName(status)} throttled=$throttled")
    }

    fun updateLocks(state: PlaybackLocks.LockState?, sounding: Boolean, remote: Boolean) {
        lastLockState = state
        lastSounding = sounding
        lastRemote = remote
        evaluateLocks(state, sounding, remote)
    }

    fun noteNetworkLoad() {
        playbackLocks.noteLoad(SystemClock.elapsedRealtime())
        evaluateLocks(lastLockState, lastSounding, lastRemote)
    }

    @Volatile private var lastHeldCpu: Boolean? = null
    @Volatile private var lastHeldWifi: Boolean? = null

    private fun evaluateLocks(state: PlaybackLocks.LockState?, sounding: Boolean, remote: Boolean) {
        val ctx = appContext ?: return
        val held = playbackLocks.decide(state, sounding, remote, SystemClock.elapsedRealtime())
        mainHandler.removeCallbacks(recheckRunnable)
        held.recheckInMs?.let { delayMs ->
            mainHandler.postDelayed(recheckRunnable, delayMs)
        }

        if (lastHeldCpu != held.cpu) {
            lastHeldCpu = held.cpu
            if (held.cpu) {
                val wake = cpuLock ?: ctx.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BitChord:spotifyPlayback")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { cpuLock = it }
                if (wake != null && !wake.isHeld) runCatching { wake.acquire() }
            } else {
                cpuLock?.let { if (it.isHeld) runCatching { it.release() } }
            }
        }

        if (lastHeldWifi != held.wifi) {
            lastHeldWifi = held.wifi
            if (held.wifi) {
                val wifi = wifiLock ?: ctx.getSystemService(WifiManager::class.java)
                    ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BitChord:spotifyWifi")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wifiLock = it }
                if (wifi != null && !wifi.isHeld) runCatching { wifi.acquire() }
            } else {
                wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
            }
        }
    }

    fun releaseLocks() {
        mainHandler.removeCallbacks(recheckRunnable)
        lastHeldCpu = false
        lastHeldWifi = false
        cpuLock?.let { if (it.isHeld) runCatching { it.release() } }
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
    }

    fun record(tag: String, message: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "$stamp [$tag] $message"
        synchronized(logEntries) {
            if (logEntries.size >= MAX_LOG_ENTRIES) logEntries.removeFirst()
            logEntries.addLast(line)
        }
    }

    fun dumpReport(): String = synchronized(logEntries) {
        buildString {
            appendLine("=== BitChord Spotify Thermal & Engine Log ===")
            appendLine("thermal=${thermalName(_thermalStatus.value)} throttled=${_thermalThrottled.value}")
            appendLine("engine=${SpotifyPlaybackManager.activeEngine.value} screenOff=${_screenOff.value} auto=${_inAndroidAuto.value}")
            appendLine("---")
            logEntries.forEach { appendLine(it) }
        }
    }

    private fun thermalName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> status.toString()
    }
}
