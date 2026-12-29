package com.dyary.inspector.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.dyary.inspector.core.ErrorQueue
import com.dyary.inspector.core.Failure
import com.dyary.inspector.core.RecordLog
import com.dyary.inspector.core.PartialJournal
import com.dyary.inspector.core.ScanCache
import com.dyary.inspector.core.StoragePolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import java.io.File

data class JobState(
    val running: Boolean = false,
    val label: String = "",
    val phase: String = "",
    /** Null while the size is not known yet. */
    val fraction: Float? = null,
    val queued: Int = 0,
    val summary: String? = null,
    val failures: List<Failure> = emptyList(),
)

/** What the service and the screens share: progress, the error queue, the cache and staging. */
object Jobs {
    private val mutable = MutableStateFlow(JobState())
    val state = mutable.asStateFlow()

    private var scanCache: ScanCache? = null
    private var errorQueue: ErrorQueue? = null

    @Synchronized
    fun cache(context: Context): ScanCache =
        scanCache ?: ScanCache(File(context.applicationContext.filesDir, "scan-cache.tsv")).also { scanCache = it }

    @Synchronized
    fun errors(context: Context): ErrorQueue =
        errorQueue ?: ErrorQueue(File(context.applicationContext.filesDir, "errors.tsv")).also {
            errorQueue = it
            publishFailures(it)
        }

    private var pendingQueue: ErrorQueue? = null
    private var recovered = false

    /** Extractions accepted by the service and not finished yet. Survives process death. */
    @Synchronized
    fun pending(context: Context): ErrorQueue =
        pendingQueue ?: ErrorQueue(File(context.applicationContext.filesDir, "pending.tsv")).also { pendingQueue = it }

    /**
     * Runs once per process, before anything writes: removes what a killed process left behind
     * and moves its unfinished extractions to the error queue, where they can be run again.
     */
    @Synchronized
    fun recover(context: Context) {
        if (recovered) return
        recovered = true
        val partials = ErrorQueue(File(context.applicationContext.filesDir, "partials.tsv"))
        val gone = partials.list().map { it.id }.filter {
            val file = File(it)
            file.name.endsWith(".partial") && (file.delete() || !file.exists())
        }
        partials.remove(gone)
        StoragePolicy.journal = object : PartialJournal {
            override fun opened(path: String) = partials.put(path, "")
            override fun closed(path: String) = partials.remove(listOf(path))
        }
        staging(context).deleteRecursively()
        markInterrupted(context)
    }

    fun markInterrupted(context: Context) {
        val pending = pending(context)
        val ids = pending.list().map { it.id }
        if (ids.isEmpty()) return
        val errors = errors(context)
        errors.putAll(ids, "Interrupted before it finished. Tap \"Re-scan failed items only\" to run it again.")
        pending.clear()
        publishFailures(errors)
    }

    /** Held while an inspection uses staging, so a purge cannot pull files away. */
    val stagingLock = Mutex()

    private var timingLog: RecordLog? = null
    private var skippedLog: RecordLog? = null

    /** Rows: time, operation, milliseconds, detail. */
    @Synchronized
    fun timings(context: Context): RecordLog =
        timingLog ?: RecordLog(File(context.applicationContext.filesDir, "timings.tsv"), 100).also { timingLog = it }

    /** Rows from the last full file scan: reason, path, detail. */
    @Synchronized
    fun skipped(context: Context): RecordLog =
        skippedLog ?: RecordLog(File(context.applicationContext.filesDir, "skipped.tsv"), 2000).also { skippedLog = it }

    fun recordTiming(context: Context, operation: String, startedNanos: Long, detail: String) {
        val millis = (System.nanoTime() - startedNanos) / 1_000_000
        val time = java.time.Instant.now().toString()
        timings(context).add(time, operation, millis.toString(), detail)
    }

    fun publishFailures(queue: ErrorQueue) = update { it.copy(failures = queue.list()) }

    fun update(change: (JobState) -> JobState) = mutable.update(change)

    /** [ids] are "file:<path>" or "app:<package>". Returns false if Android refused to start the service. */
    fun extract(context: Context, ids: List<String>): Boolean = try {
        ContextCompat.startForegroundService(
            context,
            Intent(context, ExtractionService::class.java)
                .putStringArrayListExtra(ExtractionService.EXTRA_IDS, ArrayList(ids)),
        )
        true
    } catch (e: IllegalStateException) {
        false
    } catch (e: SecurityException) {
        false
    }

    fun cancel(context: Context) {
        if (!state.value.running) return
        context.startService(Intent(context, ExtractionService::class.java).setAction(ExtractionService.ACTION_CANCEL))
    }

    fun staging(context: Context) = File(context.cacheDir, "staging")

    fun cacheBytes(context: Context): Long =
        context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Empties the app's own cache folder. Refused while a job is using it. */
    fun purge(context: Context): Boolean {
        if (state.value.running || !stagingLock.tryLock()) return false
        try {
            context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        } finally {
            stagingLock.unlock()
        }
        return true
    }
}
