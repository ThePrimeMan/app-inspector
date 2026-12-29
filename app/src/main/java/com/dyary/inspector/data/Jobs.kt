package com.dyary.inspector.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.dyary.inspector.core.ErrorQueue
import com.dyary.inspector.core.Failure
import com.dyary.inspector.core.RecordLog
import com.dyary.inspector.core.ScanCache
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
