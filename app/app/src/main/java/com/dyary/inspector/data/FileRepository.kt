package com.dyary.inspector.data

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import com.dyary.inspector.core.DuplicateGroup
import com.dyary.inspector.core.StorageIssue
import com.dyary.inspector.core.StoragePolicy
import com.dyary.inspector.core.findDuplicates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

class FileRepository(private val context: Context) {
    val root: String = Environment.getExternalStorageDirectory().absolutePath

    val policy = StoragePolicy(File(root))

    /** Folders the last finished scan could not or would not open. Non-fatal. */
    @Volatile
    var scanIssues: List<StorageIssue> = emptyList()
        private set

    fun hasAllFilesAccess(): Boolean = StoragePermission.isGranted()

    suspend fun scan(ignored: Set<String>): List<FileEntry> = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val issues = ArrayList<StorageIssue>()
        val result = ArrayList<FileEntry>()
        policy.walk(excluded = ignored, onIssue = { issues += it }, checkCancelled = { job.ensureActive() }) { file ->
            result += FileEntry(file.absolutePath, file.name, file.length(), file.lastModified())
        }
        scanIssues = issues
        result
    }

    suspend fun duplicates(files: List<FileEntry>, onProgress: (Int, Int) -> Unit): List<DuplicateGroup> =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            findDuplicates(files.map { it.path to it.size }, onProgress) { job.ensureActive() }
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
