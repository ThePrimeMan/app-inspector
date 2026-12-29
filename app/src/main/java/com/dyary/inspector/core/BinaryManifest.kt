package com.dyary.inspector.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/** The attributes of the root <manifest> element that identify an APK. */
data class ManifestInfo(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    /** Null for a base APK. */
    val split: String?,
)

/** True when the first bytes are a ZIP local file header, whatever the file is called. */
fun isZip(file: File): Boolean = try {
    file.isFile && file.inputStream().use(::startsWithZipMagic)
} catch (e: IOException) {
    false
}

fun startsWithZipMagic(input: InputStream): Boolean {
    val magic = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    return magic.all { input.read() == it.toInt() }
}

private const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
private const val ATTR_VERSION_CODE = 0x0101021b
private const val ATTR_VERSION_NAME = 0x0101021c
private const val ATTR_VERSION_CODE_MAJOR = 0x01010576

/** Null when the archive has no AndroidManifest.xml, so it is not an APK. */
fun readApkManifest(apk: File): ManifestInfo? = ZipFile(apk).use { zip ->
    val entry = zip.getEntry("AndroidManifest.xml") ?: return null
    val bytes = zip.getInputStream(entry).use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_MANIFEST_BYTES) throw IOException("AndroidManifest.xml is too large")
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }
    parseManifest(bytes)
}

/** Reads Android's binary XML up to the first element. Throws [IOException] on damaged data. */
fun parseManifest(bytes: ByteArray): ManifestInfo = try {
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun u16(at: Int) = data.getShort(at).toInt() and 0xFFFF
    fun int(at: Int) = data.getInt(at)

    if (u16(0) != 0x0003) throw IOException("Not a binary manifest")
    var offset = u16(2)
    var strings = emptyList<String>()
    var resourceIds = IntArray(0)
    var result: ManifestInfo? = null

    while (result == null && offset + 8 <= bytes.size) {
        val type = u16(offset)
        val header = u16(offset + 2)
        val size = int(offset + 4)
        if (size < 8 || size > bytes.size - offset || header !in 8..size) throw IOException("Damaged manifest chunk")
        when (type) {
            0x0001 -> strings = stringPool(data, offset)
            0x0180 -> resourceIds = IntArray((size - header) / 4) { int(offset + header + it * 4) }
            0x0102 -> {
                val body = offset + header
                if (strings.getOrNull(int(body + 4)) != "manifest") throw IOException("Unexpected root element")
                val start = body + u16(body + 8)
                val step = u16(body + 10)
                var packageName: String? = null
                var versionName: String? = null
                var split: String? = null
                var minor = 0L
                var major = 0L
                for (i in 0 until u16(body + 12)) {
                    val at = start + i * step
                    val nameIndex = int(at + 4)
                    val dataType = data.get(at + 15).toInt() and 0xFF
                    val value = int(at + 16)
                    val text = if (dataType == 0x03) strings.getOrNull(value) else strings.getOrNull(int(at + 8))
                    val id = resourceIds.getOrNull(nameIndex) ?: 0
                    val name = strings.getOrNull(nameIndex)
                    val number = if (dataType == 0x10 || dataType == 0x11) value.toLong() and 0xFFFFFFFFL
                    else text?.toLongOrNull() ?: 0L
                    when {
                        id == ATTR_VERSION_CODE || name == "versionCode" -> minor = number
                        id == ATTR_VERSION_CODE_MAJOR || name == "versionCodeMajor" -> major = number
                        id == ATTR_VERSION_NAME || name == "versionName" -> versionName = text
                        name == "package" -> packageName = text
                        name == "split" -> split = text?.takeIf { it.isNotEmpty() }
                    }
                }
                result = ManifestInfo(
                    packageName ?: throw IOException("Manifest has no package name"),
                    (major shl 32) or minor,
                    versionName,
                    split,
                )
            }
        }
        offset += size
    }
    result ?: throw IOException("Manifest has no root element")
} catch (e: IndexOutOfBoundsException) {
    throw IOException("Damaged manifest", e)
}

private fun stringPool(data: ByteBuffer, chunk: Int): List<String> {
    val header = data.getShort(chunk + 2).toInt() and 0xFFFF
    val count = data.getInt(chunk + 8)
    val utf8 = data.getInt(chunk + 16) and 0x100 != 0
    val start = chunk + data.getInt(chunk + 20)
    if (count < 0 || count > data.capacity() / 4) throw IOException("Damaged string table")
    fun byte(at: Int) = data.get(at).toInt() and 0xFF
    fun short(at: Int) = data.getShort(at).toInt() and 0xFFFF

    return List(count) { index ->
        var at = start + data.getInt(chunk + header + index * 4)
        if (utf8) {
            at += if (byte(at) and 0x80 != 0) 2 else 1 // length in characters, not needed
            var length = byte(at++)
            if (length and 0x80 != 0) length = ((length and 0x7F) shl 8) or byte(at++)
            if (length > data.capacity() - at) throw IOException("Damaged string table")
            String(data.array(), at, length, Charsets.UTF_8)
        } else {
            var length = short(at)
            at += 2
            if (length and 0x8000 != 0) {
                length = ((length and 0x7FFF) shl 16) or short(at)
                at += 2
            }
            if (length < 0 || length > (data.capacity() - at) / 2) throw IOException("Damaged string table")
            String(data.array(), at, length * 2, Charsets.UTF_16LE)
        }
    }
}
