package io.github.youzixstar.tietie

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import io.github.youzixstar.tietie.hotspot.HotspotInviteHolder
import io.github.youzixstar.tietie.protocol.Apdus
import io.github.youzixstar.tietie.protocol.CardSession
import io.github.youzixstar.tietie.protocol.Protocol
import io.github.youzixstar.tietie.protocol.TransferEnvelope
import java.util.Locale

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
            Logs.i(TAG, "session onReceived payload=${payload.size}B ${Logs.envelopeSummary(payload)}")
            try {
                val summary = Store.get(this@NfcCardService).receiveFromPeer(outgoing, payload)
                Logs.i(
                    TAG,
                    "receiveFromPeer done: legacy=${summary.legacy} text=${summary.textReceived}" +
                        "(${summary.textBytes}B) fileEvent=${summary.fileEvent} " +
                        "file=${summary.fileName} ${summary.fileReceived}/${summary.fileTotal}",
                )
            } catch (e: RuntimeException) {
                // Never let a storage hiccup break the NFC response.
                Logs.e(TAG, "receiveFromPeer failed", e)
            }
        }

        override fun onDelivered() {
            Logs.i(TAG, "session onDelivered (reader pulled every chunk and sent BYE)")
            HotspotInviteHolder.notifyDelivered()
            try {
                Store.get(this@NfcCardService).completeOutgoingSession(outgoing)
            } catch (e: RuntimeException) {
                // A failed progress update is retried by the next acknowledgement.
                Logs.e(TAG, "completeOutgoingSession failed", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Logs.init(java.io.File(filesDir, "logs"))
        Logs.i(TAG, "NfcCardService.onCreate")
    }

    @Synchronized
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null || commandApdu.size < 4) {
            Logs.w(
                TAG,
                "invalid commandApdu: ${commandApdu?.size ?: -1}B extras=${extras?.keySet()?.joinToString()}",
            )
            return logResponse(Protocol.statusWord(Protocol.SW_GENERIC), "invalid")
        }

        val commandHex = Apdus.hex(commandApdu)
        val header = if (commandApdu.size >= 4) {
            String.format(
                Locale.US,
                "CLA=%02X INS=%02X P1=%02X P2=%02X",
                commandApdu[0].toInt() and 0xFF,
                commandApdu[1].toInt() and 0xFF,
                commandApdu[2].toInt() and 0xFF,
                commandApdu[3].toInt() and 0xFF,
            )
        } else ""
        Logs.d(TAG, "APDU IN  len=${commandApdu.size} $header hex=$commandHex")

        val current = session
        val isSelect = commandApdu[0] == 0x00.toByte() && commandApdu[1] == 0xA4.toByte()
        val response = if (isSelect || current == null) {
            Logs.i(
                TAG,
                "starting new session: isSelect=$isSelect existing=${current != null} " +
                    "extraKeys=${extras?.keySet()?.joinToString()}",
            )
            val store = Store.get(this)
            val invite = HotspotInviteHolder.currentInvite
            val snapshot = try {
                if (invite != null) {
                    Logs.i(TAG, "HCE session serving hotspot invite ssid='${invite.ssid}' port=${invite.port}")
                    store.beginInviteOutgoingSession(invite)
                } else {
                    store.beginOutgoingSession()
                }
            } catch (e: RuntimeException) {
                Logs.e(TAG, "beginOutgoingSession failed; sending empty envelope", e)
                null
            }
            outgoing = snapshot
            val payload = snapshot?.bytes ?: TransferEnvelope.encode(
                TransferEnvelope.Envelope(
                    TransferEnvelope.Ack(0L, 0L),
                    TransferEnvelope.Payload.None,
                ),
            )
            Logs.i(TAG, "outgoing snapshot: ${Logs.envelopeSummary(payload)}")
            val fresh = CardSession(payload, listener)
            session = fresh
            fresh.process(commandApdu)
        } else {
            current.process(commandApdu)
        }
        return logResponse(response, if (isSelect) "SELECT" else header)
    }

    private fun logResponse(response: ByteArray, label: String): ByteArray {
        val sw = if (response.size >= 2) Apdus.sw(response) else -1
        Logs.d(
            TAG,
            "APDU OUT $label len=${response.size} " +
                (if (sw >= 0) "SW=${String.format(Locale.US, "%04X", sw)} " else "") +
                "hex=${Apdus.hex(response)}",
        )
        return response
    }

    @Synchronized
    override fun onDeactivated(reason: Int) {
        val reasonText = when (reason) {
            HostApduService.DEACTIVATION_LINK_LOSS -> "LINK_LOSS"
            HostApduService.DEACTIVATION_DESELECTED -> "DESELECTED"
            else -> "OTHER($reason)"
        }
        Logs.i(
            TAG,
            "onDeactivated reason=$reasonText outgoing=${
                outgoing?.let { "fileId=${it.fileTransferId} chunk=${it.fileChunkLength}B" } ?: "none"
            }",
        )
        session = null
        outgoing = null
    }

    private companion object {
        const val TAG = "HCE-SERVICE"
    }
}
