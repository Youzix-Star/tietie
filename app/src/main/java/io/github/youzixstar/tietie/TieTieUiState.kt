package io.github.youzixstar.tietie

import io.github.youzixstar.tietie.protocol.IncomingFile

enum class StatusTone { NEUTRAL, ACCENT, DANGER }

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
)
