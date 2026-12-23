package com.dyary.inspector.data

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import com.dyary.inspector.core.DuplicateGroup
import com.dyary.inspector.core.findDuplicates
import com.dyary.inspector.core.isInside
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

class FileRepository(private val context: Context) {
    val root: String = Environment.getExternalStorageDirectory().absolutePath

    fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

    suspend fun scan(ignored: Set<String>): List<FileEntry> = withContext(Dispatchers.IO) {
        val skip = ignored + "$root/Android/data" + "$root/Android/obb"
        val result = ArrayList<FileEntry>()
        val pending = ArrayDeque<File>()
        pending.add(File(root))
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            // listFiles() returns null for folders we are not allowed to open.
            val children = pending.removeLast().listFiles() ?: continue
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    if (skip.none { isInside(child.absolutePath, it) }) pending.add(child)
                } else {
                    result += FileEntry(child.absolutePath, child.name, child.length(), child.lastModified())
                }
            }
        }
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
