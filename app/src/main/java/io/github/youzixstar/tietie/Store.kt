package io.github.youzixstar.tietie

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.core.net.toUri
import io.github.youzixstar.tietie.protocol.FileAssembler
import io.github.youzixstar.tietie.protocol.FileEvent
import io.github.youzixstar.tietie.protocol.FileNames
import io.github.youzixstar.tietie.protocol.IncomingFile
import io.github.youzixstar.tietie.protocol.TransferEnvelope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Locale

enum class OutboxMode(val key: String) {
    TEXT("text"),
    FILE("file");

    companion object {
        fun fromKey(key: String?): OutboxMode = if (key == FILE.key) FILE else TEXT
    }
}

enum class HistoryKind(val key: String) {
    TEXT("text"),
    FILE("file");

    companion object {
        fun fromKey(key: String?): HistoryKind = if (key == FILE.key) FILE else TEXT
    }
}

data class OutgoingFile(
    val transferId: Long,
    val name: String,
    val uri: String,
    val totalSize: Long,
    val sentOffset: Long,
) {
    val completed: Boolean get() = sentOffset >= totalSize
}

data class HistoryEntry(
    val time: Long,
    val kind: HistoryKind = HistoryKind.TEXT,
    val text: String = "",
    val fileName: String = "",
    val fileSize: Long = 0L,
    val filePath: String? = null,
)

/** One outgoing envelope snapshot plus the bookkeeping needed to advance it after a tap. */
class OutgoingSession internal constructor(
    val bytes: ByteArray,
    internal val fileTransferId: Long,
    internal val fileOffsetBefore: Long,
    internal val fileChunkLength: Int,
    internal var advanceOnDelivered: Boolean,
    val readFailed: Boolean,
)

/** What one received payload contributed to the UI. */
data class ReceiveSummary(
    val legacy: Boolean = false,
    val textReceived: Boolean = false,
    val textBytes: Int = 0,
    val fileEvent: FileEvent = FileEvent.NONE,
    val fileName: String = "",
    val fileReceived: Long = 0L,
    val fileTotal: Long = 0L,
    val hotspotInvite: TransferEnvelope.Payload.HotspotInvite? = null,
)

/**
 * SharedPreferences + app-private file storage shared by the Activity and the
 * HCE service. All state transitions are synchronized because the card side
 * runs inside `HostApduService` callbacks.
 */
class Store private constructor(context: Context) {

    companion object {
        const val PREFS_NAME = "tietie"
        const val KEY_HISTORY = "history"

        /** App-level text limit (bytes of UTF-8). */
        const val MAX_TEXT_BYTES = 16 * 1024

        /** How many received entries are kept on the device. */
        const val MAX_HISTORY = 20

        /** File chunk size sent per tap, configurable in the top-right menu. */
        const val MIN_CHUNK_KB = 1
        const val MAX_CHUNK_KB = TransferEnvelope.MAX_FILE_CHUNK / 1024
        const val DEFAULT_CHUNK_KB = MAX_CHUNK_KB

        private const val KEY_OUTBOX = "outbox"
        private const val KEY_MODE = "outbox_mode"
        private const val KEY_OUTGOING = "outgoing_file"
        private const val KEY_CHUNK_KB = "chunk_kb"
        private const val KEY_AUTO_UPDATE = "auto_update"
        private const val KEY_MONET = "monet_colors"
        private const val KEY_LAN_HTTPS = "lan_https"
        private const val KEY_LAN_CHECKSUM = "lan_checksum"
        private const val KEY_HISTORY_DEFAULT = "[]"
        private const val TAG = "STORE"

        @Volatile
        private var instance: Store? = null

        fun get(context: Context): Store {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: Store(context.applicationContext).also { instance = it }
            }
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val assembler = FileAssembler(context.filesDir)
    private val receivedDir = File(context.filesDir, "received")
    private val random = SecureRandom()

    @Volatile
    private var transferListener: (() -> Unit)? = null

    init {
        Logs.init(File(context.filesDir, "logs"))
        Logs.i(TAG, "Store initialized filesDir=${context.filesDir}")
    }

    // ------------------------------------------------------------------ outbox text / mode

    @Synchronized
    fun getOutbox(): String = prefs.getString(KEY_OUTBOX, "") ?: ""

    @Synchronized
    fun setOutbox(text: String) {
        if (getOutbox() == text) return
        prefs.edit { putString(KEY_OUTBOX, text) }
    }

    // ------------------------------------------------------------------ settings

    /** How many KB of a file are written into one tap's envelope. */
    @Synchronized
    fun getChunkKb(): Int = prefs.getInt(KEY_CHUNK_KB, DEFAULT_CHUNK_KB)
        .coerceIn(MIN_CHUNK_KB, MAX_CHUNK_KB)

    @Synchronized
    fun setChunkKb(kb: Int) {
        val value = kb.coerceIn(MIN_CHUNK_KB, MAX_CHUNK_KB)
        if (getChunkKb() == value) return
        Logs.i(TAG, "chunk size ${getChunkKb()} KB -> $value KB")
        prefs.edit { putInt(KEY_CHUNK_KB, value) }
    }

    /** Whether the app checks GitHub Releases automatically on launch. */
    @Synchronized
    fun isAutoUpdateEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_UPDATE, true)

    @Synchronized
    fun setAutoUpdateEnabled(enabled: Boolean) {
        if (isAutoUpdateEnabled() == enabled) return
        Logs.i(TAG, "auto update -> $enabled")
        prefs.edit { putBoolean(KEY_AUTO_UPDATE, enabled) }
    }

    /** Whether Monet dynamic colors are used instead of the default palette. */
    @Synchronized
    fun isMonetEnabled(): Boolean = prefs.getBoolean(KEY_MONET, true)

    @Synchronized
    fun setMonetEnabled(enabled: Boolean) {
        if (isMonetEnabled() == enabled) return
        Logs.i(TAG, "monet colors -> $enabled")
        prefs.edit { putBoolean(KEY_MONET, enabled) }
    }

    /** Whether the LocalSend receiver serves HTTPS (self-signed cert + fingerprint pin). */
    @Synchronized
    fun isLanHttps(): Boolean = prefs.getBoolean(KEY_LAN_HTTPS, false)

    @Synchronized
    fun setLanHttps(enabled: Boolean) {
        if (isLanHttps() == enabled) return
        prefs.edit { putBoolean(KEY_LAN_HTTPS, enabled) }
    }

    /** Whether LocalSend uploads include a SHA-256 checksum in metadata (upstream 1.19 opt-in). */
    @Synchronized
    fun isLanChecksum(): Boolean = prefs.getBoolean(KEY_LAN_CHECKSUM, false)

    @Synchronized
    fun setLanChecksum(enabled: Boolean) {
        if (isLanChecksum() == enabled) return
        prefs.edit { putBoolean(KEY_LAN_CHECKSUM, enabled) }
    }

    @Synchronized
    fun getOutboxMode(): OutboxMode = OutboxMode.fromKey(prefs.getString(KEY_MODE, OutboxMode.TEXT.key))

    @Synchronized
    fun setOutboxMode(mode: OutboxMode) {
        if (getOutboxMode() == mode) return
        Logs.i(TAG, "outbox mode ${getOutboxMode()} -> $mode")
        prefs.edit { putString(KEY_MODE, mode.key) }
    }

    // ------------------------------------------------------------------ outgoing file

    @Synchronized
    fun getOutgoingFile(): OutgoingFile? {
        val raw = prefs.getString(KEY_OUTGOING, null) ?: return null
        return try {
            val json = JSONObject(raw)
            val id = json.optLong("id", 0L)
            val name = json.optString("name", "")
            val uri = json.optString("uri", "")
            val total = json.optLong("total", 0L)
            val sent = json.optLong("sent", 0L)
            if (id == 0L || name.isEmpty() || uri.isEmpty() || total <= 0L) null
            else OutgoingFile(id, name, uri, total, sent.coerceIn(0L, total))
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun setOutgoingFile(uri: String, name: String, size: Long) {
        require(size > 0) { "file is empty" }
        val file = OutgoingFile(
            transferId = newTransferId(),
            name = FileNames.sanitize(name),
            uri = uri,
            totalSize = size,
            sentOffset = 0L,
        )
        prefs.edit {
            putString(KEY_OUTGOING, outgoingToJson(file))
            putString(KEY_MODE, OutboxMode.FILE.key)
        }
        Logs.i(
            TAG,
            "outgoing file selected name='${file.name}' size=${file.totalSize}B " +
                "transferId=${file.transferId}",
        )
    }

    @Synchronized
    fun clearOutgoingFile() {
        Logs.i(TAG, "clear outgoing file (${getOutgoingFile()?.let { "'${it.name}' sent=${it.sentOffset}/${it.totalSize}" } ?: "none"})")
        prefs.edit { remove(KEY_OUTGOING) }
    }

    /** Starts sending the current file from the beginning again with a fresh transfer id. */
    @Synchronized
    fun restartOutgoingFile() {
        val file = getOutgoingFile() ?: return
        val restarted = file.copy(transferId = newTransferId(), sentOffset = 0L)
        Logs.i(
            TAG,
            "restart outgoing file name='${file.name}' oldId=${file.transferId} " +
                "newId=${restarted.transferId} size=${file.totalSize}B",
        )
        saveOutgoingFile(restarted)
    }

    private fun saveOutgoingFile(file: OutgoingFile) {
        prefs.edit { putString(KEY_OUTGOING, outgoingToJson(file)) }
    }

    private fun outgoingToJson(file: OutgoingFile): String = JSONObject().apply {
        put("id", file.transferId)
        put("name", file.name)
        put("uri", file.uri)
        put("total", file.totalSize)
        put("sent", file.sentOffset)
    }.toString()

    /** Builds a one-shot envelope carrying only a hotspot invite (never advances file progress). */
    @Synchronized
    fun beginInviteOutgoingSession(invite: TransferEnvelope.Payload.HotspotInvite): OutgoingSession {
        val bytes = TransferEnvelope.encode(
            TransferEnvelope.Envelope(TransferEnvelope.Ack(0L, 0L), invite),
        )
        return OutgoingSession(bytes, 0L, 0L, 0, advanceOnDelivered = false, readFailed = false)
    }

    /** Builds an empty ACK-only session for hotspot join probes (never sends local text/file). */
    @Synchronized
    fun beginPassiveOutgoingSession(): OutgoingSession {
        val bytes = TransferEnvelope.encode(
            TransferEnvelope.Envelope(TransferEnvelope.Ack(0L, 0L), TransferEnvelope.Payload.None),
        )
        return OutgoingSession(bytes, 0L, 0L, 0, advanceOnDelivered = false, readFailed = false)
    }

    // ------------------------------------------------------------------ incoming file

    @Synchronized
    fun getIncomingFile(): IncomingFile? = assembler.currentState()

    // ------------------------------------------------------------------ history

    @Synchronized
    fun getHistory(): List<HistoryEntry> = parseHistory(prefs.getString(KEY_HISTORY, KEY_HISTORY_DEFAULT))

    @Synchronized
    fun clearHistory() {
        Logs.i(TAG, "clear history (entries=${getHistory().size}, incoming=${assembler.currentState()})")
        prefs.edit { putString(KEY_HISTORY, KEY_HISTORY_DEFAULT) }
        try {
            assembler.clear()
        } catch (_: RuntimeException) {
            // History is already cleared; a failed cleanup must not crash the UI.
        }
    }

    private fun addReceivedTextInternal(text: String, now: Long) {
        val entries = ArrayList(parseHistory(prefs.getString(KEY_HISTORY, KEY_HISTORY_DEFAULT)))
        entries.add(0, HistoryEntry(time = now, kind = HistoryKind.TEXT, text = text))
        trimAndSaveHistory(entries)
    }

    private fun addHistoryEntry(entry: HistoryEntry) {
        val entries = ArrayList(parseHistory(prefs.getString(KEY_HISTORY, KEY_HISTORY_DEFAULT)))
        entries.add(0, entry)
        trimAndSaveHistory(entries)
    }

    private fun trimAndSaveHistory(entries: MutableList<HistoryEntry>) {
        while (entries.size > MAX_HISTORY) {
            entries.removeAt(entries.size - 1)
        }
        val array = JSONArray()
        for (entry in entries) {
            val item = JSONObject()
            try {
                item.put("t", entry.time)
                item.put("kind", entry.kind.key)
                if (entry.kind == HistoryKind.TEXT) {
                    item.put("text", entry.text)
                } else {
                    item.put("name", entry.fileName)
                    item.put("size", entry.fileSize)
                    item.put("path", entry.filePath ?: "")
                }
            } catch (_: Exception) {
                // put() only rejects non-finite numbers; long/String cannot fail.
            }
            array.put(item)
        }
        prefs.edit { putString(KEY_HISTORY, array.toString()) }
    }

    private fun parseHistory(raw: String?): List<HistoryEntry> {
        val entries = ArrayList<HistoryEntry>()
        if (raw.isNullOrEmpty()) return entries
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                entries.add(
                    HistoryEntry(
                        time = item.optLong("t", 0L),
                        kind = HistoryKind.fromKey(item.optString("kind", HistoryKind.TEXT.key)),
                        text = item.optString("text", ""),
                        fileName = item.optString("name", ""),
                        fileSize = item.optLong("size", 0L),
                        filePath = item.optString("path", "").takeIf { it.isNotEmpty() },
                    ),
                )
            }
        } catch (_: Exception) {
            // Corrupt history is treated as empty instead of crashing the app.
        }
        return entries
    }

    // ------------------------------------------------------------------ one tap

    /**
     * Snapshots the envelope this phone will send in the next tap: the current
     * outgoing text or file chunk, plus an acknowledgement for the peer's
     * current file transfer. Reads the file chunk synchronously.
     */
    @Synchronized
    fun beginOutgoingSession(): OutgoingSession {
        val incoming = assembler.currentState()
        val ack = if (incoming != null) {
            TransferEnvelope.Ack(incoming.transferId, incoming.receivedOffset)
        } else {
            TransferEnvelope.Ack(0L, 0L)
        }

        val mode = getOutboxMode()
        val file = getOutgoingFile()
        var payload: TransferEnvelope.Payload = TransferEnvelope.Payload.None
        var fileId = 0L
        var offsetBefore = 0L
        var chunkLength = 0
        var readFailed = false

        if (mode == OutboxMode.FILE) {
            if (file == null) {
                Logs.w(TAG, "beginOutgoingSession: FILE mode but no outgoing file; payload NONE")
            } else if (file.completed) {
                Logs.i(
                    TAG,
                    "beginOutgoingSession: outgoing file '${file.name}' already completed " +
                        "(${file.sentOffset}/${file.totalSize})",
                )
            } else {
                val chunkLimit = (getChunkKb() * 1024L)
                    .coerceIn(MIN_CHUNK_KB * 1024L, MAX_CHUNK_KB * 1024L)
                val want = minOf(
                    chunkLimit,
                    file.totalSize - file.sentOffset,
                ).toInt()
                Logs.i(
                    TAG,
                    "beginOutgoingSession: reading file chunk name='${file.name}' " +
                        "id=${file.transferId} off=${file.sentOffset} want=${want}B uri=${file.uri}",
                )
                val data = readUriRange(file.uri, file.sentOffset, want)
                if (data != null && data.size == want) {
                    payload = TransferEnvelope.Payload.FileChunk(
                        transferId = file.transferId,
                        name = file.name,
                        totalSize = file.totalSize,
                        offset = file.sentOffset,
                        data = data,
                    )
                    fileId = file.transferId
                    offsetBefore = file.sentOffset
                    chunkLength = want
                    Logs.i(
                        TAG,
                        "beginOutgoingSession: file chunk ready ${data.size}B " +
                            "crc=${String.format(Locale.US, "%08X", io.github.youzixstar.tietie.protocol.Protocol.crc32(data))}",
                    )
                } else {
                    readFailed = true
                    Logs.e(
                        TAG,
                        "beginOutgoingSession: readUriRange failed (got ${data?.size ?: -1}B, want ${want}B)",
                    )
                }
            }
        } else {
            payload = TransferEnvelope.Payload.Text(getOutbox())
            Logs.d(TAG, "beginOutgoingSession: TEXT payload")
        }

        val bytes = try {
            TransferEnvelope.encode(TransferEnvelope.Envelope(ack, payload))
        } catch (e: IllegalArgumentException) {
            Logs.e(TAG, "beginOutgoingSession: encode failed (${e.message}); falling back to NONE", e)
            TransferEnvelope.encode(
                TransferEnvelope.Envelope(ack, TransferEnvelope.Payload.None),
            )
        }
        Logs.i(
            TAG,
            "beginOutgoingSession: mode=$mode incoming=${incoming?.let { "${it.name} id=${it.transferId} off=${it.receivedOffset}/${it.totalSize} done=${it.completed}" } ?: "none"} " +
                "envelope=${bytes.size}B ${Logs.envelopeSummary(bytes)}",
        )
        return OutgoingSession(
            bytes = bytes,
            fileTransferId = fileId,
            fileOffsetBefore = offsetBefore,
            fileChunkLength = chunkLength,
            advanceOnDelivered = true,
            readFailed = readFailed,
        )
    }

    /**
     * Processes the peer's envelope from the current tap: reconciles its
     * acknowledgement with [session], then applies any text or file chunk.
     */
    fun receiveFromPeer(
        session: OutgoingSession?,
        payload: ByteArray,
        now: Long = System.currentTimeMillis(),
    ): ReceiveSummary {
        val summary = synchronized(this) { receiveFromPeerLocked(session, payload, now) }
        // Progress and completion can happen while the card side sits in the
        // background of the tap (NfcCardService), so push state to the UI
        // instead of waiting for the activity to resume.
        notifyTransferChanged()
        return summary
    }

    private fun receiveFromPeerLocked(
        session: OutgoingSession?,
        payload: ByteArray,
        now: Long,
    ): ReceiveSummary {
        Logs.i(
            TAG,
            "receiveFromPeer payload=${payload.size}B ${Logs.envelopeSummary(payload)} " +
                "session=${session?.let { "fileId=${it.fileTransferId} offBefore=${it.fileOffsetBefore} chunk=${it.fileChunkLength} advance=${it.advanceOnDelivered}" } ?: "null"}",
        )
        val envelope = TransferEnvelope.decodeOrNull(payload)
        if (envelope == null) {
            if (TransferEnvelope.looksLikeEnvelope(payload)) {
                // Corrupted new-style envelope: never store it as text.
                Logs.w(TAG, "receiveFromPeer: corrupted TTE1 envelope; dropped")
                return ReceiveSummary()
            }
            // Legacy v0.1 peer: raw UTF-8 text.
            val text = String(payload, Charsets.UTF_8)
            addReceivedTextInternal(text, now)
            Logs.i(TAG, "receiveFromPeer: legacy raw text ${payload.size}B stored")
            return ReceiveSummary(legacy = true, textReceived = true, textBytes = payload.size)
        }

        // Reconcile the peer's acknowledgement of our outgoing file against
        // the offset this session was built from.
        if (session != null && session.fileTransferId != 0L) {
            val file = getOutgoingFile()
            if (file != null && file.transferId == session.fileTransferId) {
                val ack = envelope.ack
                Logs.d(
                    TAG,
                    "ack check: peerAck=(id=${ack.transferId}, off=${ack.offset}) " +
                        "sessionFile=(id=${file.transferId}, offBefore=${session.fileOffsetBefore}, sent=${file.sentOffset})",
                )
                if (ack.transferId == file.transferId && ack.offset < session.fileOffsetBefore) {
                    val rewound = ack.offset.coerceIn(0L, file.totalSize)
                    Logs.w(
                        TAG,
                        "peer ack rewinds outgoing file '${file.name}' from ${file.sentOffset} to $rewound; " +
                            "chunk advance disabled for this tap",
                    )
                    saveOutgoingFile(file.copy(sentOffset = rewound))
                    session.advanceOnDelivered = false
                }
            } else {
                Logs.d(
                    TAG,
                    "ack check: outgoing file changed (current id=${file?.transferId} session id=${session.fileTransferId})",
                )
            }
        }

        return when (val payloadValue = envelope.payload) {
            TransferEnvelope.Payload.None -> {
                Logs.i(TAG, "receiveFromPeer: NONE payload")
                ReceiveSummary()
            }

            is TransferEnvelope.Payload.Text -> {
                addReceivedTextInternal(payloadValue.text, now)
                val bytes = payloadValue.text.toByteArray(Charsets.UTF_8).size
                Logs.i(TAG, "receiveFromPeer: TEXT stored ${bytes}B")
                ReceiveSummary(
                    textReceived = true,
                    textBytes = bytes,
                )
            }

            is TransferEnvelope.Payload.FileChunk -> applyFileChunkLocked(payloadValue, now)

            is TransferEnvelope.Payload.HotspotInvite -> {
                Logs.i(TAG, "receiveFromPeer: hotspot invite ssid='${payloadValue.ssid}' port=${payloadValue.port} (not stored in history)")
                ReceiveSummary(hotspotInvite = payloadValue)
            }
        }
    }

    /** Writes one assembled file chunk and records history when the file completes. */
    private fun applyFileChunkLocked(
        payloadValue: TransferEnvelope.Payload.FileChunk,
        now: Long,
    ): ReceiveSummary {
        Logs.i(
            TAG,
            "FILE chunk name='${payloadValue.name}' id=${payloadValue.transferId} " +
                "off=${payloadValue.offset} len=${payloadValue.data.size}B total=${payloadValue.totalSize}",
        )
        val result = assembler.receive(payloadValue)
        Logs.i(
            TAG,
            "FileAssembler result: event=${result.event} name='${result.fileName}' " +
                "received=${result.received}/${result.total} final=${result.finalPath}",
        )
        if (result.event == FileEvent.COMPLETED && result.finalPath != null) {
            addHistoryEntry(
                HistoryEntry(
                    time = now,
                    kind = HistoryKind.FILE,
                    fileName = result.fileName,
                    fileSize = result.total,
                    filePath = result.finalPath,
                ),
            )
            Logs.i(
                TAG,
                "incoming file completed: '${result.fileName}' ${result.total}B -> ${result.finalPath}",
            )
        }
        return ReceiveSummary(
            fileEvent = result.event,
            fileName = result.fileName,
            fileReceived = result.received,
            fileTotal = result.total,
        )
    }

    // ------------------------------------------------------------------ audio transfer

    /** Reads [length] bytes of the current outgoing file at [offset] for an audio frame. */
    @Synchronized
    fun readOutgoingFileBytes(offset: Long, length: Int): ByteArray? {
        val file = getOutgoingFile() ?: return null
        if (length <= 0 || offset < 0 || offset >= file.totalSize) return null
        return readUriRange(file.uri, offset, length)
    }

    /**
     * Advances the outgoing file after the peer acknowledged one audio chunk.
     * Mirrors [completeOutgoingSessionLocked] but is driven by the audio link's
     * per-frame acknowledgement instead of an NFC tap.
     */
    fun advanceOutgoingFileOffset(transferId: Long, fromOffset: Long, length: Int): Boolean {
        val changed = synchronized(this) {
            if (length <= 0) return false
            val file = getOutgoingFile()
            if (file == null) {
                Logs.w(TAG, "advanceOutgoingFileOffset: outgoing file missing")
                return false
            }
            if (file.transferId != transferId || file.sentOffset != fromOffset) {
                Logs.w(
                    TAG,
                    "advanceOutgoingFileOffset: mismatch id=$transferId/$file.transferId " +
                        "off=$fromOffset/${file.sentOffset}",
                )
                return false
            }
            val next = (fromOffset + length).coerceAtMost(file.totalSize)
            Logs.i(
                TAG,
                "audio outgoing file '${file.name}' advance: $fromOffset -> $next / ${file.totalSize}",
            )
            saveOutgoingFile(file.copy(sentOffset = next))
            true
        }
        if (changed) notifyTransferChanged()
        return changed
    }

    /** Applies one file chunk received over the audio link. */
    fun receiveAudioFileChunk(
        chunk: TransferEnvelope.Payload.FileChunk,
        now: Long = System.currentTimeMillis(),
    ): ReceiveSummary {
        val summary = synchronized(this) { applyFileChunkLocked(chunk, now) }
        notifyTransferChanged()
        return summary
    }

    /** Stores a text message fully assembled from audio frames. */
    fun receiveAudioText(text: String, now: Long = System.currentTimeMillis()) {
        synchronized(this) { addReceivedTextInternal(text, now) }
        notifyTransferChanged()
    }

    /** Stores a text message recovered from the flashlight / light-sensor link. */
    fun receiveLightText(text: String, now: Long = System.currentTimeMillis()) {
        synchronized(this) { addReceivedTextInternal(text, now) }
        notifyTransferChanged()
    }

    /** Stores a text message recovered from a dynamic QR stream. */
    fun receiveOpticalText(text: String, now: Long = System.currentTimeMillis()) {
        synchronized(this) { addReceivedTextInternal(text, now) }
        notifyTransferChanged()
    }

    /** Writes a file recovered from a dynamic QR stream and records it in history. */
    fun receiveOpticalFile(name: String, bytes: ByteArray, now: Long = System.currentTimeMillis()): HistoryEntry? {
        val entry = try {
            if (!receivedDir.exists() && !receivedDir.mkdirs()) return null
            val target = FileNames.uniqueFile(receivedDir, FileNames.sanitize(name))
            target.writeBytes(bytes)
            HistoryEntry(
                time = now,
                kind = HistoryKind.FILE,
                fileName = target.name,
                fileSize = bytes.size.toLong(),
                filePath = target.absolutePath,
            )
        } catch (e: Exception) {
            Logs.e(TAG, "receiveOpticalFile failed for '$name'", e)
            null
        } ?: return null
        synchronized(this) { addHistoryEntry(entry) }
        notifyTransferChanged()
        return entry
    }

    /** Stores a text message received over the local network (LocalSend). */
    fun receiveLanText(text: String, now: Long = System.currentTimeMillis()) {
        synchronized(this) { addReceivedTextInternal(text, now) }
        notifyTransferChanged()
    }

    /**
     * Moves a fully received LAN file (streamed to [tempFile] by the HTTP
     * server) into app storage with a unique name and records it in history.
     */
    fun receiveLanFile(tempFile: File, name: String, now: Long = System.currentTimeMillis()): HistoryEntry? {
        val entry = try {
            synchronized(this) {
                if (!receivedDir.exists() && !receivedDir.mkdirs()) return null
                val target = FileNames.uniqueFile(receivedDir, FileNames.sanitize(name))
                if (!tempFile.renameTo(target)) {
                    tempFile.inputStream().use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    tempFile.delete()
                }
                val saved = HistoryEntry(
                    time = now,
                    kind = HistoryKind.FILE,
                    fileName = target.name,
                    fileSize = target.length(),
                    filePath = target.absolutePath,
                )
                addHistoryEntry(saved)
                saved
            }
        } catch (e: Exception) {
            Logs.e(TAG, "receiveLanFile failed for '$name'", e)
            null
        } ?: return null
        notifyTransferChanged()
        return entry
    }

    /**
     * Called after the tap succeeded (initiator) or the card saw BYE: advances
     * the outgoing file by the chunk that was delivered, unless an
     * acknowledgement rewound it during [receiveFromPeer].
     */
    fun completeOutgoingSession(session: OutgoingSession?) {
        val changed = synchronized(this) { completeOutgoingSessionLocked(session) }
        if (changed) notifyTransferChanged()
    }

    private fun completeOutgoingSessionLocked(session: OutgoingSession?): Boolean {
        if (session == null) {
            Logs.d(TAG, "completeOutgoingSession: no session")
            return false
        }
        if (!session.advanceOnDelivered) {
            Logs.i(TAG, "completeOutgoingSession: advance disabled (ack rewind), skip")
            return false
        }
        if (session.fileTransferId == 0L || session.fileChunkLength <= 0) {
            Logs.d(TAG, "completeOutgoingSession: no outgoing file chunk in this session")
            return false
        }
        val file = getOutgoingFile()
        if (file == null) {
            Logs.w(TAG, "completeOutgoingSession: outgoing file missing, skip")
            return false
        }
        if (file.transferId != session.fileTransferId) {
            Logs.w(
                TAG,
                "completeOutgoingSession: transferId changed (session=${session.fileTransferId} current=${file.transferId}), skip",
            )
            return false
        }
        if (file.sentOffset != session.fileOffsetBefore) {
            Logs.w(
                TAG,
                "completeOutgoingSession: offset changed (session base=${session.fileOffsetBefore} current=${file.sentOffset}), skip",
            )
            return false
        }
        val next = (session.fileOffsetBefore + session.fileChunkLength)
            .coerceAtMost(file.totalSize)
        Logs.i(
            TAG,
            "outgoing file '${file.name}' advance: ${file.sentOffset} -> $next / ${file.totalSize} " +
                "(chunk=${session.fileChunkLength}B, completed=${next >= file.totalSize})",
        )
        saveOutgoingFile(file.copy(sentOffset = next))
        return true
    }

    // ------------------------------------------------------------------ helpers

    /** Called on any thread whenever incoming/outgoing transfer progress changes. */
    fun setTransferListener(listener: (() -> Unit)?) {
        transferListener = listener
    }

    private fun notifyTransferChanged() {
        try {
            transferListener?.invoke()
        } catch (e: RuntimeException) {
            Logs.e(TAG, "transfer listener failed", e)
        }
    }

    private fun readUriRange(uriString: String, offset: Long, length: Int): ByteArray? {
        if (length <= 0) return null
        val uri = uriString.toUri()
        // 文件型 content URI 可直接 seek 到 offset，避免每次分片都从头 skip（大文件是 O(n²)）。
        try {
            resolver.openFileDescriptor(uri, "r")?.let { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    input.channel.position(offset)
                    readExact(input, length)?.let { return it }
                }
            }
        } catch (e: Exception) {
            Logs.w(TAG, "readUriRange seek failed, fallback to skip: offset=$offset", e)
        }
        return try {
            resolver.openInputStream(uri)?.use { input ->
                var remainingSkip = offset
                while (remainingSkip > 0) {
                    val skipped = input.skip(remainingSkip)
                    if (skipped > 0) {
                        remainingSkip -= skipped
                    } else {
                        if (input.read() < 0) return null
                        remainingSkip--
                    }
                }
                readExact(input, length)
            }
        } catch (e: Exception) {
            Logs.e(
                TAG,
                "readUriRange failed uri=$uriString offset=$offset length=$length",
                e,
            )
            null
        }
    }

    private fun readExact(input: java.io.InputStream, length: Int): ByteArray? {
        val buffer = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(buffer, read, length - read)
            if (count < 0) break
            read += count
        }
        return if (read == length) buffer else null
    }

    private fun newTransferId(): Long {
        var id: Long
        do {
            id = random.nextLong()
        } while (id == 0L)
        return id
    }
}
