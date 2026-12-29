package com.dyary.inspector.core

import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Why part of the storage tree was left out. */
enum class SkipReason {
    /** Android/data: never opened. */
    POLICY,

    /** listFiles() returned null (EACCES or an I/O error), or a SecurityException was thrown. */
    UNREADABLE,

    /** A directory link that leads outside the storage root or cannot be resolved. */
    BAD_LINK,
}

/** A non-fatal entry, kept for the diagnostic dump. */
data class StorageIssue(val path: String, val reason: SkipReason, val detail: String = "")

/**
 * @property file where the data really ended up.
 * @property blockedReason why the requested location was refused; null if the direct write worked.
 */
data class WriteResult(val file: File, val blockedReason: String? = null) {
    val usedFallback: Boolean get() = blockedReason != null
}

/** Remembers the ".partial" files being written, so a killed process can clean up after itself. */
interface PartialJournal {
    fun opened(path: String)
    fun closed(path: String)
}

/**
 * The one place that decides which parts of shared storage the app reads and writes.
 * No Android imports, so it can be tested on any JVM. [root] is /storage/emulated/0 on the phone.
 */
class StoragePolicy(root: File) {
    val root: File = root.canonicalFile
    val dataDir = File(this.root, "Android/data")
    val obbDir = File(this.root, "Android/obb")
    val cacheDir = File(this.root, "Android/cache")
    val mediaDir = File(this.root, "Android/media")
    val exportDir = File(this.root, "Export")

    /** True for anything inside the storage root except Android/data. Links are resolved first. */
    fun isAllowed(file: File): Boolean {
        val path = canonicalOrNull(file)?.path ?: return false
        return within(path, root.path) && !within(path, dataDir.path)
    }

    /**
     * Visits every readable file under [start]. Each directory is entered once, by its canonical
     * path, so link loops end and no file is reported twice. File links are not reported: a target
     * inside the root is found under its own path.
     *
     * @param excluded folders the user chose to ignore; these are not reported as issues.
     */
    fun walk(
        start: File = root,
        excluded: Set<String> = emptySet(),
        onIssue: (StorageIssue) -> Unit = {},
        checkCancelled: () -> Unit = {},
        onFile: (File) -> Unit,
    ) {
        val skip = excluded.map { canonicalOrNull(File(it))?.path ?: it }
        val visited = HashSet<String>()
        val pending = ArrayDeque<File>()

        fun enqueue(directory: File) {
            val canonical = canonicalOrNull(directory)
            when {
                canonical == null || !within(canonical.path, root.path) ->
                    onIssue(StorageIssue(directory.path, SkipReason.BAD_LINK, canonical?.path.orEmpty()))
                within(canonical.path, dataDir.path) ->
                    onIssue(StorageIssue(directory.path, SkipReason.POLICY))
                skip.any { within(canonical.path, it) } -> Unit
                visited.add(canonical.path) -> pending.addLast(canonical)
            }
        }

        enqueue(start)
        while (pending.isNotEmpty()) {
            checkCancelled()
            val directory = pending.removeLast()
            var error = "listFiles() returned null"
            val children = try {
                directory.listFiles()
            } catch (e: SecurityException) {
                error = e.message.orEmpty()
                null
            }
            if (children == null) {
                onIssue(StorageIssue(directory.path, SkipReason.UNREADABLE, error))
                continue
            }

            for (child in children) {
                checkCancelled()
                when {
                    child.isDirectory -> enqueue(child)
                    !Files.isSymbolicLink(child.toPath()) -> onFile(child)
                }
            }
        }
    }

    /**
     * Writes [target] directly. If Android refuses, writes the same data under Export/ instead,
     * keeping the path relative to the storage root so equal names do not collide.
     * Data goes into "<name>.partial" first and is renamed only when complete.
     *
     * [content] can be called a second time (for the fallback), so it must open its source anew on
     * every call. Errors thrown by [content], including "disk full", are passed on, not retried.
     *
     * @param overwrite replace an existing file; otherwise "name (1).ext" and so on is used.
     */
    fun write(target: File, overwrite: Boolean = false, content: (OutputStream) -> Unit): WriteResult {
        val wanted = canonicalOrNull(target) ?: target.absoluteFile
        val blocked = if (isAllowed(wanted)) {
            try {
                return WriteResult(writePartial(wanted, overwrite, content))
            } catch (e: BlockedException) {
                e.message.orEmpty()
            }
        } else "Outside the allowed storage area"

        if (within(wanted.path, exportDir.path)) throw IOException("Cannot write ${wanted.path}: $blocked")
        val relative = if (within(wanted.path, root.path)) wanted.path.substring(root.path.length + 1) else wanted.name
        val fallback = File(exportDir, relative)
        if (!isAllowed(fallback)) throw IOException("Cannot write ${fallback.path}: outside the allowed storage area")
        return try {
            WriteResult(writePartial(fallback, overwrite, content), blocked)
        } catch (e: BlockedException) {
            throw IOException("Cannot write ${wanted.path} or ${fallback.path}: ${e.message}", e)
        }
    }

    /** The file system refused to create or rename a file, as opposed to the data failing. */
    private class BlockedException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private fun writePartial(target: File, overwrite: Boolean, content: (OutputStream) -> Unit): File {
        val (destination, partial) = reserve(target, overwrite)
        var done = false
        try {
            val stream = try {
                FileOutputStream(partial)
            } catch (e: IOException) {
                throw BlockedException(e.message ?: "Cannot open ${partial.path}", e)
            } catch (e: SecurityException) {
                throw BlockedException(e.message ?: "Cannot open ${partial.path}", e)
            }
            stream.use {
                content(KeepOpenStream(it))
                it.fd.sync()
            }
            try {
                Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                throw BlockedException("Cannot rename to ${destination.path}: ${e.message}", e)
            } catch (e: SecurityException) {
                throw BlockedException("Cannot rename to ${destination.path}: ${e.message}", e)
            }
            done = true
            return destination
        } finally {
            if (!done) partial.delete()
            if (!partial.exists()) journal?.closed(partial.path)
            release(destination)
        }
    }

    /**
     * Picks a free destination and creates a new, empty ".partial" file for it. An existing partial
     * file, perhaps left by a killed process or owned by another app, is never reused or truncated
     * and does not change the destination's name.
     */
    private fun reserve(target: File, overwrite: Boolean): Pair<File, File> {
        val parent = target.parentFile ?: throw BlockedException("No parent folder for ${target.path}")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw BlockedException("Cannot create folder ${parent.path}")
        }
        for (index in 0..999) {
            val candidate = if (index == 0) target else File(parent, numbered(target.name, index))
            if (!claim(candidate)) continue
            var reserved = false
            try {
                if (!overwrite && candidate.exists()) continue
                val partial = createPartial(parent, candidate.name) ?: continue
                journal?.opened(partial.path)
                reserved = true
                return candidate to partial
            } finally {
                if (!reserved) release(candidate)
            }
        }
        throw IOException("Too many files named ${target.name}")
    }

    private fun createPartial(parent: File, name: String): File? {
        for (attempt in 0..99) {
            val partial = File(parent, if (attempt == 0) "$name.partial" else "$name.$attempt.partial")
            val created = try {
                partial.createNewFile()
            } catch (e: IOException) {
                throw BlockedException(e.message ?: "Cannot create ${partial.path}", e)
            } catch (e: SecurityException) {
                throw BlockedException(e.message ?: "Cannot create ${partial.path}", e)
            }
            if (created) return partial
        }
        return null
    }

    private fun numbered(name: String, index: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($index)${name.substring(dot)}" else "$name ($index)"
    }

    companion object {
        @Volatile
        var journal: PartialJournal? = null

        /** Destinations being written by this process, shared by all instances. */
        private val claimed = HashSet<String>()

        private fun claim(file: File): Boolean = synchronized(claimed) { claimed.add(file.path.lowercase()) }

        private fun release(file: File) {
            synchronized(claimed) { claimed.remove(file.path.lowercase()) }
        }
    }

    /** Lets [write] sync the file even when the caller closes a wrapper such as ZipOutputStream. */
    private class KeepOpenStream(stream: OutputStream) : FilterOutputStream(stream) {
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() = flush()
    }

    private fun canonicalOrNull(file: File): File? = try {
        file.canonicalFile
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /** Shared storage ignores letter case, so "android/DATA" is Android/data too. */
    private fun within(path: String, folder: String): Boolean {
        val base = folder.trimEnd('/')
        return path.equals(base, ignoreCase = true) || path.startsWith("$base/", ignoreCase = true)
    }
}
