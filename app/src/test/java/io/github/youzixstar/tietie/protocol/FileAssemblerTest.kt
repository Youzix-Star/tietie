package io.github.youzixstar.tietie.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class FileAssemblerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var assembler: FileAssembler

    @Before
    fun setUp() {
        assembler = FileAssembler(tempFolder.root)
    }

    private fun chunk(
        id: Long,
        name: String,
        data: ByteArray,
        total: Long,
        offset: Int,
        size: Int = 32 * 1024, // 用固定分片测试多片续传，与可调的单次上限无关
    ): TransferEnvelope.Payload.FileChunk {
        val end = minOf(offset + size, data.size)
        return TransferEnvelope.Payload.FileChunk(
            transferId = id,
            name = name,
            totalSize = total,
            offset = offset.toLong(),
            data = data.copyOfRange(offset, end),
        )
    }

    @Test
    fun assemblesMultiChunkFile() {
        val data = ByteArray(80_000).also { Random(11L).nextBytes(it) }
        val total = data.size.toLong()
        val id = 777L

        val first = assembler.receive(chunk(id, "假期照片.jpg", data, total, 0))
        assertEquals(FileEvent.STARTED, first.event)
        assertEquals(32768L, first.received)
        assertFalse(assembler.currentState()!!.completed)

        val second = assembler.receive(chunk(id, "假期照片.jpg", data, total, 32768))
        assertEquals(FileEvent.PROGRESS, second.event)
        assertEquals(65536L, second.received)

        val third = assembler.receive(chunk(id, "假期照片.jpg", data, total, 65536))
        assertEquals(FileEvent.COMPLETED, third.event)
        assertEquals("假期照片.jpg", third.fileName)
        assertNotNull(third.finalPath)

        val finalFile = File(third.finalPath!!)
        assertTrue(finalFile.isFile)
        assertArrayEquals(data, finalFile.readBytes())
        val state = assembler.currentState()!!
        assertTrue(state.completed)
        assertEquals(total, state.receivedOffset)
        assertFalse(File(state.partPath).exists())
    }

    @Test
    fun ignoresDuplicateChunkAndContinues() {
        val data = ByteArray(40_000) { it.toByte() }
        val total = data.size.toLong()
        val id = 5L

        val first = assembler.receive(chunk(id, "a.bin", data, total, 0))
        assertEquals(FileEvent.STARTED, first.event)

        val duplicate = assembler.receive(chunk(id, "a.bin", data, total, 0))
        assertEquals(FileEvent.DUPLICATE, duplicate.event)
        assertEquals(32768L, duplicate.received)

        val rest = assembler.receive(chunk(id, "a.bin", data, total, 32768))
        assertEquals(FileEvent.COMPLETED, rest.event)
        assertArrayEquals(data, File(rest.finalPath!!).readBytes())
    }

    @Test
    fun reportsGapForOutOfOrderFirstChunk() {
        val data = ByteArray(40_000) { it.toByte() }
        val total = data.size.toLong()
        val id = 6L

        val gap = assembler.receive(chunk(id, "a.bin", data, total, 32768))
        assertEquals(FileEvent.GAP, gap.event)
        assertNull(assembler.currentState())

        val first = assembler.receive(chunk(id, "a.bin", data, total, 0))
        assertEquals(FileEvent.STARTED, first.event)
    }

    @Test
    fun reportsGapWhenIntermediateChunkIsMissing() {
        val data = ByteArray(100_000) { it.toByte() }
        val total = data.size.toLong()
        val id = 7L

        assertEquals(FileEvent.STARTED, assembler.receive(chunk(id, "b.bin", data, total, 0)).event)
        // Skipping offset 32768.
        val gap = assembler.receive(chunk(id, "b.bin", data, total, 65536))
        assertEquals(FileEvent.GAP, gap.event)
        assertEquals(32768L, gap.received)
        // The missing chunk still succeeds afterwards.
        assertEquals(
            FileEvent.PROGRESS,
            assembler.receive(chunk(id, "b.bin", data, total, 32768)).event,
        )
    }

    @Test
    fun sanitizesUnsafeNamesAndAvoidsOverwriting() {
        val data = ByteArray(10) { 1 }
        val total = data.size.toLong()

        val first = assembler.receive(chunk(1L, "../../evil?.txt", data, total, 0))
        assertEquals(FileEvent.COMPLETED, first.event)
        assertEquals("evil_.txt", first.fileName)
        assertTrue(File(first.finalPath!!).parentFile!!.canonicalPath.endsWith("received"))

        val second = assembler.receive(chunk(2L, "evil_.txt", data, total, 0))
        assertEquals(FileEvent.COMPLETED, second.event)
        assertEquals("evil_ (1).txt", second.fileName)
    }

    @Test
    fun rejectsMismatchedTotalSize() {
        val data = ByteArray(10) { 1 }
        val first = assembler.receive(chunk(3L, "c.bin", data, 10L, 0, size = 5))
        assertEquals(FileEvent.STARTED, first.event)
        val bad = assembler.receive(chunk(3L, "c.bin", data, 11L, 5, size = 5))
        assertEquals(FileEvent.REJECTED, bad.event)
        assertEquals(5L, bad.received)
    }

    @Test
    fun clearRemovesFilesAndState() {
        val data = ByteArray(16) { 3 }
        val result = assembler.receive(chunk(4L, "d.bin", data, 16L, 0))
        assertEquals(FileEvent.COMPLETED, result.event)
        assertTrue(File(result.finalPath!!).isFile)

        assembler.clear()

        assertNull(assembler.currentState())
        assertFalse(File(result.finalPath!!).exists())
    }
}
