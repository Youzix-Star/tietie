package io.github.youzixstar.tietie.hotspot

import io.github.youzixstar.tietie.protocol.TransferEnvelope

/**
 * Shares the active local-hotspot invite between [io.github.youzixstar.tietie.NfcCardService]
 * and the foreground activity (both run in the same app process).
 *
 * While [currentInvite] is non-null, an NFC reader tapping this phone receives the
 * hotspot invite envelope instead of the normal text/file outbox envelope.
 */
object HotspotInviteHolder {

    @Volatile
    var currentInvite: TransferEnvelope.Payload.HotspotInvite? = null
        private set

    @Volatile
    private var onDeliveredListener: (() -> Unit)? = null

    @Synchronized
    fun setInvite(invite: TransferEnvelope.Payload.HotspotInvite?, listener: (() -> Unit)? = null) {
        currentInvite = invite
        onDeliveredListener = if (invite != null) listener else null
    }

    fun notifyDelivered() {
        try {
            onDeliveredListener?.invoke()
        } catch (_: RuntimeException) {
            // UI progress callback failure must never break the HCE response.
        }
    }
}
