package com.dyary.inspector.core

import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Pure Kotlin logic with no Android imports, so it can be unit tested on any JVM. */

enum class SortMode(val label: String) { SIZE("Size"), NEWEST("Newest"), OLDEST("Oldest"), NAME("Name") }

enum class Category(val label: String, val extensions: Set<String>) {
    APKS("APKs", setOf("apk", "xapk", "apks", "apkm", "obb")),
    DOCS("Docs", setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx")),
    TEXT("TXT & Logs", setOf("txt", "md", "csv", "json", "log", "xml")),
    ARCHIVES("Archives", setOf("zip", "rar", "7z", "tar", "gz")),
    ROMS("Emulation / ROMs", setOf("iso", "chd", "rvz", "gcz", "bin")),
    OTHER("Other", emptySet());

    companion object {
        fun of(extension: String): Category =
            entries.firstOrNull { extension.lowercase(Locale.ROOT) in it.extensions } ?: OTHER
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale.ROOT, "%.1f %s", value, units[unit])
}

fun <T> List<T>.sortedBy(
    mode: SortMode,
    name: (T) -> String,
    size: (T) -> Long,
    time: (T) -> Long,
): List<T> = when (mode) {
    SortMode.SIZE -> sortedByDescending(size)
    SortMode.NEWEST -> sortedByDescending(time)
    SortMode.OLDEST -> sortedBy(time)
    SortMode.NAME -> sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, name))
}

/** "iso, .CHD  rvz" -> [iso, chd, rvz] */
fun parseExtensions(input: String): Set<String> =
    input.split(',', ' ', ';')
        .map { it.trim().trimStart('.').lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() }
        .toSet()

/** True when [path] is [folder] or lies inside it. "/a/bc" is not inside "/a/b". */
fun isInside(path: String, folder: String): Boolean {
    val base = folder.trimEnd('/')
    return path == base || path.startsWith("$base/")
}

fun csvCell(value: String): String {
    // Stop spreadsheet apps from running a label that starts like a formula.
    val safe = if (value.firstOrNull() in listOf('=', '+', '-', '@')) "'$value" else value
    return "\"" + safe.replace("\"", "\"\"") + "\""
}

fun csv(header: List<String>, rows: List<List<String>>): String =
    (listOf(header) + rows).joinToString("\r\n", postfix = "\r\n") { row -> row.joinToString(",", transform = ::csvCell) }

fun ByteArray.toHex(separator: String = ""): String =
    joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

/** SHA-256 of a file, or only of its first [limit] bytes. */
fun sha256(file: File, limit: Long = Long.MAX_VALUE, checkCancelled: () -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var remaining = limit
    file.inputStream().use { input ->
        while (remaining > 0) {
            checkCancelled()
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            digest.update(buffer, 0, read)
            remaining -= read
        }
    }
    return digest.digest().toHex()
}

data class DuplicateGroup(val size: Long, val hash: String, val paths: List<String>) {
    val wastedBytes: Long get() = size * (paths.size - 1)
}

/**
 * Three passes so that as little as possible is read:
 * same size, then same first 64 KB, then same full SHA-256.
 * Files that cannot be read are skipped.
 */
fun findDuplicates(
    files: List<Pair<String, Long>>,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    checkCancelled: () -> Unit = {},
    hasher: (File, Long, () -> Unit) -> String = { file, limit, check -> sha256(file, limit, check) },
): List<DuplicateGroup> {
    val head = 64L * 1024
    val candidates = files.filter { it.second > 0 }.distinctBy { it.first }
        .groupBy { it.second }.filterValues { it.size > 1 }
    val total = candidates.values.sumOf { it.size }
    var done = 0
    val result = mutableListOf<DuplicateGroup>()

    fun hashOrNull(path: String, limit: Long): String? = try {
        hasher(File(path), limit, checkCancelled)
    } catch (e: java.io.IOException) {
        null
    }

    for ((size, group) in candidates) {
        val byHead = group.groupBy { hashOrNull(it.first, head) }
        for ((headHash, sameHead) in byHead) {
            done += sameHead.size
            onProgress(done, total)
            if (headHash == null || sameHead.size < 2) continue
            val byFull = if (size <= head) mapOf<String?, List<Pair<String, Long>>>(headHash to sameHead)
            else sameHead.groupBy { hashOrNull(it.first, Long.MAX_VALUE) }
            for ((hash, same) in byFull) {
                if (hash != null && same.size > 1) {
                    result += DuplicateGroup(size, hash, same.map { it.first }.sorted())
                }
            }
        }
    }
    return result.sortedByDescending { it.wastedBytes }
}
