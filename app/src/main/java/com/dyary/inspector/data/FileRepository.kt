package com.dyary.inspector.data

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import com.dyary.inspector.core.DuplicateGroup
import com.dyary.inspector.core.ScanCache
import com.dyary.inspector.core.SkipReason
import com.dyary.inspector.core.StorageIssue
import com.dyary.inspector.core.StoragePolicy
import com.dyary.inspector.core.findDuplicates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

class FileRepository(private val context: Context, private val cache: ScanCache) {
    val root: String = Environment.getExternalStorageDirectory().absolutePath

    val policy = StoragePolicy(File(root))


    fun hasAllFilesAccess(): Boolean = StoragePermission.isGranted()

    /** [issues] receives the folders that could not be opened. */
    suspend fun scan(
        ignored: Set<String>,
        start: String = root,
        issues: MutableList<StorageIssue> = ArrayList(),
        onProgress: (Int) -> Unit = {},
    ): List<FileEntry> = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val result = ArrayList<FileEntry>()
        val all = ArrayList<StorageIssue>()
        policy.walk(
            start = File(start),
            excluded = ignored,
            onIssue = {
                all += it
                if (it.reason == SkipReason.UNREADABLE) issues += it
            },
            checkCancelled = { job.ensureActive() },
        ) { file ->
            result += FileEntry(file.absolutePath, file.name, file.length(), file.lastModified())
            if (result.size % 200 == 0) onProgress(result.size)
        }
        if (start == root) {
            Jobs.skipped(context).replace(all.map { listOf(it.reason.name, it.path, it.detail) })
            cache.prune()
            cache.save()
        }
        result
    }

    suspend fun duplicates(files: List<FileEntry>, onProgress: (Int, Int) -> Unit): List<DuplicateGroup> =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            var saved = System.nanoTime()
            val progress = { done: Int, total: Int ->
                // Finished hashes survive if the process is killed part-way.
                if (System.nanoTime() - saved > 10_000_000_000L) {
                    cache.save()
                    saved = System.nanoTime()
                }
                onProgress(done, total)
            }
            try {
                findDuplicates(files.map { it.path to it.size }, progress, { job.ensureActive() }, cache::hash)
            } finally {
                cache.save()
            }
        }

    /** Returns the paths that are really gone. */
    suspend fun delete(paths: Collection<String>): Set<String> = withContext(Dispatchers.IO) {
        val gone = paths.filter { val f = File(it); f.delete() || !f.exists() }.toSet()
        if (gone.isNotEmpty()) {
            MediaScannerConnection.scanFile(context, gone.toTypedArray(), null, null)
        }
        gone
    }

    suspend fun readPreview(path: String, limit: Int = 64 * 1024): String = withContext(Dispatchers.IO) {
        runCatching {
            File(path).inputStream().use { input ->
                val buffer = ByteArray(limit)
                var total = 0
                while (total < limit) {
                    val read = input.read(buffer, total, limit - total)
                    if (read < 0) break
                    total += read
                }
                val cut = if (File(path).length() > limit) "\n\n… preview stops at ${limit / 1024} KB" else ""
                String(buffer, 0, total, Charsets.UTF_8) + cut
            }
        }.getOrElse { "Could not read this file: ${it.message}" }
    }
}
