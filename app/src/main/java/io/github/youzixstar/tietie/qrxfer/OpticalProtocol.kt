package io.github.youzixstar.tietie.qrxfer

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class OpticalException(message: String) : Exception(message)

/** Self-describing QR frame header (Decimen wire format v3, little-endian). */
data class FrameHeader(
    val sessionId: Int,
    val seq: Long,
    val k: Int,
    val blockLen: Int,
    val totalLen: Long,
    val payloadFnv: Int,
    val flags: Int,
)

sealed class FrameVerdict {
    object Ok : FrameVerdict()
    object Foreign : FrameVerdict()
    object Malformed : FrameVerdict()
    data class OlderSender(val version: Int) : FrameVerdict()
    data class NewerSender(val version: Int) : FrameVerdict()
    data class UnsupportedFlags(val flags: Int) : FrameVerdict()
}

/** Everything except `seq` that must hold steady inside one transfer stream. */
data class StreamIdentity(
    val sessionId: Int,
    val k: Int,
    val blockLen: Int,
    val totalLen: Long,
    val payloadFnv: Int,
    val criticalFlags: Int,
)

data class PackedFile(
    val container: ByteArray,
    val compression: String,
    val originalSize: Int,
    val transmittedSize: Int,
)

data class OpticalFile(
    val name: String,
    val type: String,
    val bytes: ByteArray,
    val sha256: ByteArray,
    val compression: String,
    val transmittedSize: Int,
)

/**
 * Decimen wire format v3: frame header, optical container (DCF2), and the
 * small deterministic helpers shared with the fountain layer. Implemented from
 * the published wire specification so it interoperates with decimen.app.
 */
object OpticalProtocol {
    const val HEADER_LEN = 22
    const val WIRE_VERSION = 3
    const val CRITICAL_FLAGS = 0x0F
    const val SUPPORTED_FLAGS = 0x00
    const val MAX_FILE_BYTES = 16 * 1024 * 1024
    const val SNIPPET_MEDIA_TYPE = "application/vnd.decimen.snippet"
    const val SNIPPET_FILE_NAME = "snippet.txt"

    private const val MAGIC0 = 0xD1
    private const val MAGIC1 = 0xC3
    private const val FILE_HEADER_LEN = 49
    private val FILE_MAGIC = byteArrayOf(0x44, 0x43, 0x46, 0x32) // DCF2

    // ------------------------------------------------------------------ frame

    fun packFrame(header: FrameHeader, block: ByteArray): ByteArray {
        val out = ByteArray(HEADER_LEN + block.size)
        out[0] = MAGIC0.toByte()
        out[1] = MAGIC1.toByte()
        out[2] = WIRE_VERSION.toByte()
        out[3] = header.flags.toByte()
        putU16(out, 4, header.sessionId)
        putU32(out, 6, header.seq)
        putU16(out, 10, header.k)
        putU16(out, 12, header.blockLen)
        putU32(out, 14, header.totalLen)
        putU32(out, 18, header.payloadFnv.toLong() and 0xFFFFFFFFL)
        System.arraycopy(block, 0, out, HEADER_LEN, block.size)
        return out
    }

    fun classifyFrame(bytes: ByteArray): FrameVerdict {
        if (bytes.size < 4 || (bytes[0].toInt() and 0xFF) != MAGIC0) return FrameVerdict.Foreign
        val magic1 = bytes[1].toInt() and 0xFF
        if (magic1 != MAGIC1) {
            return when (magic1) {
                0x0C -> FrameVerdict.OlderSender(1)
                0x0D -> FrameVerdict.OlderSender(2)
                else -> FrameVerdict.Foreign
            }
        }
        val version = bytes[2].toInt() and 0xFF
        if (version == 0) return FrameVerdict.Malformed
        if (version != WIRE_VERSION) {
            return if (version > WIRE_VERSION) {
                FrameVerdict.NewerSender(version)
            } else {
                FrameVerdict.OlderSender(version)
            }
        }
        val flags = bytes[3].toInt() and 0xFF
        val unknownCritical = flags and CRITICAL_FLAGS and SUPPORTED_FLAGS.inv()
        if (unknownCritical != 0) return FrameVerdict.UnsupportedFlags(unknownCritical)
        if (bytes.size <= HEADER_LEN) return FrameVerdict.Malformed
        val k = getU16(bytes, 10)
        val blockLen = getU16(bytes, 12)
        val totalLen = getU32(bytes, 14)
        if (k == 0 || blockLen == 0 || totalLen == 0L) return FrameVerdict.Malformed
        if (bytes.size != HEADER_LEN + blockLen) return FrameVerdict.Malformed
        return FrameVerdict.Ok
    }

    fun verdictMessage(verdict: FrameVerdict): String? = when (verdict) {
        is FrameVerdict.OlderSender -> "对方使用较旧的格式（v${verdict.version}），请更新发送端"
        is FrameVerdict.NewerSender -> "对方使用较新的格式（v${verdict.version}），请更新本应用"
        is FrameVerdict.UnsupportedFlags -> "对方使用了不支持的格式特性，请更新本应用"
        else -> null
    }

    fun parseFrame(bytes: ByteArray): Pair<FrameHeader, ByteArray>? {
        if (classifyFrame(bytes) != FrameVerdict.Ok) return null
        val header = FrameHeader(
            sessionId = getU16(bytes, 4),
            seq = getU32(bytes, 6),
            k = getU16(bytes, 10),
            blockLen = getU16(bytes, 12),
            totalLen = getU32(bytes, 14),
            payloadFnv = getU32(bytes, 18).toInt(),
            flags = bytes[3].toInt() and 0xFF,
        )
        val block = bytes.copyOfRange(HEADER_LEN, bytes.size)
        return header to block
    }

    fun streamIdentity(h: FrameHeader): StreamIdentity = StreamIdentity(
        sessionId = h.sessionId,
        k = h.k,
        blockLen = h.blockLen,
        totalLen = h.totalLen,
        payloadFnv = h.payloadFnv,
        criticalFlags = h.flags and CRITICAL_FLAGS,
    )

    // ------------------------------------------------------------------ helpers

    fun fnv1a(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var h = 0x811C9DC5.toInt()
        val end = offset + length
        for (i in offset until end) {
            h = h xor (bytes[i].toInt() and 0xFF)
            h *= 0x01000193
        }
        return h
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun splitmix32(seed: Int): SplitMix32 = SplitMix32(seed)

    /** Deterministic PRNG matching the reference implementation bit for bit. */
    class SplitMix32(seed: Int) {
        private var s = seed

        fun next(): Int {
            s += 0x9E3779B9.toInt()
            var t = s xor (s ushr 16)
            t *= 0x21F0AAAD
            t = t xor (t ushr 15)
            t *= 0x735A2D97
            t = t xor (t ushr 15)
            return t
        }
    }

    fun unsignedMod(value: Int, mod: Int): Int =
        ((value.toLong() and 0xFFFFFFFFL) % mod).toInt()

    // ------------------------------------------------------------------ container

    fun packFile(name: String, type: String, bytes: ByteArray): PackedFile {
        if (bytes.isEmpty()) throw OpticalException("文件为空")
        if (bytes.size > MAX_FILE_BYTES) {
            throw OpticalException("文件过大（上限 ${MAX_FILE_BYTES / 1024 / 1024} MB）")
        }
        val nameBytes = safeFileName(name).toByteArray(Charsets.UTF_8)
        val typeBytes = (type.ifBlank { "application/octet-stream" }).toByteArray(Charsets.UTF_8)
        if (nameBytes.size > 0xFFFF || typeBytes.size > 0xFFFF) {
            throw OpticalException("文件名或类型过长")
        }

        val tryGzip = bytes.size >= 768 && !isPrecompressedType(type)
        val compressed = if (tryGzip) runCatching { gzip(bytes) }.getOrNull() else null
        val useGzip = compressed != null && compressed.size + 64 < bytes.size
        val transmitted = if (useGzip) compressed!! else bytes

        val out = ByteArray(FILE_HEADER_LEN + nameBytes.size + typeBytes.size + transmitted.size)
        System.arraycopy(FILE_MAGIC, 0, out, 0, FILE_MAGIC.size)
        out[4] = if (useGzip) 1 else 0
        putU16(out, 5, nameBytes.size)
        putU16(out, 7, typeBytes.size)
        putU32(out, 9, bytes.size.toLong())
        putU32(out, 13, transmitted.size.toLong())
        System.arraycopy(sha256(bytes), 0, out, 17, 32)
        System.arraycopy(nameBytes, 0, out, FILE_HEADER_LEN, nameBytes.size)
        val typeOffset = FILE_HEADER_LEN + nameBytes.size
        System.arraycopy(typeBytes, 0, out, typeOffset, typeBytes.size)
        System.arraycopy(transmitted, 0, out, typeOffset + typeBytes.size, transmitted.size)
        return PackedFile(
            container = out,
            compression = if (useGzip) "gzip" else "none",
            originalSize = bytes.size,
            transmittedSize = transmitted.size,
        )
    }

    fun unpackFile(container: ByteArray): OpticalFile {
        if (container.size < FILE_HEADER_LEN) throw OpticalException("容器长度不足")
        for (i in FILE_MAGIC.indices) {
            if (container[i] != FILE_MAGIC[i]) throw OpticalException("容器标识错误")
        }
        val compressionByte = container[4].toInt() and 0xFF
        if (compressionByte > 1) throw OpticalException("未知压缩方式")
        val compression = if (compressionByte == 1) "gzip" else "none"
        val nameLen = getU16(container, 5)
        val typeLen = getU16(container, 7)
        val fileLength = getU32(container, 9)
        val transmittedLength = getU32(container, 13)
        val dataOffset = FILE_HEADER_LEN + nameLen + typeLen
        if (fileLength == 0L || fileLength > MAX_FILE_BYTES ||
            transmittedLength == 0L || transmittedLength > MAX_FILE_BYTES ||
            dataOffset.toLong() + transmittedLength != container.size.toLong()
        ) {
            throw OpticalException("容器长度不匹配")
        }
        val transmitted = container.copyOfRange(dataOffset, container.size)
        val data = if (compression == "gzip") {
            if (transmitted.size < 18) throw OpticalException("gzip 数据不完整")
            val trailer = getU32(transmitted, transmitted.size - 4)
            if (trailer != fileLength) throw OpticalException("gzip 原始长度不匹配")
            gunzip(transmitted, fileLength.toInt())
        } else {
            transmitted
        }
        if (data.size.toLong() != fileLength) throw OpticalException("解压后长度不匹配")
        val name = safeFileName(String(container, FILE_HEADER_LEN, nameLen, Charsets.UTF_8))
        val type = String(container, FILE_HEADER_LEN + nameLen, typeLen, Charsets.UTF_8)
            .ifEmpty { "application/octet-stream" }
        return OpticalFile(
            name = name,
            type = type,
            bytes = data,
            sha256 = container.copyOfRange(17, 49),
            compression = compression,
            transmittedSize = transmittedLength.toInt(),
        )
    }

    fun verifyFile(file: OpticalFile): Boolean =
        sha256(file.bytes).contentEquals(file.sha256)

    fun isSnippet(file: OpticalFile): Boolean = file.type == SNIPPET_MEDIA_TYPE

    fun safeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString {
            for (ch in base) {
                if (ch.code >= 0x20 && ch.code != 0x7F) append(ch)
            }
        }.trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "transfer.bin" else cleaned
    }

    fun isPrecompressedType(type: String): Boolean {
        val media = type.substringBefore(';').trim().lowercase(Locale.US)
        if (media.startsWith("video/")) return true
        if (media.startsWith("image/")) {
            return !Regex("^image/(bmp|x-ms-bmp|svg\\+xml|tiff|x-icon|vnd\\.microsoft\\.icon)$").matches(media)
        }
        if (media.startsWith("audio/")) {
            return !Regex("^audio/(wav|x-wav|wave|vnd\\.wave|aiff|x-aiff|basic|l16)$").matches(media)
        }
        if (media.startsWith("application/vnd.openxmlformats-officedocument.")) return true
        if (media.startsWith("application/vnd.oasis.opendocument.")) return true
        if (media.endsWith("+zip")) return true
        return media in PRECOMPRESSED_TYPES
    }

    private val PRECOMPRESSED_TYPES = setOf(
        "application/gzip",
        "application/java-archive",
        "application/vnd.rar",
        "application/x-7z-compressed",
        "application/x-brotli",
        "application/x-bzip",
        "application/x-bzip2",
        "application/x-gzip",
        "application/x-lzma",
        "application/x-rar-compressed",
        "application/x-xz",
        "application/x-zip-compressed",
        "application/zip",
        "application/zstd",
    )

    private fun gzip(bytes: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(bytes) }
        return bos.toByteArray()
    }

    private fun gunzip(bytes: ByteArray, maxBytes: Int): ByteArray {
        GZIPInputStream(bytes.inputStream()).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw OpticalException("解压后超过声明长度")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun getU16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun getU32(bytes: ByteArray, offset: Int): Long =
        (getU16(bytes, offset).toLong()) or (getU16(bytes, offset + 2).toLong() shl 16)

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32(bytes: ByteArray, offset: Int, value: Long) {
        putU16(bytes, offset, (value and 0xFFFF).toInt())
        putU16(bytes, offset + 2, ((value ushr 16) and 0xFFFF).toInt())
    }

    @Suppress("unused")
    private fun IOException.messageOrSelf(): String = message ?: javaClass.simpleName
}
