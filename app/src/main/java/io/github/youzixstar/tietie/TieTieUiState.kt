package io.github.youzixstar.tietie

import io.github.youzixstar.tietie.protocol.IncomingFile
import io.github.youzixstar.tietie.protocol.TransferEnvelope

enum class StatusTone { NEUTRAL, ACCENT, DANGER }

/** Why the peer phone did not answer TieTie's HCE service. */
enum class NfcIssue {
    /** Peer's NFC stack answered SELECT with 6A82 from its wallet / secure element. */
    PEER_WALLET_6A82,

    /** Peer only exposed NfcA + MifareClassic (system wallet door-card mode). */
    PEER_MIFARE_NO_ISODEP,
}

/** Which side of the acoustic (speaker/microphone) link this phone plays. */
enum class AudioRole(val key: String) {
    SEND("send"),
    RECEIVE("receive");

    companion object {
        fun fromKey(key: String?): AudioRole = if (key == RECEIVE.key) RECEIVE else SEND
    }
}

data class AudioUiState(
    val role: AudioRole = AudioRole.SEND,
    val running: Boolean = false,
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
    val frameIndex: Int = 0,
    val frameCount: Int = 0,
    val retries: Int = 0,
)

enum class LightRole(val key: String) {
    SEND("send"),
    RECEIVE("receive");

    companion object {
        fun fromKey(key: String?): LightRole = if (key == RECEIVE.key) RECEIVE else SEND
    }
}

data class LightUiState(
    val role: LightRole = LightRole.SEND,
    val running: Boolean = false,
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
    val frameIndex: Int = 0,
    val frameCount: Int = 0,
    val lux: Float = 0f,
)

/** Which side of the dynamic-QR (screen to camera) link this phone plays. */
enum class QrRole(val key: String) {
    SEND("send"),
    RECEIVE("receive");

    companion object {
        fun fromKey(key: String?): QrRole = if (key == RECEIVE.key) RECEIVE else SEND
    }
}

data class QrUiState(
    val role: QrRole = QrRole.SEND,
    val running: Boolean = false,
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
    val progress: Float = 0f,
    val progressText: String = "",
    val fps: Int = 20,
    val frameBytes: Int = 1465,
    val payloadName: String = "",
    val payloadBytes: Int = 0,
    val frameCount: Int = 0,
    val qrVersion: Int = 0,
    /** Live transfer stats (sender: theoretical rate / sent frames; receiver: goodput / fps). */
    val elapsedMs: Long = 0L,
    val captureFps: Int = 0,
    val decodeFps: Int = 0,
    val goodputKbPerSec: Float = 0f,
    val framesNew: Int = 0,
    val framesDup: Int = 0,
    val blocksSolved: Int = 0,
    val blocksTotal: Int = 0,
    val blockLen: Int = 0,
    val sentFrames: Int = 0,
    /** Per-second OHLC speed history (KB/s) shown as a candlestick preview. */
    val speedCandles: List<SpeedCandle> = emptyList(),
)

/** Which side of the local-network (LocalSend) transfer this phone plays. */
enum class LanRole(val key: String) {
    SEND("send"),
    RECEIVE("receive");

    companion object {
        fun fromKey(key: String?): LanRole = if (key == RECEIVE.key) RECEIVE else SEND
    }
}

/** One LocalSend peer found on the local network. */
data class LanDevice(
    val id: String,
    val alias: String,
    val model: String = "",
    val deviceType: String = "mobile",
    val ip: String,
    val port: Int,
    val protocol: String = "http",
    val fingerprint: String = "",
    val download: Boolean = false,
)

data class LanUiState(
    val role: LanRole = LanRole.SEND,
    val running: Boolean = false,
    val discovering: Boolean = false,
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
    val localAlias: String = "",
    val devices: List<LanDevice> = emptyList(),
    val selectedId: String? = null,
    val transferName: String = "",
    val transferBytes: Long = 0L,
    val transferTotal: Long = 0L,
    val progress: Float = 0f,
    val progressText: String = "",
    val elapsedMs: Long = 0L,
    val speedKbPerSec: Float = 0f,
    val peerName: String = "",
    val pinRequired: Boolean = false,
    val pinError: Boolean = false,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    /** Per-second OHLC speed history (KB/s) shown as a candlestick preview. */
    val speedCandles: List<SpeedCandle> = emptyList(),
    /** LocalSend: receiver serves HTTPS when enabled. */
    val httpsEnabled: Boolean = false,
    /** LocalSend: attach SHA-256 to outgoing metadata. */
    val checksumEnabled: Boolean = false,
    /** LocalSend reverse download: non-empty browser URL while link sharing is active. */
    val linkShareUrl: String = "",
    val linkShareName: String = "",
)

/** Local web page file transfer (browser <-> this phone over HTTP). */
data class WebUiState(
    val role: LanRole = LanRole.SEND,
    val running: Boolean = false,
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
    /** Browser-openable addresses such as http://192.168.1.2:8080 while the server is running. */
    val urls: List<String> = emptyList(),
    val port: Int = 0,
    val localAlias: String = "",
    val transferName: String = "",
    val transferBytes: Long = 0L,
    val transferTotal: Long = 0L,
    val progress: Float = 0f,
    val progressText: String = "",
    val elapsedMs: Long = 0L,
    val speedKbPerSec: Float = 0f,
    val peerName: String = "",
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    /** Per-second OHLC speed history (KB/s) shown as a candlestick preview. */
    val speedCandles: List<SpeedCandle> = emptyList(),
)

enum class HotspotRole(val key: String) {
    HOST("host"),
    JOIN("join");

    companion object {
        fun fromKey(key: String?): HotspotRole = if (key == JOIN.key) JOIN else HOST
    }
}

/** NFC-tap-triggered local-only hotspot + auto-join state. */
data class HotspotUiState(
    val role: HotspotRole = HotspotRole.HOST,
    val hostActive: Boolean = false,
    val hostStarting: Boolean = false,
    val joining: Boolean = false,
    val connected: Boolean = false,
    val manualOnly: Boolean = false,
    val ssid: String = "",
    val passphrase: String = "",
    val securityLabel: String = "",
    /** Primary URL (host browser address, or verified URL on the join side). */
    val url: String = "",
    val peerTapped: Boolean = false,
    val pendingInvite: TransferEnvelope.Payload.HotspotInvite? = null,
    val statusText: String = "",
    val statusTone: StatusTone = StatusTone.NEUTRAL,
) {
    val active: Boolean get() = hostActive || joining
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
    val outboxText: String = "",
    val outgoingFile: OutgoingFile? = null,
    val incomingFile: IncomingFile? = null,
    val nfcIssue: NfcIssue? = null,
    val showNfcHelp: Boolean = false,
    val chunkKb: Int = Store.DEFAULT_CHUNK_KB,
    val autoUpdate: Boolean = true,
    val monet: Boolean = true,
    val audio: AudioUiState = AudioUiState(),
    val light: LightUiState = LightUiState(),
    val qr: QrUiState = QrUiState(),
    val lan: LanUiState = LanUiState(),
    val mta: LanUiState = LanUiState(),
    val p2p: LanUiState = LanUiState(),
    val web: WebUiState = WebUiState(),
    val hotspot: HotspotUiState = HotspotUiState(),
)
