package com.dyary.inspector.core

import java.io.File
import java.io.IOException

/**
 * Remembers hashes (valid while size and mtime are unchanged) and per-package facts
 * (valid while lastUpdateTime is unchanged). Thread safe; call [save] after a batch of work.
 */
class ScanCache(private val store: File) {
    private data class FileRecord(val size: Long, val modified: Long, val head: String, val full: String)
    private data class AppRecord(val lastUpdateTime: Long, val abi: String)

    private val files = HashMap<String, FileRecord>()
    private val apps = HashMap<String, AppRecord>()
    private var dirty = false

    init {
        try {
            if (store.isFile) store.forEachLine { line ->
                val f = line.split('\t').map(::unescape)
                if (f.size == 6 && f[0] == "F") {
                    val size = f[2].toLongOrNull()
                    val modified = f[3].toLongOrNull()
                    if (size != null && modified != null) files[f[1]] = FileRecord(size, modified, f[4], f[5])
                } else if (f.size == 4 && f[0] == "A") {
                    f[2].toLongOrNull()?.let { apps[f[1]] = AppRecord(it, f[3]) }
                }
            }
        } catch (e: IOException) {
            // A lost cache only costs time.
        }
    }

    /** SHA-256 of the whole file, or of its first [limit] bytes (only [HEAD] and everything are kept). */
    fun hash(file: File, limit: Long = Long.MAX_VALUE, checkCancelled: () -> Unit = {}): String {
        if (limit != HEAD && limit != Long.MAX_VALUE) return sha256(file, limit, checkCancelled)
        val size = file.length()
        val modified = file.lastModified()
        val key = file.absolutePath
        val old = synchronized(this) { files[key] }?.takeIf { it.size == size && it.modified == modified }
        val known = if (limit == HEAD) old?.head else old?.full
        if (!known.isNullOrEmpty()) return known

        val value = sha256(file, limit, checkCancelled)
        synchronized(this) {
            val now = files[key]?.takeIf { it.size == size && it.modified == modified }
                ?: FileRecord(size, modified, "", "")
            files[key] = if (limit == HEAD) now.copy(head = value) else now.copy(full = value)
            dirty = true
        }
        return value
    }

    @Synchronized
    fun abi(packageName: String, lastUpdateTime: Long): String? =
        apps[packageName]?.takeIf { it.lastUpdateTime == lastUpdateTime }?.abi

    @Synchronized
    fun putAbi(packageName: String, lastUpdateTime: Long, abi: String) {
        apps[packageName] = AppRecord(lastUpdateTime, abi)
        dirty = true
    }

    @Synchronized
    fun forgetApp(packageName: String) {
        if (apps.remove(packageName) != null) dirty = true
    }

    /** Drops records of files that no longer exist. */
    @Synchronized
    fun prune() {
        if (files.keys.removeAll { !File(it).exists() }) dirty = true
    }

    @Synchronized
    fun save() {
        if (!dirty) return
        val text = buildString {
            files.forEach { (path, r) -> line("F", path, r.size.toString(), r.modified.toString(), r.head, r.full) }
            apps.forEach { (name, r) -> line("A", name, r.lastUpdateTime.toString(), r.abi) }
        }
        dirty = !replaceText(store, text)
    }

    companion object {
        const val HEAD = 64L * 1024
    }
}

/** One thing that failed and can be tried again. [id] is "file:<path>", "app:<package>" or "scan:<folder>". */
data class Failure(val id: String, val message: String)

/** The persisted error queue. Thread safe. */
class ErrorQueue(private val store: File) {
    private val items = LinkedHashMap<String, String>()

    init {
        try {
            if (store.isFile) store.forEachLine { line ->
                val f = line.split('\t').map(::unescape)
                if (f.size == 2) items[f[0]] = f[1]
            }
        } catch (e: IOException) {
            // Starts empty.
        }
    }

    @Synchronized
    fun list(): List<Failure> = items.map { Failure(it.key, it.value) }

    @Synchronized
    fun put(id: String, message: String) {
        items[id] = message
        save()
    }

    /** Adds many items with one write. */
    @Synchronized
    fun putAll(ids: Collection<String>, message: String) {
        if (ids.isEmpty()) return
        ids.forEach { items[it] = message }
        save()
    }

    @Synchronized
    fun remove(ids: Collection<String>) {
        if (items.keys.removeAll(ids.toSet())) save()
    }

    @Synchronized
    fun clear() {
        items.clear()
        save()
    }

    private fun save() {
        replaceText(store, buildString { items.forEach { (id, message) -> line(id, message) } })
    }
}

/** A small persisted list of rows, keeping the newest [limit]. Used for scan timings and skipped paths. */
class RecordLog(private val store: File, private val limit: Int) {
    @Synchronized
    fun rows(): List<List<String>> = try {
        if (store.isFile) store.readLines().map { it.split('\t').map(::unescape) } else emptyList()
    } catch (e: IOException) {
        emptyList()
    }

    @Synchronized
    fun add(vararg fields: String) = replace(rows() + listOf(fields.toList()))

    @Synchronized
    fun replace(rows: List<List<String>>) {
        replaceText(store, buildString { rows.takeLast(limit).forEach { line(*it.toTypedArray()) } })
    }
}

private fun StringBuilder.line(vararg fields: String) {
    append(fields.joinToString("\t", transform = ::escape)).append('\n')
}

private fun escape(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

private fun unescape(s: String): String {
    if ('\\' !in s) return s
    val out = StringBuilder()
    var i = 0
    while (i < s.length) {
        var c = s[i++]
        if (c == '\\' && i < s.length) {
            c = when (val next = s[i++]) {
                't' -> '\t'
                'n' -> '\n'
                'r' -> '\r'
                else -> next
            }
        }
        out.append(c)
    }
    return out.toString()
}

/** Writes beside the target and renames, so a crash cannot leave half a file. */
private fun replaceText(target: File, text: String): Boolean = try {
    val temp = File(target.path + ".tmp")
    temp.writeText(text)
    temp.renameTo(target)
} catch (e: IOException) {
    false
}
