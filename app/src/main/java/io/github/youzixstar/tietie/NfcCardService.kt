package io.github.youzixstar.tietie

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import io.github.youzixstar.tietie.protocol.CardSession
import io.github.youzixstar.tietie.protocol.Protocol
import io.github.youzixstar.tietie.protocol.TransferEnvelope

/**
 * HCE side of TieTie: while a reader phone touches this one, the service acts
 * as an ISO-DEP card that hands over this phone's outgoing envelope (text or
 * one file chunk) and accepts the reader's envelope in the same session.
 *
 * A fresh [CardSession] and outgoing snapshot are created for every SELECT, so
 * each tap is an independent exchange.
 */
class NfcCardService : HostApduService() {

    private var session: CardSession? = null
    private var outgoing: OutgoingSession? = null

    private val listener = object : CardSession.Listener {
        override fun onReceived(payload: ByteArray) {
            try {
                Store.get(this@NfcCardService).receiveFromPeer(outgoing, payload)
            } catch (_: RuntimeException) {
                // Never let a storage hiccup break the NFC response.
            }
        }

        override fun onDelivered() {
            try {
                Store.get(this@NfcCardService).completeOutgoingSession(outgoing)
            } catch (_: RuntimeException) {
                // A failed progress update is retried by the next acknowledgement.
            }
        }
    }

    @Synchronized
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null || commandApdu.size < 4) {
            return Protocol.statusWord(Protocol.SW_GENERIC)
        }

        val current = session
        val isSelect = commandApdu[0] == 0x00.toByte() && commandApdu[1] == 0xA4.toByte()
        if (isSelect || current == null) {
            val store = Store.get(this)
            val snapshot = try {
                store.beginOutgoingSession()
            } catch (_: RuntimeException) {
                null
            }
            outgoing = snapshot
            val payload = snapshot?.bytes ?: TransferEnvelope.encode(
                TransferEnvelope.Envelope(
                    TransferEnvelope.Ack(0L, 0L),
                    TransferEnvelope.Payload.None,
                ),
            )
            val fresh = CardSession(payload, listener)
            session = fresh
            return fresh.process(commandApdu)
        }
        return current.process(commandApdu)
    }

    @Synchronized
    override fun onDeactivated(reason: Int) {
        session = null
        outgoing = null
    }
}
