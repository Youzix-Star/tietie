package io.github.youzixstar.tietie.huaweishare

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One outgoing file entry in a Huawei Share compatible transfer. */
class HsOutgoingFile(
    val id: Int,
    val name: String,
    val relPath: String,
    val size: Long,
    val file: File,
)

private class HsPeerState {
    val cancelAcked = AtomicBoolean(false)
    val previewOk = AtomicBoolean(false)
    val peerPctBits = AtomicLong(Long.MAX_VALUE)
    val peerClosed = AtomicBoolean(false)
    val peerCancelled = AtomicBoolean(false)

    fun peerPct(): Float? {
        val bits = peerPctBits.get()
        return if (bits == Long.MAX_VALUE) null else java.lang.Float.intBitsToFloat(bits.toInt())
    }
}

/**
 * Sender side of the Huawei Share / HarmonyOS interconnection protocol.
 * It performs the opening handshake, user-confirm exchange, byte/file channel
 * negotiation and DFile batch transfer.
 */
class HuaweiShareSender(
    private val identity: HuaweiShareIdentity,
    private val displayName: String,
    private val peerIp: String,
    private val peerPort: Int,
    private val files: List<HsOutgoingFile>,
    private val log: (String) -> Unit = {},
    private val onStatus: (String) -> Unit = {},
    private val onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
) {
    @Volatile
    var cancelRequested: Boolean = false

    fun cancel() {
        cancelRequested = true
    }

    private fun cancelled(): Boolean = cancelRequested

    private val totalBytes: Long = files.sumOf { it.size }
    private var written: Long = 0
    private var lastProgressAt = 0L
    private var progressCallbackBytes = -1L

    private fun reportProgress(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressAt < 120L) return
        lastProgressAt = now
        if (progressCallbackBytes == written && !force) return
        progressCallbackBytes = written
        onProgress(minOf(written, totalBytes), totalBytes)
    }

    fun send(): Long {
        if (files.isEmpty()) throw HsException("没有可发送的文件")
        onStatus("正在连接对方设备…")
        val session = HsHandshake.connectSender(identity, displayName, peerIp, peerPort, log)
        val control = session.channel
        val key = session.key
        val deviceHash = session.deviceHash
        val local = session.localIp
        val peerKind = session.peerKind
        val isTablet = session.isTablet
        val apple = peerKind == HsPeerKind.APPLE
        val seq = AtomicLong(6L)

        try {
            val names = files.map { it.name }
            val offer = HsCodec.buildOffer(names, totalBytes, displayName, folders = 0, tablet = apple)
            control.transmit(HsCodec.sealEncryptedFrame(deviceHash, key, offer, 5))
            onStatus("已发出分享请求，等待对方确认…")

            var exchangeSent = false
            var metaSent = false
            var previewSentEarly = false
            var code3Sent = false
            var fileRequestSent = false
            var byteChannel: HsChannel? = null
            var byteKey: ByteArray? = null
            var fileKey: ByteArray? = null
            var p2pDropThread: Thread? = null
            var p2pListener: HsListener? = null

            val deadline = System.currentTimeMillis() + 120_000
            while (System.currentTimeMillis() < deadline) {
                if (cancelled()) {
                    sendSenderCancel(control, deviceHash, key, seq)
                    Thread.sleep(800)
                    throw HsCancelledException("已取消发送（对方尚未接收）")
                }
                val frame = control.tryReadFrame(200)
                if (frame == null) {
                    if (control.isClosed) {
                        if (control.closeReason == "eof") throw HsException("对方中断了连接")
                        throw HsException("连接已关闭")
                    }
                    continue
                }
                val module = HsCodec.frameModule(frame)
                if (module == HsCodec.MODULE_ENVELOPE) {
                    val body = try {
                        HsCodec.openChannelFrame(frame, key).second
                    } catch (_: Exception) {
                        continue
                    }
                    val fields = try { HsTlv.list(body) } catch (_: Exception) { continue }
                    for ((tag, value) in fields) {
                        when (tag) {
                            1L -> {
                                val cmds = try { HsTlv.list(value) } catch (_: Exception) { continue }
                                for ((_, cmd) in cmds) {
                                    when (String(cmd, Charsets.UTF_8)) {
                                        "user_reject", "receiverCancel" ->
                                            throw HsException("对方拒绝了本次分享")
                                        "user_confirm" -> {
                                            onStatus("对方已接受，正在建立数据通道…")
                                            if (!exchangeSent) {
                                                control.transmit(
                                                    HsCodec.sealEncryptedFrame(deviceHash, key, netInfoOffer(local), seq.getAndIncrement()),
                                                )
                                                control.transmit(
                                                    HsCodec.sealEncryptedFrame(deviceHash, key, logicalAddr(local), seq.getAndIncrement()),
                                                )
                                                exchangeSent = true
                                            }
                                            if (isTablet && !metaSent) {
                                                sendMeta(control, key, displayName, session.nodeId, seq, peerKind, null)
                                                metaSent = true
                                            }
                                        }
                                    }
                                }
                            }
                            4L -> control.transmit(
                                HsCodec.sealEncryptedFrame(deviceHash, key, netInfoReply(local), seq.getAndIncrement()),
                            )
                            10L -> control.transmit(
                                HsCodec.sealEncryptedFrame(deviceHash, key, logicalAddr(local), seq.getAndIncrement()),
                            )
                        }
                    }
                    continue
                }

                val parsed = try {
                    HsCodec.parseChannelFrame(frame, key)
                } catch (_: Exception) {
                    continue
                }
                val header = parsed.first
                val plain = parsed.second

                if (header.magic == HsCodec.PEER_META_FRAME) {
                    val obj = HsHandshake.jsonText(plain)
                    val name = obj?.get("DEVICE_NAME")?.let { runCatching { it.toString().trim('"') }.getOrNull() }.orEmpty()
                    val tid = obj?.get("DEVICE_TYPE_ID")?.let { runCatching { it.toString().toLong() }.getOrNull() } ?: 0L
                    if (name.isNotEmpty()) log("[对端设备] $name DEVICE_TYPE_ID=$tid")
                    if (isTablet) {
                        if (!metaSent) {
                            sendMeta(control, key, displayName, session.nodeId, seq, peerKind, header)
                            metaSent = true
                        }
                    } else {
                        sendMeta(control, key, displayName, session.nodeId, seq, peerKind, header)
                        metaSent = true
                    }
                    continue
                }

                if (header.magic == HsCodec.PEER_META_ACK_FRAME && !code3Sent) {
                    val localPort: Int
                    try {
                        val listener = HsListener.bind(local, 0)
                        p2pListener = listener
                        localPort = listener.port
                        p2pDropThread = Thread({
                            val end = System.currentTimeMillis() + 180_000
                            while (System.currentTimeMillis() < end && !Thread.currentThread().isInterrupted) {
                                val c = listener.tryAccept()
                                if (c != null) c.close()
                            }
                            listener.close()
                        }, "hs-p2p-drop").apply { isDaemon = true; start() }
                    } catch (e: Exception) {
                        log("预留 P2P 端口失败：${e.message}")
                        continue
                    }
                    val payload = "{\"CODE\":3,\"P2P_IP\":\"$local\",\"P2P_PORT\":$localPort,\"PROTOCOL_TYPE\":4}"
                        .toByteArray(Charsets.UTF_8) + byteArrayOf(0)
                    control.transmit(
                        HsCodec.sealChannelFrame(
                            key,
                            HsChannelHeader(HsCodec.CHANNEL_BYTES, 16, randomSeq(), 0, 0),
                            payload,
                            seq.getAndIncrement(),
                        ),
                    )
                    code3Sent = true
                    continue
                }

                val obj = HsHandshake.jsonText(plain) ?: continue
                val type = header.magic
                if (type == HsCodec.CHANNEL_BYTES && header.sub == 16 && header.flags == 1) {
                    val ip = jsonString(obj, "P2P_IP")
                    val port = jsonInt(obj, "P2P_PORT") ?: 0
                    if (!HsCodec.isPrivateIpv4(ip) || port == 0) throw HsException("字节通道地址非法")
                    val chan = HsChannel.connect(ip, port, 8000)
                    val bkey = HsCrypto.randomBytes(32)
                    chan.transmit(byteHandshake(session, bkey, peerKind, apple))
                    val rawAck = chan.readFrame(8000)
                    val wrapped = HsCodec.encodeFrame(HsCodec.MODULE_CHANNEL, 0, 0, rawAck, lenient = true)
                    val ackParsed = HsCodec.parseChannelFrame(wrapped, key)
                    val ackHeader = ackParsed.first
                    val ackJson = HsHandshake.jsonText(ackParsed.second)
                    if (ackHeader.sub != 6 || (ackHeader.flags != 0x95 && ackHeader.flags != 0x91) ||
                        jsonInt(ackJson, "CODE") != 1
                    ) {
                        throw HsException("字节通道握手被拒绝（flags=0x%02X）".format(ackHeader.flags))
                    }
                    if (ackJson?.containsKey("ERR_CODE") == true) {
                        throw HsException("字节通道返回错误")
                    }
                    log("预览通道已建立")
                    if (isTablet && !previewSentEarly) {
                        val body = buildPreviewPayload(files)
                        val inner = HsCodec.sealEncryptedEnvelopePayload(deviceHash, key, body)
                        chan.transmit(HsCodec.sealBytesFrame(bkey, inner, 0))
                        previewSentEarly = true
                    }
                    byteChannel = chan
                    byteKey = bkey

                    val fkey = HsCrypto.randomBytes(32)
                    val payload = fileChannelRequest(session, fkey, peerKind, apple) + byteArrayOf(0)
                    control.transmit(
                        HsCodec.sealChannelFrame(
                            key,
                            HsChannelHeader(HsCodec.CHANNEL_BYTES, 17, randomSeq(), 0, 0),
                            payload,
                            seq.getAndIncrement(),
                        ),
                    )
                    fileKey = fkey
                    fileRequestSent = true
                    continue
                }

                if (type == HsCodec.CHANNEL_BYTES && header.sub == 17 && header.flags == 1 && fileRequestSent) {
                    val ip = jsonString(obj, "MY_IP")
                    val port = jsonInt(obj, "P2P_PORT") ?: 0
                    if (!HsCodec.isPrivateIpv4(ip) || port == 0) throw HsException("文件通道应答不可用")
                    val fkey = fileKey ?: throw HsException("文件通道密钥丢失")
                    val bchan = byteChannel ?: throw HsException("字节通道未建立")
                    val bkey = byteKey ?: throw HsException("字节通道密钥丢失")

                    val fchan = HsChannel.connect(ip, port, 8000)
                    try {
                        onStatus("正在建立文件通道…")
                        val chunk = HsCodec.DFILE_MAX_CONTENT
                        val frameSize = minOf(chunk + 50, 65535)
                        val profile = if (apple) HsSettingsProfile.phoneExact(frameSize) else HsSettingsProfile.senderBaseline(1472, frameSize)
                        log("分块: $chunk B（帧长 $frameSize）")
                        fchan.transmit(profile.encode())
                        val reply = readDfileWithin(fchan, 10_000) ?: throw HsException("对端未回应 DFile settings")
                        val (replyHeader, replyPayload) = HsCodec.parseDfilePacket(reply)
                        if (replyHeader.kind != 8) throw HsException("DFile settings 应答异常 kind=${replyHeader.kind}")
                        if (replyPayload.size < 100 || HsCodec.be16(replyPayload, 2) != 2) {
                            throw HsException("对端 DFile settings 档位不兼容")
                        }
                        if (!apple && (HsCodec.be32(replyPayload, 96) and 1) == 0) {
                            throw HsException("对端 DFile 能力不支持加密传输")
                        }
                        val cipher = HsCodec.negotiateCipher(HsCodec.settingsCipherCaps(replyPayload), apple)
                        log("密码协商：${HsCodec.settingsCipherCaps(replyPayload)?.let { "0x%X".format(it) } ?: "未声明"} → $cipher")

                        val state = HsPeerState()
                        val stop = AtomicBoolean(false)
                        val controlWatcher = startControlWatcher(
                            control, key, deviceHash, local, seq, state, stop,
                        )

                        try {
                            waitPreview(
                                bchan, bkey, key, deviceHash, files,
                                sendFrame = !previewSentEarly,
                                timeoutMs = if (isTablet) 800 else 15_000,
                                strict = !isTablet,
                                state = state,
                                cancelled = { cancelled() },
                            )
                            if (cancelled()) throw HsCancelledException("你取消了发送")

                            val byteWatcher = startByteWatcher(bchan, bkey, key, state, stop)
                            try {
                                onStatus("正在传输文件…")
                                var groupNo = 0
                                val groups = files.chunked(100)
                                for (group in groups) {
                                    if (groupNo > 0) {
                                        Thread.sleep(500)
                                    }
                                    groupNo++
                                    val reindexed = group.mapIndexed { i, f ->
                                        HsOutgoingFile(i + 1, f.name, f.relPath, f.size, f.file)
                                    }
                                    sendBatch(
                                        fchan, fkey, cipher, apple, groupNo, reindexed,
                                        state, { cancelled() },
                                    )
                                }
                                val peerAt100 = (state.peerPct() ?: 0f) >= 100f
                                fchan.gracefulClose(1200)
                                val waitMs = when {
                                    peerAt100 -> 0L
                                    isTablet -> 1500L
                                    else -> 15_000L
                                }
                                val waitEnd = System.currentTimeMillis() + waitMs
                                while (System.currentTimeMillis() < waitEnd && !state.peerClosed.get()) {
                                    if ((state.peerPct() ?: 0f) >= 100f) break
                                    Thread.sleep(20)
                                }
                                reportProgress(force = true)
                                return written
                            } finally {
                                stop.set(true)
                                runCatching { byteWatcher.join(600) }
                            }
                        } finally {
                            stop.set(true)
                            runCatching { controlWatcher.join(1200) }
                            runCatching { fchan.close() }
                            runCatching { bchan.close() }
                            runCatching { p2pListener?.close() }
                            p2pDropThread?.interrupt()
                        }
                    } catch (e: Exception) {
                        runCatching { fchan.close() }
                        throw e
                    }
                }
            }
            throw HsException(if (!code3Sent) "等待手机准备通道超时（对方可能未点接受）" else "通道协商超时")
        } catch (e: HsCancelledException) {
            throw e
        } catch (e: HsException) {
            throw e
        } catch (e: Exception) {
            throw HsException(e.message ?: "发送失败")
        } finally {
            runCatching { control.gracefulClose(300) }
        }
    }

    private fun randomSeq(): Long {
        val bytes = HsCrypto.randomBytes(8)
        return HsCodec.le64(bytes, 0)
    }

    private fun jsonString(obj: kotlinx.serialization.json.JsonObject?, key: String): String =
        runCatching { obj?.get(key)?.toString()?.trim('"') ?: "" }.getOrDefault("")

    private fun jsonInt(obj: kotlinx.serialization.json.JsonObject?, key: String): Int? =
        runCatching { obj?.get(key)?.toString()?.trim('"')?.toIntOrNull() }.getOrNull()

    private fun readDfileWithin(channel: HsChannel, timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val p = channel.tryReadDfile(100)
            if (p != null) return p
            if (channel.isClosed) return null
        }
        return null
    }

    private fun netInfoOffer(local: String): ByteArray {
        val fields = HsTlv.encode(1, "") + HsTlv.encode(2, "") + HsTlv.encode(3, "") + HsTlv.encode(4, local)
        return HsTlv.encode(4, fields)
    }

    private fun netInfoReply(local: String): ByteArray {
        val fields = HsTlv.encode(1, "") + HsTlv.encode(2, "") + HsTlv.encode(3, "true") + HsTlv.encode(4, local)
        return HsTlv.encode(5, fields)
    }

    private fun logicalAddr(local: String): ByteArray = HsTlv.encode(10, HsTlv.encode(1, local))

    private fun sendMeta(
        channel: HsChannel,
        key: ByteArray,
        displayName: String,
        nodeId: String,
        seq: AtomicLong,
        peerKind: HsPeerKind,
        peerHeader: HsChannelHeader?,
    ) {
        val innerSeq = if (peerKind == HsPeerKind.HARMONY && peerHeader != null) peerHeader.sequence else randomSeq()
        val infoHeader = if (peerKind == HsPeerKind.HARMONY && peerHeader != null) {
            peerHeader
        } else {
            HsChannelHeader(HsCodec.PEER_META_FRAME, 5, innerSeq, 0, 0)
        }
        val token = "0".repeat(63) + "1"
        val info = if (peerKind == HsPeerKind.APPLE) {
            "{\"DEVICE_NAME\":${HsDiscovery.jsonString(displayName)},\"DEVICE_TYPE_ID\":12,\"FLAG\":100," +
                "\"META_AUTH_CAPA\":1,\"META_NODE_ID\":\"$nodeId\",\"TOKEN_ID\":\"$token\"}"
        } else {
            "{\"DEVICE_NAME\":${HsDiscovery.jsonString(displayName)},\"DEVICE_TYPE_ID\":12," +
                "\"META_NODE_ID\":\"$nodeId\",\"FLAG\":100}"
        }
        channel.transmit(HsCodec.sealChannelFrame(key, infoHeader, info.toByteArray(Charsets.UTF_8), seq.getAndIncrement()))
        channel.transmit(
            HsCodec.sealChannelFrame(
                key,
                HsChannelHeader(HsCodec.PEER_META_ACK_FRAME, 5, innerSeq, 0, 0),
                HsCodec.PEER_META_ACK_JSON,
                seq.getAndIncrement(),
            ),
        )
    }

    private fun byteHandshake(session: HsSenderSession, byteKey: ByteArray, kind: HsPeerKind, apple: Boolean): ByteArray {
        val clientBus = if (apple) "IShareSenderBytesSession_${session.identity}" else "IShareSenderBytesSession"
        val transCap = if (apple) 19 else 0
        val businessType = if (apple) 2 else 1
        val flags = if (apple) 0x90 else 0x94
        val deviceId = if (apple) session.nodeId else session.identity
        val payload = "{\"CODE\":1,\"API_VERSION\":2,\"BUS_NAME\":\"${HsHandshake.BYTES_BUS}\"," +
            "\"CLIENT_BUS_NAME\":\"$clientBus\",\"PKG_NAME\":\"${HsHandshake.PKG_NAME}\"," +
            "\"MTU_SIZE\":4194304,\"TRANS_CAPABILITY\":$transCap,\"ROUTE_TYPE\":2," +
            "\"DEVICE_ID\":\"$deviceId\",\"BUSINESS_TYPE\":$businessType,\"TRANS_FLAGS\":2," +
            "\"SESSION_KEY\":\"${HsCrypto.b64Encode(byteKey)}\"}"
        val body = payload.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        val wire = HsCodec.sealChannelFrame(
            session.key,
            HsChannelHeader(HsCodec.MAGIC, 6, randomSeq(), flags, 0),
            body,
            0,
        )
        return wire.copyOfRange(HsCodec.FRAME_HEADER, wire.size)
    }

    private fun fileChannelRequest(session: HsSenderSession, fileKey: ByteArray, kind: HsPeerKind, apple: Boolean): ByteArray {
        val key = HsCrypto.b64Encode(fileKey)
        val deviceId = if (apple) session.nodeId else session.identity
        val payload = if (apple) {
            "{\"MY_CHANNEL_ID\":2,\"MY_IP\":\"${session.localIp}\",\"DEVICE_ID\":\"$deviceId\",\"CODE\":1538," +
                "\"API_VERSION\":2,\"CHANNEL_TYPE\":1,\"STREAM_TYPE\":0,\"UDP_CONN_TYPE\":1," +
                "\"BUS_NAME\":\"${HsHandshake.FILE_BUS}\",\"BUSINESS_TYPE\":3," +
                "\"CLIENT_BUS_NAME\":\"IShareSenderFileSession_${session.identity}\"," +
                "\"PKG_NAME\":\"${HsHandshake.PKG_NAME}\",\"TRANS_CAPABILITY\":19,\"SESSION_KEY\":\"$key\"," +
                "\"UDP_CHANNEL_CAPABILITY\":0}"
        } else {
            "{\"MY_CHANNEL_ID\":1,\"MY_IP\":\"${session.localIp}\",\"DEVICE_ID\":\"$deviceId\",\"CODE\":1538," +
                "\"API_VERSION\":2,\"BUSINESS_TYPE\":3,\"STREAM_TYPE\":255,\"CHANNEL_TYPE\":1,\"UDP_CONN_TYPE\":1," +
                "\"BUS_NAME\":\"${HsHandshake.FILE_BUS}\",\"CLIENT_BUS_NAME\":\"IShareSenderFileSession\"," +
                "\"PKG_NAME\":\"${HsHandshake.PKG_NAME}\",\"TRANS_CAPABILITY\":0,\"SESSION_KEY\":\"$key\"}"
        }
        return payload.toByteArray(Charsets.UTF_8)
    }

    private fun buildPreviewPayload(files: List<HsOutgoingFile>): ByteArray {
        val names = files.joinToString("|") { it.name }
        val stamps = files.map { f ->
            val ms = if (f.file.exists()) f.file.lastModified() else System.currentTimeMillis()
            if (ms > 0) ms else System.currentTimeMillis()
        }
        val metadata = buildString {
            append("{\"date_added\":[").append(stamps.joinToString(",")).append("],")
            append("\"date_taken\":[").append(stamps.joinToString(",")).append("],")
            append("\"detail_time\":[").append(stamps.joinToString(",") { "\"$it\"" }).append("]}")
        }
        val inner = HsTlv.encode(11, names) + HsTlv.encode(13, metadata)
        return HsTlv.encode(8, inner)
    }

    private fun waitPreview(
        byteChan: HsChannel,
        byteKey: ByteArray,
        sessionKey: ByteArray,
        deviceHash: ByteArray,
        files: List<HsOutgoingFile>,
        sendFrame: Boolean,
        timeoutMs: Long,
        strict: Boolean,
        state: HsPeerState,
        cancelled: () -> Boolean,
    ) {
        if (sendFrame) {
            val body = buildPreviewPayload(files)
            val inner = HsCodec.sealEncryptedEnvelopePayload(deviceHash, sessionKey, body)
            state.previewOk.set(false)
            byteChan.transmit(HsCodec.sealBytesFrame(byteKey, inner, 0))
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cancelled()) throw HsCancelledException("你取消了发送")
            if (state.peerCancelled.get()) throw HsException("对方取消了本次分享")
            if (state.previewOk.get()) {
                log("预览已确认（控制通道 previewOK），开始传输")
                return
            }
            val frame = try {
                byteChan.tryReadBytesFrame(200)
            } catch (_: Exception) {
                null
            }
            if (frame == null) continue
            val (_, plain) = try { HsCodec.openBytesFrame(byteKey, frame) } catch (_: Exception) { continue }
            val body = try {
                HsCodec.openEncryptedEnvelopePayload(plain, sessionKey)
            } catch (_: Exception) {
                continue
            }
            for ((tag, value) in try { HsTlv.list(body) } catch (_: Exception) { continue }) {
                if (tag != 1L) continue
                val inner = try { HsTlv.list(value) } catch (_: Exception) { continue }
                for ((field, data) in inner) {
                    if (field == 8L && data.contentEquals("previewOK".toByteArray())) {
                        log("预览已确认，开始传输")
                        return
                    }
                }
            }
        }
        if (strict) throw HsException("预览未获确认")
        log("对端未回 previewOK（非媒体文件常见），继续传输")
    }

    private fun startControlWatcher(
        control: HsChannel,
        key: ByteArray,
        deviceHash: ByteArray,
        local: String,
        seq: AtomicLong,
        state: HsPeerState,
        stop: AtomicBoolean,
    ): Thread = Thread({
        var cancelSent = false
        try {
            while (!stop.get()) {
                if (cancelled() && !cancelSent) {
                    cancelSent = true
                    sendSenderCancel(control, deviceHash, key, seq)
                }
                val frame = control.tryReadFrame(100)
                if (frame == null) {
                    if (control.isClosed) {
                        state.peerClosed.set(true)
                        break
                    }
                    continue
                }
                val module = HsCodec.frameModule(frame)
                if (module == 0x15) {
                    if (frame.size >= HsCodec.FRAME_HEADER + 4 &&
                        HsCodec.le32(frame, HsCodec.FRAME_HEADER) == HsCodec.CHANNEL_BYTES
                    ) {
                        runCatching { control.transmit(HsCodec.encodeFrame(0x15, seq.getAndIncrement(), 0, ByteArray(0))) }
                    }
                    continue
                }
                if (module != HsCodec.MODULE_ENVELOPE) continue
                val body = try { HsCodec.openChannelFrame(frame, key).second } catch (_: Exception) { continue }
                val fields = try { HsTlv.list(body) } catch (_: Exception) { continue }
                for ((tag, value) in fields) {
                    when (tag) {
                        1L -> {
                            val cmds = try { HsTlv.list(value) } catch (_: Exception) { continue }
                            for ((cmdTag, cmd) in cmds) {
                                when (String(cmd, Charsets.UTF_8)) {
                                    "user_reject", "receiverCancel", "senderCancel" -> {
                                        state.peerCancelled.set(true)
                                    }
                                    "previewOK" -> state.previewOk.set(true)
                                    "senderCancelACK" -> state.cancelAcked.set(true)
                                }
                            }
                        }
                        4L -> runCatching {
                            control.transmit(HsCodec.sealEncryptedFrame(deviceHash, key, netInfoReply(local), seq.getAndIncrement()))
                        }
                        10L -> runCatching {
                            control.transmit(HsCodec.sealEncryptedFrame(deviceHash, key, logicalAddr(local), seq.getAndIncrement()))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            state.peerClosed.set(true)
        } finally {
            runCatching { control.gracefulClose(500) }
        }
    }, "hs-control-watch").apply { isDaemon = true; start() }

    private fun absorbPeerFrame(plain: ByteArray, sessionKey: ByteArray, state: HsPeerState) {
        val body = try { HsCodec.openEncryptedEnvelopePayload(plain, sessionKey) } catch (_: Exception) { return }
        val fields = try { HsTlv.list(body) } catch (_: Exception) { return }
        for ((tag, value) in fields) {
            if (tag != 1L) continue
            val inner = try { HsTlv.list(value) } catch (_: Exception) { continue }
            for ((field, data) in inner) {
                when (field) {
                    3L -> if (data.contentEquals("senderCancelACK".toByteArray())) state.cancelAcked.set(true)
                    9L -> {
                        val text = String(data, Charsets.UTF_8)
                        val pct = text.removePrefix("dfileRecvPercent#").takeIf { it != text }
                            ?: text.removePrefix("fileRecvPercent#").takeIf { it != text }
                        if (pct != null) {
                            pct.toFloatOrNull()?.let { state.peerPctBits.set(java.lang.Float.floatToIntBits(it).toLong()) }
                        }
                    }
                }
            }
        }
    }

    private fun startByteWatcher(
        byteChan: HsChannel,
        byteKey: ByteArray,
        sessionKey: ByteArray,
        state: HsPeerState,
        stop: AtomicBoolean,
    ): Thread = Thread({
        try {
            while (!stop.get()) {
                val frame = byteChan.tryReadBytesFrame(200) ?: continue
                val (_, plain) = try { HsCodec.openBytesFrame(byteKey, frame) } catch (_: Exception) { break }
                absorbPeerFrame(plain, sessionKey, state)
            }
        } catch (_: Exception) {
        }
    }, "hs-byte-watch").apply { isDaemon = true; start() }

    private fun sendSenderCancel(control: HsChannel, deviceHash: ByteArray, key: ByteArray, seq: AtomicLong) {
        runCatching {
            val body = HsTlv.encode(1, HsTlv.encode(2, "senderCancel"))
            control.transmit(HsCodec.sealEncryptedFrame(deviceHash, key, body, seq.getAndIncrement()))
        }
    }

    private fun sendBatch(
        chan: HsChannel,
        key: ByteArray,
        cipher: HsCipher,
        apple: Boolean,
        trans: Int,
        files: List<HsOutgoingFile>,
        state: HsPeerState,
        cancelled: () -> Boolean,
    ): Long {
        if (apple) {
            val payload = byteArrayOf(
                0x00, 0x00, 0x01, 0xb0.toByte(), 0x00, 0x00, 0x01, 0xb0.toByte(),
                0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xea.toByte(),
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            )
            chan.transmit(HsCodec.assembleDfilePacket(11, 0, 0, 0, payload))
            log("已发 CONGEST（窗口 432/432）")
        }
        val entries = files.map { HsManifestEntry(it.id, it.size, it.relPath) }
        for (packet in HsCodec.buildManifestFrames(entries, trans)) {
            chan.transmit(HsCodec.sealDfileControl(cipher, key, packet))
        }
        log("已发送文件清单：${files.size} 个")

        val sent = ArrayList<Int>()
        val done = ArrayList<Int>()
        var doneTrans: Int? = null
        val writtenBefore = written
        val t0 = System.currentTimeMillis()
        var lastActivity = System.currentTimeMillis()
        val dupRequests = HashMap<Int, Int>()
        val filesTotal = files.sumOf { it.size }
        var groupWritten = 0L
        var nextLog = 64L * 1024 * 1024

        val deadline = System.currentTimeMillis() + 3600_000L
        while (System.currentTimeMillis() < deadline) {
            if (cancelled()) {
                throw HsCancelledException("你取消了发送")
            }
            if (state.peerCancelled.get()) throw HsException("对方取消了本次分享")
            var handled = false
            while (true) {
                val raw = try { chan.tryReadDfile(1) } catch (e: Exception) {
                    throw HsException(e.message ?: "文件通道异常")
                } ?: break
                handled = true
                val (header, payload) = HsCodec.parseDfilePacket(raw)
                when (header.kind) {
                    11 -> {}
                    2, 3 -> {
                        val inner = HsCodec.openDfileControl(cipher, key, header, payload)
                        val ids = HsCodec.parseManifestIds(inner)
                        for (id in ids) {
                            if (sent.contains(id)) {
                                val n = (dupRequests[id] ?: 0) + 1
                                dupRequests[id] = n
                                if (n == 3) log("[警告] 对端重复请求 id=$id（已发过）")
                                if (n > 20) throw HsException("对端反复请求同一个文件 id=$id，放弃本次传输")
                                continue
                            }
                            val file = files.firstOrNull { it.id == id } ?: continue
                            sendFileChunks(
                                chan, key, cipher, file, done, sent,
                                trans, state, cancelled,
                            ) { delta ->
                                groupWritten += delta
                                written = writtenBefore + groupWritten
                                reportProgress()
                            }
                            sent.add(id)
                            if (done.size >= files.size) {
                                finishBatch(chan, key, cipher, doneTrans ?: trans)
                                reportProgress(force = true)
                                return written - writtenBefore
                            }
                            if (written >= nextLog) {
                                log("已发送 %.1f MB / %.1f MB".format(written / 1048576.0, filesTotal / 1048576.0))
                                nextLog += 64L * 1024 * 1024
                            }
                            lastActivity = System.currentTimeMillis()
                        }
                    }
                    6 -> {
                        val inner = HsCodec.openDfileControl(cipher, key, header, payload)
                        val ids = HsCodec.parseManifestIds(inner)
                        val before = done.size
                        for (id in ids) if (!done.contains(id)) done.add(id)
                        log("[DONE] 收到 ${ids.size} 个 id，新增 ${done.size - before}，累计 ${done.size}/${files.size}")
                        if (done.size >= files.size) {
                            finishBatch(chan, key, cipher, trans)
                            reportProgress(force = true)
                            return written - writtenBefore
                        }
                        runCatching {
                            val ack = HsCodec.assembleDfilePacket(7, 0, 0, trans, ByteArray(0))
                            chan.transmit(HsCodec.sealDfileControl(cipher, key, ack))
                        }
                        lastActivity = System.currentTimeMillis()
                    }
                    9 -> throw HsException("接收端中止了本次传输")
                    5 -> {
                        runCatching { HsCodec.openDfileControl(cipher, key, header, payload) }
                    }
                    22 -> Thread.sleep(20)
                    13 -> {
                        log("[背压] 对端要求减速，暂停 50 ms")
                        Thread.sleep(50)
                    }
                    else -> log("[未知帧] kind=${header.kind} trans=${header.transaction} size=${header.size}，已忽略")
                }
            }
            if (System.currentTimeMillis() - lastActivity > 60_000) {
                throw HsException("等待接收端响应超时：已发 ${sent.size}/${files.size} 个文件、${written} 字节，已收 ${done.size} 个 DONE")
            }
            if (!handled) Thread.sleep(5)
        }
        throw HsException("批量传输超时")
    }

    private fun finishBatch(chan: HsChannel, key: ByteArray, cipher: HsCipher, trans: Int) {
        val ack = HsCodec.sealDfileControl(
            cipher, key, HsCodec.assembleDfilePacket(7, 0, 0, trans, ByteArray(0)),
        )
        for (i in 0 until 3) {
            try {
                chan.transmit(ack)
            } catch (e: Exception) {
                if (i > 0) {
                    log("补偿 DONE_ACK 写失败（对端已收尾）：${e.message}")
                    break
                }
                throw e
            }
            if (i < 2) Thread.sleep(15)
        }
    }

    private fun sendFileChunks(
        chan: HsChannel,
        key: ByteArray,
        cipher: HsCipher,
        file: HsOutgoingFile,
        done: MutableList<Int>,
        sent: MutableList<Int>,
        trans: Int,
        state: HsPeerState,
        cancelled: () -> Boolean,
        onBytes: (Long) -> Unit,
    ) {
        val chunk = HsCodec.DFILE_MAX_CONTENT
        val raf = try { RandomAccessFile(file.file, "r") } catch (e: Exception) {
            throw HsException("打开 ${file.name} 失败：${e.message}")
        }
        raf.use { input ->
            val buf = ByteArray(chunk)
            var sequence = 0
            var offset = 0L
            val batch = ByteArrayOutputStream(256 * 1024 + chunk + 64)
            var batchContent = 0L
            try {
                while (true) {
                    if (cancelled()) {
                        waitCancelAck(state)
                        throw HsCancelledException("你取消了发送")
                    }
                    if (state.peerCancelled.get()) throw HsException("对方取消了本次分享")
                    var filled = 0
                    while (filled < buf.size) {
                        val n = input.read(buf, filled, buf.size - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled == 0) break
                    val flag = when {
                        offset + filled >= file.size -> 3
                        sequence == 0 -> 0
                        else -> 1
                    }
                    val block = HsCodec.buildDataBlock(cipher, key, buf.copyOfRange(0, filled), sequence, flag, file.id, trans)
                    batch.write(block)
                    batchContent += filled
                    var flushed = false
                    if (batch.size() >= HsCodec.BATCH_BYTES) {
                        if (cancelled()) throw HsCancelledException("你取消了发送")
                        chan.transmit(batch.toByteArray())
                        batch.reset()
                        onBytes(batchContent)
                        batchContent = 0
                        flushed = true
                    }
                    offset += filled
                    sequence++
                    if (flushed || sequence % 64 == 0) {
                        drainAcks(chan, key, cipher, done, sent, trans, state)
                    }
                    if (offset >= file.size) break
                }
                if (batch.size() > 0) {
                    chan.transmit(batch.toByteArray())
                    onBytes(batchContent)
                }
            } catch (e: HsCancelledException) {
                throw e
            } catch (e: HsException) {
                throw e
            } catch (e: Exception) {
                throw HsException(e.message ?: "读取文件失败")
            }
        }
    }

    private fun waitCancelAck(state: HsPeerState) {
        val deadline = System.currentTimeMillis() + 800
        while (System.currentTimeMillis() < deadline) {
            if (state.cancelAcked.get()) return
            Thread.sleep(20)
        }
    }

    private fun drainAcks(
        chan: HsChannel,
        key: ByteArray,
        cipher: HsCipher,
        done: MutableList<Int>,
        sent: MutableList<Int>,
        trans: Int,
        state: HsPeerState,
    ) {
        while (true) {
            val raw = try { chan.tryReadDfile(0) } catch (_: Exception) { null } ?: break
            val (header, payload) = try { HsCodec.parseDfilePacket(raw) } catch (_: Exception) {
                chan.putBack(raw)
                break
            }
            if (header.kind == 2 || header.kind == 3) {
                // 文件请求交给外层循环调度，避免丢失。
                chan.putBack(raw)
                break
            }
            when (header.kind) {
                5 -> runCatching { HsCodec.openDfileControl(cipher, key, header, payload) }
                6 -> {
                    val inner = runCatching { HsCodec.openDfileControl(cipher, key, header, payload) }.getOrNull() ?: continue
                    val ids = runCatching { HsCodec.parseManifestIds(inner) }.getOrDefault(emptyList())
                    for (id in ids) if (!done.contains(id)) done.add(id)
                    if (done.isNotEmpty()) {
                        runCatching {
                            val ack = HsCodec.assembleDfilePacket(7, 0, 0, trans, ByteArray(0))
                            chan.transmit(HsCodec.sealDfileControl(cipher, key, ack))
                        }
                    }
                }
                9 -> throw HsException("接收端中止了本次传输")
                22 -> Thread.sleep(20)
                13, 11 -> {}
                else -> {}
            }
        }
    }
}
