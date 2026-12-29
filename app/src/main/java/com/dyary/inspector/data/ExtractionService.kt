package com.dyary.inspector.data

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.dyary.inspector.core.ExtractResult
import com.dyary.inspector.core.ExtractionEngine
import com.dyary.inspector.core.StoragePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Foreground service that runs queued extractions one at a time. */
class ExtractionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = ArrayDeque<String>()
    private var worker: Job? = null
    private var current: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Jobs.recover(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            stopWork("Cancelled. Finished files were kept.")
            return START_NOT_STICKY
        }
        // Must happen for every startForegroundService call.
        val requested = intent?.getStringArrayListExtra(EXTRA_IDS).orEmpty().distinct()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification("Starting…", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: RuntimeException) {
            // Android can refuse, for example when the daily time limit is used up.
            val errors = Jobs.errors(this)
            errors.putAll(requested, "Android did not allow the extraction to start")
            Jobs.publishFailures(errors)
            stopSelf()
            return START_NOT_STICKY
        }
        val active = worker?.isActive == true
        val added = requested.filter { it !in queue && !(active && it == current) }
        added.forEach { queue.addLast(it) }
        Jobs.pending(this).putAll(added, "")
        if (active) Jobs.update { it.copy(queued = queue.size) } else worker = scope.launch { drain() }
        return START_NOT_STICKY
    }

    /** Android 15 limits how long this kind of service may run. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Jobs.markInterrupted(this)
        stopWork("Stopped by Android's time limit. Run Extract All again to continue.")
    }

    override fun onDestroy() {
        scope.cancel()
        // Anything still pending was neither finished nor cancelled by the user.
        Jobs.markInterrupted(this)
        Jobs.update { it.copy(running = false, queued = 0) }
        super.onDestroy()
    }

    private fun stopWork(summary: String) {
        worker?.cancel()
        worker = null
        queue.clear()
        Jobs.pending(this).clear()
        Jobs.update { it.copy(running = false, queued = 0, summary = summary) }
        finish()
    }

    private fun finish() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun drain() {
        var folders = 0
        var failed = 0
        val errors = Jobs.errors(this)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            current = id
            val label = labelOf(id)
            Jobs.update {
                it.copy(running = true, label = label, phase = "Reading", fraction = null,
                    queued = queue.size, summary = null)
            }
            val result = withContext(Dispatchers.IO) {
                val started = System.nanoTime()
                run(id, label).also {
                    Jobs.recordTiming(this@ExtractionService, "extraction", started, "$label, ${it.errors.size} error(s)")
                }
            }
            folders += result.folders.size
            if (result.errors.isEmpty()) {
                errors.remove(listOf(id))
            } else {
                failed++
                errors.put(id, result.errors.joinToString("\n"))
            }
            Jobs.pending(this).remove(listOf(id))
            Jobs.publishFailures(errors)
        }
        val summary = "Saved $folders folder(s) to Export/" + if (failed > 0) ", $failed item(s) had errors" else ""
        Jobs.update { it.copy(running = false, label = "", phase = "", fraction = null, summary = summary) }
        finish()
    }

    private suspend fun run(id: String, label: String): ExtractResult {
        val job = currentCoroutineContext()
        val cache = Jobs.cache(this)
        var shown = 0L
        var notified = 0L
        return try {
            if (!StoragePermission.isGranted()) throw IOException("All files access is not granted")
            val policy = StoragePolicy(Environment.getExternalStorageDirectory())
            val engine = ExtractionEngine(
                policy = policy,
                staging = Jobs.staging(this),
                hashSource = { cache.hash(it) { job.ensureActive() } },
                checkCancelled = { job.ensureActive() },
                deviceSdk = Build.VERSION.SDK_INT,
                onProgress = { phase, done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (job.isActive && (now - shown > 200 || done == total)) {
                        shown = now
                        val fraction = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
                        Jobs.update { it.copy(phase = phase, fraction = fraction) }
                        if (now - notified > 1000) {
                            notified = now
                            show(label, fraction)
                        }
                    }
                },
            )
            if (id.startsWith("app:")) {
                val packageName = id.removePrefix("app:")
                val app = packageManager.getApplicationInfo(packageName, 0)
                val sources = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map { File(it) }
                val obbFolder = File(policy.obbDir, packageName)
                val listed = obbFolder.listFiles()
                val result = engine.extract(sources, obbsIn(listed))
                if (listed == null && obbFolder.exists()) {
                    result.copy(errors = result.errors + "OBB folder could not be read: ${obbFolder.path}")
                } else result
            } else {
                val source = File(id.removePrefix("file:"))
                if (!source.isFile || !policy.isAllowed(source)) throw IOException("File is missing or not allowed")
                engine.extract(listOf(source), obbsIn(source.parentFile?.listFiles()), requireObbName = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PackageManager.NameNotFoundException) {
            ExtractResult(emptyList(), listOf("The app is no longer installed"))
        } catch (e: Exception) {
            ExtractResult(emptyList(), listOf(e.message ?: e.javaClass.simpleName))
        } finally {
            cache.save()
        }
    }

    private fun obbsIn(files: Array<File>?): List<File> =
        files.orEmpty().filter { it.isFile && it.name.endsWith(".obb", ignoreCase = true) }

    private fun labelOf(id: String): String =
        if (id.startsWith("app:")) id.removePrefix("app:") else File(id.removePrefix("file:")).name

    @SuppressLint("MissingPermission") // Without the permission Android just hides the notification.
    private fun show(label: String, fraction: Float?) {
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification(label, fraction))
    }

    private fun notification(text: String, fraction: Float?): android.app.Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Extraction")
                .build(),
        )
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, ExtractionService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Extracting")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, ((fraction ?: 0f) * 100).toInt(), fraction == null)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel)
            .build()
    }

    companion object {
        const val EXTRA_IDS = "ids"
        const val ACTION_CANCEL = "com.dyary.inspector.CANCEL"
        private const val CHANNEL = "extraction"
        private const val NOTIFICATION_ID = 1
    }
}
