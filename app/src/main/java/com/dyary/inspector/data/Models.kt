package com.dyary.inspector.data

import com.dyary.inspector.core.Category

data class AppEntry(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val targetSdk: Int,
    val abi: String,
    val isSystem: Boolean,
    val sourceDir: String,
    val splitDirs: List<String>,
    val apkBytes: Long,
    val storage: AppStorage? = null,
) {
    val isSplit: Boolean get() = splitDirs.isNotEmpty()
    val totalBytes: Long get() = storage?.let { it.appBytes + it.dataBytes } ?: apkBytes
}

/** [dataBytes] already includes [cacheBytes]. */
data class AppStorage(val appBytes: Long, val dataBytes: Long, val cacheBytes: Long)

data class AppDetails(val permissions: List<String>, val signers: List<String>)

data class FileEntry(val path: String, val name: String, val size: Long, val modified: Long) {
    val extension: String get() = name.substringAfterLast('.', "").lowercase()
    val category: Category get() = Category.of(extension)
}

data class CustomGroup(val name: String, val extensions: Set<String>)

data class DeviceStats(val ramTotal: Long, val ramAvailable: Long, val diskTotal: Long, val diskFree: Long)

enum class ThemeMode(val label: String) { AMOLED("AMOLED"), DARK("Dark"), LIGHT("Light") }

data class SignatureReport(val title: String, val lines: List<String>, val isProblem: Boolean)
