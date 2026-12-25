package io.github.youzixstar.tietie.huaweishare

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal enum class HsPeerKind { HARMONY, APPLE }

internal class HsSenderSession(
    val channel: HsChannel,
    val key: ByteArray,
    val deviceHash: ByteArray,
    val localIp: String,
    val identity: String,
    val nodeId: String,
    val peerKind: HsPeerKind,
    val isTablet: Boolean,
    val mgfSha1: Boolean,
)

internal class HsReceiveSession(
    val fileCount: Int,
    val folders: Int,
    val totalBytes: Long,
    val sessionKey: ByteArray,
    val deviceHash: ByteArray,
    val peer: String,
    val accepted: Boolean,
    val peerApple: Boolean,
)

internal object HsHandshake {
    const val PKG_NAME = "ohos.InterConnection.iShare"
    const val SRC_BUS = "IShareEcologyAuthSession"
    const val BYTES_BUS = "IShareReceiverBytesSession"
    const val FILE_BUS = "IShareReceiverFileSession"
    const val AUTH_STATE_KEY = "AUTH_START_STATE"

    fun jsonText(bytes: ByteArray): JsonObject? = try {
        var end = bytes.size
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        Json.parseToJsonElement(String(bytes, 0, end, Charsets.UTF_8)).jsonObject
    } catch (_: Exception) {
        null
    }

    private fun jsonStringField(obj: JsonObject, key: String): String? =
        runCatching { obj[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private fun jsonIntField(obj: JsonObject, key: String): Int? =
        runCatching { obj[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() }.getOrNull()

    fun openingPayload(identity: String): ByteArray {
        val body = "{\"CODE\":4,\"DEVICE_ID\":\"$identity\",\"PEER_NETWORK_ID\":\"$identity\"," +
            "\"PKG_NAME\":\"$PKG_NAME\",\"SRC_BUS_NAME\":\"$SRC_BUS\",\"DST_BUS_NAME\":\"$SRC_BUS\"," +
            "\"REQ_ID\":\"0\",\"API_VERSION\":2,\"MTU_SIZE\":39968,\"ROUTE_TYPE\":2}"
        return HsCodec.encodeFrame(8, 1, 0, body.toByteArray(Charsets.UTF_8) + byteArrayOf(0))
    }

    fun openingAckPayload(identity: String): ByteArray {
        val id = identity.lowercase()
        val body = "{\"CODE\":4,\"DEVICE_ID\":\"$id\",\"PEER_NETWORK_ID\":\"$id\",\"API_VERSION\":2," +
            "\"PKG_NAME\":\"$PKG_NAME\",\"SRC_BUS_NAME\":\"ohos.InterConnection.iShare\"," +
            "\"DST_BUS_NAME\":\"$SRC_BUS\",\"REQ_ID\":\"0\",\"MTU_SIZE\":39968,\"ROUTE_TYPE\":2}"
        return HsCodec.encodeFrame(8, 0, 1, body.toByteArray(Charsets.UTF_8) + byteArrayOf(0))
    }

    fun capabilityFrame(deviceHash: ByteArray, appleForm: Boolean, osVersion: String, machine: String): ByteArray {
        val fields = ArrayList<Byte>()
        if (appleForm) {
            fields.addAll(HsTlv.encode(1, "").toList())
            fields.addAll(HsTlv.encode(5, "TRUE").toList())
            fields.addAll(HsTlv.encode(6, "ENABLE").toList())
        } else {
            fields.addAll(HsTlv.encode(1, "1").toList())
            fields.addAll(HsTlv.encode(2, "1.0.0").toList())
            fields.addAll(HsTlv.encode(3, osVersion).toList())
            fields.addAll(HsTlv.encode(4, machine).toList())
        }
        val payload = HsTlv.encode(2, fields.toByteArray())
        return HsCodec.sealHandshakeEnvelope(deviceHash, payload, 2)
    }

    fun capabilityAckFrame(deviceHash: ByteArray): ByteArray =
        HsCodec.sealHandshakeEnvelope(deviceHash, HsTlv.encode(3, HsTlv.encode(1, "")), 0)

    fun publicKeyFrame(deviceHash: ByteArray, publicDer: ByteArray, sequence: Long): ByteArray {
        val payload = HsTlv.encode(6, HsTlv.encode(1, publicDer))
        return HsCodec.sealHandshakeEnvelope(deviceHash, payload, sequence)
    }

    private fun extractPeerPublic(frame: ByteArray): ByteArray {
        val env = HsCodec.openEnvelope(frame)
        if (env.mode != 0) throw HsException("公钥信封模式非法")
        val inner = HsTlv.requireSingle(HsTlv.requireSingle(env.body, 6), 2)
        return inner
    }

    private fun secureVersion(capabilityResponse: ByteArray): Int? {
        return try {
            val env = HsCodec.openEnvelope(capabilityResponse)
            if (env.mode != 0) return null
            val fields = HsTlv.requireSingle(env.body, 3)
            val list = HsTlv.list(fields)
            val first = list.firstOrNull() ?: return null
            if (first.first != 1L || first.second.size > 10) return null
            val text = String(first.second, Charsets.UTF_8).trim()
            if (text.isEmpty()) 0 else text.toIntOrNull()?.and(1) ?: 0
        } catch (_: Exception) {
            null
        }
    }

    private fun buildMode3Envelope(deviceHash: ByteArray, body: ByteArray, sequence: Long): ByteArray {
        val metadata = HsTlv.encode(1, HsCrypto.randomBytes(8))
        val payload = ArrayList<Byte>()
        payload.addAll(deviceHash.toList())
        payload.addAll(HsVarInt.encode(1).toList())
        payload.addAll(HsVarInt.encode(101).toList())
        payload.addAll(HsVarInt.encode(3).toList())
        payload.addAll(HsVarInt.encode(metadata.size.toLong()).toList())
        payload.addAll(metadata.toList())
        payload.addAll(HsVarInt.encode(body.size.toLong()).toList())
        payload.addAll(body.toList())
        return HsCodec.encodeFrame(HsCodec.MODULE_ENVELOPE, sequence, 0, payload.toByteArray())
    }

    /** Runs the sender side of the authentication handshake against peerIp:peerPort. */
    fun connectSender(
        identity: HuaweiShareIdentity,
        displayName: String,
        peerIp: String,
        peerPort: Int,
        log: (String) -> Unit = {},
    ): HsSenderSession {
        val local = HsCodec.localIpv4(peerIp)
        log("本机地址: $local")
        val channel = HsChannel.connect(peerIp, peerPort, 8000)
        try {
            channel.transmit(openingPayload(identity.identity))
            val ack = channel.readFrame(10_000)
            if (HsCodec.frameModule(ack) != 8 || HsCodec.frameFlags(ack) != 1) {
                throw HsException("对方拒绝建立认证通道（可能正忙）")
            }
            val ackJson = jsonText(HsCodec.framePayload(ack))
            val routeType = ackJson?.let { jsonIntField(it, "ROUTE_TYPE") } ?: 0
            val isTablet = routeType == 2
            val peerKind = if (isTablet) HsPeerKind.APPLE else HsPeerKind.HARMONY
            log(if (isTablet) "对端 ROUTE_TYPE=2，按 Apple 档处理" else "对端 ROUTE_TYPE=0，按鸿蒙档处理")

            val osVersion = "10.0"
            val machine = "ARM64"
            channel.transmit(capabilityFrame(identity.deviceHashBytes, appleForm = isTablet, osVersion = osVersion, machine = machine))

            var capabilityResponse = channel.readFrame(12_000)
            val capProbe = HsCodec.envelopeMode(capabilityResponse) == 2
            if (capProbe) {
                log("收到 mode=2 探针，不回显，直接发公钥")
            } else {
                val env = HsCodec.openEnvelope(capabilityResponse)
                if (env.mode != 0) throw HsException("对方未回应能力协商")
                val list = HsTlv.list(env.body)
                val hasCapTag = list.any { it.first == 3L }
                val isNextRecv = list.any { it.first == 1L && containsBytes(it.second, "next_recv".toByteArray()) }
                if (!hasCapTag && !isNextRecv) throw HsException("对方未回应能力协商")
                if (isNextRecv) {
                    log("收到 next_recv，等预交换探针（mode=2）后再发公钥")
                    val deadline = System.currentTimeMillis() + 8000
                    var gotProbe = false
                    while (System.currentTimeMillis() < deadline) {
                        val f = channel.tryReadFrame(200) ?: continue
                        if (HsCodec.envelopeMode(f) == 2) {
                            capabilityResponse = f
                            gotProbe = true
                            break
                        }
                    }
                    if (!gotProbe) throw HsException("对方还在处理上一个分享，稍后自动重试")
                }
            }

            channel.transmit(publicKeyFrame(identity.deviceHashBytes, identity.publicDer, 3))

            var peerPublicResponse: ByteArray? = null
            val pubDeadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < pubDeadline) {
                val frame = channel.readFrame((pubDeadline - System.currentTimeMillis()).coerceAtLeast(500))
                if (HsCodec.envelopeMode(frame) == 2) continue
                peerPublicResponse = frame
                break
            }
            val peerPubFrame = peerPublicResponse ?: throw HsException("等待对方公钥超时")

            val peerDer = extractPeerPublic(peerPubFrame)
            val peerKey = HsCrypto.publicKeyFromDer(peerDer)
            val mgfSha1 = if (peerKind == HsPeerKind.APPLE) {
                false
            } else {
                val v = secureVersion(capabilityResponse)
                if (v == null) true else v == 1
            }

            val nonce = HsCrypto.randomBytes(16)
            val tempKey = HsCrypto.randomBytes(32)
            val innerPlain = nonce + tempKey
            val oaepPlain = HsTlv.encode(6, HsTlv.encode(3, innerPlain))
            val cipher = HsCrypto.oaepEncrypt(peerKey, oaepPlain, mgfSha1)
            channel.transmit(buildMode3Envelope(identity.deviceHashBytes, cipher, 4))

            val response = channel.readFrame(10_000)
            val env = HsCodec.openEnvelope(response)
            if (env.mode != 3) throw HsException("期望 RSA 回应")
            val decrypted = HsCrypto.oaepDecrypt(identity.privateKey, env.body, mgfSha1)
            val encryptedSession = HsTlv.requireSingle(HsTlv.requireSingle(decrypted, 6), 4)
            val session = HsCrypto.aesGcmOpen(tempKey, nonce, encryptedSession)
            if (session.size != 32) throw HsException("会话密钥长度异常")
            log("挑战完成：mgf_sha1=$mgfSha1")
            return HsSenderSession(
                channel = channel,
                key = session,
                deviceHash = identity.deviceHashBytes,
                localIp = local,
                identity = identity.identity,
                nodeId = identity.nodeId,
                peerKind = peerKind,
                isTablet = isTablet,
                mgfSha1 = mgfSha1,
            )
        } catch (e: Exception) {
            runCatching { channel.shutdown() }
            throw e
        }
    }

    private fun containsBytes(data: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || data.size < needle.size) return false
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /** Runs the receiver side of the authentication handshake on an accepted control channel. */
    fun acceptReceiver(
        channel: HsChannel,
        identity: HuaweiShareIdentity,
        accept: Boolean,
        timeoutMs: Long = 15_000,
    ): HsReceiveSession {
        var opening = channel.readFrame(timeoutMs)
        var authRound = 0
        var request: JsonObject
        while (true) {
            val module = HsCodec.frameModule(opening)
            val body = HsCodec.framePayload(opening)
            val obj = jsonText(body) ?: throw HsException("开场请求不是 JSON")
            if (jsonIntField(obj, "CODE") == 4) {
                request = obj
                break
            }
            val hasAuthState = obj.containsKey(AUTH_STATE_KEY)
            if (hasAuthState || module == 1) {
                authRound++
                if (authRound > 6) throw HsException("认证帧连续 $authRound 轮仍未进入建链")
                opening = channel.readFrame(timeoutMs)
                continue
            }
            throw HsException("不支持的开场请求")
        }
        val peerApple = jsonStringField(request, "PKG_NAME") == "com.huawei.nearby"
        val publicDer = identity.publicDer
        val deviceHash = identity.deviceHashBytes

        channel.transmit(openingAckPayload(identity.identity))

        val capabilityRequest = channel.readFrame(timeoutMs)
        val capEnv = HsCodec.openEnvelope(capabilityRequest)
        if (capEnv.mode != 0) throw HsException("能力协商格式非法")
        HsTlv.requireSingle(capEnv.body, 2)
        channel.transmit(capabilityAckFrame(deviceHash))

        val publicRequest = channel.readFrame(timeoutMs)
        val pubEnv = HsCodec.openEnvelope(publicRequest)
        if (pubEnv.mode != 0) throw HsException("公钥请求格式非法")
        val peerDer = HsTlv.requireSingle(HsTlv.requireSingle(pubEnv.body, 6), 1)
        val peerKey = HsCrypto.publicKeyFromDer(peerDer)

        channel.transmit(HsCodec.sealHandshakeEnvelope(deviceHash, HsTlv.encode(6, HsTlv.encode(2, publicDer)), 0))

        val challengeFrame = channel.readFrame(timeoutMs)
        val challengeEnv = HsCodec.openEnvelope(challengeFrame)
        if (challengeEnv.mode != 3) throw HsException("挑战请求格式非法")
        val decrypted = HsCrypto.oaepDecrypt(identity.privateKey, challengeEnv.body, mgfSha1 = false)
        val authPayload = HsTlv.requireSingle(HsTlv.requireSingle(decrypted, 6), 3)
        if (authPayload.size != 48) throw HsException("挑战负载长度非法")
        val nonce = authPayload.copyOfRange(0, 16)
        val peerTempKey = authPayload.copyOfRange(16, 48)
        val sessionKey = HsCrypto.randomBytes(32)
        val encrypted = HsCrypto.aesGcmSeal(peerTempKey, nonce, sessionKey)
        val wrapped = HsCrypto.oaepEncrypt(
            peerKey,
            HsTlv.encode(6, HsTlv.encode(4, encrypted)),
            mgfSha1 = false,
        )
        channel.transmit(buildMode3Envelope(deviceHash, wrapped, 0))

        val offerFrame = channel.readFrame(24_000)
        val plain = HsCodec.openChannelFrame(offerFrame, sessionKey).second
        val offerTlv = HsTlv.requireSingle(plain, 7)
        val offer = HsCodec.parseOffer(offerTlv)
        return HsReceiveSession(
            fileCount = offer.count,
            folders = offer.folders,
            totalBytes = offer.total,
            sessionKey = sessionKey,
            deviceHash = deviceHash,
            peer = channel.peer,
            accepted = accept,
            peerApple = peerApple,
        )
    }
}
