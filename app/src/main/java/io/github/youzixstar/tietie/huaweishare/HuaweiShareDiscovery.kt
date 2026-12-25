package io.github.youzixstar.tietie.huaweishare

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.Inet4Address
import java.net.NetworkInterface

internal class HsNic(val ip: String, val prefixLength: Int, val interfaceName: String = "") {
    private val ipInt = ipv4ToInt(ip) ?: 0
    private val maskInt: Int = if (prefixLength == 0) 0 else (-1 shl (32 - prefixLength))

    fun contains(other: String): Boolean {
        if (prefixLength <= 0 || prefixLength >= 32) return false
        val v = ipv4ToInt(other) ?: return false
        return (v and maskInt) == (ipInt and maskInt)
    }

    fun broadcast(): String = intToIpv4(ipInt or maskInt.inv())

    companion object {
        fun ipv4ToInt(text: String): Int? {
            val parts = text.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return null
            return (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
        }

        fun intToIpv4(v: Int): String =
            "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
    }
}

internal data class HsPeerInfo(
    val id: String,
    val host: String,
    val port: Int,
    val name: String,
    val brand: String = "HUAWEI",
    val kind: String,
    val accepts: Boolean,
    val lastSeen: Long = System.currentTimeMillis(),
)

internal class HsParsedBeacon(
    val peer: HsPeerInfo,
    val confirmable: Boolean,
    val messageId: ByteArray,
)

internal object HsDiscovery {
    const val PORT = 5684
    const val MULTICAST = "224.0.0.1"
    const val SHARE_CAPABILITY_BIT = 256
    private const val CAPABILITY_BITS = 455
    private const val DEVICE_TYPE_PC = 12

    fun isDiscoveryPacket(data: ByteArray): Boolean =
        data.size >= 32 && containsBytes(data, "device_discover".toByteArray(Charsets.US_ASCII))

    private fun containsBytes(data: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append(String.format("\\u%04x", ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun summaryHex(identity: String): String =
        HsCrypto.hexUpper(HsCrypto.sha1(identity.toByteArray(Charsets.UTF_8)))

    private fun pushOption(out: MutableList<Byte>, delta: Int, value: ByteArray) {
        val len = value.size
        when {
            len < 13 -> out.add(((delta shl 4) or len).toByte())
            len < 269 -> {
                out.add(((delta shl 4) or 13).toByte())
                out.add((len - 13).toByte())
            }
            else -> {
                out.add(((delta shl 4) or 14).toByte())
                out.add(((len - 269) ushr 8).toByte())
                out.add((len - 269).toByte())
            }
        }
        for (b in value) out.add(b)
    }

    fun buildBeacon(
        localIp: String,
        port: Int,
        identity: String,
        name: String,
        discovering: Boolean,
    ): ByteArray {
        val seqNo = (HsCrypto.randomBytes(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) })
        val deviceId = "{\"UDID\":\"$identity\"}"
        val mode = if (discovering) 1 else 10
        val clippedName = name.take(60)
        val json = buildString {
            append("{\"deviceId\":").append(jsonString(deviceId))
            append(",\"devicename\":").append(jsonString(clippedName))
            append(",\"type\":").append(DEVICE_TYPE_PC)
            append(",\"hicomversion\":\"\"")
            append(",\"mode\":").append(mode)
            append(",\"deviceHash\":\"\"")
            append(",\"serviceData\":\"port:").append(port).append(",\"")
            if (discovering) {
                append(",\"extendServiceData\":\"summary:").append(summaryHex(identity))
                    .append(",nbVer:9,OH:1,icon:1,abl:31,rssi:-58\"")
            } else {
                append(",\"extendServiceData\":\"osType:2,nbVer:9,rssi:-58,abl:8\"")
            }
            append(",\"wlanIp\":").append(jsonString(localIp))
            append(",\"capabilityBitmap\":[").append(CAPABILITY_BITS).append("]")
            append(",\"bType\":5")
            append(",\"seqNo\":").append(seqNo)
            append("}")
        }
        val out = ArrayList<Byte>(32 + json.length)
        if (discovering) {
            out.add(0x50); out.add(0x02)
            val rnd = HsCrypto.randomBytes(2)
            out.add(rnd[0]); out.add(rnd[1])
            pushOption(out, 3, localIp.toByteArray(Charsets.UTF_8))
            pushOption(out, 8, "device_discover".toByteArray(Charsets.US_ASCII))
            out.add(0xFF.toByte())
        } else {
            val token = HsCrypto.randomBytes(4)
            out.add(0x42); out.add(0x02)
            for (b in token) out.add(b)
            out.add(0xBD.toByte()); out.add(0x02)
            for (b in "device_discover".toByteArray(Charsets.US_ASCII)) out.add(b)
            out.add(0x11); out.add(0x32)
            out.add(0xFF.toByte())
        }
        for (b in json.toByteArray(Charsets.UTF_8)) out.add(b)
        return out.toByteArray()
    }

    fun buildAdvertisementQuery(
        localIp: String,
        port: Int,
        identity: String,
        name: String,
    ): ByteArray {
        val token = HsCrypto.randomBytes(4)
        val seqNo = HsCrypto.randomBytes(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
        val deviceId = "{\"UDID\":\"$identity\"}"
        val json = buildString {
            append("{\"deviceId\":").append(jsonString(deviceId))
            append(",\"devicename\":").append(jsonString(name.take(60)))
            append(",\"type\":").append(DEVICE_TYPE_PC)
            append(",\"hicomversion\":\"\",\"mode\":1,\"deviceHash\":\"\"")
            append(",\"serviceData\":\"port:").append(port).append(",\"")
            append(",\"extendServiceData\":\"osType:2,nbVer:9,rssi:-58,abl:8\"")
            append(",\"wlanIp\":").append(jsonString(localIp))
            append(",\"capabilityBitmap\":[").append(CAPABILITY_BITS).append("]")
            append(",\"bType\":5,\"seqNo\":").append(seqNo)
            append(",\"coapUri\":\"coap://").append(localIp).append("/device_discover\"")
            append("}")
        }
        val out = ArrayList<Byte>(32 + json.length)
        out.add(0x42); out.add(0x02)
        for (b in token) out.add(b)
        out.add(0xBD.toByte()); out.add(0x02)
        for (b in "device_discover".toByteArray(Charsets.US_ASCII)) out.add(b)
        out.add(0x11); out.add(0x32)
        out.add(0xFF.toByte())
        for (b in json.toByteArray(Charsets.UTF_8)) out.add(b)
        return out.toByteArray()
    }

    fun ack(messageId: ByteArray): ByteArray = byteArrayOf(0x60, 0x00, messageId[0], messageId[1])

    private fun readExtended(nibble: Int, data: ByteArray, offset: Int): Pair<Int, Int> = when {
        nibble < 13 -> nibble to offset
        nibble == 13 -> {
            if (offset >= data.size) throw HsException("发现包被截断")
            ((data[offset].toInt() and 0xFF) + 13) to (offset + 1)
        }
        nibble == 14 -> {
            if (offset + 2 > data.size) throw HsException("发现包被截断")
            (((data[offset].toInt() and 0xFF) shl 8) + (data[offset + 1].toInt() and 0xFF) + 269) to (offset + 2)
        }
        else -> throw HsException("发现包选项长度非法")
    }

    private fun parseOptions(data: ByteArray, start: Int): Pair<Int, Map<Int, ByteArray>> {
        var offset = start
        var number = 0
        val options = LinkedHashMap<Int, ByteArray>()
        while (offset < data.size && (data[offset].toInt() and 0xFF) != 0xFF) {
            val initial = data[offset].toInt() and 0xFF
            offset++
            val (delta, o1) = readExtended(initial ushr 4, data, offset)
            offset = o1
            number += delta
            val (len, o2) = readExtended(initial and 0x0F, data, offset)
            offset = o2
            if (offset + len > data.size || options.size >= 16) throw HsException("发现包选项越界")
            options[number] = data.copyOfRange(offset, offset + len)
            offset += len
        }
        return offset to options
    }

    fun parseBeacon(data: ByteArray, host: String, nics: List<HsNic>): HsParsedBeacon {
        val src = HsNic.ipv4ToInt(host) ?: throw HsException("来源地址非法")
        if (nics.any { HsNic.ipv4ToInt(it.ip) == src }) throw HsException("本机自己的广播")
        if (nics.none { it.contains(host) }) throw HsException("源地址不在本网段")
        if (data.size < 4) throw HsException("发现包过短")
        val first = data[0].toInt() and 0xFF
        if ((first ushr 6) != 1 || (first and 0x0F) > 8) throw HsException("发现包类型非法")
        val messageType = (first ushr 4) and 3
        val tokenSize = first and 0x0F
        if (messageType > 1 || (data[1].toInt() and 0xFF) != 2 || 4 + tokenSize > data.size) {
            throw HsException("发现包头部非法")
        }
        var offset = 4 + tokenSize
        val (marker, options) = parseOptions(data, offset)
        offset = marker
        val tagValue = options[11]
        if (tagValue == null || !tagValue.contentEquals("device_discover".toByteArray(Charsets.US_ASCII))) {
            throw HsException("发现包缺少 device_discover")
        }
        if (offset >= data.size) throw HsException("发现包缺少负载")
        val payloadStart = offset + 1
        if (payloadStart > data.size) throw HsException("发现包负载缺失")
        var payload = data.copyOfRange(payloadStart, data.size)
        if (payload.isNotEmpty() && payload.last().toInt() == 0) payload = payload.copyOf(payload.size - 1)
        val obj = try {
            Json.parseToJsonElement(String(payload, Charsets.UTF_8)).jsonObject
        } catch (_: Exception) {
            throw HsException("发现包 JSON 非法")
        }
        if (obj["wlanIp"]?.stringOrNull != host) throw HsException("广播地址与源 IP 不一致")
        if (obj["bType"]?.longOrNull != 5L) throw HsException("发现包 bType 非法")
        val caps = obj["capabilityBitmap"] as? JsonArray ?: throw HsException("发现包缺少能力位")
        if (caps.isEmpty() || caps.size > 4) throw HsException("发现包能力位数量非法")
        val firstCap = (caps[0] as? JsonPrimitive)?.longOrNull ?: 0L
        val kind = when (obj["type"]?.longOrNull) {
            12L -> "computer"
            14L -> "phone"
            17L -> "tablet"
            else -> "unknown"
        }
        val accepts = (firstCap and SHARE_CAPABILITY_BIT.toLong()) != 0L
        val service = obj["serviceData"]?.stringOrNull ?: ""
        val port = service.split(',').map { it.trim() }.firstOrNull { it.startsWith("port:") }
            ?.removePrefix("port:")?.toIntOrNull() ?: throw HsException("发现包缺少端口")
        val name = obj["devicename"]?.stringOrNull ?: "HUAWEI"
        val deviceId = obj["deviceId"]?.stringOrNull?.let { raw ->
            runCatching {
                val nested = Json.parseToJsonElement(raw).jsonObject
                nested["UDID"]?.stringOrNull?.trim() ?: ""
            }.getOrNull() ?: ""
        } ?: ""
        val peer = HsPeerInfo(id = deviceId, host = host, port = port, name = name, kind = kind, accepts = accepts)
        return HsParsedBeacon(peer, messageType == 0, byteArrayOf(data[2], data[3]))
    }

    fun parseBeaconOrNull(data: ByteArray, host: String, nics: List<HsNic>): HsParsedBeacon? =
        try {
            parseBeacon(data, host, nics)
        } catch (_: Exception) {
            null
        }

    private val JsonElement?.stringOrNull: String?
        get() = (this as? JsonPrimitive)?.contentOrNull
    private val JsonElement?.longOrNull: Long?
        get() = (this as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    fun currentNics(): List<HsNic> {
        val out = ArrayList<HsNic>()
        val networks = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return out
        for (ni in java.util.Collections.list(networks)) {
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in ni.interfaceAddresses) {
                val ip = addr.address
                if (ip !is Inet4Address) continue
                if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isAnyLocalAddress) continue
                val prefix = addr.networkPrefixLength.toInt()
                if (prefix <= 0 || prefix >= 32) continue
                val nic = HsNic(ip.hostAddress ?: continue, prefix, ni.name)
                if (out.none { it.ip == nic.ip }) out.add(nic)
                if (out.size >= 16) break
            }
            if (out.size >= 16) break
        }
        return out
    }
}
