package com.dyary.inspector.core

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** One row of a folder listing. */
data class FolderItem(
    val file: File,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val isLink: Boolean,
    /** False for anything [StoragePolicy] keeps the app out of. */
    val allowed: Boolean,
) {
    val path: String get() = file.path
    val name: String get() = file.name
    val extension: String get() = if (isDirectory) "" else name.substringAfterLast('.', "").lowercase()
}

/**
 * Listing and file management behind the Folders tab. Every path is checked against [policy].
 * One instance serves one operation: the results stay readable even when it is cancelled.
 * No Android imports, so it can be tested on any JVM.
 */
class FolderOps(
    private val policy: StoragePolicy,
    private val checkCancelled: () -> Unit = {},
    private val onProgress: (name: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
) {
    /** Items that were fully handled. */
    var done = 0
        private set
    val errors = ArrayList<String>()

    /** Things that worked, but not the way the user may expect. */
    val notes = ArrayList<String>()

    /** Every file or folder that appeared or disappeared, for the media index. */
    val changed = LinkedHashSet<String>()

    /** Old path to new path, for renames and complete moves. */
    val relocated = ArrayList<Pair<String, String>>()

    private var copied = 0L
    private var total = 0L

    /** Folders first, then by name. Null when the folder cannot be read or is off limits. */
    fun list(directory: File): List<FolderItem>? {
        if (!policy.isAllowed(directory)) return null
        val children = try {
            directory.listFiles()
        } catch (e: SecurityException) {
            null
        } ?: return null
        return children.map { child ->
            checkCancelled()
            val isDirectory = child.isDirectory
            FolderItem(
                file = child,
                isDirectory = isDirectory,
                size = if (isDirectory) 0L else child.length(),
                modified = child.lastModified(),
                isLink = isLink(child),
                allowed = policy.isAllowed(child),
            )
        }.sortedWith(compareByDescending<FolderItem> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    /** The storage root and Android's own folders can be browsed but never renamed, moved or deleted. */
    fun isProtected(file: File): Boolean {
        // The parent is resolved but not the entry itself: removing a link does not touch its target.
        val parent = file.absoluteFile.parentFile ?: return true
        val path = try {
            File(parent.canonicalFile, file.name).canonicalPathUnlessLink()
        } catch (e: IOException) {
            return true
        }
        return listOf(policy.root, File(policy.root, "Android"), policy.dataDir, policy.obbDir, policy.mediaDir)
            .any { it.path.equals(path, ignoreCase = true) }
    }

    private fun File.canonicalPathUnlessLink(): String = if (isLink(this)) absolutePath else canonicalPath

    fun newFolder(parent: File, name: String): File {
        nameProblem(name)?.let { throw IOException(it) }
        val folder = File(parent, name)
        if (!policy.isAllowed(folder)) throw IOException("This location is off limits")
        if (folder.exists()) throw IOException("\"$name\" already exists")
        if (!folder.mkdir()) throw IOException("Android did not allow creating a folder here")
        changed += folder.path
        done++
        return folder
    }

    /** Never replaces something else. */
    fun rename(source: File, name: String): File {
        nameProblem(name)?.let { throw IOException(it) }
        requireMovable(source)
        val target = File(source.parentFile, name)
        if (name == source.name) return source
        if (!policy.isAllowed(target)) throw IOException("This name is off limits")
        // Shared storage ignores letter case, so "a" to "A" finds itself at the target.
        val caseOnly = name.equals(source.name, ignoreCase = true)
        if (!caseOnly && (target.exists() || isLink(target))) throw IOException("\"$name\" already exists")
        val before = filesUnder(source)
        if (caseOnly) {
            val temporary = unique(source.parentFile!!, "${source.name}.renaming")
            Files.move(source.toPath(), temporary.toPath())
            try {
                Files.move(temporary.toPath(), target.toPath())
            } catch (e: IOException) {
                Files.move(temporary.toPath(), source.toPath())
                throw e
            }
        } else {
            Files.move(source.toPath(), target.toPath())
        }
        record(source, target, before)
        done++
        return target
    }

    fun delete(sources: List<File>) {
        for (source in topLevel(sources)) {
            checkCancelled()
            guarded(source.name) {
                requireMovable(source)
                if (deleteTree(source)) done++
            }
        }
    }

    fun copy(sources: List<File>, destination: File) {
        requireDestination(destination)
        val items = topLevel(sources)
        prepare(items, destination)
        for (source in items) {
            checkCancelled()
            guarded(source.name) {
                requireNotInside(destination, source)
                val before = errors.size
                copyEntry(source, destination)
                if (errors.size == before) done++
            }
        }
    }

    /**
     * Renames where Android allows it. Otherwise copies, and removes the original only when
     * every byte arrived where it was asked for.
     */
    fun move(sources: List<File>, destination: File) {
        requireDestination(destination)
        for (source in topLevel(sources)) {
            checkCancelled()
            guarded(source.name) {
                requireMovable(source)
                requireNotInside(destination, source)
                if (source.absoluteFile.parentFile?.canonicalFile == destination.canonicalFile) {
                    notes += "${source.name} is already in this folder"
                    return@guarded
                }
                val target = unique(destination, source.name)
                if (!policy.isAllowed(target)) throw IOException("This location is off limits")
                val before = filesUnder(source)
                val renamed = try {
                    Files.move(source.toPath(), target.toPath())
                    true
                } catch (e: IOException) {
                    false
                }
                if (renamed) {
                    record(source, target, before)
                    done++
                    return@guarded
                }
                prepare(listOf(source), destination)
                val errorsBefore = errors.size
                val diverted = copyEntry(source, destination)
                if (errors.size != errorsBefore || diverted) {
                    notes += "${source.name}: the original was kept"
                } else if (deleteTree(source)) {
                    done++
                }
            }
        }
    }

    private fun guarded(label: String, block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            errors += "$label: ${e.message ?: e.javaClass.simpleName}"
        } catch (e: SecurityException) {
            errors += "$label: Android blocked this"
        }
    }

    private fun requireMovable(file: File) {
        if (!file.exists() && !isLink(file)) throw IOException("It no longer exists")
        if (isProtected(file)) throw IOException("This system folder is protected")
        if (!policy.isAllowed(file)) throw IOException("This location is off limits")
    }

    private fun requireDestination(folder: File) {
        if (!policy.isAllowed(folder) || !folder.isDirectory) throw IOException("The destination is not available")
    }

    private fun requireNotInside(destination: File, source: File) {
        if (!source.isDirectory || isLink(source)) return
        val base = source.canonicalPath
        val wanted = destination.canonicalPath
        if (wanted.equals(base, true) || wanted.startsWith("$base/", true)) {
            throw IOException("A folder cannot go inside itself")
        }
    }

    /** Drops entries that lie inside another chosen folder, which already covers them. */
    private fun topLevel(sources: List<File>): List<File> {
        val all = sources.distinctBy { it.absolutePath }
        return all.filter { file ->
            all.none { other -> other !== file && file.absolutePath.startsWith(other.absolutePath + "/") }
        }
    }

    /** Sums what will be copied and fails early when it cannot fit. */
    private fun prepare(sources: List<File>, destination: File) {
        val bytes = sources.sumOf { source ->
            filesUnder(source).sumOf { File(it).let { f -> if (f.isFile) f.length() else 0L } }
        }
        val free = freeSpaceFor(destination)
        if (bytes > free) throw IOException("Not enough free space: needs ${formatBytes(bytes)}, has ${formatBytes(free)}")
        total += bytes
    }

    /** [root] and everything below it. Links are listed but never followed. */
    private fun filesUnder(root: File): List<String> {
        val result = ArrayList<String>()
        val pending = ArrayDeque<File>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            checkCancelled()
            val file = pending.removeLast()
            result += file.path
            if (!isLink(file) && file.isDirectory && policy.isAllowed(file)) file.listFiles()?.forEach { pending.add(it) }
        }
        return result
    }

    private fun record(source: File, target: File, before: List<String>) {
        changed += before
        changed += before.map { target.path + it.removePrefix(source.path) }
        relocated += source.path to target.path
    }

    /** Returns true if anything had to be written somewhere other than [destination]. */
    private fun copyEntry(source: File, destination: File, depth: Int = 0): Boolean {
        checkCancelled()
        // Guards the call stack against absurdly deep trees.
        if (depth > MAX_DEPTH) throw IOException("Folders are nested too deeply")
        if (isLink(source)) {
            errors += "${source.name}: links are not copied"
            return false
        }
        if (!policy.isAllowed(source)) {
            errors += "${source.name}: off limits, skipped"
            return false
        }
        if (source.isDirectory) {
            val children = source.listFiles() ?: throw IOException("Cannot read ${source.name}")
            val folder = unique(destination, source.name)
            // If this fails, the writes below fall back to Export/ and say so.
            val made = folder.mkdirs()
            if (made) changed += folder.path
            else if (children.isEmpty()) errors += "${source.name}: the folder could not be created"
            var diverted = false
            for (child in children) {
                guarded(child.name) { if (copyEntry(child, folder, depth + 1)) diverted = true }
            }
            return diverted
        }
        val length = source.length()
        var written = 0L
        val result = policy.write(File(destination, source.name)) { output ->
            written = 0L
            source.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    written += read
                    onProgress(source.name, copied + written, total)
                }
            }
            if (written != length) throw IOException("The file changed while it was being copied")
        }
        copied += written
        result.file.setLastModified(source.lastModified())
        changed += result.file.path
        if (result.usedFallback) notes += "${source.name}: Android refused the location, saved under Export/"
        return result.usedFallback
    }

    private fun deleteTree(file: File, depth: Int = 0): Boolean {
        checkCancelled()
        if (depth > MAX_DEPTH) {
            errors += "${file.name}: nested too deeply, so it was not deleted"
            return false
        }
        var complete = true
        if (!isLink(file) && file.isDirectory) {
            val children = file.listFiles()
            if (children == null) {
                errors += "${file.name}: cannot be read, so it was not deleted"
                return false
            }
            for (child in children) if (!deleteTree(child, depth + 1)) complete = false
        }
        if (!complete) return false
        return try {
            Files.delete(file.toPath())
            changed += file.path
            onProgress(file.name, 0, 0)
            true
        } catch (e: IOException) {
            errors += "${file.name}: could not be deleted"
            false
        } catch (e: SecurityException) {
            errors += "${file.name}: Android blocked deleting it"
            false
        }
    }

    private fun isLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    /** "name", or "name (1)" and so on if taken. */
    private fun unique(folder: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val isFolderName = File(folder, name).isDirectory
        for (index in 0..999) {
            val candidate = when {
                index == 0 -> name
                dot > 0 && !isFolderName -> "${name.substring(0, dot)} ($index)${name.substring(dot)}"
                else -> "$name ($index)"
            }
            val file = File(folder, candidate)
            if (!file.exists() && !isLink(file)) return file
        }
        throw IOException("Too many items named $name")
    }

    companion object {
        private const val MAX_DEPTH = 256

        /** Why [name] cannot be used on shared storage, or null if it can. */
        fun nameProblem(name: String): String? = when {
            name.isBlank() -> "Enter a name"
            name == "." || name == ".." -> "This name is reserved"
            name.any { it < ' ' || it in "/\\:*?\"<>|" } -> "These characters are not allowed: / \\ : * ? \" < > |"
            name.toByteArray().size > 255 -> "The name is too long"
            else -> null
        }
    }
}
