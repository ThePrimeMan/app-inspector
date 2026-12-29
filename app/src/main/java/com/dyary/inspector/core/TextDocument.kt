package com.dyary.inspector.core

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

private val TEXT_EXTENSIONS = setOf(
    "txt", "json", "xml", "cfg", "ini", "log", "properties", "conf", "config", "md", "csv", "tsv",
    "yaml", "yml", "toml", "sh", "prop", "lua", "smali", "java", "kt", "kts", "gradle", "html", "htm",
    "css", "js", "pro", "cue", "m3u", "srt",
)

/** Whether a tap should open the built-in viewer. */
fun isTextFileName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS

/**
 * A file opened as text. [text] uses "\n" when the whole file used CRLF, and [crlf] restores it.
 *
 * @property readOnlyReason null when the file can be edited and saved without losing anything.
 */
data class TextDocument(
    val text: String,
    val readOnlyReason: String?,
    val bom: Boolean,
    val crlf: Boolean,
    val size: Long,
    val modified: Long,
) {
    val editable: Boolean get() = readOnlyReason == null

    /** The bytes to save for an edited [newText]. */
    fun encode(newText: String): ByteArray {
        val body = if (crlf) newText.replace("\r\n", "\n").replace("\n", "\r\n") else newText
        val bytes = body.toByteArray(Charsets.UTF_8)
        return if (bom) BOM + bytes else bytes
    }

    fun changedOnDisk(file: File): Boolean = file.length() != size || file.lastModified() != modified

    companion object {
        /** Larger files stall the editor. */
        const val EDIT_LIMIT = 200 * 1024
        const val VIEW_LIMIT = 2 * 1024 * 1024
        private const val LINE_LIMIT = 10_000
        private val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

        fun read(file: File): TextDocument {
            val size = file.length()
            val modified = file.lastModified()
            val buffer = ByteArray(minOf(size, VIEW_LIMIT.toLong()).toInt())
            var count = 0
            file.inputStream().use { input ->
                while (count < buffer.size) {
                    val read = input.read(buffer, count, buffer.size - count)
                    if (read < 0) break
                    count += read
                }
            }
            val bytes = buffer.copyOf(count)
            if (bytes.any { it == 0.toByte() }) {
                throw IOException("This is a binary file, not plain text. Use \"Open with\".")
            }
            val bom = bytes.size >= 3 && bytes.copyOf(3).contentEquals(BOM)
            val start = if (bom) 3 else 0
            var validUtf8 = true
            val decoded = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
            } catch (e: CharacterCodingException) {
                validUtf8 = false
                String(bytes, start, bytes.size - start, Charsets.UTF_8)
            }
            val newlines = decoded.count { it == '\n' }
            val crlf = newlines > 0 && Regex("\r\n").findAll(decoded).count() == newlines
            val text = if (crlf) decoded.replace("\r\n", "\n") else decoded
            val reason = when {
                size > VIEW_LIMIT -> "Showing the first ${formatBytes(VIEW_LIMIT.toLong())} only. Read-only."
                !validUtf8 -> "Not valid UTF-8. Read-only, so saving cannot damage it."
                size > EDIT_LIMIT -> "Too large to edit (limit ${formatBytes(EDIT_LIMIT.toLong())}). Read-only."
                text.lineSequence().any { it.length > LINE_LIMIT } -> "A line is too long to edit smoothly. Read-only."
                else -> null
            }
            return TextDocument(text, reason, bom, crlf, size, modified)
        }
    }
}
