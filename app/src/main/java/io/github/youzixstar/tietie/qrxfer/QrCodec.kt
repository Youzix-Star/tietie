package io.github.youzixstar.tietie.qrxfer

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.Binarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.ByteMatrix
import com.google.zxing.qrcode.encoder.Encoder

/** QR layer for optical frames: ECC L, pinned mask, one module per pixel. */
object QrCodec {
    const val QUIET_ZONE_MODULES = 4
    private const val PINNED_MASK_PATTERN = 4
    private const val BLACK = 0xFF000000.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()

    class Encoded(val matrix: ByteMatrix, val version: Int)

    fun encode(bytes: ByteArray, version: Int?): Encoded {
        val hints = HashMap<EncodeHintType, Any>()
        hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.L
        // No CHARACTER_SET hint: ZXing's default byte encoding is already
        // ISO-8859-1, and passing it explicitly adds an ECI header that
        // shrinks the v40-L ceiling below 2953 bytes.
        hints[EncodeHintType.QR_MASK_PATTERN] = PINNED_MASK_PATTERN
        if (version != null) hints[EncodeHintType.QR_VERSION] = version
        val qr = Encoder.encode(
            String(bytes, Charsets.ISO_8859_1),
            ErrorCorrectionLevel.L,
            hints,
        )
        return Encoded(qr.matrix, qr.version.versionNumber)
    }

    fun renderBitmap(matrix: ByteMatrix, quietZone: Int = QUIET_ZONE_MODULES): Bitmap {
        val mw = matrix.width
        val mh = matrix.height
        val size = maxOf(mw, mh) + 2 * quietZone
        val pixels = IntArray(size * size) { WHITE }
        for (y in 0 until mh) {
            val row = (y + quietZone) * size + quietZone
            for (x in 0 until mw) {
                if (matrix.get(x, y).toInt() != 0) pixels[row + x] = BLACK
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    class Decoded(val bytes: ByteArray, val bounds: Bounds?)

    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
    )
    private val decodeHintsHarder: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )

    /** Decodes one luminance frame; returns the exact QR byte payload. */
    fun decode(luminance: ByteArray, width: Int, height: Int): ByteArray? =
        decodeDetailed(luminance, width, height, null, tryHarder = true)?.bytes

    /**
     * Decodes one luminance frame, optionally restricted to [crop] in frame
     * coordinates, and reports the symbol bounds so callers can track a locked
     * code with a much smaller decode window on subsequent frames.
     *
     * [tryHarder] scans rows more densely, which pure-Java ZXing needs when the
     * code occupies a small part of a large frame (its row skip is derived
     * from the full frame height). Cropped tracking windows skip this cost.
     */
    fun decodeDetailed(
        luminance: ByteArray,
        width: Int,
        height: Int,
        crop: Bounds? = null,
        tryHarder: Boolean = true,
    ): Decoded? {
        if (width <= 0 || height <= 0 || luminance.size < width * height) return null
        val validCrop = crop?.takeIf {
            it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height &&
                it.right - it.left > 0 && it.bottom - it.top > 0
        }
        val left = validCrop?.left ?: 0
        val top = validCrop?.top ?: 0
        val cropWidth = if (validCrop != null) validCrop.right - validCrop.left else width
        val cropHeight = if (validCrop != null) validCrop.bottom - validCrop.top else height
        val source = PlanarYUVLuminanceSource(
            luminance,
            width,
            height,
            left,
            top,
            cropWidth,
            cropHeight,
            false,
        )
        // Hybrid handles real camera lighting; Global keeps flat synthetic or
        // screen-captured codes (no sensor noise) decodable as well.
        val binarizers: List<() -> Binarizer> = listOf(
            { HybridBinarizer(source) },
            { GlobalHistogramBinarizer(source) },
        )
        for (factory in binarizers) {
            try {
                val hints = if (tryHarder) decodeHintsHarder else decodeHints
                val result = QRCodeReader().decode(BinaryBitmap(factory()), hints)
                val payload = extractBytes(result) ?: continue
                return Decoded(payload, boundsOf(result, left, top, width, height))
            } catch (_: Exception) {
                // Try the next binarizer.
            }
        }
        return null
    }

    private fun extractBytes(result: Result): ByteArray? {
        val segments = result.resultMetadata?.get(ResultMetadataType.BYTE_SEGMENTS) as? List<*>
        if (!segments.isNullOrEmpty()) {
            val out = java.io.ByteArrayOutputStream()
            for (segment in segments) {
                if (segment is ByteArray) out.write(segment)
            }
            return out.toByteArray()
        }
        return result.text.toByteArray(Charsets.ISO_8859_1)
    }

    private fun boundsOf(
        result: Result,
        offsetX: Int,
        offsetY: Int,
        frameWidth: Int,
        frameHeight: Int,
    ): Bounds? {
        val points = result.resultPoints ?: return null
        if (points.isEmpty()) return null
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (point in points) {
            if (point.x < minX) minX = point.x
            if (point.x > maxX) maxX = point.x
            if (point.y < minY) minY = point.y
            if (point.y > maxY) maxY = point.y
        }
        if (minX > maxX || minY > maxY) return null
        return Bounds(
            (offsetX + minX).toInt().coerceIn(0, frameWidth),
            (offsetY + minY).toInt().coerceIn(0, frameHeight),
            (offsetX + maxX).toInt().coerceIn(0, frameWidth),
            (offsetY + maxY).toInt().coerceIn(0, frameHeight),
        )
    }
}
