package io.github.youzixstar.tietie.qrxfer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class QrCoreTest {

    private fun testPayload(byteLength: Int): ByteArray =
        ByteArray(byteLength) { i -> ((i * 37 + (i shr 8) * 11) and 0xFF).toByte() }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString(" ") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }

    @Test
    fun frameHeaderMatchesGoldenVector() {
        val header = FrameHeader(
            sessionId = 0xBEEF,
            seq = 0x01020304L,
            k = 0x0111,
            blockLen = 6,
            totalLen = 0x00FEDCBA,
            payloadFnv = 0x89ABCDEF.toInt(),
            flags = 0,
        )
        val frame = OpticalProtocol.packFrame(header, byteArrayOf(1, 2, 3, 4, 5, 6))
        assertEquals(
            "d1 c3 03 00 ef be 04 03 02 01 11 01 06 00 ba dc fe 00 ef cd ab 89 01 02 03 04 05 06",
            hex(frame),
        )
        val (parsed, block) = OpticalProtocol.parseFrame(frame)!!
        assertEquals(header, parsed)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), block)
    }

    @Test
    fun classificationVectors() {
        fun verdict(vararg prefix: Int): FrameVerdict {
            val valid = OpticalProtocol.packFrame(
                FrameHeader(0xBEEF, 1, 1, 6, 6, 1, 0),
                byteArrayOf(1, 2, 3, 4, 5, 6),
            )
            if (prefix.size == 4 && prefix[0] == 0xD1 && prefix[1] == 0xC3 && prefix[2] == 0x03 &&
                prefix[3] != 0x01
            ) {
                val patched = valid.copyOf()
                prefix.forEachIndexed { i, v -> patched[i] = v.toByte() }
                return OpticalProtocol.classifyFrame(patched)
            }
            val tail = ByteArray(23 - 4) { 0 }
            val bytes = ByteArray(prefix.size + tail.size)
            prefix.forEachIndexed { i, v -> bytes[i] = v.toByte() }
            return OpticalProtocol.classifyFrame(bytes)
        }
        assertEquals(FrameVerdict.Ok, verdict(0xD1, 0xC3, 0x03, 0x00))
        assertEquals(FrameVerdict.OlderSender(1), verdict(0xD1, 0x0C, 0x03, 0x00))
        assertEquals(FrameVerdict.OlderSender(2), verdict(0xD1, 0x0D, 0x03, 0x00))
        assertEquals(FrameVerdict.Foreign, verdict(0xD1, 0x42, 0x03, 0x00))
        assertEquals(FrameVerdict.Foreign, verdict(0xD2, 0xC3, 0x03, 0x00))
        assertEquals(FrameVerdict.NewerSender(4), verdict(0xD1, 0xC3, 0x04, 0x00))
        assertEquals(FrameVerdict.OlderSender(2), verdict(0xD1, 0xC3, 0x02, 0x00))
        assertEquals(FrameVerdict.Malformed, verdict(0xD1, 0xC3, 0x00, 0x00))
        assertEquals(FrameVerdict.UnsupportedFlags(1), verdict(0xD1, 0xC3, 0x03, 0x01))
        assertEquals(FrameVerdict.Ok, verdict(0xD1, 0xC3, 0x03, 0x10))
    }

    @Test
    fun fountainStreamMatchesGoldenFingerprint() {
        data class Case(val k: Int, val blockLen: Int, val sessionId: Int, val expected: String)
        val cases = listOf(
            Case(1, 64, 1, "f6a115c5"),
            Case(23, 64, 7, "4a5d3eaa"),
            Case(179, 2933, 4242, "54f78d05"),
        )
        for (case in cases) {
            val encoder = LTEncoder(testPayload(case.k * case.blockLen - 7), case.blockLen, case.sessionId)
            assertEquals(case.k, encoder.k)
            val stream = ByteArray(64 * case.blockLen)
            for (seq in 0 until 64) {
                System.arraycopy(encoder.encode(seq.toLong()), 0, stream, seq * case.blockLen, case.blockLen)
            }
            val actual = String.format(Locale.US, "%08x", OpticalProtocol.fnv1a(stream))
            assertEquals("k=${case.k}", case.expected, actual)
        }
    }

    @Test
    fun fountainRoundTripSurvivesFrameLoss() {
        val payload = testPayload(200_000)
        val blockLen = 1465
        val sessionId = 91
        val encoder = LTEncoder(payload, blockLen, sessionId)
        val decoder = LTDecoder(encoder.k, blockLen, sessionId, payload.size)
        val rnd = OpticalProtocol.splitmix32(12345)
        var seq = 0L
        val ceiling = encoder.k * 60L + 5000
        while (!decoder.isComplete && seq < ceiling) {
            val drop = OpticalProtocol.unsignedMod(rnd.next(), 100) < 25
            if (!drop) decoder.addFrame(seq, encoder.encode(seq))
            seq++
        }
        assertTrue(decoder.isComplete)
        assertArrayEquals(payload, decoder.assemble())
    }

    @Test
    fun containerRoundTripAndSanitization() {
        val source = "decimen optical transfer\n".repeat(4000).toByteArray()
        val packed = OpticalProtocol.packFile("../../notes.txt", "text/plain", source)
        assertEquals("gzip", packed.compression)
        val unpacked = OpticalProtocol.unpackFile(packed.container)
        assertEquals("notes.txt", unpacked.name)
        assertEquals("text/plain", unpacked.type)
        assertArrayEquals(source, unpacked.bytes)
        assertTrue(OpticalProtocol.verifyFile(unpacked))

        val raw = testPayload(1000)
        val binary = OpticalProtocol.packFile("photo.jpg", "image/jpeg", raw)
        assertEquals("none", binary.compression)
        val unpackedBinary = OpticalProtocol.unpackFile(binary.container)
        assertArrayEquals(raw, unpackedBinary.bytes)
        assertTrue(OpticalProtocol.verifyFile(unpackedBinary))
    }

    @Test
    fun tamperedContainerFailsVerification() {
        val packed = OpticalProtocol.packFile("a.txt", "text/plain", "hello world".toByteArray())
        val unpacked = OpticalProtocol.unpackFile(packed.container)
        unpacked.bytes[0] = (unpacked.bytes[0].toInt() xor 0xFF).toByte()
        assertFalse(OpticalProtocol.verifyFile(unpacked))
    }

    private fun rasterLuminance(encoded: QrCodec.Encoded, scale: Int = 4): Triple<ByteArray, Int, Int> {
        val matrix = encoded.matrix
        val quiet = QrCodec.QUIET_ZONE_MODULES
        val modules = maxOf(matrix.width, matrix.height) + 2 * quiet
        val size = modules * scale
        val out = ByteArray(size * size) { 0xFF.toByte() }
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix.get(x, y).toInt() != 0) {
                    val ox = (x + quiet) * scale
                    val oy = (y + quiet) * scale
                    for (dy in 0 until scale) {
                        val row = (oy + dy) * size + ox
                        for (dx in 0 until scale) out[row + dx] = 0
                    }
                }
            }
        }
        return Triple(out, size, size)
    }

    @Test
    fun everyFrameSizeOptionEncodes() {
        for (frameBytes in io.github.youzixstar.tietie.qrxfer.QrSettings.FRAME_BYTES_OPTIONS) {
            val bytes = testPayload(frameBytes)
            val encoded = QrCodec.encode(bytes, null)
            assertTrue("v${encoded.version} for $frameBytes B", encoded.version in 1..40)
            val (lum, w, h) = rasterLuminance(encoded, scale = 2)
            val decoded = QrCodec.decode(lum, w, h)
            assertNotNull("decode failed for $frameBytes B", decoded)
            assertArrayEquals("payload mismatch for $frameBytes B", bytes, decoded)
        }
    }

    @Test
    fun croppedDecodeTracksBoundsWithinFrame() {
        val bytes = testPayload(1465)
        val encoded = QrCodec.encode(bytes, null)
        val (qrLum, qw, qh) = rasterLuminance(encoded, scale = 3)
        val frameW = 1280
        val frameH = 960
        val frame = ByteArray(frameW * frameH) { 0xFF.toByte() }
        val ox = (frameW - qw) / 2
        val oy = (frameH - qh) / 2
        for (y in 0 until qh) {
            System.arraycopy(qrLum, y * qw, frame, (oy + y) * frameW + ox, qw)
        }
        val full = QrCodec.decodeDetailed(frame, frameW, frameH)
        assertNotNull(full)
        assertArrayEquals(bytes, full!!.bytes)
        val bounds = full.bounds
        assertNotNull(bounds)
        assertTrue(bounds!!.left >= ox - 4 && bounds.right <= ox + qw + 4)
        assertTrue(bounds.top >= oy - 4 && bounds.bottom <= oy + qh + 4)

        val marginX = maxOf(12, ((bounds.right - bounds.left) * 0.22f).toInt())
        val marginY = maxOf(12, ((bounds.bottom - bounds.top) * 0.22f).toInt())
        val crop = QrCodec.Bounds(
            (bounds.left - marginX).coerceAtLeast(0),
            (bounds.top - marginY).coerceAtLeast(0),
            (bounds.right + marginX).coerceAtMost(frameW),
            (bounds.bottom + marginY).coerceAtMost(frameH),
        )
        val cropped = QrCodec.decodeDetailed(frame, frameW, frameH, crop, tryHarder = false)
        assertNotNull(cropped)
        assertArrayEquals(bytes, cropped!!.bytes)
        val inner = cropped.bounds!!
        assertTrue(inner.left >= crop.left && inner.top >= crop.top)
        assertTrue(inner.right <= crop.right && inner.bottom <= crop.bottom)
    }

    @Test
    fun qrRoundTripPreservesArbitraryBytes() {
        val bytes = testPayload(1465)
        val encoded = QrCodec.encode(bytes, null)
        val (luminance, w, h) = rasterLuminance(encoded)
        val decoded = QrCodec.decode(luminance, w, h)
        assertNotNull(decoded)
        assertArrayEquals(bytes, decoded)
    }

    @Test
    fun fullOpticalPipelineThroughQrCodes() {
        val source = ByteArray(12_000) { i -> ((i * 73 + (i shr 5) * 19) and 0xFF).toByte() }
        val packed = OpticalProtocol.packFile("payload.bin", "application/octet-stream", source)
        val container = packed.container
        val frameBytes = 1000
        val sessionId = 0x1234
        val encoder = LTEncoder(container, frameBytes - OpticalProtocol.HEADER_LEN, sessionId)
        val decoder = LTDecoder(
            k = encoder.k,
            blockLen = frameBytes - OpticalProtocol.HEADER_LEN,
            sessionId = sessionId,
            totalLen = container.size,
        )
        val payloadFnv = OpticalProtocol.fnv1a(container)
        var version: Int? = null
        val rnd = OpticalProtocol.splitmix32(7)
        var seq = 0L
        while (!decoder.isComplete && seq < encoder.k * 40L + 1000) {
            val drop = OpticalProtocol.unsignedMod(rnd.next(), 100) < 15
            if (!drop) {
                val header = FrameHeader(
                    sessionId = sessionId,
                    seq = seq,
                    k = encoder.k,
                    blockLen = frameBytes - OpticalProtocol.HEADER_LEN,
                    totalLen = container.size.toLong(),
                    payloadFnv = payloadFnv,
                    flags = 0,
                )
                val frame = OpticalProtocol.packFrame(header, encoder.encode(seq))
                assertEquals(frameBytes, frame.size)
                val qr = QrCodec.encode(frame, version)
                if (version == null) version = qr.version
                assertEquals(version, qr.version)
                val (lum, w, h) = rasterLuminance(qr)
                val decodedBytes = QrCodec.decode(lum, w, h)
                assertNotNull("QR decode failed at seq=$seq", decodedBytes)
                val (parsedHeader, block) = OpticalProtocol.parseFrame(decodedBytes!!)!!
                assertEquals(seq, parsedHeader.seq)
                decoder.addFrame(parsedHeader.seq, block)
            }
            seq++
        }
        assertTrue(decoder.isComplete)
        val assembled = decoder.assemble()!!
        val unpacked = OpticalProtocol.unpackFile(assembled)
        assertTrue(OpticalProtocol.verifyFile(unpacked))
        assertArrayEquals(source, unpacked.bytes)
    }
}
