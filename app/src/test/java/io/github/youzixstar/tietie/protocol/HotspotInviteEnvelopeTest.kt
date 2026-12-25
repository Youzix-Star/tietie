package io.github.youzixstar.tietie.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HotspotInviteEnvelopeTest {

    private fun encode(invite: TransferEnvelope.Payload.HotspotInvite): ByteArray =
        TransferEnvelope.encode(TransferEnvelope.Envelope(TransferEnvelope.Ack(0L, 0L), invite))

    @Test
    fun roundTripsWpa2InviteWithUnicodeFields() {
        val invite = TransferEnvelope.Payload.HotspotInvite(
            ssid = "AndroidShare_猫贴贴",
            passphrase = "hotspot-密码-1234",
            security = TransferEnvelope.HotspotSecurity.WPA2,
            port = 8080,
            hostName = "Pixel 9 Pro",
            hostIpHint = "192.168.49.1",
        )
        val bytes = encode(invite)
        assertTrue(TransferEnvelope.looksLikeEnvelope(bytes))
        assertTrue(bytes.size < Protocol.CHUNK_SIZE) // Fits in a single APDU chunk.
        val decoded = TransferEnvelope.decodeOrNull(bytes)
        assertNotNull(decoded)
        assertEquals(invite, decoded!!.payload)
        assertEquals(1, TransferEnvelope.VERSION) // Version stays 1 for backward safety.
    }

    @Test
    fun roundTripsOpenAndWpa3Defaults() {
        val open = TransferEnvelope.Payload.HotspotInvite(
            ssid = "NekoShare-Open",
            passphrase = "",
            security = TransferEnvelope.HotspotSecurity.OPEN,
            port = 8081,
        )
        assertEquals(open, TransferEnvelope.decodeOrNull(encode(open))!!.payload)

        val wpa3 = TransferEnvelope.Payload.HotspotInvite(
            ssid = "WPA3-Hotspot",
            passphrase = "p".repeat(63),
            security = TransferEnvelope.HotspotSecurity.WPA3,
            port = 65535,
            hostName = "h".repeat(64),
        )
        assertEquals(wpa3, TransferEnvelope.decodeOrNull(encode(wpa3))!!.payload)
    }

    @Test
    fun rejectsInvalidInviteParameters() {
        val invalid = listOf(
            TransferEnvelope.Payload.HotspotInvite("", "", TransferEnvelope.HotspotSecurity.OPEN, 8080),
            TransferEnvelope.Payload.HotspotInvite("s", "short", TransferEnvelope.HotspotSecurity.WPA2, 8080),
            TransferEnvelope.Payload.HotspotInvite("s", "12345678", TransferEnvelope.HotspotSecurity.OPEN, 0),
            TransferEnvelope.Payload.HotspotInvite("s", "12345678", TransferEnvelope.HotspotSecurity.WPA2, 65536),
            TransferEnvelope.Payload.HotspotInvite("s", "x".repeat(64), TransferEnvelope.HotspotSecurity.WPA2, 8080),
            TransferEnvelope.Payload.HotspotInvite("中".repeat(30), "12345678", TransferEnvelope.HotspotSecurity.WPA2, 8080),
            TransferEnvelope.Payload.HotspotInvite("s", "12345678", TransferEnvelope.HotspotSecurity.WPA2, 8080, hostName = "h".repeat(65)),
            TransferEnvelope.Payload.HotspotInvite("s", "12345678", TransferEnvelope.HotspotSecurity.WPA2, 8080, hostIpHint = "i".repeat(46)),
        )
        for (invite in invalid) {
            try {
                encode(invite)
                fail("expected IllegalArgumentException for $invite")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }

    @Test
    fun decodeRejectsTamperedHotspotBodies() {
        val good = encode(
            TransferEnvelope.Payload.HotspotInvite(
                ssid = "TapShare",
                passphrase = "12345678",
                security = TransferEnvelope.HotspotSecurity.WPA2,
                port = 8080,
            ),
        )
        // Truncated by one byte.
        assertNull(TransferEnvelope.decodeOrNull(good.copyOf(good.size - 1)))
        // Extra trailing byte breaks exact body length check.
        assertNull(TransferEnvelope.decodeOrNull(good + byteArrayOf(0)))
        // Unknown security code.
        val badSec = good.copyOf().apply { this[TransferEnvelope.HEADER_SIZE + 2] = 99 }
        assertNull(TransferEnvelope.decodeOrNull(badSec))
        // Zero port.
        val zeroPort = good.copyOf().apply {
            this[TransferEnvelope.HEADER_SIZE + 3] = 0
            this[TransferEnvelope.HEADER_SIZE + 4] = 0
        }
        assertNull(TransferEnvelope.decodeOrNull(zeroPort))
        // Future kind is still a valid TTE1 envelope header prefix, but decodeOrNull returns null safely.
        val futureKind = good.copyOf().apply { this[4] = 42 }
        assertTrue(TransferEnvelope.looksLikeEnvelope(futureKind))
        assertNull(TransferEnvelope.decodeOrNull(futureKind))
    }

    @Test
    fun nfcLoopbackDeliversHotspotInviteWithoutTouchingPayloadSemantics() {
        val invite = TransferEnvelope.Payload.HotspotInvite(
            ssid = "AndroidShare_8888",
            passphrase = "abcd1234efgh",
            security = TransferEnvelope.HotspotSecurity.WPA2,
            port = 8080,
            hostName = "Xiaomi 15",
        )
        val cardPayload = encode(invite)
        val probePayload = TransferEnvelope.encode(
            TransferEnvelope.Envelope(
                TransferEnvelope.Ack(0L, 0L),
                TransferEnvelope.Payload.None,
            ),
        )
        val receivedByCard = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
        val listener = object : CardSession.Listener {
            override fun onReceived(payload: ByteArray) {
                receivedByCard.set(payload)
            }
        }
        val card = CardSession(cardPayload, listener)
        val returned = Initiator { command -> card.process(command) }.exchange(probePayload)

        assertArrayEquals(cardPayload, returned)
        assertNotNull(receivedByCard.get())
        assertEquals(
            TransferEnvelope.Payload.None,
            TransferEnvelope.decodeOrNull(receivedByCard.get()!!)!!.payload,
        )
        assertFalse(receivedByCard.get()!!.let { TransferEnvelope.decodeOrNull(it)?.payload is TransferEnvelope.Payload.Text })
    }
}
