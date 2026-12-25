package io.github.youzixstar.tietie.huaweishare

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

class HsClipInfo(
    val bytes: Int,
    val chars: Int,
    val ok: Boolean,
    val skipped: Boolean,
    val reason: String,
)

class HsReceiveResult(
    val saved: List<File>,
    val bytes: Long,
    val clip: HsClipInfo?,
    val clipText: String?,
)

class HsReceiveCallbacks(
    val onStatus: (String) -> Unit = {},
    val onProgress: (received: Long, total: Long) -> Unit = { _, _ -> },
    val onFileSaved: (File) -> Unit = {},
    val onClipboardText: (String) -> String? = { null },
    val isCancelled: () -> Boolean = { false },
)

internal object HsPaths {
    private const val MAX_NAME_CHARS = 120

    private fun clipChars(text: String, max: Int): String =
        if (text.length <= max) text else text.substring(0, max)

    fun sanitize(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        var cleaned = buildString(base.length) {
            for (ch in base) {
                if (ch.code < 0x20 || ch.code == 0x7F || ch in "<>:\"|?*") append('_') else append(ch)
            }
        }.trimEnd('.', ' ')
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "received.bin"
        if (isReservedDeviceName(cleaned)) {
            return clipChars("_$cleaned", MAX_NAME_CHARS)
        }
        return clipChars(cleaned, MAX_NAME_CHARS)
    }

    private fun isReservedDeviceName(name: String): Boolean {
        val stem = name.substringBefore('.').trim().uppercase()
        if (stem == "CON" || stem == "PRN" || stem == "AUX" || stem == "NUL") return true
        return stem.length == 4 && (stem.startsWith("COM") || stem.startsWith("LPT")) && stem[3].isDigit()
    }

    fun safeRelSegments(rel: String): List<String> {
        return rel.split('/', '\\')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .filter { !(it.length == 2 && it.endsWith(":")) }
            .map { sanitize(it) }
            .filter { it.isNotEmpty() }
    }

    fun splitName(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
    }

    fun partPath(target: File): File = File(target.parentFile, target.name + ".part")

    fun occupied(target: File): Boolean = target.exists() || partPath(target).exists()

    fun uniquePath(dir: File, name: String): File {
        val first = File(dir, name)
        if (!occupied(first)) return first
        val (stem, ext) = splitName(name)
        for (n in 1..9999) {
            val candidate = File(dir, "$stem ($n)$ext")
            if (!occupied(candidate)) return candidate
        }
        val stamp = System.currentTimeMillis()
        return File(dir, "$stem-$stamp$ext")
    }

    class PartHandle(val target: File, val part: File, val output: OutputStream)

    fun createPartAtomic(dest: File, rel: String): PartHandle {
        val segs = safeRelSegments(rel)
        val parent: File
        val name: String
        if (segs.isEmpty()) {
            parent = dest
            name = "received.bin"
        } else {
            parent = File(dest, segs.dropLast(1).joinToString(File.separator))
            name = segs.last()
        }
        if (parent != dest && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw HsException("创建目录失败：${parent.absolutePath}")
        }
        val (stem, ext) = splitName(name)
        for (n in 0..9999) {
            val candidate = if (n == 0) File(parent, name) else File(parent, "$stem ($n)$ext")
            if (candidate.exists()) continue
            val part = partPath(candidate)
            val created = try {
                part.createNewFile()
            } catch (_: Exception) {
                false
            }
            if (!created) continue
            val out = try {
                FileOutputStream(part)
            } catch (e: Exception) {
                part.delete()
                throw HsException("创建文件失败：${e.message}")
            }
            return PartHandle(candidate, part, out)
        }
        val candidate = File(parent, "$stem-${System.currentTimeMillis()}$ext")
        val part = partPath(candidate)
        if (!part.createNewFile()) throw HsException("无法创建接收文件")
        return PartHandle(candidate, part, FileOutputStream(part))
    }
}

internal class HsActiveFile private constructor(
    private val dest: File,
    private val clipMode: Boolean,
    private val partHandle: HsPaths.PartHandle?,
    private var out: OutputStream?,
    private val textBuf: ByteArrayOutputStream?,
    var overflow: Boolean = false,
) {
    var written: Long = 0L
        private set

    val part: File? get() = partHandle?.part
    private val target: File? get() = partHandle?.target

    companion object {
        private const val MAX_CLIP_BYTES = 4 * 1024 * 1024

        fun open(dest: File, name: String, declared: Long): HsActiveFile {
            if (isClipTarget(name)) {
                val cap = minOf(declared, MAX_CLIP_BYTES.toLong()).toInt().coerceAtLeast(0)
                return HsActiveFile(dest, true, null, null, ByteArrayOutputStream(cap))
            }
            val handle = HsPaths.createPartAtomic(dest, name)
            return HsActiveFile(dest, false, handle, handle.output, null)
        }

        fun isClipTarget(name: String): Boolean {
            val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
            return base.equals("Huawei Share.txt", ignoreCase = true)
        }
    }

    fun write(data: ByteArray) {
        if (clipMode) {
            if (!overflow) {
                val buf = textBuf!!
                if (buf.size() + data.size > 4 * 1024 * 1024) {
                    overflow = true
                    buf.reset()
                } else {
                    buf.write(data)
                }
            }
        } else {
            out!!.write(data)
        }
        written += data.size
    }

    sealed class Finished {
        class Disk(val file: File) : Finished()
        class Text(val bytes: ByteArray, val overflow: Boolean) : Finished()
    }

    fun finish(): Finished {
        if (clipMode) return Finished.Text(textBuf?.toByteArray() ?: ByteArray(0), overflow)
        try {
            out?.flush()
            out?.close()
        } catch (e: Exception) {
            throw HsException("刷新落盘失败：${e.message}")
        }
        out = null
        val handle = partHandle!!
        var finalTarget = handle.target
        if (finalTarget.exists()) {
            finalTarget = HsPaths.uniquePath(finalTarget.parentFile ?: dest, finalTarget.name)
        }
        if (!handle.part.renameTo(finalTarget)) {
            try {
                handle.part.inputStream().use { input ->
                    finalTarget.outputStream().use { output -> input.copyTo(output) }
                }
                handle.part.delete()
            } catch (e: Exception) {
                throw HsException("保存文件失败：${e.message}")
            }
        }
        return Finished.Disk(finalTarget)
    }

    fun discard() {
        if (!clipMode) runCatching { out?.close() }
        out = null
    }
}

internal class HsPartGuard {
    private var path: File? = null
    private var keep = false

    fun track(file: File?) {
        path = file
    }

    fun clear() {
        path = null
    }

    fun commit() {
        keep = true
    }

    fun cleanup() {
        if (keep) return
        path?.let { runCatching { it.delete() } }
        path = null
    }
}

internal object HsClip {
    const val TARGET_NAME = "Huawei Share.txt"
    const val MAX_BYTES = 4 * 1024 * 1024

    fun decode(bytes: ByteArray): Pair<String, Boolean> {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return decodeCharset(bytes.copyOfRange(3, bytes.size), Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return decodeUtf16(bytes.copyOfRange(2, bytes.size), littleEndian = true)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return decodeUtf16(bytes.copyOfRange(2, bytes.size), littleEndian = false)
        }
        return decodeCharset(bytes, Charsets.UTF_8)
    }

    private fun decodeCharset(bytes: ByteArray, charset: java.nio.charset.Charset): Pair<String, Boolean> {
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString() to false
        } catch (_: Exception) {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            decoder.decode(ByteBuffer.wrap(bytes)).toString() to true
        }
    }

    private fun decodeUtf16(bytes: ByteArray, littleEndian: Boolean): Pair<String, Boolean> {
        var lossy = bytes.size % 2 != 0
        val usable = bytes.size - (bytes.size % 2)
        val chars = CharArray(usable / 2)
        for (i in 0 until usable / 2) {
            val b0 = bytes[i * 2].toInt() and 0xFF
            val b1 = bytes[i * 2 + 1].toInt() and 0xFF
            chars[i] = (if (littleEndian) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)).toChar()
        }
        val out = StringBuilder(chars.size)
        var i = 0
        while (i < chars.size) {
            val c = chars[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < chars.size && Character.isLowSurrogate(chars[i + 1])) {
                    out.append(c).append(chars[i + 1])
                    i += 2
                } else {
                    out.append('\uFFFD')
                    lossy = true
                    i++
                }
            } else if (Character.isLowSurrogate(c)) {
                out.append('\uFFFD')
                lossy = true
                i++
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString() to lossy
    }

    fun deliver(
        raw: ByteArray,
        overflow: Boolean,
        receivedBytes: Long,
        onClipboardText: (String) -> String?,
    ): Pair<HsClipInfo, String?> {
        val bytes = receivedBytes.toInt()
        if (overflow) {
            val reason = "文本超过 4 MiB，未写入剪贴板"
            return HsClipInfo(bytes, 0, false, false, reason) to null
        }
        val (text, _) = decode(raw)
        val chars = text.codePointCount(0, text.length)
        if (text.trim().isEmpty()) {
            return HsClipInfo(bytes, chars, false, true, "内容为空，未改写剪贴板") to null
        }
        val error = onClipboardText(text)
        return if (error == null) {
            HsClipInfo(bytes, chars, true, false, "") to text
        } else {
            HsClipInfo(bytes, chars, false, false, "剪贴板写入失败：$error") to null
        }
    }

    fun deliverEmpty(onClipboardText: (String) -> String?): Pair<HsClipInfo, String?> =
        deliver(ByteArray(0), false, 0, onClipboardText)

    fun isClipTarget(name: String): Boolean = HsActiveFile.isClipTarget(name)
}

/** Receiver side of the Huawei Share compatible protocol. */
internal object HuaweiShareReceiver {
    private const val POLL_MS = 2L
    private const val DRAIN_BUDGET_MS = 30L
    private const val DRAIN_LIMIT = 64
    private const val DONE_ACK_GRACE_MS = 600L
    private const val DONE_DRAIN_MS = 200L
    private const val MAX_AUTH_ROUNDS = 6

    fun receive(
        channel: HsChannel,
        identity: HuaweiShareIdentity,
        destination: File,
        displayName: String,
        accept: Boolean = true,
        timeoutMs: Long = 30_000,
        callbacks: HsReceiveCallbacks = HsReceiveCallbacks(),
    ): HsReceiveResult {
        val session = HsHandshake.acceptReceiver(channel, identity, accept, timeoutMs)
        return runSession(session, channel, identity, destination, displayName, callbacks)
    }

    private fun jsonEscape(value: String): String = HsDiscovery.jsonString(value)

    private fun buildTag5Reply(localIp: String): ByteArray {
        var fields = HsTlv.encode(1, "") + HsTlv.encode(2, "") + HsTlv.encode(3, "true")
        if (localIp.isNotEmpty()) fields += HsTlv.encode(4, localIp)
        return HsTlv.encode(5, fields)
    }

    private fun buildMetaInfoJson(displayName: String, deviceHash: ByteArray): String {
        val node = HsCrypto.hexLower(HsCrypto.sha256(deviceHash))
        val token = "0".repeat(63) + "1"
        return "{\"DEVICE_NAME\":${jsonEscape(displayName)},\"DEVICE_TYPE_ID\":12,\"FLAG\":100," +
            "\"META_AUTH_CAPA\":1,\"META_NODE_ID\":\"$node\",\"TOKEN_ID\":\"$token\"}"
    }

    private fun buildP2pReply(localIp: String, port: Int): ByteArray =
        "{\"CODE\":3,\"P2P_IP\":\"$localIp\",\"P2P_PORT\":$port,\"PROTOCOL_TYPE\":4}"
            .toByteArray(Charsets.UTF_8) + byteArrayOf(0)

    private fun fileChannelReply(port: Int, localIp: String, peerChannel: Long?): ByteArray {
        val pkg = HsHandshake.PKG_NAME
        val text = if (peerChannel != null) {
            "{\"MY_CHANNEL_ID\":1,\"PEER_CHANNEL_ID\":$peerChannel,\"P2P_PORT\":$port,\"MY_IP\":\"$localIp\"," +
                "\"CODE\":1538,\"STREAM_TYPE\":255,\"PKG_NAME\":\"$pkg\",\"BUSINESS_TYPE\":3," +
                "\"API_VERSION\":0,\"TRANS_CAPABILITY\":0,\"UDP_CHANNEL_CAPABILITY\":0}"
        } else {
            "{\"MY_CHANNEL_ID\":1,\"P2P_PORT\":$port,\"MY_IP\":\"$localIp\",\"CODE\":1538," +
                "\"STREAM_TYPE\":255,\"PKG_NAME\":\"$pkg\",\"BUSINESS_TYPE\":3,\"API_VERSION\":0," +
                "\"TRANS_CAPABILITY\":0,\"UDP_CHANNEL_CAPABILITY\":0}"
        }
        return text.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
    }

    private fun buildByteAck(peerApple: Boolean, nodeId: String): ByteArray {
        val text = if (peerApple) {
            "{\"API_VERSION\":2,\"CODE\":1,\"DEVICE_ID\":\"\",\"MTU_SIZE\":4194304," +
                "\"PKG_NAME\":\"${HsHandshake.PKG_NAME}\",\"TRANS_CAPABILITY\":0}"
        } else {
            "{\"CODE\":1,\"API_VERSION\":2,\"MTU_SIZE\":1048576,\"DEVICE_ID\":\"$nodeId\"," +
                "\"PKG_NAME\":\"${HsHandshake.PKG_NAME}\",\"TRANS_CAPABILITY\":0,\"AUTH_STATE\":\"\"}"
        }
        return text.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
    }

    private fun decodeSessionKey(obj: kotlinx.serialization.json.JsonObject): ByteArray {
        val text = runCatching { obj["SESSION_KEY"]?.toString()?.trim('"') ?: "" }.getOrDefault("")
        val raw = HsCrypto.b64Decode(text) ?: throw HsException("会话密钥编码非法")
        if (raw.size != 32) throw HsException("会话密钥长度非法")
        return raw
    }

    private fun jsonInt(obj: kotlinx.serialization.json.JsonObject?, key: String): Int? =
        runCatching { obj?.get(key)?.toString()?.trim('"')?.toIntOrNull() }.getOrNull()

    private fun jsonLong(obj: kotlinx.serialization.json.JsonObject?, key: String): Long? =
        runCatching { obj?.get(key)?.toString()?.trim('"')?.toLongOrNull() }.getOrNull()

    private fun jsonStr(obj: kotlinx.serialization.json.JsonObject?, key: String): String =
        runCatching { obj?.get(key)?.toString()?.trim('"') ?: "" }.getOrDefault("")

    private fun isCancelCommand(cmd: String): Boolean =
        cmd == "senderCancel" || cmd == "receiverCancel" || cmd == "user_reject"

    private fun buildCongestFrame(): ByteArray = HsCodec.assembleDfilePacket(
        11, 0, 0, 0, byteArrayOf(
            0x00, 0x00, 0x01, 0xb0.toByte(), 0x00, 0x00, 0x01, 0xb0.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xea.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        ),
    )

    fun runSession(
        session: HsReceiveSession,
        control: HsChannel,
        identity: HuaweiShareIdentity,
        destination: File,
        displayName: String,
        callbacks: HsReceiveCallbacks,
        idleMs: Long = 20_000,
    ): HsReceiveResult {
        val key = session.sessionKey
        val deviceHash = session.deviceHash
        val localIp = control.localIp
        val peerAppleState = booleanArrayOf(session.peerApple)
        var cipher: HsCipher = HsCipher.AES128_GCM

        val verdict: ByteArray = if (session.accepted) {
            HsCodec.sealEncryptedFrame(deviceHash, key, HsTlv.encode(1, HsTlv.encode(1, "user_confirm")), 6)
        } else {
            HsCodec.sealEncryptedFrame(deviceHash, key, HsTlv.encode(1, HsTlv.encode(1, "user_reject")), 6)
        }
        if (!session.accepted) {
            runCatching { control.transmit(verdict) }
            return HsReceiveResult(emptyList(), 0, null, null)
        }
        control.transmit(verdict)
        if (!destination.exists() && !destination.mkdirs() && !destination.exists()) {
            throw HsException("创建接收目录失败")
        }

        var byteChannel: HsChannel? = null
        var fileChannel: HsChannel? = null
        var byteListener: HsListener? = null
        var fileListener: HsListener? = null
        var byteKey: ByteArray? = null
        var fileKey: ByteArray? = null
        var filePort: Int? = null
        var metaSent = false
        var myMetaSeq: Long? = null
        var tag10Replied = false
        var peerMetaSeq: Long? = null
        var previewAcked = false
        var byteErrors = 0
        var ecoByteLast = System.currentTimeMillis() - 2000
        var ecoByteSeq = 1
        val expectedFiles = ArrayList<HsManifestEntry>()
        val emptyFiles = ArrayList<HsManifestEntry>()
        val totalExpected = session.fileCount
        var baseDone = 0
        var pendingMore = false
        var settingsSeen = false
        var headerSeen = false
        var manifestCount = 0
        var transaction: Int? = null
        var active: Int? = null
        var activeFile: HsActiveFile? = null
        var currentDeclared = 0L
        var currentName = ""
        var doneSent = false
        var doneAt: Long? = null
        var doneAcked = false
        var doneCount = 0
        val doneIds = ArrayList<Int>()
        val saved = ArrayList<File>()
        var clipInfo: HsClipInfo? = null
        var clipText: String? = null
        var totalReceived = 0L
        var lastByteProgress = System.currentTimeMillis()
        var lastProgressNotify = 0L
        val partGuard = HsPartGuard()
        val t0 = System.currentTimeMillis()
        var lastStatusAt = 0L

        fun notifyProgress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastProgressNotify < 120) return
            lastProgressNotify = now
            callbacks.onProgress(totalReceived, maxOf(session.totalBytes, totalReceived))
        }

        fun materializeEmptyFiles() {
            val pending = ArrayList(emptyFiles)
            emptyFiles.clear()
            for (entry in pending) {
                val name = entry.name
                if (name.trim().isEmpty()) continue
                if (HsClip.isClipTarget(name)) {
                    val (info, text) = HsClip.deliverEmpty(callbacks.onClipboardText)
                    clipInfo = info
                    if (text != null) clipText = text
                    if (!doneIds.contains(entry.id)) doneIds.add(entry.id)
                    doneCount++
                    continue
                }
                try {
                    val handle = HsPaths.createPartAtomic(destination, name)
                    handle.output.close()
                    var target = handle.target
                    if (target.exists()) target = HsPaths.uniquePath(destination, target.name)
                    if (handle.part.renameTo(target)) {
                        saved.add(target)
                        callbacks.onFileSaved(target)
                        if (!doneIds.contains(entry.id)) doneIds.add(entry.id)
                        doneCount++
                    }
                } catch (_: Exception) {
                }
            }
        }

        fun ackManifest(chan: HsChannel, trans: Int, dk: ByteArray) {
            val ids = ArrayList<Int>(expectedFiles.size + emptyFiles.size)
            for (e in expectedFiles) ids.add(e.id)
            for (e in emptyFiles) ids.add(e.id)
            val packet = HsCodec.assembleDfilePacket(2, 0, 0, trans, HsCodec.manifestIdsPayload(ids))
            chan.transmit(HsCodec.sealDfileControl(cipher, dk, packet))
        }

        fun finishTx(chan: HsChannel, trans: Int, dk: ByteArray) {
            val packet = HsCodec.assembleDfilePacket(6, 0, 0, trans, HsCodec.manifestIdsPayload(doneIds))
            chan.transmit(HsCodec.sealDfileControl(cipher, dk, packet))
            doneSent = true
            doneAt = System.currentTimeMillis()
            val more = if (totalExpected == 0) {
                session.totalBytes > 0 && totalReceived < session.totalBytes
            } else {
                doneCount < totalExpected
            }
            if (more) {
                pendingMore = true
                expectedFiles.clear()
                emptyFiles.clear()
                doneIds.clear()
                headerSeen = false
                transaction = null
                doneSent = false
                doneAt = null
                doneAcked = false
                baseDone = doneCount
            }
        }

        fun sendProgressPercent() {
            val bchan = byteChannel ?: return
            val bk = byteKey ?: return
            if (!previewAcked) return
            val total = maxOf(session.totalBytes, 1L)
            val pct = totalReceived.toDouble() * 100.0 / total.toDouble()
            val text = "dfileRecvPercent#%.6f".format(pct)
            runCatching {
                val plain = HsTlv.encode(1, HsTlv.encode(9, text))
                val env = HsCodec.sealEncryptedFrame(deviceHash, key, plain, ecoByteSeq.toLong())
                val wire = HsCodec.sealBytesFrame(bk, env.copyOfRange(HsCodec.FRAME_HEADER, env.size), ecoByteSeq)
                bchan.transmit(wire)
            }
            ecoByteSeq++
        }

        try {
            val hardDeadline = System.currentTimeMillis() + 3600_000L
            while (System.currentTimeMillis() < hardDeadline) {
                if (callbacks.isCancelled()) {
                    runCatching {
                        val payload = HsTlv.encode(1, HsTlv.encode(1, "receiverCancel"))
                        control.transmit(HsCodec.sealEncryptedFrame(deviceHash, key, payload, 7))
                    }
                    Thread.sleep(800)
                    throw HsCancelledException("你取消了接收")
                }
                val now = System.currentTimeMillis()
                if (now - lastByteProgress > idleMs) {
                    val fileState = fileChannel?.closeReason ?: "none"
                    val byteState = byteChannel?.closeReason ?: "none"
                    val peerClosed = fileState == "eof" || byteState == "eof"
                    throw HsException(
                        if (peerClosed) {
                            "对方结束了传输（已关闭数据通道），已收 %.1f MB".format(totalReceived / 1048576.0)
                        } else {
                            "传输中断：${idleMs / 1000} 秒没有收到数据，对方可能已锁屏或离开"
                        },
                    )
                }
                if (now - lastStatusAt >= 1000) {
                    lastStatusAt = now
                    callbacks.onStatus("正在接收 ${saved.size} 个文件 · ${formatBytes(totalReceived)}")
                }

                if (doneAcked && !pendingMore && expectedFiles.isNotEmpty() &&
                    doneCount - baseDone >= expectedFiles.size
                ) {
                    break
                }
                var progressed = false

                // Accept pending byte/file data connections.
                if (byteChannel == null) {
                    byteListener?.let { listener ->
                        val chan = listener.tryAccept()
                        if (chan != null) {
                            byteChannel = chan
                            byteListener = null
                            runCatching { listener.close() }
                            progressed = true
                        }
                    }
                }
                if (fileChannel == null) {
                    fileListener?.let { listener ->
                        val chan = listener.tryAccept()
                        if (chan != null) {
                            fileChannel = chan
                            fileListener = null
                            runCatching { listener.close() }
                            progressed = true
                        }
                    }
                }

                // File channel (DFile frames).
                val fchan = fileChannel
                val fkey = fileKey
                if (fchan != null && fkey != null) {
                    val drainStart = System.currentTimeMillis()
                    var drained = 0
                    while (drained < DRAIN_LIMIT && System.currentTimeMillis() - drainStart < DRAIN_BUDGET_MS) {
                        val wait = if (drained == 0) POLL_MS else 1L
                        val raw = fchan.tryReadDfile(wait) ?: run {
                            if (fchan.closeReason == "eof") {
                                val doneNow = !pendingMore && expectedFiles.isNotEmpty() &&
                                    doneCount - baseDone >= expectedFiles.size
                                if (!doneNow) {
                                    val pct = if (session.totalBytes == 0L) 0.0 else totalReceived * 100.0 / session.totalBytes
                                    if (takePendingCancel(control, key) != null) {
                                        throw HsException("对方取消了本次传输")
                                    }
                                    throw HsException(
                                        "对方中断了传输（关闭了文件通道），已收 %.1f MB / %.1f MB（%.0f%%）".format(
                                            totalReceived / 1048576.0, session.totalBytes / 1048576.0, pct,
                                        ),
                                    )
                                }
                            }
                            null
                        }
                        if (raw == null) break
                        drained++
                        progressed = true
                        val (header, payload) = HsCodec.parseDfilePacket(raw)
                        when (header.kind) {
                            8 -> if (!settingsSeen) {
                                val caps = HsCodec.settingsCipherCaps(payload)
                                if (caps != null) {
                                    val apple = when {
                                        (caps and HsCodec.CIPHER_CHACHA) != 0 && (caps and HsCodec.CIPHER_AES) == 0 -> true
                                        (caps and HsCodec.CIPHER_AES) != 0 -> false
                                        else -> peerAppleState[0]
                                    }
                                    peerAppleState[0] = apple
                                    cipher = HsCodec.negotiateCipher(caps, apple)
                                } else {
                                    cipher = HsCodec.negotiateCipher(null, peerAppleState[0])
                                }
                                val mine = HsSettingsProfile.receiver(true, 1472, 65485).encode()
                                fchan.transmit(mine)
                                fchan.transmit(buildCongestFrame())
                                settingsSeen = true
                            }
                            11 -> {}
                            1 -> {
                                val inner = HsCodec.openDfileControl(cipher, fkey, header, payload)
                                if (!headerSeen) {
                                    pendingMore = false
                                    doneAcked = false
                                    doneSent = false
                                    doneAt = null
                                    baseDone = doneCount
                                    expectedFiles.clear()
                                    emptyFiles.clear()
                                    doneIds.clear()
                                    val data = inner.copyOfRange(8, inner.size)
                                    HsCodec.mergeManifest(expectedFiles, emptyFiles, data)
                                    if (expectedFiles.isEmpty() && emptyFiles.isEmpty()) {
                                        throw HsException("对端发来的文件清单为空，无法继续")
                                    }
                                    manifestCount = if (data.size >= 2) HsCodec.be16(data, 0) else 0
                                    transaction = header.transaction
                                    headerSeen = true
                                    val got = expectedFiles.size + emptyFiles.size
                                    if (manifestCount == 0 || got >= manifestCount) {
                                        ackManifest(fchan, header.transaction, fkey)
                                        if (expectedFiles.isEmpty() && emptyFiles.isNotEmpty()) {
                                            materializeEmptyFiles()
                                            finishTx(fchan, header.transaction, fkey)
                                        }
                                    }
                                } else {
                                    val data = inner.copyOfRange(8, inner.size)
                                    HsCodec.mergeManifest(expectedFiles, emptyFiles, data)
                                    val got = expectedFiles.size + emptyFiles.size
                                    if (manifestCount == 0 || got >= manifestCount) {
                                        ackManifest(fchan, header.transaction, fkey)
                                        if (expectedFiles.isEmpty() && emptyFiles.isNotEmpty()) {
                                            materializeEmptyFiles()
                                            finishTx(fchan, header.transaction, fkey)
                                        }
                                    }
                                }
                            }
                            4 -> if (headerSeen && transaction == header.transaction) {
                                val chunk = HsCodec.parseDataChunk(cipher, fkey, payload)
                                if (active != chunk.fileId) {
                                    active = chunk.fileId
                                    val entry = expectedFiles.firstOrNull { it.id == chunk.fileId }
                                    currentDeclared = entry?.size ?: 0L
                                    currentName = entry?.name ?: "file-${chunk.fileId}.bin"
                                    val slot = HsActiveFile.open(destination, currentName, currentDeclared)
                                    partGuard.track(slot.part)
                                    activeFile = slot
                                }
                                val slot = activeFile ?: throw HsException("目标文件未打开")
                                slot.write(chunk.content)
                                totalReceived += chunk.content.size
                                lastByteProgress = System.currentTimeMillis()
                                notifyProgress()
                                val written = slot.written
                                val complete = currentDeclared > 0 && written >= currentDeclared
                                if (header.flags == 3 || complete) {
                                    val finishedId = active ?: 1
                                    if (header.flags == 3 && currentDeclared > 0 && written < currentDeclared) {
                                        val partName = slot.part?.absolutePath ?: ""
                                        partGuard.clear()
                                        throw HsException(
                                            "文件不完整：$currentName 声明 $currentDeclared 字节，只收到 $written 字节（残包保留在 $partName）",
                                        )
                                    }
                                    val finished = activeFile?.finish()
                                    activeFile = null
                                    partGuard.clear()
                                    var completed = false
                                    when (finished) {
                                        is HsActiveFile.Finished.Disk -> {
                                            saved.add(finished.file)
                                            callbacks.onFileSaved(finished.file)
                                            completed = true
                                        }
                                        is HsActiveFile.Finished.Text -> {
                                            val (info, text) = HsClip.deliver(
                                                finished.bytes, finished.overflow, written, callbacks.onClipboardText,
                                            )
                                            clipInfo = info
                                            if (text != null) clipText = text
                                            completed = true
                                        }
                                        null -> {}
                                    }
                                    if (completed) doneCount++
                                    doneIds.add(finishedId)
                                    val allDone = doneCount - baseDone >= maxOf(expectedFiles.size, 1)
                                    if (allDone) {
                                        materializeEmptyFiles()
                                        finishTx(fchan, header.transaction, fkey)
                                    }
                                    active = null
                                    currentDeclared = 0
                                    currentName = ""
                                    notifyProgress(force = true)
                                }
                            }
                            9 -> throw HsException(
                                "对方中止了传输（DFile kind=9），已收 %.1f MB".format(totalReceived / 1048576.0),
                            )
                            7 -> if (doneSent) {
                                HsCodec.openDfileControl(cipher, fkey, header, payload)
                                doneAcked = true
                                partGuard.commit()
                            }
                            else -> {}
                        }
                    }
                }

                // Byte channel (preview + progress + cancel ACK).
                var byteBroken = false
                byteChannel?.let { bchan ->
                    val bk = byteKey
                    if (bk == null) {
                        val raw = bchan.tryReadFrame(POLL_MS)
                        if (raw != null) {
                            progressed = true
                            val wrapped = HsCodec.encodeFrame(HsCodec.MODULE_CHANNEL, 0, 0, raw, lenient = true)
                            val parsed = HsCodec.parseChannelFrame(wrapped, key)
                            val header = parsed.first
                            val obj = HsHandshake.jsonText(parsed.second)
                                ?: throw HsException("字节通道握手 JSON 非法")
                            if (jsonInt(obj, "CODE") != 1 ||
                                jsonStr(obj, "BUS_NAME") != HsHandshake.BYTES_BUS
                            ) {
                                throw HsException("不支持的字节通道请求")
                            }
                            val newKey = decodeSessionKey(obj)
                            byteKey = newKey
                            val node = identity.receiverNodeId
                            val body = buildByteAck(peerAppleState[0], node)
                            val wire = HsCodec.sealChannelFrame(
                                key,
                                HsChannelHeader(header.magic, 6, header.sequence, header.flags or 1, 0),
                                body,
                                0,
                            )
                            bchan.transmit(wire.copyOfRange(HsCodec.FRAME_HEADER, wire.size))
                        }
                    } else {
                        try {
                            val frame = bchan.tryReadBytesFrame(POLL_MS)
                            if (frame != null) {
                                progressed = true
                                byteErrors = 0
                                val (_, plain) = HsCodec.openBytesFrame(bk, frame)
                                var handledAsList = false
                                val body = runCatching {
                                    HsCodec.openEncryptedEnvelopePayload(plain, key)
                                }.getOrNull()
                                if (body != null) {
                                    val fields = runCatching { HsTlv.list(body) }.getOrNull()
                                    val isNameList = fields != null && fields.size == 1 &&
                                        fields[0].first == 8L && fields[0].second.size > 500 &&
                                        body.size >= 1000
                                    if (isNameList) {
                                        handledAsList = true
                                        previewAcked = true
                                        runCatching {
                                            control.transmit(
                                                HsCodec.sealEncryptedFrame(
                                                    deviceHash, key,
                                                    HsTlv.encode(1, HsTlv.encode(8, "previewOK")),
                                                    ecoByteSeq.toLong(),
                                                ),
                                            )
                                        }
                                    }
                                }
                                if (!handledAsList && !previewAcked) {
                                    val reply = HsCodec.sealEncryptedFrame(
                                        deviceHash, key,
                                        HsTlv.encode(1, HsTlv.encode(8, "previewOK")),
                                        0,
                                    )
                                    bchan.transmit(
                                        HsCodec.sealBytesFrame(bk, reply.copyOfRange(HsCodec.FRAME_HEADER, reply.size), 0),
                                    )
                                    previewAcked = true
                                }
                            }
                        } catch (e: Exception) {
                            byteErrors++
                            if (byteErrors >= 8) byteBroken = true
                        }
                    }
                }
                if (byteBroken) {
                    runCatching { byteChannel?.close() }
                    byteChannel = null
                    byteKey = null
                    byteErrors = 0
                }

                // Byte progress frames once preview is acknowledged.
                if (previewAcked && byteChannel != null && byteKey != null &&
                    System.currentTimeMillis() - ecoByteLast >= 1000
                ) {
                    ecoByteLast = System.currentTimeMillis()
                    sendProgressPercent()
                }

                if (doneAcked && !pendingMore && expectedFiles.isNotEmpty() &&
                    doneCount - baseDone >= expectedFiles.size
                ) {
                    break
                }

                // Control channel.
                val ctl = control.tryReadFrame(POLL_MS)
                if (ctl == null && control.isClosed) {
                    val doneNow = !pendingMore && expectedFiles.isNotEmpty() &&
                        doneCount - baseDone >= expectedFiles.size
                    if (!doneNow) {
                        val pct = if (session.totalBytes == 0L) 0.0 else totalReceived * 100.0 / session.totalBytes
                        if (control.bufferedLen > 0 && takePendingCancel(control, key) != null) {
                            throw HsException("对方取消了本次传输")
                        }
                        throw HsException(
                            "对方中断了本次分享（关闭了控制通道），已收 %.1f MB / %.1f MB（%.0f%%）".format(
                                totalReceived / 1048576.0, session.totalBytes / 1048576.0, pct,
                            ),
                        )
                    }
                } else if (ctl != null) {
                    val module = HsCodec.frameModule(ctl)
                    if (module == HsCodec.MODULE_ENVELOPE) {
                        val body = HsCodec.openChannelFrame(ctl, key).second
                        val fields = HsTlv.list(body)
                        for ((tag, value) in fields) {
                            when (tag) {
                                4L -> control.transmit(
                                    HsCodec.sealEncryptedFrame(deviceHash, key, buildTag5Reply(localIp), 0),
                                )
                                10L -> {
                                    if (!tag10Replied) {
                                        tag10Replied = true
                                        val addr = HsTlv.find(value, 1) ?: ByteArray(0)
                                        val reply = HsTlv.encode(10, HsTlv.encode(1, addr))
                                        control.transmit(HsCodec.sealEncryptedFrame(deviceHash, key, reply, 0))
                                        if (!metaSent && peerAppleState[0]) {
                                            metaSent = true
                                            val info = buildMetaInfoJson(displayName, deviceHash)
                                            val metaSeq = randomLong()
                                            myMetaSeq = metaSeq
                                            control.transmit(
                                                HsCodec.sealChannelFrame(
                                                    key,
                                                    HsChannelHeader(HsCodec.PEER_META_FRAME, 5, metaSeq, 0, 0),
                                                    info.toByteArray(Charsets.UTF_8),
                                                    0,
                                                ),
                                            )
                                            control.transmit(
                                                HsCodec.sealChannelFrame(
                                                    key,
                                                    HsChannelHeader(HsCodec.PEER_META_ACK_FRAME, 5, metaSeq, 0, 0),
                                                    HsCodec.PEER_META_ACK_JSON,
                                                    0,
                                                ),
                                            )
                                        }
                                    }
                                }
                                1L -> {
                                    val cmds = runCatching { HsTlv.list(value) }.getOrNull() ?: continue
                                    for ((_, cmdBytes) in cmds) {
                                        val cmd = String(cmdBytes, Charsets.UTF_8)
                                        if (cmd == "senderCancel") {
                                            val bchan = byteChannel
                                            val bk = byteKey
                                            if (bchan != null && bk != null) {
                                                runCatching {
                                                    val plain = HsTlv.encode(1, HsTlv.encode(3, "senderCancelACK"))
                                                    val env = HsCodec.sealEncryptedFrame(deviceHash, key, plain, ecoByteSeq.toLong())
                                                    val wire = HsCodec.sealBytesFrame(
                                                        bk, env.copyOfRange(HsCodec.FRAME_HEADER, env.size), ecoByteSeq,
                                                    )
                                                    bchan.transmit(wire)
                                                }
                                                ecoByteSeq++
                                            }
                                        }
                                        if (isCancelCommand(cmd)) {
                                            throw HsException("对方取消了本次传输")
                                        }
                                    }
                                }
                            }
                        }
                        continue
                    }

                    val parsed = try {
                        HsCodec.parseChannelFrame(ctl, key)
                    } catch (_: Exception) {
                        if (ctl.size == HsCodec.FRAME_HEADER) continue
                        try {
                            val plain = HsCodec.decodeChannelHeaderless(ctl, key)
                            HsChannelHeader(HsCodec.CHANNEL_BYTES, 16, 0, 0, 0) to plain
                        } catch (_: Exception) {
                            continue
                        }
                    }
                    val header = parsed.first
                    val plain = parsed.second
                    if (header.magic == HsCodec.PEER_META_FRAME) {
                        val peerRepeated = peerMetaSeq == header.sequence
                        peerMetaSeq = header.sequence
                        val mine = myMetaSeq
                        if (mine != null) {
                            if (peerRepeated) {
                                control.transmit(
                                    HsCodec.sealChannelFrame(
                                        key,
                                        HsChannelHeader(HsCodec.PEER_META_ACK_FRAME, 5, mine, 0, 0),
                                        HsCodec.PEER_META_ACK_JSON,
                                        0,
                                    ),
                                )
                            }
                        } else {
                            val info = buildMetaInfoJson(displayName, deviceHash)
                            val metaSeq = randomLong()
                            myMetaSeq = metaSeq
                            metaSent = true
                            control.transmit(
                                HsCodec.sealChannelFrame(
                                    key,
                                    HsChannelHeader(HsCodec.PEER_META_FRAME, 5, metaSeq, 0, 0),
                                    info.toByteArray(Charsets.UTF_8),
                                    0,
                                ),
                            )
                            control.transmit(
                                HsCodec.sealChannelFrame(
                                    key,
                                    HsChannelHeader(HsCodec.PEER_META_ACK_FRAME, 5, metaSeq, 0, 0),
                                    HsCodec.PEER_META_ACK_JSON,
                                    0,
                                ),
                            )
                        }
                        continue
                    }
                    if (header.magic == HsCodec.PEER_META_ACK_FRAME && plain.contentEquals(HsCodec.PEER_META_ACK_JSON)) {
                        continue
                    }
                    val obj = HsHandshake.jsonText(plain)
                    if (obj == null) {
                        val text = String(plain, Charsets.UTF_8)
                        if (text.uppercase().contains("CANCEL") || text.contains("取消")) {
                            throw HsException("对方取消了本次传输")
                        }
                        continue
                    }
                    if (header.magic == HsCodec.CHANNEL_BYTES && header.sub == 16 && header.flags == 0) {
                        if (jsonInt(obj, "CODE") != 3) throw HsException("通道协商格式错误")
                        val listener = HsListener.bind(localIp, 0)
                        val body = buildP2pReply(localIp, listener.port)
                        control.transmit(
                            HsCodec.sealChannelFrame(
                                key,
                                HsChannelHeader(header.magic, 16, header.sequence, 1, 0),
                                body,
                                0,
                            ),
                        )
                        byteListener = listener
                        continue
                    }
                    if (header.magic == HsCodec.CHANNEL_BYTES && header.sub == 17 && header.flags == 0) {
                        if (jsonInt(obj, "CODE") != 1538) throw HsException("文件通道请求格式错误")
                        if (fileChannel != null || fileListener != null) {
                            val peerCh = jsonLong(obj, "MY_CHANNEL_ID") ?: 0L
                            val port = filePort
                            if (port != null) {
                                val body = fileChannelReply(port, localIp, peerCh)
                                control.transmit(
                                    HsCodec.sealChannelFrame(
                                        key,
                                        HsChannelHeader(header.magic, 17, header.sequence, 1, 0),
                                        body,
                                        0,
                                    ),
                                )
                            }
                            continue
                        }
                        fileKey = decodeSessionKey(obj)
                        val listener = HsListener.bind(localIp, 0)
                        filePort = listener.port
                        val body = fileChannelReply(listener.port, localIp, null)
                        control.transmit(
                            HsCodec.sealChannelFrame(
                                key,
                                HsChannelHeader(header.magic, 17, header.sequence, 1, 0),
                                body,
                                0,
                            ),
                        )
                        fileListener = listener
                        continue
                    }
                    val text = String(plain, Charsets.UTF_8)
                    if (text.uppercase().contains("CANCEL") || text.contains("取消")) {
                        throw HsException("对方取消了本次传输")
                    }
                }

                if (!progressed) Thread.sleep(10)

                if (!pendingMore && doneCount > 0 &&
                    doneCount - baseDone >= maxOf(expectedFiles.size, 1) && active == null
                ) {
                    val settled = doneAcked || doneAt == null || System.currentTimeMillis() - doneAt!! >= DONE_ACK_GRACE_MS
                    if (settled) break
                }
            }

            val expected = expectedFiles.size
            if (doneCount == 0) {
                throw HsException(
                    if (expected == 0) "等待对端开始传输超时（没收到文件清单）"
                    else "传输超时：清单 $expected 个文件，一个都没收完",
                )
            }
            if (pendingMore) {
                throw HsException("传输超时：还有后续文件未送达（已收 $doneCount 个）")
            }
            if (doneCount < expected && !doneAcked) {
                throw HsException(
                    "传输超时：清单 $expected 个文件，只收完 $doneCount 个（共 %.1f MB）".format(totalReceived / 1048576.0),
                )
            }
            val drain = if (doneAcked) DONE_DRAIN_MS else DONE_ACK_GRACE_MS
            runCatching { fileChannel?.gracefulClose(drain) }
            runCatching { byteChannel?.gracefulClose(DONE_DRAIN_MS) }
            runCatching { control.gracefulClose(drain) }
            callbacks.onProgress(totalReceived, maxOf(session.totalBytes, totalReceived))
            return HsReceiveResult(saved, totalReceived, clipInfo, clipText)
        } catch (e: Exception) {
            runCatching { activeFile?.discard() }
            runCatching { fileChannel?.close() }
            runCatching { byteChannel?.close() }
            runCatching { fileListener?.close() }
            runCatching { byteListener?.close() }
            runCatching { control.close() }
            partGuard.cleanup()
            if (e is HsException) throw e
            throw HsException("接收失败：${e.message ?: "未知错误"}")
        }
    }

    private fun takePendingCancel(control: HsChannel, key: ByteArray): String? {
        val deadline = System.currentTimeMillis() + 250
        while (System.currentTimeMillis() < deadline) {
            val frame = control.tryReadFrame(10) ?: continue
            if (HsCodec.frameModule(frame) != HsCodec.MODULE_ENVELOPE) continue
            val body = runCatching { HsCodec.openChannelFrame(frame, key).second }.getOrNull() ?: continue
            val fields = runCatching { HsTlv.list(body) }.getOrNull() ?: continue
            for ((tag, value) in fields) {
                if (tag != 1L) continue
                val cmds = runCatching { HsTlv.list(value) }.getOrNull() ?: continue
                for ((_, cmd) in cmds) {
                    val text = String(cmd, Charsets.UTF_8)
                    if (isCancelCommand(text)) return text
                }
            }
        }
        return null
    }

    private fun randomLong(): Long = HsCodec.le64(HsCrypto.randomBytes(8), 0)

    internal fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }
}
