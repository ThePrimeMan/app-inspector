package com.dyary.inspector.data

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import com.dyary.inspector.core.ScanCache
import com.dyary.inspector.core.csv
import com.dyary.inspector.core.sha256
import com.dyary.inspector.core.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@Suppress("DEPRECATION")
class AppRepository(private val context: Context, private val cache: ScanCache) {
    private val pm: PackageManager = context.packageManager
    private val icons = LruCache<String, Bitmap>(200)

    fun deviceStats(): DeviceStats {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val disk = StatFs(Environment.getDataDirectory().path)
        return DeviceStats(memory.totalMem, memory.availMem, disk.totalBytes, disk.availableBytes)
    }

    fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    suspend fun loadApps(): List<AppEntry> = withContext(Dispatchers.IO) {
        val usage = hasUsageAccess()
        val apps = pm.getInstalledPackages(0).mapNotNull { info ->
            currentCoroutineContext().ensureActive()
            entryOf(info, usage)
        }
        cache.save()
        apps
    }

    /** One package, for updates after an install or removal. Null when it is gone. */
    suspend fun loadApp(packageName: String): AppEntry? = withContext(Dispatchers.IO) {
        val entry = try {
            entryOf(pm.getPackageInfo(packageName, 0), hasUsageAccess())
        } catch (e: PackageManager.NameNotFoundException) {
            cache.forgetApp(packageName)
            null
        }
        cache.save()
        entry
    }

    private fun entryOf(info: PackageInfo, usage: Boolean): AppEntry? {
        val app = info.applicationInfo ?: return null
        val splits = app.splitSourceDirs?.toList().orEmpty()
        val paths = listOf(app.sourceDir) + splits
        val abi = cache.abi(info.packageName, info.lastUpdateTime)
            ?: abiOf(app, paths).also { cache.putAbi(info.packageName, info.lastUpdateTime, it) }
        return AppEntry(
            packageName = info.packageName,
            label = app.loadLabel(pm).toString(),
            versionName = info.versionName ?: "—",
            versionCode = info.longVersionCode,
            firstInstallTime = info.firstInstallTime,
            lastUpdateTime = info.lastUpdateTime,
            targetSdk = app.targetSdkVersion,
            abi = abi,
            isSystem = app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            sourceDir = app.sourceDir,
            splitDirs = splits,
            apkBytes = paths.sumOf { File(it).length() },
            storage = if (usage) storageOf(app) else null,
        )
    }

    /**
     * The ABI Android installed the app with shows in the native library folder.
     * Without that, fall back to the lib/<abi>/ folders inside the APKs.
     */
    private fun abiOf(app: ApplicationInfo, apks: List<String>): String {
        val packaged = sortedSetOf<String>()
        for (path in apks) {
            try {
                ZipFile(path).use { zip ->
                    zip.entries().asSequence()
                        .map { it.name }
                        .filter { it.startsWith("lib/") && it.endsWith(".so") }
                        .forEach { packaged += it.split('/')[1] }
                }
            } catch (e: IOException) {
                // Unreadable APK: leave it out.
            }
        }
        val libDir = app.nativeLibraryDir.orEmpty()
        return when {
            libDir.endsWith("/arm64") -> "64-bit"
            libDir.endsWith("/arm") -> "32-bit"
            packaged.any { it.contains("64") } -> "64-bit"
            packaged.isNotEmpty() -> "32-bit"
            else -> "No native code"
        }
    }

    private fun storageOf(app: ApplicationInfo): AppStorage? = try {
        val stats = context.getSystemService(StorageStatsManager::class.java)
            .queryStatsForPackage(app.storageUuid, app.packageName, Process.myUserHandle())
        AppStorage(stats.appBytes, stats.dataBytes, stats.cacheBytes)
    } catch (e: Exception) {
        null
    }

    fun icon(packageName: String): Bitmap? = icons.get(packageName) ?: try {
        pm.getApplicationIcon(packageName).toBitmap(96, 96).also { icons.put(packageName, it) }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    suspend fun details(packageName: String): AppDetails = withContext(Dispatchers.IO) {
        try {
            val info = pm.getPackageInfo(
                packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES,
            )
            AppDetails(info.requestedPermissions?.sorted().orEmpty(), currentSigners(info))
        } catch (e: PackageManager.NameNotFoundException) {
            AppDetails(emptyList(), emptyList())
        }
    }

    private fun fingerprint(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex(":")

    private fun currentSigners(info: PackageInfo): List<String> {
        val signing = info.signingInfo
        val signatures = signing?.apkContentsSigners ?: info.signatures
        return signatures?.map { fingerprint(it.toByteArray()) }.orEmpty()
    }

    /** Current signer plus any earlier keys from APK Signature Scheme v3 rotation. */
    private fun lineage(info: PackageInfo): Set<String> {
        val signing = info.signingInfo
        val history = if (signing != null && !signing.hasMultipleSigners()) {
            signing.signingCertificateHistory?.map { fingerprint(it.toByteArray()) }.orEmpty()
        } else emptyList()
        return (history + currentSigners(info)).toSet()
    }

    suspend fun compareSignature(file: File): SignatureReport = withContext(Dispatchers.IO) {
        var temp: File? = null
        try {
            val apk = if (file.extension.lowercase() == "apk") file else extractBaseApk(file).also { temp = it }
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            var archive = apk?.let { pm.getPackageArchiveInfo(it.path, flags) }
            if (archive != null && currentSigners(archive).isEmpty()) {
                // Some Android builds leave signingInfo empty for files that are not installed.
                archive = pm.getPackageArchiveInfo(apk!!.path, flags or PackageManager.GET_SIGNATURES)
            }
            if (archive == null) {
                return@withContext SignatureReport("Cannot read this package", listOf(file.name), true)
            }
            val fileSigners = currentSigners(archive)
            val lines = mutableListOf(
                "Package: ${archive.packageName}",
                "File version: ${archive.versionName} (${archive.longVersionCode})",
                "File SHA-256:\n${fileSigners.joinToString("\n").ifEmpty { "not readable" }}",
            )
            val installed = try {
                pm.getPackageInfo(archive.packageName, flags)
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
            if (installed == null) {
                return@withContext SignatureReport("Not installed, nothing to clash with", lines, false)
            }
            val installedSigners = currentSigners(installed)
            lines += "Installed version: ${installed.versionName} (${installed.longVersionCode})"
            lines += "Installed SHA-256:\n${installedSigners.joinToString("\n")}"
            if (fileSigners.isEmpty()) {
                return@withContext SignatureReport("Could not read the file's signature", lines, true)
            }
            val same = fileSigners.toSet() == installedSigners.toSet()
            val rotated = installedSigners.size == 1 && installedSigners.first() in lineage(archive)
            val older = archive.longVersionCode < installed.longVersionCode
            val title = when {
                !same && !rotated -> "Signature mismatch: it will not install over the installed app"
                older -> "Signature OK, but this is an older version (downgrade is blocked)"
                else -> "Signature matches"
            }
            SignatureReport(title, lines, (!same && !rotated) || older)
        } catch (e: IOException) {
            SignatureReport("Cannot read this file", listOf(e.message.orEmpty()), true)
        } finally {
            temp?.delete()
        }
    }

    /** Pulls the base APK out of an .apks or .xapk bundle into the cache. */
    private fun extractBaseApk(bundle: File): File? = ZipFile(bundle).use { zip ->
        val apks = zip.entries().asSequence().filter { it.name.endsWith(".apk") }.toList()
        val base = apks.firstOrNull { it.name.substringAfterLast('/') == "base.apk" }
            ?: apks.filterNot { it.name.substringAfterLast('/').startsWith("config.") }.maxByOrNull { it.size }
            ?: return null
        File.createTempFile("base", ".apk", context.cacheDir).also { target ->
            zip.getInputStream(base).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        }
    }

    /** Writes base.apk, or an .apks zip of all splits, into the folder picked by the user. */
    suspend fun export(app: AppEntry, tree: Uri): String = withContext(Dispatchers.IO) {
        val extension = if (app.isSplit) "apks" else "apk"
        val safeName = "${app.packageName}_${app.versionName}_${app.versionCode}"
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val target = DocumentsContract.createDocument(
            context.contentResolver, folder, "application/octet-stream", "$safeName.$extension",
        ) ?: throw IOException("Could not create the file in that folder")
        try {
            context.contentResolver.openOutputStream(target)?.use { output ->
                if (!app.isSplit) {
                    File(app.sourceDir).inputStream().use { it.copyTo(output) }
                } else {
                    ZipOutputStream(output.buffered()).use { zip ->
                        // APKs are already compressed.
                        zip.setLevel(Deflater.NO_COMPRESSION)
                        for (path in listOf(app.sourceDir) + app.splitDirs) {
                            currentCoroutineContext().ensureActive()
                            zip.putNextEntry(ZipEntry(File(path).name))
                            File(path).inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
            } ?: throw IOException("Could not open the new file")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, target) }
            throw e
        }
        "$safeName.$extension"
    }

    suspend fun exportInventory(apps: List<AppEntry>, asJson: Boolean): String = withContext(Dispatchers.IO) {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val header = listOf("name", "package", "version", "versionCode", "installDate", "abi", "targetSdkVersion", "system")
        val rows = apps.map {
            listOf(
                it.label, it.packageName, it.versionName, it.versionCode.toString(),
                day.format(Date(it.firstInstallTime)), it.abi, it.targetSdk.toString(), it.isSystem.toString(),
            )
        }
        val text = if (asJson) {
            val array = JSONArray()
            rows.forEach { row ->
                val item = JSONObject()
                header.forEachIndexed { i, key -> item.put(key, row[i]) }
                array.put(item)
            }
            array.toString(2)
        } else csv(header, rows)

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val name = "apps-$stamp.${if (asJson) "json" else "csv"}"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, if (asJson) "application/json" else "text/csv")
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create a file in Downloads")
        context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            ?: throw IOException("Could not write to Downloads")
        name
    }
}
