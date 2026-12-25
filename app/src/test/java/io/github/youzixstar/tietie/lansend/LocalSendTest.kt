package io.github.youzixstar.tietie.lansend

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.cert.X509Certificate
import java.util.Collections
import javax.security.auth.x500.X500Principal

class LocalSendTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------------ protocol JSON

    @Test
    fun announcementUsesLocalSendCamelCaseFields() {
        val info = LocalSendDeviceInfo(
            alias = "贴贴",
            deviceModel = "Pixel",
            deviceType = "mobile",
            fingerprint = "ABCDEF",
            port = 53317,
            protocol = "http",
            announce = true,
        )
        val json = LocalSendJson.encodeToString(LocalSendDeviceInfo.serializer(), info.copy(announce = true))
        assertTrue(json.contains("\"alias\":\"贴贴\""))
        assertTrue(json.contains("\"version\":\"2.2\""))
        assertTrue(json.contains("\"deviceModel\":\"Pixel\""))
        assertTrue(json.contains("\"deviceType\":\"mobile\""))
        assertTrue(json.contains("\"fingerprint\":\"ABCDEF\""))
        assertTrue(json.contains("\"port\":53317"))
        assertTrue(json.contains("\"protocol\":\"http\""))
        assertTrue(json.contains("\"download\":false"))
        assertTrue(json.contains("\"announce\":true"))

        // A register body never carries the announce flag.
        val register = LocalSendJson.encodeToString(LocalSendDeviceInfo.serializer(), info.copy(announce = null))
        assertFalse(register.contains("announce"))
    }

    @Test
    fun decodesOfficialAnnouncementWithUnknownFieldsAndDefaults() {
        val json = """
            {"alias":"Tien","version":"2.2","deviceModel":"Samsung","deviceType":"desktop",
             "fingerprint":"0123456789abcdef","port":53317,"protocol":"https","download":true,
             "announce":true,"extraField":"ignored"}
        """.trimIndent()
        val info = LocalSendJson.decodeFromString(LocalSendDeviceInfo.serializer(), json)
        assertEquals("Tien", info.alias)
        assertEquals("desktop", info.deviceType)
        assertTrue(info.usesHttps)
        assertEquals(true, info.download)
        assertEquals(true, info.announce)

        // Register responses omit port/protocol; defaults must fill them in.
        val response = LocalSendJson.decodeFromString(
            LocalSendDeviceInfo.serializer(),
            """{"alias":"Tien","version":"2.2","fingerprint":"abc"}""",
        )
        assertEquals(LS_DEFAULT_PORT, response.port)
        assertEquals("http", response.protocol)
        assertFalse(response.usesHttps)
    }

    @Test
    fun prepareUploadRequestEncodesFilesAsObject() {
        val request = PrepareUploadRequest(
            info = LocalSendDeviceInfo(alias = "sender", fingerprint = "fp"),
            files = mapOf(
                "f1" to FileMeta(
                    id = "f1",
                    fileName = "photo.jpg",
                    size = 1234L,
                    fileType = "image/jpeg",
                    sha256 = "aa",
                    metadata = FileMetadata(modified = "2024-01-01T00:00:00Z"),
                ),
            ),
        )
        val json = LocalSendJson.encodeToString(PrepareUploadRequest.serializer(), request)
        assertTrue(json.contains("\"files\":{\"f1\":{"))
        assertTrue(json.contains("\"fileName\":\"photo.jpg\""))
        assertTrue(json.contains("\"size\":1234"))
        assertTrue(json.contains("\"fileType\":\"image/jpeg\""))
        assertTrue(json.contains("\"modified\":\"2024-01-01T00:00:00Z\""))
        assertFalse(json.contains("\"preview\":null"))

        val response = LocalSendJson.decodeFromString(
            PrepareUploadResponse.serializer(),
            """{"sessionId":"s1","files":{"f1":"tok-1"}}""",
        )
        assertEquals("s1", response.sessionId)
        assertEquals("tok-1", response.files["f1"])
    }

    @Test
    fun recognizesTextMessages() {
        val text = "你好，LocalSend"
        val message = FileMeta(
            id = "m",
            fileName = "msg.txt",
            size = text.toByteArray(Charsets.UTF_8).size.toLong(),
            fileType = "text/plain",
            preview = text,
        )
        assertEquals(message, isMessageRequest(listOf(message)))

        assertNull(isMessageRequest(listOf(message, message.copy(id = "m2"))))
        assertNull(isMessageRequest(listOf(message.copy(preview = null))))
        assertNull(isMessageRequest(listOf(message.copy(fileType = "application/octet-stream"))))
        assertNull(isMessageRequest(listOf(message.copy(size = LS_MAX_MESSAGE_BYTES + 1L))))
        val bigPreview = "a".repeat(LS_MAX_MESSAGE_BYTES + 1)
        assertNull(
            isMessageRequest(
                listOf(message.copy(size = bigPreview.length.toLong(), preview = bigPreview)),
            ),
        )
    }

    // ------------------------------------------------------------------ identity

    @Test
    fun identityIsASelfSignedCertificateThatPersists() {
        val identity = LocalSendIdentity.generate()
        assertTrue(identity.fingerprint.matches(Regex("[0-9A-F]{64}")))
        assertEquals(identity.fingerprint, sha256Hex(identity.certDer))
        assertEquals("CN=LocalSend User", identity.certificate.subjectX500Principal.getName(X500Principal.RFC2253))
        assertEquals("SHA256withRSA", identity.certificate.sigAlgName)
        assertEquals("RSA", identity.publicKey.algorithm)
        // Self-signed and currently valid, as LocalSend's verifier requires.
        identity.certificate.verify(identity.certificate.publicKey)
        identity.certificate.checkValidity()
        assertTrue(identity.certificate.subjectX500Principal == identity.certificate.issuerX500Principal)
        assertTrue(identity.privateKey.encoded.isNotEmpty())

        // Persisted and reloaded: same fingerprint, matching key pair.
        val dir = tmp.newFolder("lansend")
        assertTrue(identity.save(dir))
        val reloaded = LocalSendIdentity.loadOrCreate(dir)
        assertNotNull(reloaded)
        assertEquals(identity.fingerprint, reloaded.fingerprint)
        assertEquals(identity.privateKey.encoded.toList(), reloaded.privateKey.encoded.toList())
        assertArrayEquals(identity.certDer, reloaded.certDer)

        // A fresh identity differs.
        assertNotEquals(identity.fingerprint, LocalSendIdentity.generate().fingerprint)

        // A corrupt pair (cert without matching key) is rejected so a new one is made.
        val other = LocalSendIdentity.generate()
        File(dir, "lansend-key.der").writeBytes(other.keyDer)
        val repaired = LocalSendIdentity.load(dir)
        assertNull(repaired)
    }

    @Test
    fun certificateParsesWithStandardJca() {
        val identity = LocalSendIdentity.generate()
        val factory = java.security.cert.CertificateFactory.getInstance("X.509")
        val cert = factory.generateCertificate(ByteArrayInputStream(identity.certDer)) as X509Certificate
        assertEquals(identity.fingerprint, sha256Hex(cert.encoded))
        assertTrue(LocalSendTls.isCertFingerprint(identity.fingerprint.lowercase()))
        assertTrue(LocalSendTls.isCertFingerprint(identity.fingerprint))
        assertFalse(LocalSendTls.isCertFingerprint("abc"))
        assertFalse(LocalSendTls.isCertFingerprint(null))
    }

    // ------------------------------------------------------------------ server

    private class RecordingListener(
        val info: LocalSendDeviceInfo,
        val saveDir: File,
        val share: LinkShareProvider? = null,
    ) : LocalSendServerListener {
        override fun linkShareProvider(): LinkShareProvider? = share

        @Volatile
        var receiving = true

        val messages = Collections.synchronizedList(ArrayList<String>())
        val registered = Collections.synchronizedList(ArrayList<LocalSendDeviceInfo>())
        val received = Collections.synchronizedList(ArrayList<Pair<FileMeta, ByteArray>>())
        val finished = Collections.synchronizedList(ArrayList<String>())
        val cancelled = Collections.synchronizedList(ArrayList<String>())
        val failed = Collections.synchronizedList(ArrayList<String>())
        val progress = Collections.synchronizedList(ArrayList<Long>())

        override fun localInfo(): LocalSendDeviceInfo = info

        override fun isReceiving(): Boolean = receiving

        override fun onDeviceRegistered(ip: String, info: LocalSendDeviceInfo) {
            registered.add(info)
        }

        override fun onMessageReceived(ip: String, info: LocalSendDeviceInfo, text: String, files: List<FileMeta>): Boolean {
            if (!receiving) return false
            messages.add(text)
            return true
        }

        override fun onSessionStarted(sessionId: String, ip: String, info: LocalSendDeviceInfo, files: List<FileMeta>) = Unit

        override fun onFileProgress(sessionId: String, fileId: String, bytes: Long) {
            progress.add(bytes)
        }

        override fun onFileReceived(sessionId: String, file: FileMeta, tempFile: File): Boolean {
            received.add(file to tempFile.readBytes())
            return true
        }

        override fun onFileFailed(sessionId: String, fileId: String, reason: String) {
            failed.add(fileId)
        }

        override fun onSessionFinished(sessionId: String) {
            finished.add(sessionId)
        }

        override fun onSessionCancelled(sessionId: String) {
            cancelled.add(sessionId)
        }
    }

    private data class Resp(val code: Int, val body: String)

    private fun http(method: String, url: String, body: ByteArray? = null, contentType: String? = null): Resp {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 3000
        connection.readTimeout = 5000
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType ?: "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return Resp(code, text)
        } finally {
            connection.disconnect()
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun startServer(
        listener: RecordingListener,
        tlsIdentity: LocalSendIdentity? = null,
    ): Pair<LocalSendServer, Int> {
        val server = LocalSendServer(tmp.newFolder("lansend_tmp"), listener)
        return server to server.start(freePort(), tlsIdentity = tlsIdentity)
    }

    /** Uploads [payload] with Transfer-Encoding: chunked, like LocalSend's streaming client. */
    private fun chunkedUpload(port: Int, path: String, payload: ByteArray, chunkSize: Int): Int {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            out.write(
                ("POST $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                    "Content-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
            )
            var offset = 0
            while (offset < payload.size) {
                val n = minOf(chunkSize, payload.size - offset)
                out.write(Integer.toHexString(n).toByteArray(Charsets.US_ASCII))
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.write(payload, offset, n)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                offset += n
            }
            out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
            val status = reader.readLine() ?: return -1
            while (reader.readLine() != null) {
                // drain so the server finishes the response cleanly
            }
            return status.split(" ")[1].toInt()
        }
    }

    @Test
    fun serverAnswersRegisterInfoAndTextMessages() {
        val receiver = LocalSendDeviceInfo(alias = "receiver", deviceModel = "Pixel", fingerprint = "RECEIVER")
        val listener = RecordingListener(receiver, tmp.newFolder("saved"))
        val (server, port) = startServer(listener)
        try {
            val base = "http://127.0.0.1:$port/api/localsend/v2"
            val sender = LocalSendDeviceInfo(alias = "sender", fingerprint = "SENDER")
            val register = http("POST", "$base/register", LocalSendJson.encodeToString(LocalSendDeviceInfo.serializer(), sender).toByteArray())
            assertEquals(200, register.code)
            val info = LocalSendJson.decodeFromString(LocalSendDeviceInfo.serializer(), register.body)
            assertEquals("receiver", info.alias)
            assertEquals("Pixel", info.deviceModel)
            assertEquals(1, listener.registered.size)
            assertEquals("sender", listener.registered[0].alias)

            val infoResp = http("GET", "$base/info")
            assertEquals(200, infoResp.code)
            assertEquals("receiver", LocalSendJson.decodeFromString(LocalSendDeviceInfo.serializer(), infoResp.body).alias)
            assertEquals(404, http("GET", "$base/nothing").code)

            // A text message is accepted without a session and answered with 204.
            val text = "来自 LocalSend 的消息"
            val message = FileMeta(
                id = "m1",
                fileName = "msg.txt",
                size = text.toByteArray(Charsets.UTF_8).size.toLong(),
                fileType = "text/plain",
                preview = text,
            )
            val prepare = LocalSendJson.encodeToString(PrepareUploadRequest.serializer(), PrepareUploadRequest(sender, mapOf("m1" to message)))
            val messageResp = http("POST", "$base/prepare-upload", prepare.toByteArray())
            assertEquals(204, messageResp.code)
            assertEquals("", messageResp.body)
            assertEquals(listOf(text), listener.messages.toList())

            // Rejected while not receiving.
            listener.receiving = false
            val rejected = http("POST", "$base/prepare-upload", prepare.toByteArray())
            assertEquals(403, rejected.code)
            assertEquals(1, listener.messages.size)
            assertTrue(LocalSendJson.decodeFromString(ErrorResponse.serializer(), rejected.body).message != null)
        } finally {
            server.stop()
        }
    }

    @Test
    fun serverReceivesFilesWithContentLengthAndChunkedBodies() {
        val receiver = LocalSendDeviceInfo(alias = "receiver", fingerprint = "RECEIVER")
        val listener = RecordingListener(receiver, tmp.newFolder("saved"))
        val (server, port) = startServer(listener)
        try {
            val base = "http://127.0.0.1:$port/api/localsend/v2"
            val sender = LocalSendDeviceInfo(alias = "sender", fingerprint = "SENDER")
            val payload = ByteArray(150_000) { ((it * 37 + (it shr 8)) and 0xFF).toByte() }
            val meta = FileMeta(
                id = "f1",
                fileName = "a.bin",
                size = payload.size.toLong(),
                fileType = "application/octet-stream",
                sha256 = sha256Hex(payload).lowercase(),
            )
            fun prepare(body: Map<String, FileMeta>): PrepareUploadResponse {
                val request = LocalSendJson.encodeToString(PrepareUploadRequest.serializer(), PrepareUploadRequest(sender, body))
                val resp = http("POST", "$base/prepare-upload", request.toByteArray())
                assertEquals(200, resp.code)
                return LocalSendJson.decodeFromString(PrepareUploadResponse.serializer(), resp.body)
            }

            // Content-Length upload (our client).
            val first = prepare(mapOf("f1" to meta))
            assertTrue(first.files["f1"]!!.isNotEmpty())
            val upload = http(
                "POST",
                "$base/upload?sessionId=${first.sessionId}&fileId=f1&token=${first.files["f1"]}",
                payload,
                "application/octet-stream",
            )
            assertEquals(200, upload.code)
            assertEquals("", upload.body)
            assertEquals(1, listener.received.size)
            assertArrayEquals(payload, listener.received[0].second)
            assertEquals("a.bin", listener.received[0].first.fileName)
            assertEquals(payload.size.toLong(), listener.progress.last())
            assertEquals(listOf(first.sessionId), listener.finished.toList())

            // Chunked upload (LocalSend's client), split across several chunks.
            val second = prepare(mapOf("f2" to meta.copy(id = "f2", fileName = "b.bin")))
            val code = chunkedUpload(
                port,
                "/api/localsend/v2/upload?sessionId=${second.sessionId}&fileId=f2&token=${second.files["f2"]}",
                payload,
                64 * 1024,
            )
            assertEquals(200, code)
            assertEquals(2, listener.received.size)
            assertArrayEquals(payload, listener.received[1].second)
            assertTrue(listener.cancelled.isEmpty())

            // Checksum mismatch is refused with 422 and marks the file failed.
            val bad = prepare(mapOf("f3" to meta.copy(id = "f3", sha256 = "00".repeat(32))))
            val mismatch = http(
                "POST",
                "$base/upload?sessionId=${bad.sessionId}&fileId=f3&token=${bad.files["f3"]}",
                payload,
                "application/octet-stream",
            )
            assertEquals(422, mismatch.code)
            assertEquals(2, listener.received.size)
            assertEquals(listOf("f3"), listener.failed.toList())

            // A wrong token is refused with 403.
            val wrong = prepare(mapOf("f4" to meta.copy(id = "f4")))
            assertEquals(
                403,
                http(
                    "POST",
                    "$base/upload?sessionId=${wrong.sessionId}&fileId=f4&token=wrong",
                    payload,
                    "application/octet-stream",
                ).code,
            )

            // Cancel closes the session and reports it.
            assertEquals(200, http("POST", "$base/cancel?sessionId=${wrong.sessionId}").code)
            assertEquals(listOf(wrong.sessionId), listener.cancelled.toList())
        } finally {
            server.stop()
        }
    }

    @Test
    fun serverRefusesSecondSessionWhileOneIsActive() {
        val receiver = LocalSendDeviceInfo(alias = "receiver", fingerprint = "RECEIVER")
        val listener = RecordingListener(receiver, tmp.newFolder("saved"))
        val (server, port) = startServer(listener)
        try {
            val base = "http://127.0.0.1:$port/api/localsend/v2"
            val sender = LocalSendDeviceInfo(alias = "sender", fingerprint = "SENDER")
            val request = LocalSendJson.encodeToString(
                PrepareUploadRequest.serializer(),
                PrepareUploadRequest(
                    sender,
                    mapOf("f1" to FileMeta(id = "f1", fileName = "a.bin", size = 1L, fileType = "application/octet-stream")),
                ),
            ).toByteArray()
            assertEquals(200, http("POST", "$base/prepare-upload", request).code)
            assertEquals(409, http("POST", "$base/prepare-upload", request).code)
            // Empty file lists are a bad request.
            assertEquals(400, http("POST", "$base/prepare-upload", "not json".toByteArray()).code)
            assertEquals(
                400,
                http(
                    "POST",
                    "$base/prepare-upload",
                    LocalSendJson.encodeToString(PrepareUploadRequest.serializer(), PrepareUploadRequest(sender, emptyMap())).toByteArray(),
                ).code,
            )
        } finally {
            server.stop()
        }
    }

    // ------------------------------------------------------------------ client ↔ server loopback

    @Test
    fun clientTalksToOurServerEndToEnd() {
        val receiver = LocalSendDeviceInfo(alias = "receiver", fingerprint = "RECEIVER")
        val listener = RecordingListener(receiver, tmp.newFolder("saved"))
        val (server, port) = startServer(listener)
        try {
            val client = LocalSendClient(LocalSendIdentity.generate())
            val target = LocalSendTarget("127.0.0.1", port, "http")
            val me = LocalSendDeviceInfo(alias = "sender", fingerprint = "SENDER")

            val registered = client.register(target, me)
            assertNotNull(registered)
            assertEquals("receiver", registered!!.alias)

            val payload = ByteArray(300_000) { (it % 251).toByte() }
            val meta = FileMeta(
                id = "f1",
                fileName = "photo.jpg",
                size = payload.size.toLong(),
                fileType = "image/jpeg",
                sha256 = sha256Hex(payload),
            )
            val prepared = client.prepareUpload(target, PrepareUploadRequest(me, mapOf("f1" to meta)), null) {}
            assertTrue(prepared is PrepareResult.Accepted)
            val token = (prepared as PrepareResult.Accepted).files["f1"]
            assertNotNull(token)
            val progress = ArrayList<Long>()
            val result = client.upload(
                target,
                prepared.sessionId,
                "f1",
                token!!,
                payload.size.toLong(),
                { ByteArrayInputStream(payload) },
                { progress.add(it) },
                { false },
                {},
            )
            assertEquals(UploadResult.Done, result)
            assertEquals(payload.size.toLong(), progress.last())
            assertEquals(1, listener.received.size)
            assertArrayEquals(payload, listener.received[0].second)

            // Text messages are delivered inline and answered with 204.
            val text = "贴贴 ↔ LocalSend"
            val message = FileMeta(
                id = "m",
                fileName = "msg.txt",
                size = text.toByteArray(Charsets.UTF_8).size.toLong(),
                fileType = "text/plain",
                preview = text,
            )
            val messageResult = client.prepareUpload(target, PrepareUploadRequest(me, mapOf("m" to message)), null) {}
            assertEquals(PrepareResult.NoContent, messageResult)
            assertEquals(listOf(text), listener.messages.toList())

            // Cancelling mid-upload surfaces as Cancelled rather than a failure.
            val second = client.prepareUpload(
                target,
                PrepareUploadRequest(me, mapOf("f2" to meta.copy(id = "f2", sha256 = null))),
                null,
            ) {}
            assertTrue(second is PrepareResult.Accepted)
            val cancelled = client.upload(
                target,
                (second as PrepareResult.Accepted).sessionId,
                "f2",
                second.files["f2"]!!,
                payload.size.toLong(),
                { ByteArrayInputStream(payload) },
                {},
                { true },
                {},
            )
            assertEquals(UploadResult.Cancelled, cancelled)
            // An aborted upload leaves the session on the receiver; the sender
            // cancels it so the next prepare-upload is not refused with 409.
            assertEquals(409, run {
                val again = client.prepareUpload(target, PrepareUploadRequest(me, mapOf("f9" to meta.copy(id = "f9"))), null) {}
                (again as PrepareResult.Failed).code
            })
            client.cancel(target, second.sessionId)
            assertEquals(listOf(second.sessionId), listener.cancelled.toList())

            // A size that does not match the declared one fails.
            val third = client.prepareUpload(
                target,
                PrepareUploadRequest(me, mapOf("f3" to meta.copy(id = "f3", sha256 = null, size = payload.size + 1L))),
                null,
            ) {}
            // A local stream shorter than the declared size is refused before completion.
            val thirdAccepted = third as PrepareResult.Accepted
            assertThrows(java.io.IOException::class.java) {
                client.upload(
                    target,
                    thirdAccepted.sessionId,
                    "f3",
                    thirdAccepted.files["f3"]!!,
                    payload.size + 1L,
                    { ByteArrayInputStream(payload) },
                    {},
                    { false },
                    {},
                )
            }
            client.cancel(target, thirdAccepted.sessionId)
        } finally {
            server.stop()
        }
    }

    @Test
    fun clientSurfacesUnreachablePeersAsExceptions() {
        val client = LocalSendClient(LocalSendIdentity.generate())
        val target = LocalSendTarget("127.0.0.1", freePort(), "http")
        val me = LocalSendDeviceInfo(alias = "sender", fingerprint = "SENDER")
        // Connection failures propagate so the manager can report "连接失败".
        assertThrows(java.io.IOException::class.java) {
            client.register(target, me)
        }
        assertThrows(java.io.IOException::class.java) {
            client.prepareUpload(
                target,
                PrepareUploadRequest(
                    me,
                    mapOf("f" to FileMeta(id = "f", fileName = "a", size = 1L, fileType = "text/plain")),
                ),
                null,
            ) {}
        }
    }

    // ------------------------------------------------------------------ manual address / hashtag

    @Test
    fun manualAddressResolvesIpPortAndHashtag() {
        val prefixes = listOf("192.168.1", "10.0.0")
        assertEquals(
            listOf(
                ManualAddressCandidate("10.0.0.23", LS_DEFAULT_PORT),
                ManualAddressCandidate("192.168.1.23", LS_DEFAULT_PORT),
            ).sortedBy { it.host },
            resolveManualCandidates("#23", prefixes).sortedBy { it.host },
        )
        assertEquals(
            listOf(ManualAddressCandidate("192.168.1.7", 53317, "https")),
            resolveManualCandidates("https://192.168.1.7:53317/", prefixes),
        )
        assertEquals(
            listOf(ManualAddressCandidate("192.168.1.7", 1234, null)),
            resolveManualCandidates(" 192.168.1.7:1234 ", prefixes),
        )
        assertEquals(
            listOf(ManualAddressCandidate("fe80::1", 53317, null)),
            resolveManualCandidates("[fe80::1]:53317", prefixes),
        )
        assertTrue(resolveManualCandidates("", prefixes).isEmpty())
        assertTrue(resolveManualCandidates("#0", prefixes).isEmpty())
        assertTrue(resolveManualCandidates("not-an-ip", prefixes).isEmpty())
        assertTrue(resolveManualCandidates("192.168.1.7:99999", prefixes).isEmpty())
    }

    // ------------------------------------------------------------------ link share / reverse download

    private fun shareProvider(payload: ByteArray): LinkShareProvider = object : LinkShareProvider {
        private val meta = FileMeta(
            id = "s1",
            fileName = "shared.txt",
            size = payload.size.toLong(),
            fileType = "text/plain",
            sha256 = sha256Hex(payload),
        )

        override fun files(): Map<String, FileMeta> = mapOf("s1" to meta)

        override fun openFile(fileId: String): java.io.InputStream? =
            if (fileId == "s1") ByteArrayInputStream(payload) else null
    }

    @Test
    fun serverServesLinkShareBrowserPageAndDownload() {
        val payload = "来自链接分享的内容".toByteArray(Charsets.UTF_8)
        val listener = RecordingListener(
            LocalSendDeviceInfo(alias = "receiver", fingerprint = "RECEIVER"),
            tmp.newFolder("saved"),
            share = shareProvider(payload),
        )
        val (server, port) = startServer(listener)
        try {
            val page = http("GET", "http://127.0.0.1:$port/")
            assertEquals(200, page.code)
            assertTrue(page.body.contains("shared.txt"))
            assertTrue(page.body.contains("receiver"))

            val base = "http://127.0.0.1:$port/api/localsend/v2"
            val prepare = http("POST", "$base/prepare-download")
            assertEquals(200, prepare.code)
            val parsed = LocalSendJson.decodeFromString(PrepareDownloadResponse.serializer(), prepare.body)
            assertTrue(parsed.info.download)
            assertEquals("s1", parsed.files["s1"]?.id)
            assertEquals(parsed.sessionId, "127.0.0.1")

            val download = http("GET", "$base/download?sessionId=${parsed.sessionId}&fileId=s1")
            assertEquals(200, download.code)
            assertEquals(String(payload, Charsets.UTF_8), download.body)
            assertEquals(403, http("GET", "$base/download?sessionId=wrong&fileId=s1").code)
            assertEquals(403, http("GET", "$base/download?sessionId=${parsed.sessionId}&fileId=missing").code)
        } finally {
            server.stop()
        }
    }

    @Test
    fun clientDownloadsSharedFileAndVerifiesChecksum() {
        val payload = ByteArray(120_000) { (it % 239).toByte() }
        val listener = RecordingListener(
            LocalSendDeviceInfo(alias = "receiver", fingerprint = "RECEIVER"),
            tmp.newFolder("saved"),
            share = shareProvider(payload),
        )
        val (server, port) = startServer(listener)
        try {
            val client = LocalSendClient(LocalSendIdentity.generate())
            val target = LocalSendTarget("127.0.0.1", port, "http")
            val prepared = client.prepareDownload(target)
            assertTrue(prepared is PrepareDownloadResult.Ready)
            val ready = prepared as PrepareDownloadResult.Ready
            assertEquals("shared.txt", ready.files["s1"]?.fileName)

            val out = tmp.newFile("downloaded.bin")
            val progress = ArrayList<Long>()
            val result = client.download(
                target = target,
                sessionId = ready.sessionId,
                fileId = "s1",
                openSink = { out.outputStream() },
                onProgress = { progress.add(it) },
                isCancelled = { false },
                onConnection = {},
            )
            assertEquals(UploadResult.Done, result)
            assertArrayEquals(payload, out.readBytes())
            assertEquals(payload.size.toLong(), progress.last())
            assertEquals(ready.files["s1"]?.sha256, sha256OfStream(out.inputStream()))
        } finally {
            server.stop()
        }
    }

    // ------------------------------------------------------------------ HTTPS / mTLS server

    @Test
    fun serverAcceptsHttpsClientAndPinsFingerprint() {
        val identity = LocalSendIdentity.generate()
        val listener = RecordingListener(
            LocalSendDeviceInfo(alias = "receiver", fingerprint = identity.fingerprint),
            tmp.newFolder("saved"),
        )
        val (server, port) = startServer(listener, tlsIdentity = identity)
        try {
            val client = LocalSendClient(LocalSendIdentity.generate())
            val me = LocalSendDeviceInfo(alias = "sender", fingerprint = "SENDER")
            val ok = client.register(
                LocalSendTarget("127.0.0.1", port, "https", identity.fingerprint),
                me,
            )
            assertNotNull(ok)
            assertEquals("receiver", ok!!.alias)

            val wrongPin = LocalSendClient(LocalSendIdentity.generate())
            assertThrows(java.io.IOException::class.java) {
                wrongPin.register(
                    LocalSendTarget("127.0.0.1", port, "https", "00".repeat(32)),
                    me,
                )
            }
        } finally {
            server.stop()
        }
    }
}
