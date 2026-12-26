package io.github.youzixstar.tietie.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.math.min

/** A minimal QR module grid (already includes the quiet zone). */
internal data class QrMatrix(
    val width: Int,
    val height: Int,
    val bits: BooleanArray,
) {
    fun at(x: Int, y: Int): Boolean = bits[y * width + x]
}

/** Encodes [content] into a minimal QR matrix; null if the payload cannot fit. */
internal fun encodeQrMatrix(content: String, margin: Int = 2): QrMatrix? {
    if (content.isEmpty()) return null
    return runCatching {
        val matrix = QRCodeWriter().encode(
            content,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.MARGIN to margin,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            ),
        )
        val width = matrix.width
        val height = matrix.height
        val bits = BooleanArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                bits[y * width + x] = matrix[x, y]
            }
        }
        QrMatrix(width, height, bits)
    }.getOrNull()
}

/** Builds a standard `WIFI:` QR payload so the system camera can join the hotspot. */
internal fun wifiQrContent(ssid: String, passphrase: String, securityLabel: String = ""): String {
    val type = when {
        passphrase.isEmpty() -> "nopass"
        securityLabel.contains("WPA3", ignoreCase = true) -> "SAE"
        else -> "WPA"
    }
    val payload = buildString {
        append("WIFI:T:").append(type).append(';')
        append("S:").append(escapeWifiField(ssid)).append(';')
        if (passphrase.isNotEmpty()) {
            append("P:").append(escapeWifiField(passphrase)).append(';')
        }
        append(';')
    }
    return payload
}

private fun escapeWifiField(raw: String): String = buildString {
    for (ch in raw) {
        if (ch == '\\' || ch == ';' || ch == ',' || ch == ':' || ch == '"') append('\\')
        append(ch)
    }
}

/** Renders [content] as a scannable black-on-white QR code. */
@Composable
internal fun ShareQr(
    content: String,
    modifier: Modifier = Modifier,
    qrSize: Dp = 128.dp,
) {
    val matrix = remember(content) { encodeQrMatrix(content) }
    Canvas(
        modifier = modifier
            .size(qrSize)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White),
    ) {
        val grid = matrix ?: return@Canvas
        val cell = min(size.width / grid.width, size.height / grid.height)
        val left = (size.width - cell * grid.width) / 2f
        val top = (size.height - cell * grid.height) / 2f
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                if (grid.at(x, y)) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(left + x * cell, top + y * cell),
                        size = Size(cell + 0.5f, cell + 0.5f),
                    )
                }
            }
        }
    }
}
