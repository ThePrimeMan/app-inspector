package com.dyary.inspector.core

/** One package as found in a file on disk. */
data class PackageFile(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    /** Null when base.apk is missing or its manifest cannot be decoded. */
    val manifest: ManifestDetail?,
    val splits: List<SplitInfo>,
    val abis: List<String>,
    val signers: ApkSigners?,
    val problems: List<String>,
    /** A split is signed with another key than base.apk; Android refuses such a set. */
    val mixedSigners: Boolean = false,
)

data class SplitInfo(val name: String, val abis: List<String>, val configForSplit: String?, val feature: Boolean)

data class InstalledIdentity(val versionCode: Long, val versionName: String?, val signers: Set<String>)

enum class DiffStatus(val label: String) {
    INSTALLED("Installed"), NEWER("Newer"), OLDER("Older"), SIGNATURE_MISMATCH("Signature Mismatch"),
}

/**
 * The file compared with the installed app. Null when there is nothing to compare:
 * not installed, or a signature that could not be read.
 */
fun diffStatus(file: PackageFile, installed: InstalledIdentity?): DiffStatus? {
    if (installed == null) return null
    val signers = file.signers ?: return null
    if (installed.signers.isEmpty()) return null
    val compatible = signers.current.toSet() == installed.signers ||
        // Key rotation: the file proves it descends from the installed key.
        (installed.signers.size == 1 && installed.signers.first() in signers.lineage)
    return when {
        !compatible || file.mixedSigners -> DiffStatus.SIGNATURE_MISMATCH
        file.versionCode > installed.versionCode -> DiffStatus.NEWER
        file.versionCode < installed.versionCode -> DiffStatus.OLDER
        else -> DiffStatus.INSTALLED
    }
}

/** Groups the APKs found in one source by package and version, and reads each one's signature. */
fun describePackages(apks: List<FoundApk>, deviceSdk: Int): List<PackageFile> =
    apks.groupBy { it.info.packageName to it.info.versionCode }.map { (key, group) ->
        val problems = ArrayList<String>()
        fun <T> read(what: String, block: () -> T): T? = try {
            block()
        } catch (e: java.io.IOException) {
            problems += "$what: ${e.message}"
            null
        } catch (e: IllegalArgumentException) {
            problems += "$what: ${e.message}"
            null
        }

        val base = group.firstOrNull { it.info.split == null }
        if (base == null) problems += "base.apk is missing"
        val manifest = base?.let { read("Manifest") { decodeManifest(it.file) } }
        val signers = (base ?: group.first()).let { read("Signature") { readApkSigners(it.file, deviceSdk) } }
        var mixed = false
        val splits = group.filter { it.info.split != null }.map { apk ->
            val name = apk.info.split.orEmpty()
            val detail = read(name) { decodeManifest(apk.file) }
            val own = read(name) { readApkSigners(apk.file, deviceSdk) }
            if (signers != null && own?.current?.toSet() != signers.current.toSet()) {
                mixed = true
                problems += "$name is not signed like base.apk"
            }
            SplitInfo(name, apk.abis, detail?.configForSplit, detail?.isFeatureSplit == true)
        }.distinctBy { it.name }.sortedBy { it.name }

        PackageFile(
            packageName = key.first,
            versionCode = key.second,
            versionName = (base ?: group.first()).info.versionName,
            manifest = manifest,
            splits = splits,
            abis = (group.flatMap { it.abis } + splits.mapNotNull { abiOfSplit(it.name) }).distinct().sorted(),
            signers = signers,
            problems = problems,
            mixedSigners = mixed,
        )
    }

/** "config.arm64_v8a" -> "arm64-v8a"; null for language and density splits. */
fun abiOfSplit(split: String): String? = when (split.substringAfterLast("config.")) {
    "arm64_v8a" -> "arm64-v8a"
    "armeabi_v7a" -> "armeabi-v7a"
    "armeabi" -> "armeabi"
    "x86" -> "x86"
    "x86_64" -> "x86_64"
    else -> null
}
