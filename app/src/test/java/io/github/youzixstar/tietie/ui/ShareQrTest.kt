package io.github.youzixstar.tietie.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareQrTest {

    private fun decode(matrix: QrMatrix): String {
        val scale = 4
        val width = matrix.width * scale
        val height = matrix.height * scale
        val pixels = IntArray(width * height) { index ->
            val x = index % width / scale
            val y = index / width / scale
            if (matrix.at(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val source = RGBLuminanceSource(width, height, pixels)
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.PURE_BARCODE to true,
        )
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
    }

    @Test
    fun encodesAndDecodesWebUrl() {
        val url = "http://192.168.1.20:8080"
        val matrix = encodeQrMatrix(url)
        assertNotNull(matrix)
        assertEquals(url, decode(matrix!!))
    }

    @Test
    fun wifiQrPayloadEscapesSpecialCharactersAndRoundTrips() {
        val ssid = "Neko;Net:5G"
        val pass = "p:a,ss\"word\\1"
        val payload = wifiQrContent(ssid, pass)
        assertEquals("WIFI:T:WPA;S:Neko\\;Net\\:5G;P:p\\:a\\,ss\\\"word\\\\1;;", payload)
        val decoded = decode(encodeQrMatrix(payload)!!)
        assertEquals(payload, decoded)
        assertTrue(decoded.startsWith("WIFI:T:WPA;"))
    }

    @Test
    fun openHotspotUsesNoPasswordQrPayload() {
        val payload = wifiQrContent("贴贴热点", "")
        assertEquals("WIFI:T:nopass;S:贴贴热点;;", payload)
        assertEquals(payload, decode(encodeQrMatrix(payload)!!))
    }

    @Test
    fun rejectsEmptyPayload() {
        assertNull(encodeQrMatrix(""))
    }
}
