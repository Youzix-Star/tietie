package io.github.youzixstar.tietie

import io.github.youzixstar.tietie.protocol.IncomingFile

enum class StatusTone { NEUTRAL, ACCENT, DANGER }

/** Why the peer phone did not answer TieTie's HCE service. */
enum class NfcIssue {
    /** Peer's NFC stack answered SELECT with 6A82 from its wallet / secure element. */
    PEER_WALLET_6A82,

    /** Peer only exposed NfcA + MifareClassic (system wallet door-card mode). */
    PEER_MIFARE_NO_ISODEP,
}

data class TieTieUiState(
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
    val scanning: Boolean = false,
    val exchanging: Boolean = false,
    val hasNfc: Boolean = true,
    val nfcEnabled: Boolean = true,
    val history: List<HistoryEntry> = emptyList(),
    val outboxMode: OutboxMode = OutboxMode.TEXT,
    val outgoingFile: OutgoingFile? = null,
    val incomingFile: IncomingFile? = null,
    val nfcIssue: NfcIssue? = null,
    val showNfcHelp: Boolean = false,
    val chunkKb: Int = Store.DEFAULT_CHUNK_KB,
    val autoUpdate: Boolean = true,
    val monet: Boolean = true,
)
