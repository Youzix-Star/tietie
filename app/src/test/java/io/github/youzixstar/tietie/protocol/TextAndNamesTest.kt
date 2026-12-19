package io.github.youzixstar.tietie.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TextAndNamesTest {

    @Test
    fun utf8ByteLengthCountsCodePoints() {
        assertEquals(0, Utf8.byteLength(""))
        assertEquals(3, Utf8.byteLength("abc"))
        assertEquals(6, Utf8.byteLength("你好"))
        assertEquals(4, Utf8.byteLength("🌍"))
    }

    @Test
    fun truncateDoesNotSplitCodePoints() {
        assertEquals("你好", Utf8.truncate("你好世界", 7))
        assertEquals("你好世", Utf8.truncate("你好世界", 9))
        assertEquals("", Utf8.truncate("你好", 2))
        assertEquals("a🌍", Utf8.truncate("a🌍b", 5))
    }

    @Test
    fun sanitizeStripsPathsAndReservedCharacters() {
        assertEquals("file", FileNames.sanitize(""))
        assertEquals("file", FileNames.sanitize(".."))
        assertEquals("evil_.txt", FileNames.sanitize("../../evil?.txt"))
        assertEquals("a_b_c.txt", FileNames.sanitize("a<b>c.txt"))
        assertEquals("normal name.txt", FileNames.sanitize("normal name.txt"))
        val longName = "长".repeat(120)
        val sanitized = FileNames.sanitize(longName)
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= 200)
    }

    @Test
    fun uniqueFileAppendsCounter() {
        val dir = File(System.getProperty("java.io.tmpdir"), "tietie-names-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val first = FileNames.uniqueFile(dir, "note.txt")
            assertEquals("note.txt", first.name)
            assertTrue(first.createNewFile())
            val second = FileNames.uniqueFile(dir, "note.txt")
            assertEquals("note (1).txt", second.name)
            assertTrue(second.createNewFile())
            val third = FileNames.uniqueFile(dir, "note.txt")
            assertEquals("note (2).txt", third.name)
            assertFalse(third.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
