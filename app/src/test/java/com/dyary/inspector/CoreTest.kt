package com.dyary.inspector

import com.dyary.inspector.core.Category
import com.dyary.inspector.core.SortMode
import com.dyary.inspector.core.csvCell
import com.dyary.inspector.core.findDuplicates
import com.dyary.inspector.core.formatBytes
import com.dyary.inspector.core.isInside
import com.dyary.inspector.core.parseExtensions
import com.dyary.inspector.core.sortedBy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CoreTest {
    @Test fun categories() {
        assertEquals(Category.APKS, Category.of("APK"))
        assertEquals(Category.ROMS, Category.of("rvz"))
        assertEquals(Category.OTHER, Category.of("mp4"))
        assertEquals(Category.OTHER, Category.of(""))
    }

    @Test fun formatting() {
        assertEquals("1023 B", formatBytes(1023))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("2.0 GB", formatBytes(2L shl 30))
    }

    @Test fun helpers() {
        assertEquals(setOf("iso", "chd"), parseExtensions(" .ISO, chd,, "))
        assertTrue(isInside("/a/b/c", "/a/b/"))
        assertFalse(isInside("/a/bc", "/a/b"))
        assertEquals("\"'=1+1\"", csvCell("=1+1"))
        assertEquals("\"a \"\"b\"\"\"", csvCell("a \"b\""))
        val items = listOf("b", "A", "c")
        assertEquals(listOf("A", "b", "c"), items.sortedBy(SortMode.NAME, { it }, { 0L }, { 0L }))
    }

    @Test fun duplicates() {
        val dir = Files.createTempDirectory("dup").toFile()
        fun file(name: String, bytes: ByteArray) = File(dir, name).apply { writeBytes(bytes) }
        val big = ByteArray(200_000) { (it % 251).toByte() }
        val sameHeadDifferentTail = big.copyOf().also { it[it.lastIndex] = 99 }
        val files = listOf(
            file("a", big), file("b", big), file("c", sameHeadDifferentTail),
            file("d", byteArrayOf(1, 2)), file("e", byteArrayOf(1, 2)), file("f", byteArrayOf(3, 4)),
            file("empty1", ByteArray(0)), file("empty2", ByteArray(0)),
        ).map { it.absolutePath to it.length() } + (File(dir, "missing").absolutePath to 2L)

        val groups = findDuplicates(files)
        assertEquals(listOf(listOf("a", "b"), listOf("d", "e")), groups.map { g -> g.paths.map { File(it).name } })
        assertEquals(200_000L, groups.first().wastedBytes)
        dir.deleteRecursively()
    }
}
