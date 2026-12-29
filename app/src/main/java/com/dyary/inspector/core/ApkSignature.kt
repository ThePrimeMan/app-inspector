package com.dyary.inspector.core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.util.zip.ZipFile

/**
 * SHA-256 certificate digests as written in an APK. This identifies the signer;
 * it does not verify the file's contents, which Android does at install time.
 */
data class ApkSigners(
    val current: List<String>,
    /** Earlier and current keys from APK Signature Scheme v3 rotation. */
    val lineage: List<String>,
    val scheme: String,
)

private const val V2 = 0x7109871a
private val V3 = 0xf05368c0.toInt()
private const val V31 = 0x1b93ad61
private const val ROTATION = 0x3ba06f8c
private const val MAGIC = "APK Sig Block 42"
private const val MAX_BLOCK = 16L * 1024 * 1024

/** Null when the APK carries no signature. [deviceSdk] selects among v3 signers. */
fun readApkSigners(apk: File, deviceSdk: Int): ApkSigners? = try {
    val blocks = signingBlock(apk)
    // Same preference as Android: v3.1, v3, v2, then the old JAR signature.
    val v31 = blocks[V31]?.let { v3Signers(it, deviceSdk, "v3.1") }?.takeIf { deviceSdk >= 33 }
    v31
        ?: blocks[V3]?.let { v3Signers(it, deviceSdk, "v3") }
        ?: blocks[V2]?.let(::v2Signers)
        ?: v1Signers(apk)
} catch (e: IndexOutOfBoundsException) {
    throw IOException("Damaged signature block", e)
} catch (e: IllegalArgumentException) {
    throw IOException("Damaged signature block", e)
} catch (e: java.nio.BufferUnderflowException) {
    throw IOException("Damaged signature block", e)
} catch (e: CertificateException) {
    throw IOException("Unreadable certificate", e)
}

private fun little(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

/** The id/value pairs of the APK Signing Block, which sits just before the ZIP central directory. */
private fun signingBlock(apk: File): Map<Int, ByteBuffer> = RandomAccessFile(apk, "r").use { file ->
    val length = file.length()
    val tail = ByteArray(minOf(length, 65_557L).toInt())
    file.seek(length - tail.size)
    file.readFully(tail)
    val end = little(tail)
    val eocd = (tail.size - 22 downTo 0).firstOrNull { end.getInt(it) == 0x06054b50 } ?: return emptyMap()
    val directory = end.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
    if (directory < 32 || directory > length) return emptyMap()

    val footer = ByteArray(24)
    file.seek(directory - 24)
    file.readFully(footer)
    if (String(footer, 8, 16, Charsets.US_ASCII) != MAGIC) return emptyMap()
    val size = little(footer).getLong(0)
    if (size < 24 || size > MAX_BLOCK || size + 8 > directory) throw IOException("Damaged signature block")

    val pairs = ByteArray((size - 24).toInt())
    file.seek(directory - size)
    file.readFully(pairs)
    val data = little(pairs)
    val result = HashMap<Int, ByteBuffer>()
    while (data.remaining() >= 12) {
        val pairLength = data.getLong()
        if (pairLength < 4 || pairLength > data.remaining()) throw IOException("Damaged signature block")
        val id = data.getInt()
        result[id] = data.take(pairLength.toInt() - 4)
    }
    result
}

private fun ByteBuffer.take(count: Int): ByteBuffer {
    if (count < 0 || count > remaining()) throw IOException("Damaged signature block")
    val part = slice().order(ByteOrder.LITTLE_ENDIAN)
    part.limit(count)
    position(position() + count)
    return part
}

/** A uint32 length followed by that many bytes. */
private fun ByteBuffer.prefixed(): ByteBuffer = take(getInt())

private fun ByteBuffer.sequence(): List<ByteBuffer> {
    val items = ArrayList<ByteBuffer>()
    while (remaining() >= 4) items += prefixed()
    return items
}

private fun ByteBuffer.bytes(): ByteArray = ByteArray(remaining()).also { duplicate().get(it) }

private fun digest(certificate: ByteArray) = MessageDigest.getInstance("SHA-256").digest(certificate).toHex(":")

private fun v2Signers(block: ByteBuffer): ApkSigners? {
    val current = block.duplicate().order(ByteOrder.LITTLE_ENDIAN).prefixed().sequence().mapNotNull { signer ->
        val signed = signer.prefixed()
        signed.prefixed() // digests
        signed.prefixed().sequence().firstOrNull()?.let { digest(it.bytes()) }
    }
    return if (current.isEmpty()) null else ApkSigners(current, current, "v2")
}

private fun v3Signers(block: ByteBuffer, deviceSdk: Int, scheme: String): ApkSigners? {
    val current = ArrayList<String>()
    val lineage = LinkedHashSet<String>()
    for (signer in block.duplicate().order(ByteOrder.LITTLE_ENDIAN).prefixed().sequence()) {
        val signed = signer.prefixed()
        val min = signer.getInt()
        val max = signer.getInt() // unsigned; Int.MAX_VALUE means no upper limit
        if (deviceSdk < min || deviceSdk > max) continue
        signed.prefixed() // digests
        val certificate = signed.prefixed().sequence().firstOrNull() ?: continue
        signed.getInt()
        signed.getInt()
        current += digest(certificate.bytes())
        for (attribute in signed.prefixed().sequence()) {
            if (attribute.getInt() != ROTATION) continue
            attribute.getInt() // structure version
            for (level in attribute.sequence()) {
                lineage += digest(level.prefixed().prefixed().bytes())
            }
        }
    }
    lineage += current
    return if (current.isEmpty()) null else ApkSigners(current, lineage.toList(), scheme)
}

private fun v1Signers(apk: File): ApkSigners? = ZipFile(apk).use { zip ->
    val blocks = zip.entries().asSequence().filter {
        val name = it.name.uppercase()
        name.startsWith("META-INF/") && name.count { c -> c == '/' } == 1 &&
            (name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC"))
    }.toList()
    val factory = CertificateFactory.getInstance("X.509")
    val current = blocks.mapNotNull { entry ->
        if (entry.size > 1024 * 1024) throw IOException("Signature file is too large")
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        factory.generateCertificates(ByteArrayInputStream(bytes)).firstOrNull()?.let { digest(it.encoded) }
    }.distinct()
    if (current.isEmpty()) null else ApkSigners(current, current, "v1")
}
