package com.dyary.inspector.data

import android.content.Context
import android.os.Build
import android.util.LruCache
import com.dyary.inspector.core.ExtractionEngine
import com.dyary.inspector.core.PackageFile
import com.dyary.inspector.core.StoragePolicy
import com.dyary.inspector.core.describePackages
import com.dyary.inspector.core.readManifestBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class Inspection(val packages: List<PackageFile>, val errors: List<String>)

/** Looks inside APKs and bundles without extracting them to shared storage. One at a time. */
class Inspector(private val context: Context, private val policy: StoragePolicy) {
    private val cache = LruCache<String, Inspection>(100)

    private fun key(files: List<File>) = files.joinToString("|") { "${it.path}:${it.length()}:${it.lastModified()}" }

    /** True for a single APK, judged by content. Bundles need unpacking and are inspected on request. */
    suspend fun isSingleApk(file: File): Boolean = withContext(Dispatchers.IO) {
        try {
            readManifestBytes(file) != null
        } catch (e: IOException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    /** [files] is one APK or bundle, or an installed app's base and split APKs. */
    suspend fun inspect(files: List<File>): Inspection = withContext(Dispatchers.IO) {
        val key = key(files)
        cache.get(key) ?: Jobs.stagingLock.withLock {
            val job = currentCoroutineContext()
            val engine = ExtractionEngine(
                policy = policy,
                staging = Jobs.staging(context),
                checkCancelled = { job.ensureActive() },
                deviceSdk = Build.VERSION.SDK_INT,
            )
            val result = try {
                engine.survey(files) { apks, errors ->
                    val packages = describePackages(apks, Build.VERSION.SDK_INT)
                    Inspection(packages, errors.ifEmpty { if (packages.isEmpty()) listOf("No APK found inside") else errors })
                }
            } catch (e: IOException) {
                Inspection(emptyList(), listOf(e.message ?: "Cannot read this file"))
            } catch (e: SecurityException) {
                Inspection(emptyList(), listOf("Android blocked reading this file"))
            } catch (e: IllegalArgumentException) {
                Inspection(emptyList(), listOf("Damaged archive: ${e.message}"))
            } catch (e: OutOfMemoryError) {
                Inspection(emptyList(), listOf("This file is too large or damaged to inspect"))
            }
            // Failures such as a full disk may pass, so only clean results are kept.
            if (result.errors.isEmpty()) cache.put(key, result)
            result
        }
    }
}
