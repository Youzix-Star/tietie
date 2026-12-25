package io.github.youzixstar.tietie.mutualshare

import io.github.youzixstar.tietie.lansend.LocalSendIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

class MtaProtocolTest {

    @Test
    fun advertFramesRoundTrip() {
        val deviceId = "c67802bf15cf42e0"
        val flags = 0x03
        val brand = 0x00
        assertEquals("00000300-0000-1000-8000-00805f9b34fb", Mta.serviceDataUuid(flags, brand))

        val prefix = Mta.deviceIdPrefix(deviceId)
        assertEquals("c67802", String(prefix, Charsets.US_ASCII))
        val main = Mta.parseMainAdv(Mta.serviceDataUuid(flags, brand), prefix)
        assertNotNull(main)
        assertEquals(flags, main!!.flags)
        assertEquals(brand, main.brand)
        assertEquals("c67802", main.prefix)

        val frame = Mta.buildNameFrame(deviceId, "NekoShare 测试设备名字很长很长")
        assertEquals(27, frame.size)
        val parsed = Mta.parseNameFrame(frame)
        assertNotNull(parsed)
        assertEquals("bf15cf42e0", parsed!!.prefix)
        assertTrue(parsed.name.startsWith("NekoShare"))
        assertEquals(0, frame[25].toInt())
        assertEquals(1, frame[26].toInt())

        val asciiFrame = Mta.buildNameFrame(deviceId, "NekoPhone")
        assertEquals("NekoPhone", Mta.parseNameFrame(asciiFrame)!!.name)

        val short = Mta.parseNameFrame(frame.copyOf()).let { it!!.name.toByteArray().size }
        assertTrue(short <= 15)
        assertFalse(Mta.isAllHex("zzzz", 4))
    }

    @Test
    fun p2pInfoEncryptDecryptRoundTrip() {
        val receiverPair = MtaCrypto.generateP256KeyPair()
        val receiverPub = MtaCrypto.publicKeyBase64(receiverPair.public)
        val plain = MtaP2pInfo(
            id = "c67802bf15cf42e0",
            ssid = "DIRECT-37-MTA-Neko",
            psk = "aB3dE7gH",
            mac = "c0:b5:d7:59:0f:cf",
            port = 46321,
            freq = 5180,
        )
        val encrypted = MtaCrypto.encryptP2pInfo(plain, receiverPub)
        assertTrue(encrypted.key != null)
        assertFalse(encrypted.ssid.contains("DIRECT"))
        assertFalse(encrypted.psk == plain.psk)
        assertFalse(encrypted.mac == plain.mac)

        val parsed = MtaP2pInfo.parse(encrypted.toJson())
        assertNotNull(parsed)
        val decrypted = MtaCrypto.decryptP2pInfo(parsed!!, receiverPair.private)
        assertEquals(plain, decrypted)

        val deviceInfo = MtaDeviceInfo(0, "C0:B5:D7:59:0F:D0", receiverPub)
        val parsedInfo = MtaDeviceInfo.parse(deviceInfo.toJson())
        assertEquals(0, parsedInfo!!.state)
        assertEquals(receiverPub, parsedInfo.key)
        val plainInfo = MtaDeviceInfo(0, "C0:B5:D7:59:0F:D0")
        assertEquals(null, MtaDeviceInfo.parse(plainInfo.toJson())!!.key)
    }

    @Test
    fun wsMessagesRoundTrip() {
        val version = MtaWsMessage.versionAction(6)
        assertEquals("action:6:versionNegotiation?{\"version\":1,\"versions\":[1]}", version.serialize())
        val parsedVersion = MtaWsMessage.parse(version.serialize())!!
        assertEquals("versionNegotiation", parsedVersion.name)
        assertEquals(6, parsedVersion.id)
        val ack = parsedVersion.ack(kotlinx.serialization.json.buildJsonObject {
            put("version", 1)
            put("threadLimit", 5)
        })
        assertEquals("ack:6:versionNegotiation?{\"version\":1,\"threadLimit\":5}", ack.serialize())

        val request = MtaSendRequest(
            taskId = "-355403191669629663",
            senderId = "137898b99b2b4ee",
            senderName = "meizu 17",
            fileName = "a.jpg",
            fileCount = 2,
            totalSize = 1034,
            mimeType = "image/png",
            files = listOf(
                MtaFileEntry("a.jpg", "image/png", 1024),
                MtaFileEntry("b.txt", "text/plain", 10),
            ),
        )
        val reqMsg = MtaWsMessage.sendRequestAction(7, request)
        val parsedReq = MtaWsMessage.parse(reqMsg.serialize())!!
        val back = MtaSendRequest.parse(parsedReq.payload!!)
        assertEquals(request.taskId, back.taskId)
        assertEquals(2, back.files.size)
        assertEquals(1024L, back.files[0].size)
        assertEquals("b.txt", back.files[1].name)

        val status = MtaWsMessage.statusAction(100, MtaStatus("-355403191669629663", Mta.STATUS_OK))
        assertEquals(
            "action:100:status?{\"taskId\":\"-355403191669629663\",\"id\":\"-355403191669629663\",\"type\":1}",
            status.serialize(),
        )
        val refused = MtaWsMessage.statusAction(
            101,
            MtaStatus("-1", Mta.STATUS_TERMINATED, Mta.REASON_USER_REFUSE),
        )
        assertEquals("user refuse", MtaStatus.parse(MtaWsMessage.parse(refused.serialize())!!.payload!!).reason)

        val textReq = MtaSendRequest("-1", "id", "name", "文字.txt", 1, 12, "text/plain", catShareText = "你好世界")
        assertEquals("你好世界", MtaSendRequest.parse(MtaWsMessage.parse(
            MtaWsMessage.sendRequestAction(8, textReq).serialize(),
        )!!.payload!!).catShareText)

        val seq = MtaFrameSeq(9998)
        assertEquals(9998, seq.next())
        assertEquals(9999, seq.next())
        assertEquals(1, seq.next())
    }

    @Test
    fun taskIdMatchesJavaRandom() {
        for (seed in longArrayOf(1700000000000L, 1798218891593L, -1L, 0L)) {
            assertEquals(Random(seed).nextLong().toString(), Mta.newTaskId(seed))
        }
        // May be negative; must stay a decimal string.
        val id = Mta.newTaskId(1798218891593L)
        assertTrue(id.toLongOrNull() != null)
    }

    @Test
    fun zipPackAndUnpack() {
        val big = ByteArray(200_000) { (it * 31 % 251).toByte() }
        val empty = ByteArray(0)
        val zip = MtaZip.packInMemory(
            listOf(
                "dir/a.bin" to big,
                "empty.txt" to empty,
                "b.txt" to "hello".toByteArray(),
            ),
        )
        assertTrue(zip.size > big.size)
        val names = ArrayList<String>()
        var total = 0L
        val extracted = MtaZip.unpack(ByteArrayInputStream(zip)) { baseName, input ->
            names.add(baseName)
            val data = input.readBytes()
            total += data.size
            when (baseName) {
                "a.bin" -> assertArrayEquals(big, data)
                "empty.txt" -> assertEquals(0, data.size)
                "b.txt" -> assertEquals("hello", String(data))
                else -> throw AssertionError("unexpected $baseName")
            }
            data.size.toLong()
        }
        assertEquals(listOf("a.bin", "empty.txt", "b.txt"), names)
        assertEquals(3, extracted.size)
        assertEquals(big.size + 5L, total)
        assertEquals(big.size + 5L, extracted.sumOf { it.bytes })
    }

    @Test
    fun base64RoundTrip() {
        for (length in 0..40) {
            val bytes = ByteArray(length) { (it * 7 + 3).toByte() }
            val encoded = MtaBase64.encode(bytes)
            assertArrayEquals(bytes, MtaBase64.decode(encoded))
        }
        assertEquals("aGVsbG8=", MtaBase64.encode("hello".toByteArray()))
        assertEquals("hello", String(MtaBase64.decode("aGVs bG8=")!!))
        assertEquals("dqo=", MtaBase64.encode(byteArrayOf(0x76, 0xaa.toByte())))
    }

    private fun tempIdentity(): Pair<LocalSendIdentity, File> {
        val dir = Files.createTempDirectory("mta-identity").toFile()
        dir.deleteOnExit()
        return LocalSendIdentity.loadOrCreate(dir) to dir
    }

    @Test
    fun loopbackFilesAndProgress() {
        val (identity, _) = tempIdentity()
        val aBytes = ByteArray(190_000) { (it * 17).toByte() }
        val bBytes = "MTA 互传联盟测试".toByteArray()
        val sources = listOf(
            MtaZip.Source("photo.jpg", aBytes.size.toLong(), MtaZlib.crc32(aBytes)) { ByteArrayInputStream(aBytes) },
            MtaZip.Source("note.txt", bBytes.size.toLong(), MtaZlib.crc32(bBytes)) { ByteArrayInputStream(bBytes) },
        )
        val sendProgress = AtomicLong()
        val server = MtaSendServer(
            identity = identity,
            sources = sources,
            senderId = "137898b99b2b4ee",
            senderName = "NekoShare",
            taskId = "-355403191669629663",
            mimeType = "application/octet-stream",
            onProgress = { sent, _ -> sendProgress.set(sent) },
        )
        val port = server.start()
        try {
            val outDir = Files.createTempDirectory("mta-recv").toFile().apply { deleteOnExit() }
            val receivedSizes = HashMap<String, Long>()
            val progress = AtomicLong()
            val client = MtaReceiveClient()
            val result = client.receive(
                host = "127.0.0.1",
                port = port,
                saveEntry = { baseName, input ->
                    val target = File(outDir, baseName)
                    target.outputStream().use { out -> input.copyTo(out) }
                    target.length().also { receivedSizes[baseName] = it }
                },
                onProgress = { got, _ -> progress.set(got) },
            )
            assertTrue(result.accepted)
            assertTrue(result.complete)
            assertEquals(2, result.files.size)
            assertEquals(aBytes.size.toLong(), receivedSizes["photo.jpg"])
            assertEquals(bBytes.size.toLong(), receivedSizes["note.txt"])
            assertArrayEquals(aBytes, File(outDir, "photo.jpg").readBytes())
            assertEquals("MTA 互传联盟测试", File(outDir, "note.txt").readText())

            val sendResult = server.awaitResult(10_000)
            assertEquals(MtaSendServer.Kind.SUCCESS, sendResult.kind)
            assertTrue(sendProgress.get() > 0L)
            assertTrue(progress.get() > 0L)
        } finally {
            server.close()
        }
    }

    @Test
    fun loopbackTextShare() {
        val (identity, _) = tempIdentity()
        val text = "互传联盟剪贴板文本"
        val bytes = text.toByteArray()
        val server = MtaSendServer(
            identity = identity,
            sources = listOf(
                MtaZip.Source("NekoShare.txt", bytes.size.toLong(), MtaZlib.crc32(bytes)) { ByteArrayInputStream(bytes) },
            ),
            senderId = "137898b99b2b4ee",
            senderName = "NekoShare",
            text = text,
            mimeType = "text/plain",
        )
        val port = server.start()
        try {
            val gotText = StringBuilder()
            val result = MtaReceiveClient().receive(
                host = "127.0.0.1",
                port = port,
                saveEntry = { _, input -> input.readBytes().size.toLong() },
                textSink = { gotText.append(it) },
            )
            assertTrue(result.accepted)
            assertTrue(result.complete)
            assertEquals(text, result.text)
            assertEquals(text, gotText.toString())
            assertEquals(MtaSendServer.Kind.SUCCESS, server.awaitResult(10_000).kind)
        } finally {
            server.close()
        }
    }

    @Test
    fun loopbackRejected() {
        val (identity, _) = tempIdentity()
        val bytes = ByteArray(2048) { it.toByte() }
        val server = MtaSendServer(
            identity = identity,
            sources = listOf(
                MtaZip.Source("a.bin", bytes.size.toLong(), MtaZlib.crc32(bytes)) { ByteArrayInputStream(bytes) },
            ),
            senderId = "sender",
            senderName = "NekoShare",
        )
        val port = server.start()
        try {
            val result = MtaReceiveClient().receive(
                host = "127.0.0.1",
                port = port,
                acceptRequest = { false },
                saveEntry = { _, input -> input.readBytes().size.toLong() },
            )
            assertFalse(result.accepted)
            val sendResult = server.awaitResult(10_000)
            assertEquals(MtaSendServer.Kind.REJECTED, sendResult.kind)
            assertEquals(Mta.REASON_USER_REFUSE, sendResult.reason)
        } finally {
            server.close()
        }
    }
}
