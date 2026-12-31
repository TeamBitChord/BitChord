package com.music.bitchord.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.music.bitchord.R
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The receiver and worker share one session. Only its child job is stopped,
 * leaving WorkManager's periodic schedule intact. */
internal object SmartDownloadControls {
    private const val CHANNEL = "smart_downloads"
    private const val ID = 0x8177
    private const val PAUSE = "smart.pause"
    private const val RESUME = "smart.resume"
    private const val CANCEL = "smart.cancel"
    private var active: Job? = null
    @Volatile private var pausedJob: Job? = null
    fun shouldKeepPartial(job: Job): Boolean = pausedJob === job
    private var track = ""
    private var position = ""
    private var percent = -1
    private var lastPost = 0L
    private val isPaused = MutableStateFlow(false)
    val paused = isPaused.asStateFlow()

    private fun prefs(context: Context) =
        context.getSharedPreferences("smart_download_controls", Context.MODE_PRIVATE)

    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized || !AppSettings.smartDownloads.value) return
        initialized = true
        val stored = prefs(context)
        if (!stored.contains("track")) return
        track = stored.getString("track", "").orEmpty()
        position = stored.getString("position", "").orEmpty()
        percent = stored.getInt("percent", -1)
        isPaused.value = true
        show(context)
    }

    @Synchronized
    fun running() = active != null

    @Synchronized
    fun begin(job: Job): Boolean {
        if (isPaused.value || active?.isActive == true) return false
        active = job
        return true
    }

    @Synchronized
    fun progress(context: Context, job: Job, song: Song, number: Int, count: Int, value: Int) {
        if (active !== job || !job.isActive || isPaused.value) return
        val now = SystemClock.elapsedRealtime()
        if (value >= 0 && (value == percent || (percent >= 0 && now - lastPost < 750L))) return
        if (value < 0) {
            track = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" · ")
            position = context.getString(R.string.smart_track_number, number, count)
        }
        percent = value
        lastPost = now
        show(context)
    }

    @Synchronized
    fun finish(context: Context, job: Job) {
        if (pausedJob === job) pausedJob = null
        if (active !== job) return
        active = null
        if (!isPaused.value) dismiss(context)
    }

    @Synchronized
    fun handle(context: Context, action: String?) {
        init(context)
        when (action) {
            PAUSE -> {
                if (active?.isActive != true || !AppSettings.smartDownloads.value) return
                prefs(context).edit().putString("track", track).putString("position", position)
                    .putInt("percent", percent).apply()
                isPaused.value = true
                pausedJob = active
                active?.cancel()
                show(context)
            }
            RESUME -> resume(context)
            CANCEL -> {
                SmartDownloads.skipUntilNextRun(context)
                cancel(context)
            }
        }
    }

    @Synchronized
    fun resume(context: Context) {
        if (!isPaused.value || !AppSettings.smartDownloads.value) return
        prefs(context).edit().clear().apply()
        isPaused.value = false
        dismiss(context)
        SmartDownloads.restart(context)
    }

    @Synchronized
    fun cancel(context: Context) {
        pausedJob = null
        active?.cancel()
        prefs(context).edit().clear().apply()
        isPaused.value = false
        SmartPartial(context.noBackupFilesDir).clear()
        dismiss(context)
    }

    private fun dismiss(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    private fun show(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, context.getString(R.string.smart_downloads), NotificationManager.IMPORTANCE_LOW,
            ))
        }
        fun action(name: String) = PendingIntent.getBroadcast(
            context, ID, Intent(context, SmartDownloadAction::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopped = isPaused.value
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(context.getString(if (stopped) R.string.smart_paused else R.string.smart_downloads))
            .setContentText(track)
            .setSubText(if (percent >= 0) "$position · $percent%" else position)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0 && !stopped)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, context.getString(if (stopped) R.string.smart_resume else R.string.pause),
                action(if (stopped) RESUME else PAUSE))
            .addAction(0, context.getString(R.string.cancel), action(CANCEL))
        // A killed process cannot clear its own live notification.
        if (!stopped) builder.setTimeoutAfter(120_000L)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(context, ID, it, PendingIntent.FLAG_IMMUTABLE))
        }
        try {
            manager.notify(ID, builder.build())
        } catch (_: SecurityException) {
            // Notification permission may have been revoked while downloading.
        }
    }
}

class SmartDownloadAction : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SmartDownloadControls.handle(context.applicationContext, intent.action)
    }
}
