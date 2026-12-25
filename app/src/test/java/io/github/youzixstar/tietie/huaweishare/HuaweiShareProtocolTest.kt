package io.github.youzixstar.tietie.huaweishare

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HuaweiShareProtocolTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private data class LoopbackResult(
        val sender: Result<Long>,
        val receiver: Result<HsReceiveResult>,
    )

    private fun receiveOn(
        listener: HsListener,
        identity: HuaweiShareIdentity,
        dest: File,
        accept: Boolean = true,
        timeoutMs: Long = 5000,
        callbacks: HsReceiveCallbacks = HsReceiveCallbacks(),
    ): Pair<Thread, AtomicReference<Result<HsReceiveResult>>> {
        val ref = AtomicReference<Result<HsReceiveResult>>()
        val t = thread(name = "hs-test-receiver") {
            try {
                val ch = listener.accept(8000)
                val result = HuaweiShareReceiver.receive(ch, identity, dest, "测试接收端", accept, timeoutMs, callbacks)
                ch.gracefulClose(100)
                ref.set(Result.success(result))
            } catch (e: Throwable) {
                ref.set(Result.failure(e))
            }
        }
        return t to ref
    }

    private fun runLoopback(
        entries: List<Pair<Int, Pair<String, File>>>,
        accept: Boolean = true,
        destName: String = "recv",
        receiverCb: HsReceiveCallbacks = HsReceiveCallbacks(),
        senderCancel: () -> Boolean = { false },
    ): LoopbackResult {
        val senderId = HuaweiShareIdentity.loadOrCreate(tmp.root.resolve("sender-${System.nanoTime()}.pem"))
        val receiverId = HuaweiShareIdentity.loadOrCreate(tmp.root.resolve("receiver-${System.nanoTime()}.pem"))
        val dest = tmp.newFolder(destName)
        val listener = HsListener.bind("127.0.0.1")
        val (t, ref) = receiveOn(listener, receiverId, dest, accept, 6000, receiverCb)
        val outgoing = entries.map { (id, item) ->
            val (relPath, src) = item
            HsOutgoingFile(id, relPath.substringAfterLast('/'), relPath, src.length(), src)
        }
        val sender = HuaweiShareSender(
            identity = senderId,
            displayName = "发送端",
            peerIp = "127.0.0.1",
            peerPort = listener.port,
            files = outgoing,
        )
        if (senderCancel()) sender.cancel()
        val senderResult = runCatching { sender.send() }
        listener.close()
        t.join(20_000)
        if (t.isAlive) {
            t.interrupt()
            error("接收线程超时未结束")
        }
        val receiverResult = ref.get() ?: error("接收线程没有结果")
        return LoopbackResult(senderResult, receiverResult)
    }

    private fun atomicFile(name: String, length: Int, seed: Int = 7): File {
        val f = tmp.newFile(name)
        val data = ByteArray(length) { i -> (seed + i * 31 + (i shr 8) * 17).toByte() }
        f.writeBytes(data)
        return f
    }

    @Test
    fun settingsProfilesMatchObservedLayout() {
        val exact = HsSettingsProfile.phoneExact(65535).encode()
        assertEquals(8 + 103, exact.size)
        val expected = "0800000000000067" + "05c000020000000100000000000000400000ffff0000036c" +
            "756e6b6e6f776e" + "00".repeat(65 - 7) + "0100" + "01000000" + "0a000000" + "07000000"
        assertEquals(expected, HsCrypto.hexLower(exact))

        val receiver = HsSettingsProfile.receiver(true, 1472, 65485).encode()
        assertEquals(8 + 100, receiver.size)
        assertEquals(8, receiver[0].toInt() and 0xFF)
        assertEquals(100, HsCodec.be16(receiver, 6))
        assertEquals(1472, HsCodec.be16(receiver, 8))
        assertEquals(0x100, HsCodec.be32(receiver, 8 + 20))
        assertEquals(7, HsCodec.be32(receiver, 8 + 96) and 0xFF)

        val baseline = HsSettingsProfile.senderBaseline(1472, 65535).encode()
        assertEquals(8 + 100, baseline.size)
        assertEquals(1, HsCodec.be32(baseline, 8 + 96) and 0xFF)
        assertEquals(0x144, HsCodec.be32(baseline, 8 + 20))
    }

    @Test
    fun dfileControlAndDataBlockRoundTripForBothCiphers() {
        val key = ByteArray(32) { (it * 7 + 1).toByte() }
        for (cipher in listOf(HsCipher.AES128_GCM, HsCipher.CHACHA20_POLY1305)) {
            val packet = HsCodec.assembleDfilePacket(1, 0, 0, 1, byteArrayOf(1, 2, 3, 4, 5))
            val sealed = HsCodec.sealDfileControl(cipher, key, packet)
            val (header, payload) = HsCodec.parseDfilePacket(sealed)
            assertArrayEquals(packet, HsCodec.openDfileControl(cipher, key, header, payload))

            val content = ByteArray(1000) { (it * 13).toByte() }
            val block = HsCodec.buildDataBlock(cipher, key, content, 9, 3, 2, 1)
            val (dataHeader, dataPayload) = HsCodec.parseDfilePacket(block)
            assertEquals(4, dataHeader.kind)
            assertEquals(3, dataHeader.flags)
            val chunk = HsCodec.parseDataChunk(cipher, key, dataPayload)
            assertEquals(2, chunk.fileId)
            assertEquals(9, chunk.sequence)
            assertArrayEquals(content, chunk.content)
        }
    }

    @Test
    fun channelAndByteFramesRoundTrip() {
        val key = ByteArray(32) { it.toByte() }
        val body = "hello channel".toByteArray()
        val header = HsChannelHeader(0xFFFF0004.toInt(), 17, 123456789L, 1, 0)
        val sealed = HsCodec.sealChannelFrame(key, header, body, 7)
        val (gotHeader, gotBody) = HsCodec.parseChannelFrame(sealed, key)
        assertEquals(header.magic, gotHeader.magic)
        assertEquals(header.sub, gotHeader.sub)
        assertEquals(header.sequence, gotHeader.sequence)
        assertEquals(header.flags, gotHeader.flags)
        assertArrayEquals(body, gotBody)

        val bytesFrame = HsCodec.sealBytesFrame(key, body, 42)
        val (seq, plain) = HsCodec.openBytesFrame(key, bytesFrame)
        assertEquals(42, seq)
        assertArrayEquals(body, plain)

        val envPayload = HsCodec.sealEncryptedEnvelopePayload(ByteArray(16) { 3 }, key, body)
        assertArrayEquals(body, HsCodec.openEncryptedEnvelopePayload(envPayload, key))
        assertArrayEquals(
            body,
            HsCodec.openChannelFrame(HsCodec.encodeFrame(9, 1, 0, envPayload), key).second,
        )
    }

    @Test
    fun varintAndTlvRoundTrip() {
        for (v in listOf(0L, 1L, 127L, 128L, 300L, 16383L, 16384L, 39968L, (1L shl 28) - 1)) {
            val enc = HsVarInt.encode(v)
            val r = HsReader(enc)
            assertEquals(v, r.varint())
            assertEquals(0, r.remaining)
        }
        assertThrows(HsException::class.java) { HsVarInt.encode(-1) }
        assertThrows(HsException::class.java) { HsVarInt.encode(1L shl 28) }

        val tlv = HsTlv.encode(7, HsTlv.encode(1, "3") + HsTlv.encode(2, "hello") + HsTlv.encode(300, ByteArray(140)))
        val nested = HsTlv.requireSingle(tlv, 7)
        val fields = HsTlv.list(nested)
        assertEquals(listOf(1L, 2L, 300L), fields.map { it.first })
        assertEquals("3", String(fields[0].second))
        assertEquals("hello", String(fields[1].second))
        assertEquals(140, fields[2].second.size)
        assertThrows(HsException::class.java) { HsTlv.requireSingle(tlv + byteArrayOf(1, 2), 7) }
    }

    @Test
    fun genericFrameAndOfferRoundTrip() {
        val offer = HsCodec.buildOffer(listOf("a.jpg", "b.png", "note.txt"), 12345L, "我的手机", 0, false)
        val parsed = HsCodec.parseOffer(HsTlv.requireSingle(offer, 7))
        assertEquals(3, parsed.count)
        assertEquals(12345L, parsed.total)
        assertEquals(0, parsed.folders)
        assertEquals(3, parsed.sendType)

        val gallery = HsCodec.parseOffer(HsTlv.requireSingle(
            HsCodec.buildOffer(listOf("a.jpg", "b.png"), 10L, "x", 0, true), 7,
        ))
        assertEquals("0", HsCodec.shareBatchCategory(listOf("a.jpg", "b.png"), 0))
        assertEquals("4", HsCodec.shareBatchCategory(listOf("a.jpg"), 1))
        assertEquals(2, gallery.count)

        val frame = HsCodec.encodeFrame(9, 6, 0, HsTlv.encode(1, "x"))
        assertEquals(9, HsCodec.frameModule(frame))
        assertEquals(6L, HsCodec.frameSequence(frame))
        assertEquals(frame.size, HsCodec.frameTotalSize(frame))
        assertArrayEquals(HsTlv.encode(1, "x"), HsCodec.framePayload(frame))
    }

    @Test
    fun manifestSplitsAcrossFramesWithTotalCount() {
        val entries = (1..200).map { i ->
            HsManifestEntry(i, (i * 1024).toLong(), "照片_长文件名_测试_$i.jpg")
        }
        val frames = HsCodec.buildManifestFrames(entries, 1)
        assertTrue("应拆成多帧", frames.size > 1)
        val expected = ArrayList<HsManifestEntry>()
        val empty = ArrayList<HsManifestEntry>()
        for (frame in frames) {
            val (header, payload) = HsCodec.parseDfilePacket(frame)
            assertEquals(1, header.kind)
            assertEquals(200, HsCodec.be16(payload, 0))
            HsCodec.mergeManifest(expected, empty, payload)
        }
        assertEquals(entries, expected)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun discoveryBeaconMatchesWireFormatAndParsesBack() {
        val identity = "ABCDEF123456"
        val beacon = HsDiscovery.buildBeacon(
            localIp = "192.168.1.10",
            port = 5684,
            identity = identity,
            name = "NekoShare 测试",
            discovering = true,
        )
        assertEquals(0x50, beacon[0].toInt() and 0xFF)
        assertEquals(0x02, beacon[1].toInt() and 0xFF)
        assertTrue(HsDiscovery.isDiscoveryPacket(beacon))
        assertTrue(String(beacon, Charsets.UTF_8).contains("UDID"))
        assertTrue(String(beacon, Charsets.UTF_8).contains(identity))
        assertTrue(String(beacon, Charsets.UTF_8).contains("port:5684,"))

        val nics = listOf(HsNic("192.168.1.1", 24))
        val parsed = HsDiscovery.parseBeacon(beacon, "192.168.1.10", nics)
        assertFalse(parsed.confirmable)
        assertEquals(identity, parsed.peer.id)
        assertEquals("NekoShare 测试", parsed.peer.name)
        assertEquals(5684, parsed.peer.port)
        assertEquals("192.168.1.10", parsed.peer.host)
        assertTrue(parsed.peer.accepts)
        assertEquals(2, parsed.messageId.size)

        val reply = HsDiscovery.buildBeacon(
            localIp = "192.168.1.10",
            port = 5684,
            identity = identity,
            name = "NekoShare 测试",
            discovering = false,
        )
        assertTrue(HsDiscovery.parseBeacon(reply, "192.168.1.10", nics).confirmable)

        // Beacon from our own address or outside the subnet must be rejected.
        assertThrows(HsException::class.java) {
            HsDiscovery.parseBeacon(beacon, "192.168.1.10", listOf(HsNic("192.168.1.10", 24)))
        }
        assertThrows(HsException::class.java) {
            HsDiscovery.parseBeacon(beacon, "192.168.1.10", listOf(HsNic("10.0.0.1", 24)))
        }
    }

    @Test
    fun loopbackSingleSmallFile() {
        val src = tmp.newFile("hello.txt").apply { writeText("hello huawei share") }
        val out = runLoopback(listOf(1 to ("hello.txt" to src)))
        assertEquals(src.length(), out.sender.getOrThrow())
        val result = out.receiver.getOrThrow()
        assertEquals(1, result.saved.size)
        assertEquals("hello huawei share", result.saved[0].readText())
        assertEquals(src.length(), result.bytes)
    }

    @Test
    fun loopbackMultipleFilesNestedEmptyAndLarge() {
        val empty = tmp.newFile("empty.txt")
        val small = tmp.newFile("小文件.txt").apply { writeBytes("contents 你好".toByteArray()) }
        val large = atomicFile("big.bin", 400 * 1024 + 123, 9)
        val out = runLoopback(
            listOf(
                1 to ("empty.txt" to empty),
                2 to ("小文件.txt" to small),
                3 to ("nested/dir/big.bin" to large),
            ),
        )
        assertEquals(empty.length() + small.length() + large.length(), out.sender.getOrThrow())
        val result = out.receiver.getOrThrow()
        assertEquals(3, result.saved.size)
        val dest = tmp.root.resolve("recv")
        assertEquals(0L, File(dest, "empty.txt").length())
        assertArrayEquals(small.readBytes(), File(dest, "小文件.txt").readBytes())
        assertArrayEquals(large.readBytes(), File(dest, "nested/dir/big.bin").readBytes())
        assertEquals(empty.length() + small.length() + large.length(), result.bytes)
    }

    @Test
    fun loopbackClipboardTextIsDeliveredWithoutFile() {
        val text = "你好，NekoShare 剪贴板\n第二行 😺"
        val src = tmp.newFile("clip-source.txt").apply { writeText(text) }
        val clipRef = AtomicReference<String?>()
        val statuses = ArrayList<String>()
        val out = runLoopback(
            listOf(1 to ("Huawei Share.txt" to src)),
            receiverCb = HsReceiveCallbacks(
                onClipboardText = { clipRef.set(it); null },
                onFileSaved = { error("剪贴板文本不应落盘为文件：$it") },
            ),
        )
        out.sender.getOrThrow()
        val result = out.receiver.getOrThrow()
        assertTrue(result.saved.isEmpty())
        assertEquals(text, clipRef.get())
        assertEquals(text, result.clipText)
        assertTrue(result.clip!!.ok)
        assertFalse(result.clip!!.skipped)
        assertEquals(text.codePointCount(0, text.length), result.clip!!.chars)
    }

    @Test
    fun loopbackRejectedShareFailsSender() {
        val src = tmp.newFile("reject.txt").apply { writeText("no") }
        val out = runLoopback(listOf(1 to ("reject.txt" to src)), accept = false)
        val err = out.sender.exceptionOrNull()
        assertTrue(err is HsException)
        assertTrue(err!!.message!!.contains("拒绝"))
        val recv = out.receiver.getOrThrow()
        assertTrue(recv.saved.isEmpty())
    }

    @Test
    fun loopbackDuplicateAndTraversalNamesAreSanitized() {
        val a = tmp.newFile("a.txt").apply { writeText("AAA") }
        val b = tmp.newFile("b.txt").apply { writeText("BBB") }
        val out = runLoopback(
            listOf(
                1 to ("../evil.txt" to a),
                2 to ("evil.txt" to b),
            ),
        )
        out.sender.getOrThrow()
        out.receiver.getOrThrow()
        val dest = tmp.root.resolve("recv")
        assertFalse(File(tmp.root, "evil.txt").exists())
        val names = dest.listFiles()!!.map { it.name }.toSet()
        assertEquals(setOf("evil.txt", "evil (1).txt"), names)
        val contents = dest.listFiles()!!.map { it.readText() }.toSet()
        assertEquals(setOf("AAA", "BBB"), contents)
    }

    @Test
    fun senderCancelBeforeConfirmUnblocksBothSides() {
        val src = tmp.newFile("cancel.txt").apply { writeText("cancel me") }
        val out = runLoopback(
            listOf(1 to ("cancel.txt" to src)),
            senderCancel = { true },
        )
        assertTrue(out.sender.exceptionOrNull() is HsCancelledException)
        val recvErr = out.receiver.exceptionOrNull()
        assertTrue(recvErr is HsException)
        assertTrue(recvErr!!.message!!.contains("取消"))
    }

    @Test
    fun clipboardHelpersDecodeEncodingsAndEnforceLimit() {
        assertTrue(HsClip.isClipTarget("Huawei Share.txt"))
        assertTrue(HsClip.isClipTarget("dir/Huawei Share.TXT"))
        assertFalse(HsClip.isClipTarget("Huawei Share.txt.part"))
        assertFalse(HsClip.isClipTarget("other.txt"))

        val plain = "A中😺"
        val utf8 = plain.toByteArray(Charsets.UTF_8)
        assertEquals(plain, HsClip.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8).first)
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + plain.toByteArray(Charsets.UTF_16LE)
        assertEquals(plain, HsClip.decode(le).first)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + plain.toByteArray(Charsets.UTF_16BE)
        assertEquals(plain, HsClip.decode(be).first)
        val bad = HsClip.decode(byteArrayOf(0x61, 0xFF.toByte(), 0x62))
        assertTrue(bad.first.startsWith("a"))
        assertTrue(bad.second)

        val called = AtomicReference(false)
        val overflow = HsClip.deliver(ByteArray(10), true, 5_000_000L) { called.set(true); null }.first
        assertFalse(overflow.ok)
        assertFalse(called.get())
        assertTrue(overflow.reason.contains("4 MiB"))

        val skipped = HsClip.deliver("   \n".toByteArray(), false, 4L) { called.set(true); null }.first
        assertTrue(skipped.skipped)
        assertFalse(called.get())

        val ok = HsClip.deliver("hello".toByteArray(), false, 5L) { "boom" }
        assertFalse(ok.first.ok)
        assertNull(ok.second)
        assertTrue(ok.first.reason.contains("boom"))
    }
}
