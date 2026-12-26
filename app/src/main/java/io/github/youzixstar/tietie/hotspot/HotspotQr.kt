package io.github.youzixstar.tietie.hotspot

import io.github.youzixstar.tietie.protocol.TransferEnvelope.HotspotSecurity
import java.net.URI

/** Parsed Wi-Fi credentials from a standard `WIFI:` QR payload. */
internal data class WifiQrCredential(
    val ssid: String,
    val passphrase: String,
    val security: HotspotSecurity,
    val hidden: Boolean,
)

internal sealed interface HotspotQrPayload {
    data class Wifi(val credential: WifiQrCredential) : HotspotQrPayload
    data class Url(val url: String) : HotspotQrPayload
    data class Invalid(val reason: String) : HotspotQrPayload
}

/**
 * Parses a QR scanned on the hotspot join page.
 *
 * Supports the standard ZXing `WIFI:` format (used by the host page's
 * 「扫码连热点」 QR) and plain http/https URLs (the host page's 「扫码开网页」 QR).
 */
internal fun parseHotspotQr(raw: String): HotspotQrPayload {
    val text = raw.trim()
    if (text.isEmpty()) return HotspotQrPayload.Invalid("二维码内容为空")
    if (text.startsWith("WIFI:", ignoreCase = true)) return parseWifiQr(text)
    if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
        val host = runCatching { URI(text).host }.getOrNull()
        return if (!host.isNullOrBlank()) {
            HotspotQrPayload.Url(text)
        } else {
            HotspotQrPayload.Invalid("网页二维码无效")
        }
    }
    return HotspotQrPayload.Invalid("无法识别二维码，请扫描对方「扫码连热点」二维码")
}

private fun parseWifiQr(text: String): HotspotQrPayload {
    val body = text.substring(5)
    val fields = HashMap<Char, String>()
    val token = StringBuilder()
    var escaped = false
    var i = 0

    fun flush() {
        if (token.isEmpty()) return
        val value = token.toString()
        token.clear()
        val colon = value.indexOf(':')
        if (colon == 1) {
            fields[value[0].uppercaseChar()] = value.substring(2)
        }
    }

    while (i < body.length) {
        val ch = body[i]
        if (escaped) {
            token.append(ch)
            escaped = false
        } else {
            when (ch) {
                '\\' -> escaped = true
                ';' -> flush()
                else -> token.append(ch)
            }
        }
        i++
    }
    if (escaped) token.append('\\')
    flush()

    val ssid = fields['S'].orEmpty()
    if (ssid.isEmpty()) return HotspotQrPayload.Invalid("二维码里没有 Wi-Fi 名称")
    val passphrase = fields['P'].orEmpty()
    val type = fields['T'].orEmpty().trim()
    val hidden = fields['H'].equals("true", ignoreCase = true)
    val security = when {
        type.isEmpty() || type.equals("nopass", ignoreCase = true) -> HotspotSecurity.OPEN
        type.contains("WEP", ignoreCase = true) ->
            return HotspotQrPayload.Invalid("暂不支持 WEP 热点，请在系统 Wi-Fi 设置中手动连接")
        type.contains("SAE", ignoreCase = true) || type.contains("WPA3", ignoreCase = true) ->
            HotspotSecurity.WPA3
        else -> HotspotSecurity.WPA2
    }
    if (security != HotspotSecurity.OPEN && passphrase.length < 8) {
        return HotspotQrPayload.Invalid("二维码里的 Wi-Fi 密码无效")
    }
    return HotspotQrPayload.Wifi(
        WifiQrCredential(
            ssid = ssid,
            passphrase = if (security == HotspotSecurity.OPEN) "" else passphrase,
            security = security,
            hidden = hidden,
        ),
    )
}
