package com.music.bitchord.download

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/** Private, replaceable copies. Never hand these files to MediaStore or the export pipeline. */
object SmartDownloads {
    private const val CLEANUP = "smart_download_cleanup"
    private const val WORK = "smart_downloads"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val restoredOnce = CompletableDeferred<Unit>()
    private val index = MutableStateFlow<Map<String, Song>>(emptyMap())
    val songs = index.asStateFlow()
    // Sizes are refreshed from disk on startup and updated under the transfer lock.
    private val sizes = mutableMapOf<String, Long>()
    private val usage = MutableStateFlow(0L)
    val usedBytes = usage.asStateFlow()
    private val limit get() = AppSettings.smartLimitMb.value * 1_000_000L
    private val songLimit get() = AppSettings.smartSongLimit.value
    private val enabled get() = AppSettings.smartDownloads.value

    private data class Schedule(val enabled: Boolean, val limitMb: Int, val wifi: Boolean, val days: Int, val songs: Int)

    private fun history(context: Context) =
        context.getSharedPreferences("smart_download_runs", Context.MODE_PRIVATE)

    internal fun skipUntilNextRun(context: Context) {
        history(context).edit().putLong("cancelled", System.currentTimeMillis()).apply()
    }

    // MainActivity may be opened many times in one process. Only reset the unique
    // periodic request when it is overdue or the previous pass was interrupted.
    fun onOpen(context: Context) {
        if (!enabled) return
        scope.launch {
            restoredOnce.await()
            if (!enabled || SmartDownloadControls.running() || SmartDownloadControls.paused.value) return@launch
            val prefs = history(context)
            val days = AppSettings.smartIntervalDays.value
            val now = System.currentTimeMillis()
            if (!SmartDownloadPolicy.due(prefs.getLong("cancelled", 0L), now, days)) return@launch
            lock.withLock {
                if (!enabled || SmartDownloadControls.running() || SmartDownloadControls.paused.value) return@withLock
                if (!SmartDownloadPolicy.due(prefs.getLong("complete", 0L), now, days) &&
                    prefs.getInt("count", 0) <= index.value.size
                ) return@withLock
                restart(context)
            }
        }
    }

    fun init(context: Context) {
        scope.launch {
            SmartDownloadControls.init(context)
            var previous: Schedule? = null
            combine(
                AppSettings.smartDownloads,
                AppSettings.smartLimitMb,
                AppSettings.smartWifiOnly,
                AppSettings.smartIntervalDays,
                AppSettings.smartSongLimit,
                ::Schedule,
            ).collect { schedule ->
                val before = previous
                previous = schedule
                if (!schedule.enabled && before == null && !directory(context).exists()) {
                    restoredOnce.complete(Unit)
                    return@collect
                }
                val manager = WorkManager.getInstance(context)
                if (!schedule.enabled) {
                    history(context).edit().clear().apply()
                    manager.cancelUniqueWork(WORK)
                    SmartDownloadControls.cancel(context)
                    val delay = SmartRetention.remaining(AppSettings.smartDisabledAt, System.currentTimeMillis())
                    if (delay > 0) {
                        manager.enqueueUniqueWork(
                            CLEANUP, ExistingWorkPolicy.REPLACE,
                            OneTimeWorkRequestBuilder<SmartCleanupWorker>()
                                .setInitialDelay(delay, TimeUnit.MILLISECONDS).build(),
                        )
                    }
                } else {
                    manager.cancelUniqueWork(CLEANUP)
                }
                if (before?.enabled != schedule.enabled || before.limitMb != schedule.limitMb || before.songs != schedule.songs) {
                    lock.withLock { restore(context) }
                }
                restoredOnce.complete(Unit)
                if (!schedule.enabled) return@collect

                // A cadence change alone preserves the last run as the scheduling anchor.
                val restart = before != null && (before.wifi != schedule.wifi ||
                    before.limitMb != schedule.limitMb || before.songs != schedule.songs || !before.enabled)
                // Give audio-only libraries one immediate upgrade pass under the
                // same Wi-Fi constraint, even if the song limit is already reached.
                val prefs = context.getSharedPreferences("smart_download_controls_upgrade", Context.MODE_PRIVATE)
                val upgrade = before == null && index.value.isNotEmpty() && !prefs.getBoolean("extras", false)
                enqueue(manager, schedule, restart || upgrade)
                if (!prefs.getBoolean("extras", false)) prefs.edit().putBoolean("extras", true).apply()
            }
        }
        scope.launch {
            Downloads.saved.collect { saved ->
                if (index.value.keys.any { it in saved }) {
                    lock.withLock { index.value.keys.intersect(saved.keys).forEach { remove(context, it) } }
                }
            }
        }
    }

    internal fun restart(context: Context) {
        val schedule = Schedule(true, AppSettings.smartLimitMb.value,
            AppSettings.smartWifiOnly.value, AppSettings.smartIntervalDays.value, songLimit)
        enqueue(WorkManager.getInstance(context), schedule, restart = true)
    }

    private fun enqueue(manager: WorkManager, schedule: Schedule, restart: Boolean) {
        val constraints = Constraints.Builder().setRequiresStorageNotLow(true)
        if (schedule.wifi) {
            val wifi = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            // Older Android versions use the fallback. Check the actual transport
            // in the worker too, including during a switch to mobile data.
            constraints.setRequiredNetworkRequest(wifi, NetworkType.CONNECTED)
        } else {
            constraints.setRequiredNetworkType(NetworkType.CONNECTED)
        }
        val policy = if (restart) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
            else ExistingPeriodicWorkPolicy.UPDATE
        manager.enqueueUniquePeriodicWork(
            WORK, policy,
            PeriodicWorkRequestBuilder<SmartDownloadWorker>(schedule.days.toLong(), TimeUnit.DAYS)
                .setConstraints(constraints.build()).build(),
        )
    }

    private fun directory(context: Context) = File(context.noBackupFilesDir, "smart-audio")

    internal suspend fun cleanup(context: Context): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            if (enabled || !SmartRetention.expired(AppSettings.smartDisabledAt, System.currentTimeMillis())) {
                return@withLock true
            }
            restore(context)
            directory(context).listFiles().isNullOrEmpty()
        }
    }

    // A sidecar is committed last. An interrupted transfer is never playable.
    private fun restore(context: Context) {
        val dir = directory(context)
        val files = dir.listFiles().orEmpty()
        val restored = mutableMapOf<String, Song>()
        sizes.clear()
        val expired = !enabled && SmartRetention.expired(AppSettings.smartDisabledAt, System.currentTimeMillis())
        val policy = when {
            enabled -> SmartDownloadPolicy(songLimit, limit)
            expired -> SmartDownloadPolicy(0, 0L)
            else -> SmartDownloadPolicy(Int.MAX_VALUE, Long.MAX_VALUE)
        }
        var used = 0L
        // Do not stat every file on every sort comparison, or sort the JSON sidecars.
        val audioFiles = files.asSequence().filter { it.extension == "webm" || it.extension == "m4a" }
            .map { it to it.lastModified() }.sortedByDescending { it.second }
        for ((file, modified) in audioFiles) {
            val id = file.nameWithoutExtension
            val length = file.length()
            val bytes = length + SmartExtras.size(dir, id)
            val meta = File(dir, "$id.json")
            val song = runCatching {
                require(SmartDownloadPolicy.youtubeId.matches(id) && (file.extension == "webm" || file.extension == "m4a"))
                require(id !in Downloads.saved.value && id !in restored && length > 0 && policy.canAdd(restored.size, used, bytes))
                val data = JSONObject(meta.readText())
                require(data.getLong("bytes") == length)
                Song(id, data.getString("title"), data.getString("artist"),
                    SmartExtras.coverUri(dir, id) ?: data.optString("art").ifEmpty { null }, albumName = data.optString("album").ifEmpty { null },
                    localUri = Uri.fromFile(file).toString(), localDateAddedSeconds = modified / 1000)
            }.getOrNull()
            if (song == null) file.delete() else {
                restored[id] = song
                sizes[id] = bytes
                used += bytes
            }
        }
        files.filter { it.nameWithoutExtension !in restored || it.extension == "tmp" }.forEach { it.delete() }
        val partial = SmartPartial(context.noBackupFilesDir)
        if (!policy.canAdd(restored.size, used, partial.audio.length())) partial.clear()
        usage.value = sizes.values.sum()
        index.value = restored
    }

    private fun audio(song: Song) = File(requireNotNull(Uri.parse(requireNotNull(song.localUri)).path))

    private fun remove(context: Context, id: String) {
        val file = audio(index.value[id] ?: return)
        if (file.exists() && !file.delete()) return
        File(directory(context), "$id.json").delete()
        SmartExtras.delete(directory(context), id)
        sizes.remove(id)
        usage.value = sizes.values.sum()
        index.value = index.value - id
    }

    private suspend fun addExtras(context: Context, song: Song) {
        val dir = directory(context)
        val id = song.videoId
        if (!SmartExtras.needsFetch(dir, id) || usage.value >= limit) return
        val extras = SmartExtras.fetch(context, dir, song)
        lock.withLock {
            val current = index.value[id] ?: return
            if (!enabled || !AppSettings.smartNetworkAllowed) return
            SmartExtras.save(dir, id, extras, limit - usage.value)
            sizes[id] = audio(current).length() + SmartExtras.size(dir, id)
            usage.value = sizes.values.sum()
            SmartExtras.coverUri(dir, id)?.let { uri ->
                if (current.thumbnailUrl != uri) index.value += id to current.copy(thumbnailUrl = uri)
            }
        }
    }

    internal suspend fun refresh(context: Context, job: Job): Boolean = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext true
        val prefs = history(context)
        prefs.edit().remove("complete").remove("cancelled").apply()
        val complete = runBatch(context, job)
        currentCoroutineContext().ensureActive()
        if (complete && enabled) {
            prefs.edit().putLong("complete", System.currentTimeMillis())
                .putInt("count", index.value.size).remove("failed").apply()
        }
        complete
    }

    private suspend fun runBatch(context: Context, job: Job): Boolean {
        val policy = SmartDownloadPolicy(songLimit, limit)
        lock.withLock { restore(context) }
        // Older versions saved only audio. Fill in missing extras even at the song cap.
        val missingExtras = index.value.values.filter { SmartExtras.needsFetch(directory(context), it.videoId) }
        for ((i, song) in missingExtras.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!enabled || !AppSettings.smartNetworkAllowed) return false
            if (usage.value >= limit) return true
            SmartDownloadControls.progress(context, job, song, i + 1, missingExtras.size, -1)
            addExtras(context, song)
        }
        if (!policy.canAdd(index.value.size, usage.value)) return true
        val ranked = SmartDownloadPolicy.rankedTracks(
            ListeningStats.summary(ReplayPeriod.THIS_MONTH).songs,
            ListeningStats.summary(ReplayPeriod.ALL_TIME).songs,
        )
        val dir = directory(context)
        val prefs = history(context)
        val previousFailures = prefs.getStringSet("failed", emptySet()).orEmpty()
        val failed = mutableSetOf<String>()
        val partial = SmartPartial(context.noBackupFilesDir)
        val pending = ranked.filter {
            it.videoId !in Downloads.saved.value && it.videoId !in Downloads.active.value && it.videoId !in index.value
        }.sortedBy { it.videoId in previousFailures }
        val batchSize = minOf(pending.size, (policy.songLimit - index.value.size).coerceAtLeast(0))
        var completed = 0
        suspend fun transfer(song: Song): Boolean {
            val id = song.videoId
            lock.withLock {
                if (!enabled || !AppSettings.smartNetworkAllowed ||
                    policy.songLimit != songLimit || policy.byteLimit != limit
                ) return false
                if (id in index.value || id in Downloads.saved.value) return true
                if (!policy.canAdd(sizes.size, usage.value)) throw NoRoom()
                SmartDownloadControls.progress(context, job, song, completed + 1, batchSize, -1)
                val kbps = AppSettings.downloadQuality.value.maxKbps
                val stream = StreamResolver.resolveForDownload(id, kbps)
                dir.mkdirs()
                val tmp = partial.audio
                val dest = File(dir, "$id.${stream.downloadExtension}")
                try {
                    job.ensureActive()
                    FileOutputStream(tmp, true).use { sink ->
                        Downloader.fetch(id, stream, kbps, false, sink, onProgress = { written, total ->
                            SmartDownloadControls.progress(context, job, song, completed + 1, batchSize,
                                (written * 100 / total).toInt())
                            check(enabled && policy.byteLimit == limit && policy.songLimit == songLimit && AppSettings.smartNetworkAllowed)
                        }, reserveBytes = { bytes ->
                            check(enabled && policy.byteLimit == limit && policy.songLimit == songLimit && AppSettings.smartNetworkAllowed)
                            job.ensureActive()
                            if (!policy.canAdd(sizes.size, usage.value, bytes)) throw NoRoom()
                            partial.prepare(sink, id, "${stream.mimeType}|${stream.kbps}", bytes)
                        })
                    }
                    currentCoroutineContext().ensureActive()
                    if (!enabled || policy.songLimit != songLimit || policy.byteLimit != limit ||
                        !policy.canAdd(sizes.size, usage.value, tmp.length())
                    ) return false
                    if (id in Downloads.saved.value) return@withLock
                    check(tmp.renameTo(dest))
                    File(dir, "$id.json").writeText(JSONObject().put("title", song.title)
                        .put("artist", song.artist).put("art", song.thumbnailUrl)
                        .put("album", song.albumName).put("bytes", dest.length()).toString())
                    sizes[id] = dest.length()
                    usage.value = sizes.values.sum()
                    index.value += id to song.copy(localUri = Uri.fromFile(dest).toString(),
                        localDateAddedSeconds = dest.lastModified() / 1000)
                    completed++
                } finally {
                    // Cancel may have arrived while the file was open. Retry deletion
                    // after closing it, preserving only an explicit pause.
                    if (!SmartDownloadControls.shouldKeepPartial(job)) partial.clear()
                    if (id !in index.value) dest.delete()
                }
            }
            return true
        }

        var consecutive = 0
        for (song in pending) {
            currentCoroutineContext().ensureActive()
            val id = song.videoId
            if (!enabled || !AppSettings.smartNetworkAllowed) return false
            if (!policy.canAdd(index.value.size, usage.value) || completed >= batchSize) return true
            if (id in Downloads.saved.value || id in Downloads.active.value || id in index.value) continue
            for (attempt in 1..2) {
                try {
                    if (!transfer(song)) return false
                    consecutive = 0
                    break
                } catch (_: NoRoom) {
                    return true
                } catch (e: Exception) {
                    // A resolver timeout can cancel its own request without cancelling the worker.
                    currentCoroutineContext().ensureActive()
                    if (!enabled || !AppSettings.smartNetworkAllowed) return false
                    Log.w("BitChord", "Smart download $id attempt $attempt failed: ${e.message}")
                    if (attempt == 1) {
                        delay(2_000L)
                    } else {
                        failed += id
                        consecutive++
                    }
                }
            }
            if (consecutive >= 3) {
                // Let WorkManager back off during outages. On the next run, give
                // untried tracks a chance before revisiting unavailable ones.
                val deferred = if (pending.all { it.videoId in previousFailures }) failed else previousFailures + failed
                prefs.edit().putStringSet("failed", deferred).apply()
                return false
            }
            index.value[id]?.let { addExtras(context, it) }
        }
        if (failed.isEmpty() || !policy.canAdd(index.value.size, usage.value)) return true
        prefs.edit().putStringSet("failed", failed).apply()
        return false
    }

    private class NoRoom : Exception()
}

class SmartCleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (SmartDownloads.cleanup(applicationContext)) Result.success() else Result.retry()
}

class SmartDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // The worker may be the first entry point after a cold start.
        SmartDownloadControls.init(applicationContext)
        if (!AppSettings.smartDownloads.value || SmartDownloadControls.paused.value) return Result.success()
        if (!AppSettings.smartNetworkAllowed) return Result.retry()
        var retryLater = false
        var interrupted = false
        coroutineScope {
            launch {
                val job = currentCoroutineContext().job
                if (!SmartDownloadControls.begin(job)) {
                    retryLater = !SmartDownloadControls.paused.value
                    return@launch
                }
                try {
                    // Yield before the regular worker timeout. Already saved files
                    // are skipped on retry, including completed artwork and lyrics.
                    val finished = kotlinx.coroutines.withTimeoutOrNull(8 * 60_000L) {
                        SmartDownloads.refresh(applicationContext, job)
                    }
                    retryLater = finished != true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("BitChord", "Smart download refresh failed: ${e.message}")
                    retryLater = true
                } finally {
                    interrupted = !job.isActive
                    SmartDownloadControls.finish(applicationContext, job)
                }
            }
        }
        return if (interrupted || (!retryLater && AppSettings.smartNetworkAllowed)) Result.success() else Result.retry()
    }
}
