package io.github.youzixstar.tietie.hotspot

import io.github.youzixstar.tietie.protocol.TransferEnvelope.HotspotSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotQrTest {
    @Test
    fun parsesStandardWpaWifiQr() {
        val parsed = parseHotspotQr("WIFI:T:WPA;S:NekoHotspot;P:12345678;;")
        assertTrue(parsed is HotspotQrPayload.Wifi)
        val cred = (parsed as HotspotQrPayload.Wifi).credential
        assertEquals("NekoHotspot", cred.ssid)
        assertEquals("12345678", cred.passphrase)
        assertEquals(HotspotSecurity.WPA2, cred.security)
        assertEquals(false, cred.hidden)
    }

    @Test
    fun parsesEscapedFieldsAndAnyOrder() {
        val parsed = parseHotspotQr("WIFI:S:My\\;Net\\:A;T:WPA2;P:p\\;a\\,s\\\\s123;H:true;;")
        assertTrue(parsed is HotspotQrPayload.Wifi)
        val cred = (parsed as HotspotQrPayload.Wifi).credential
        assertEquals("My;Net:A", cred.ssid)
        assertEquals("p;a,s\\s123", cred.passphrase)
        assertEquals(HotspotSecurity.WPA2, cred.security)
        assertEquals(true, cred.hidden)
    }

    @Test
    fun parsesOpenAndWpa3() {
        val open = parseHotspotQr("WIFI:T:nopass;S:FreeNet;;") as HotspotQrPayload.Wifi
        assertEquals(HotspotSecurity.OPEN, open.credential.security)
        assertEquals("", open.credential.passphrase)

        val sae = parseHotspotQr("WIFI:T:SAE;S:NewNet;P:abcdefgh;;") as HotspotQrPayload.Wifi
        assertEquals(HotspotSecurity.WPA3, sae.credential.security)
    }

    @Test
    fun rejectsInvalidWifiQr() {
        assertTrue(parseHotspotQr("WIFI:T:WPA;S:;P:12345678;;") is HotspotQrPayload.Invalid)
        assertTrue(parseHotspotQr("WIFI:T:WPA;S:Net;P:123;;") is HotspotQrPayload.Invalid)
        assertTrue(parseHotspotQr("WIFI:T:WEP;S:Old;P:12345678;;") is HotspotQrPayload.Invalid)
    }

    @Test
    fun parsesUrlAndRejectsGarbage() {
        val url = parseHotspotQr("http://192.168.43.1:8080/") as HotspotQrPayload.Url
        assertEquals("http://192.168.43.1:8080/", url.url)
        assertTrue(parseHotspotQr("hello world") is HotspotQrPayload.Invalid)
        assertTrue(parseHotspotQr("http://") is HotspotQrPayload.Invalid)
    }
}
