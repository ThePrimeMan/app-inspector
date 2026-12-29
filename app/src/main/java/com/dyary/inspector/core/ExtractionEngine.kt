package com.dyary.inspector.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Folders created, plus everything that went wrong. Both can be non-empty at once. */
data class ExtractResult(val folders: List<File>, val errors: List<String>)

/** One APK found in a source; [file] is only valid while the engine's staging folder exists. */
class FoundApk(
    val file: File,
    val info: ManifestInfo,
    val abis: List<String>,
    val source: String,
    internal val staged: Boolean,
)

/**
 * Turns APKs and bundles (.apks, .xapk, .apkm, .apk.1, nested .zip) into
 * Export/<packageName>_<versionCode>/ with base.apk, splits/, obb/ and manifest_dump.json.
 * Archives are recognised by content. Entry names inside archives are never used as paths.
 */
class ExtractionEngine(
    private val policy: StoragePolicy,
    private val staging: File,
    private val hashSource: (File) -> String = { sha256(it) },
    private val checkCancelled: () -> Unit = {},
    private val onProgress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    private val usableSpace: (File) -> Long = ::freeSpaceFor,
    private val deviceSdk: Int = 35,
) {
    private class Obb(val file: File, val name: String, val source: String, val staged: Boolean)
    private class Item(val relative: String, val file: File, val source: String, val staged: Boolean, val apk: FoundApk?) {
        val size = file.length()
        var hash = ""
    }

    private val apks = ArrayList<FoundApk>()
    private val obbs = ArrayList<Obb>()
    private val errors = ArrayList<String>()
    private var stagedCount = 0
    private var entryCount = 0
    private var surveying = false

    /**
     * @param sources APK or bundle files; for an installed app, sourceDir plus splitSourceDirs.
     * @param obbCandidates OBB files that may belong to the sources.
     * @param requireObbName only take candidates whose name contains the package name.
     */
    fun extract(sources: List<File>, obbCandidates: List<File> = emptyList(), requireObbName: Boolean = false): ExtractResult {
        apks.clear(); obbs.clear(); errors.clear(); entryCount = 0
        val work = File(staging, "job-${System.nanoTime()}")
        try {
            if (!work.mkdirs()) throw IOException("Cannot create the staging folder")
            for (source in sources) {
                checkCancelled()
                attempt(source.name) { inspect(source, source.path, work, 0, staged = false) }
            }
            val folders = ArrayList<File>()
            val packages = apks.groupBy { it.info.packageName to it.info.versionCode }
            if (packages.isEmpty() && errors.isEmpty()) errors += "No APK found inside"
            for ((key, group) in packages) {
                val (packageName, versionCode) = key
                attempt(packageName) {
                    val extra = obbCandidates
                        .filter { !requireObbName || it.name.contains(".$packageName.", ignoreCase = true) }
                        .map { Obb(it, it.name, it.path, staged = false) }
                    val inside = obbs.filter {
                        packages.size == 1 || it.name.contains(".$packageName.", ignoreCase = true)
                    }
                    writePackage(packageName, versionCode, group, inside + extra)?.let { folders += it }
                }
            }
            return ExtractResult(folders, errors.toList())
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * Finds every APK in [sources] without writing to shared storage (OBB files are not unpacked).
     * [use] runs while nested APKs still exist in staging.
     */
    fun <T> survey(sources: List<File>, use: (apks: List<FoundApk>, errors: List<String>) -> T): T {
        apks.clear(); obbs.clear(); errors.clear(); entryCount = 0
        surveying = true
        val work = File(staging, "job-${System.nanoTime()}")
        try {
            if (!work.mkdirs()) throw IOException("Cannot create the staging folder")
            for (source in sources) {
                checkCancelled()
                attempt(source.name) { inspect(source, source.path, work, 0, staged = false) }
            }
            return use(apks.toList(), errors.toList())
        } finally {
            surveying = false
            work.deleteRecursively()
        }
    }

    private fun attempt(label: String, block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            errors += "$label: ${e.message}"
        } catch (e: SecurityException) {
            errors += "$label: ${e.message}"
        } catch (e: IllegalArgumentException) {
            // ZipFile reports badly encoded entry names this way.
            errors += "$label: ${e.message}"
        }
    }

    private fun inspect(file: File, source: String, work: File, depth: Int, staged: Boolean) {
        if (!isZip(file)) throw IOException("Not a ZIP or APK file, or it cannot be read")
        val info = readApkManifest(file)
        if (info != null) {
            if (!PACKAGE_NAME.matches(info.packageName)) throw IOException("Invalid package name in manifest")
            apks += FoundApk(file, info, abisOf(file), source, staged)
            return
        }
        if (depth >= MAX_DEPTH) throw IOException("Archives are nested more than $MAX_DEPTH deep")
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                checkCancelled()
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                if (++entryCount > MAX_ENTRIES) throw IOException("Too many entries in the archive")
                val name = entry.name.substringAfterLast('/')
                attempt(name) {
                    // OBB has no reliable signature of its own, so the name is the only clue.
                    val isObb = name.endsWith(".obb", ignoreCase = true)
                    if (isObb && surveying) return@attempt
                    if (isObb || zip.getInputStream(entry).use(::startsWithZipMagic)) {
                        val target = unpack(zip, entry, work)
                        if (isObb) obbs += Obb(target, safeName(name), "$source!/${entry.name}", staged = true)
                        else inspect(target, "$source!/${entry.name}", work, depth + 1, staged = true)
                    }
                }
            }
        }
    }

    private fun unpack(zip: ZipFile, entry: ZipEntry, work: File): File {
        val declared = entry.size
        if (declared < 0) throw IOException("Unknown entry size")
        requireSpace(work, declared)
        val target = File(work, "${++stagedCount}.bin")
        var done = false
        try {
            zip.getInputStream(entry).use { input ->
                target.outputStream().use { output ->
                    copy(input, output) { written ->
                        if (written > declared) throw IOException("Entry is larger than it claims")
                        onProgress("Unpacking ${entry.name.substringAfterLast('/')}", written, declared)
                    }
                }
            }
            done = true
            return target
        } finally {
            if (!done) target.delete()
        }
    }

    private fun writePackage(packageName: String, versionCode: Long, group: List<FoundApk>, obbFiles: List<Obb>): File? {
        val items = ArrayList<Item>()
        val used = HashMap<String, Item>()
        fun add(relative: String, file: File, source: String, staged: Boolean, apk: FoundApk?) {
            val item = Item(relative, file, source, staged, apk)
            item.hash = if (staged) sha256(file, checkCancelled = checkCancelled) else hashSource(file)
            val clash = used[relative.lowercase()]
            if (clash == null) {
                used[relative.lowercase()] = item
                items += item
            } else if (clash.hash != item.hash) {
                errors += "$packageName: two different files are both $relative; kept the one from ${clash.source}"
            }
        }
        for (apk in group) {
            val relative = apk.info.split?.let { "splits/${safeName(it)}.apk" } ?: "base.apk"
            attempt(relative) { add(relative, apk.file, apk.source, apk.staged, apk) }
        }
        for (obb in obbFiles) attempt(obb.name) { add("obb/${obb.name}", obb.file, obb.source, obb.staged, null) }
        if (group.none { it.info.split == null }) errors += "$packageName: base.apk is missing"
        if (items.isEmpty()) return null

        val folder = chooseFolder("${packageName}_$versionCode", items)
        val missing = items.filter { !File(folder, it.relative).exists() }
        requireSpace(policy.root, missing.sumOf { it.size })

        // Read now: staged files are deleted as soon as they are copied.
        val base = group.firstOrNull { it.info.split == null }
        var manifest: Map<String, Any?>? = null
        var signers: List<String>? = null
        if (base != null) {
            attempt("Manifest of $packageName") { manifest = decodeManifest(base.file).toMap() }
            attempt("Signature of $packageName") { signers = readApkSigners(base.file, deviceSdk)?.current }
        }

        val total = missing.sumOf { it.size }
        var finished = 0L
        val written = ArrayList<Item>()
        for (item in items) {
            checkCancelled()
            if (item !in missing) {
                written += item // an identical copy is already there
                continue
            }
            attempt(item.relative) {
                policy.write(File(folder, item.relative)) { output ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    item.file.inputStream().use { input ->
                        copy(input, output, digest) { onProgress("Writing ${item.relative}", finished + it, total) }
                    }
                    if (digest.digest().toHex() != item.hash) throw IOException("Source changed while copying")
                }
                written += item
                // Frees space right away; staged and shared storage are on the same disk.
                if (item.staged) item.file.delete()
            }
            finished += item.size
        }

        val json = dump(packageName, versionCode, group, written, items.size == written.size, signers, manifest)
        attempt("manifest_dump.json") {
            policy.write(File(folder, "manifest_dump.json"), overwrite = true) { it.write(json.toByteArray()) }
        }
        return folder
    }

    /** Reuses a folder only if nothing in it differs from what is about to be written. */
    private fun chooseFolder(name: String, items: List<Item>): File {
        val planned = items.associateBy { it.relative }
        for (index in 0..999) {
            val folder = File(policy.exportDir, if (index == 0) name else "$name ($index)")
            if (!folder.exists()) return folder
            if (!folder.isDirectory) continue
            val same = folder.walkTopDown().filter { it.isFile }.all { existing ->
                val relative = existing.relativeTo(folder).invariantSeparatorsPath
                relative == "manifest_dump.json" || relative.endsWith(".partial") ||
                    planned[relative]?.let { it.size == existing.length() && it.hash == hashSource(existing) } == true
            }
            if (same) return folder
        }
        throw IOException("Too many folders named $name")
    }

    private fun dump(
        packageName: String,
        versionCode: Long,
        group: List<FoundApk>,
        items: List<Item>,
        complete: Boolean,
        signers: List<String>?,
        manifest: Map<String, Any?>?,
    ) =
        json(
            mapOf(
                "packageName" to packageName,
                "versionCode" to versionCode,
                "versionName" to group.firstOrNull { it.info.split == null }?.info?.versionName,
                "complete" to (complete && errors.isEmpty()),
                "abis" to group.flatMap { it.abis }.distinct().sorted(),
                "files" to items.map {
                    mapOf(
                        "path" to it.relative,
                        "size" to it.size,
                        "sha256" to it.hash,
                        "split" to it.apk?.info?.split,
                        "abis" to it.apk?.abis.orEmpty(),
                        "source" to it.source,
                    )
                },
                "errors" to errors.toList(),
                "signerSha256" to signers,
                "manifest" to manifest,
            ),
        )

    private fun abisOf(apk: File): List<String> = ZipFile(apk).use { zip ->
        zip.entries().asSequence().map { it.name }
            .filter { it.startsWith("lib/") && it.endsWith(".so") && it.count { c -> c == '/' } == 2 }
            .map { it.split('/')[1] }.distinct().sorted().toList()
    }

    private fun requireSpace(where: File, bytes: Long) {
        val free = usableSpace(where)
        if (bytes > free - SPACE_MARGIN) {
            throw IOException("Not enough free space: needs ${formatBytes(bytes + SPACE_MARGIN)}, has ${formatBytes(free)}")
        }
    }

    private fun copy(input: InputStream, output: OutputStream, digest: MessageDigest? = null, progress: (Long) -> Unit) {
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
            checkCancelled()
            val read = input.read(buffer)
            if (read < 0) return
            total += read
            progress(total)
            output.write(buffer, 0, read)
            digest?.update(buffer, 0, read)
        }
    }

    private fun safeName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.').takeLast(120).ifEmpty { "unnamed" }

    companion object {
        const val MAX_DEPTH = 3
        private const val MAX_ENTRIES = 20_000
        private const val SPACE_MARGIN = 64L * 1024 * 1024
        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*")
    }
}

/** Free bytes on the volume that would hold [file], which need not exist yet. */
fun freeSpaceFor(file: File): Long = generateSequence(file.absoluteFile) { it.parentFile }
    .firstOrNull { it.exists() }?.usableSpace ?: 0L

/** A small JSON writer for maps, lists, strings, numbers, booleans and null. */
fun json(value: Any?): String = when (value) {
    null -> "null"
    is Boolean, is Int, is Long -> value.toString()
    is Map<*, *> -> value.entries.joinToString(",", "{", "}") { "${json(it.key.toString())}:${json(it.value)}" }
    is Iterable<*> -> value.joinToString(",", "[", "]") { json(it) }
    else -> buildString {
        append('"')
        for (c in value.toString()) {
            when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }
}
