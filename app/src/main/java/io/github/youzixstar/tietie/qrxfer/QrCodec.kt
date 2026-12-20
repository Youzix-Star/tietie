package io.github.youzixstar.tietie.qrxfer

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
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

    /** Decodes one upright luminance frame; returns the exact QR byte payload. */
    fun decode(luminance: ByteArray, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || luminance.size < width * height) return null
        val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
        val hints = mapOf<DecodeHintType, Any>(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        )
        // Hybrid handles real camera lighting; Global keeps flat synthetic or
        // screen-captured codes (no sensor noise) decodable as well.
        val binarizers: List<() -> Binarizer> = listOf(
            { HybridBinarizer(source) },
            { GlobalHistogramBinarizer(source) },
        )
        for (factory in binarizers) {
            try {
                val result = QRCodeReader().decode(BinaryBitmap(factory()), hints)
                val segments = result.resultMetadata?.get(ResultMetadataType.BYTE_SEGMENTS) as? List<*>
                if (!segments.isNullOrEmpty()) {
                    val out = java.io.ByteArrayOutputStream()
                    for (segment in segments) {
                        if (segment is ByteArray) out.write(segment)
                    }
                    return out.toByteArray()
                }
                return result.text.toByteArray(Charsets.ISO_8859_1)
            } catch (_: Exception) {
                // Try the next binarizer.
            }
        }
        return null
    }
}
