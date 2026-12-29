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
private const val MAX_ELEMENTS = 100_000
private const val MAX_DEPTH = 64
private const val MAX_STRING_BYTES = 2L * MAX_MANIFEST_BYTES

/** Attribute names by framework resource id, which survives when the name strings are stripped. */
private val KNOWN_ATTRIBUTES = mapOf(
    0x01010003 to "name", 0x01010006 to "permission", 0x01010007 to "readPermission",
    0x01010008 to "writePermission", 0x0101000e to "enabled", 0x0101000f to "debuggable",
    0x01010010 to "exported", 0x01010018 to "authorities", 0x01010026 to "mimeType",
    0x01010027 to "scheme", 0x01010028 to "host", 0x01010029 to "port", 0x0101002a to "path",
    0x0101002b to "pathPrefix", 0x0101002c to "pathPattern", 0x01010202 to "targetActivity",
    0x0101020c to "minSdkVersion", 0x0101021b to "versionCode", 0x0101021c to "versionName",
    0x01010270 to "targetSdkVersion", 0x01010271 to "maxSdkVersion", 0x010104ee to "autoVerify",
    0x0101055b to "isFeatureSplit", 0x01010576 to "versionCodeMajor", 0x01010591 to "isSplitRequired",
)

/** An attribute as stored: [text] for strings, [number] for integers, booleans and references. */
data class XmlValue(val text: String?, val number: Long?, val type: Int) {
    val isReference: Boolean get() = type == 0x01 || type == 0x02

    /** Text, number, boolean or "@0x7f…" for a resource, which is not looked up. */
    fun show(): String = when {
        text != null -> text
        type == 0x12 -> (number != 0L).toString()
        isReference -> "@0x%08x".format(number)
        else -> number?.toString().orEmpty()
    }
}

class XmlNode(val name: String, val attributes: Map<String, XmlValue>) {
    val children = ArrayList<XmlNode>()

    fun string(key: String): String? = attributes[key]?.show()

    /** Null when absent or a resource reference. */
    fun boolean(key: String): Boolean? = attributes[key]?.takeIf { !it.isReference }?.let {
        if (it.text != null) it.text.toBooleanStrictOrNull() else it.number != 0L
    }

    fun long(key: String): Long? = attributes[key]?.takeIf { !it.isReference }?.let { it.number ?: it.text?.toLongOrNull() }

    fun all(tag: String): List<XmlNode> = children.filter { it.name == tag }
}

/** The raw AndroidManifest.xml of an APK, or null when the archive has none. */
fun readManifestBytes(apk: File): ByteArray? = ZipFile(apk).use { zip ->
    val entry = zip.getEntry("AndroidManifest.xml") ?: return null
    zip.getInputStream(entry).use { input ->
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
}

/** Null when the archive has no AndroidManifest.xml, so it is not an APK. */
fun readApkManifest(apk: File): ManifestInfo? = readManifestBytes(apk)?.let(::parseManifest)

/** Reads only the root element. Throws [IOException] on damaged data. */
fun parseManifest(bytes: ByteArray): ManifestInfo = manifestInfo(parseBinaryXml(bytes, rootOnly = true))

fun manifestInfo(root: XmlNode): ManifestInfo {
    if (root.name != "manifest") throw IOException("Unexpected root element")
    val minor = root.long("versionCode") ?: 0L
    val major = root.long("versionCodeMajor") ?: 0L
    return ManifestInfo(
        root.string("package") ?: throw IOException("Manifest has no package name"),
        (major shl 32) or (minor and 0xFFFFFFFFL),
        root.string("versionName"),
        root.string("split")?.takeIf { it.isNotEmpty() },
    )
}

/** Decodes Android's binary XML into a tree. Throws [IOException] on damaged data. */
fun parseBinaryXml(bytes: ByteArray, rootOnly: Boolean = false): XmlNode = try {
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun u16(at: Int) = data.getShort(at).toInt() and 0xFFFF
    fun int(at: Int) = data.getInt(at)

    if (u16(0) != 0x0003) throw IOException("Not a binary manifest")
    var offset = u16(2)
    var strings = emptyList<String>()
    var resourceIds = IntArray(0)
    var root: XmlNode? = null
    val open = ArrayList<XmlNode>()
    var elements = 0

    while (offset >= 0 && offset + 8 <= bytes.size) {
        val type = u16(offset)
        val header = u16(offset + 2)
        val size = int(offset + 4)
        if (size < 8 || size > bytes.size - offset || header !in 8..size) throw IOException("Damaged manifest chunk")
        when (type) {
            0x0001 -> strings = stringPool(data, offset)
            0x0180 -> resourceIds = IntArray((size - header) / 4) { int(offset + header + it * 4) }
            0x0102 -> {
                val body = offset + header
                val start = body + u16(body + 8)
                val step = u16(body + 10)
                val count = u16(body + 12)
                if (count > 0 && (step < 20 || start + count.toLong() * step > offset + size)) {
                    throw IOException("Damaged attributes")
                }
                val attributes = LinkedHashMap<String, XmlValue>()
                for (i in 0 until count) {
                    val at = start + i * step
                    val nameIndex = int(at + 4)
                    val key = KNOWN_ATTRIBUTES[resourceIds.getOrNull(nameIndex)] ?: strings.getOrNull(nameIndex) ?: continue
                    val dataType = data.get(at + 15).toInt() and 0xFF
                    val value = int(at + 16)
                    val text = if (dataType == 0x03) strings.getOrNull(value) else strings.getOrNull(int(at + 8))
                    attributes[key] = XmlValue(text, if (dataType == 0x03) null else value.toLong() and 0xFFFFFFFFL, dataType)
                }
                val node = XmlNode(strings.getOrNull(int(body + 4)).orEmpty(), attributes)
                if (++elements > MAX_ELEMENTS || open.size >= MAX_DEPTH) throw IOException("Manifest is too complex")
                if (root == null) root = node else open.lastOrNull()?.children?.add(node)
                if (rootOnly) break
                open.add(node)
            }
            0x0103 -> open.removeLastOrNull()
        }
        offset += size
    }
    root ?: throw IOException("Manifest has no root element")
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

    var decoded = 0L
    // Offsets may all point at the same long string, so the total is limited as well.
    fun charge(length: Int) {
        decoded += length
        if (decoded > MAX_STRING_BYTES) throw IOException("String table is too large")
    }

    return List(count) { index ->
        var at = start + data.getInt(chunk + header + index * 4)
        if (utf8) {
            at += if (byte(at) and 0x80 != 0) 2 else 1 // length in characters, not needed
            var length = byte(at++)
            if (length and 0x80 != 0) length = ((length and 0x7F) shl 8) or byte(at++)
            if (length > data.capacity() - at) throw IOException("Damaged string table")
            charge(length)
            String(data.array(), at, length, Charsets.UTF_8)
        } else {
            var length = short(at)
            at += 2
            if (length and 0x8000 != 0) {
                length = ((length and 0x7FFF) shl 16) or short(at)
                at += 2
            }
            if (length < 0 || length > (data.capacity() - at) / 2) throw IOException("Damaged string table")
            charge(length * 2)
            String(data.array(), at, length * 2, Charsets.UTF_16LE)
        }
    }
}
