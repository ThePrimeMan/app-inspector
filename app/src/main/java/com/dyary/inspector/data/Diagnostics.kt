package com.dyary.inspector.data

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.core.content.ContextCompat
import com.dyary.inspector.core.StoragePolicy
import com.dyary.inspector.core.formatBytes
import com.dyary.inspector.core.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes one .zip describing the device, the last scans, what failed and the installed packages. */
class Diagnostics(private val context: Context, private val repo: AppRepository, private val policy: StoragePolicy) {

    /** Returns the path written: Download/, or Export/Download/ if Android refuses that. */
    suspend fun export(): String = withContext(Dispatchers.IO) {
        val apps = repo.loadApps().sortedBy { it.packageName }
        val packages = apps.map { app ->
            currentCoroutineContext().ensureActive()
            val identity = repo.installedIdentity(app.packageName)
            mapOf(
                "name" to app.label,
                "package" to app.packageName,
                "versionName" to app.versionName,
                "versionCode" to app.versionCode,
                "minSdk" to repo.minSdk(app.packageName),
                "targetSdk" to app.targetSdk,
                "abi" to app.abi,
                "system" to app.isSystem,
                "splits" to app.splitDirs.size,
                "apkBytes" to app.apkBytes,
                "dataBytes" to app.storage?.dataBytes,
                "signerSha256" to identity?.signers?.toList(),
            )
        }
        val markdown = buildString {
            appendLine("# Installed packages (${apps.size})").appendLine()
            appendLine("| Name | Package | Version | Code | Target SDK | ABI | System | APK size |")
            appendLine("|---|---|---|---|---|---|---|---|")
            apps.forEach {
                val cells = listOf(
                    it.label, it.packageName, it.versionName, it.versionCode, it.targetSdk, it.abi,
                    if (it.isSystem) "yes" else "no", formatBytes(it.apkBytes),
                )
                appendLine(cells.joinToString(" | ", "| ", " |") { cell -> escapeCell(cell.toString()) })
            }
        }
        val entries = linkedMapOf(
            "device.json" to json(device()),
            "permissions.json" to json(permissions()),
            "scan-timings.json" to json(
                Jobs.timings(context).rows().filter { it.size == 4 }.map {
                    mapOf("time" to it[0], "operation" to it[1], "milliseconds" to it[2].toLongOrNull(), "detail" to it[3])
                },
            ),
            "errors.json" to json(
                mapOf(
                    "errorQueue" to Jobs.errors(context).list().map { mapOf("item" to it.id, "message" to it.message) },
                    "skippedPaths" to Jobs.skipped(context).rows().filter { it.size == 3 }.map {
                        mapOf("reason" to it[0], "path" to it[1], "detail" to it[2])
                    },
                ),
            ),
            "packages.json" to json(packages),
            "packages.md" to markdown,
        )

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val target = File(File(policy.root, Environment.DIRECTORY_DOWNLOADS), "app-inspector-diagnostics-$stamp.zip")
        // May run twice (fallback), so everything is built above and only written here.
        policy.write(target) { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, text) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }.file.path
    }

    private fun escapeCell(text: String) = text.replace("\\", "\\\\").replace("|", "\\|").replace('\n', ' ').replace('\r', ' ')

    private fun device(): Map<String, Any?> {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val disk = StatFs(Environment.getDataDirectory().path)
        val own = context.packageManager.getPackageInfo(context.packageName, 0)
        return mapOf(
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "device" to Build.DEVICE,
            "androidVersion" to Build.VERSION.RELEASE,
            "sdk" to Build.VERSION.SDK_INT,
            "securityPatch" to Build.VERSION.SECURITY_PATCH,
            "build" to Build.DISPLAY,
            "abis" to Build.SUPPORTED_ABIS.toList(),
            "ramTotal" to memory.totalMem,
            "ramAvailable" to memory.availMem,
            "storageTotal" to disk.totalBytes,
            "storageFree" to disk.availableBytes,
            "appVersion" to own.versionName,
        )
    }

    private fun permissions(): Map<String, Any?> = mapOf(
        "allFilesAccess" to StoragePermission.isGranted(),
        "usageAccess" to repo.hasUsageAccess(),
        "installUnknownApps" to context.packageManager.canRequestPackageInstalls(),
        "notifications" to (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") ==
            PackageManager.PERMISSION_GRANTED),
    )
}
