package io.github.youzixstar.tietie

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import io.github.youzixstar.tietie.protocol.FileAssembler
import io.github.youzixstar.tietie.protocol.FileEvent
import io.github.youzixstar.tietie.protocol.FileNames
import io.github.youzixstar.tietie.protocol.IncomingFile
import io.github.youzixstar.tietie.protocol.TransferEnvelope
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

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

        /** Largest file accepted for sending or receiving. */
        const val MAX_FILE_SIZE = 512L * 1024 * 1024

        private const val KEY_OUTBOX = "outbox"
        private const val KEY_MODE = "outbox_mode"
        private const val KEY_OUTGOING = "outgoing_file"
        private const val KEY_HISTORY_DEFAULT = "[]"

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
    private val random = SecureRandom()

    // ------------------------------------------------------------------ outbox text / mode

    @Synchronized
    fun getOutbox(): String = prefs.getString(KEY_OUTBOX, "") ?: ""

    @Synchronized
    fun setOutbox(text: String) {
        val value = text ?: ""
        if (getOutbox() == value) return
        prefs.edit().putString(KEY_OUTBOX, value).apply()
    }

    @Synchronized
    fun getOutboxMode(): OutboxMode = OutboxMode.fromKey(prefs.getString(KEY_MODE, OutboxMode.TEXT.key))

    @Synchronized
    fun setOutboxMode(mode: OutboxMode) {
        if (getOutboxMode() == mode) return
        prefs.edit().putString(KEY_MODE, mode.key).apply()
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
        prefs.edit()
            .putString(KEY_OUTGOING, outgoingToJson(file))
            .putString(KEY_MODE, OutboxMode.FILE.key)
            .apply()
    }

    @Synchronized
    fun clearOutgoingFile() {
        prefs.edit().remove(KEY_OUTGOING).apply()
    }

    /** Starts sending the current file from the beginning again with a fresh transfer id. */
    @Synchronized
    fun restartOutgoingFile() {
        val file = getOutgoingFile() ?: return
        saveOutgoingFile(file.copy(transferId = newTransferId(), sentOffset = 0L))
    }

    private fun saveOutgoingFile(file: OutgoingFile) {
        prefs.edit().putString(KEY_OUTGOING, outgoingToJson(file)).apply()
    }

    private fun outgoingToJson(file: OutgoingFile): String = JSONObject().apply {
        put("id", file.transferId)
        put("name", file.name)
        put("uri", file.uri)
        put("total", file.totalSize)
        put("sent", file.sentOffset)
    }.toString()

    // ------------------------------------------------------------------ incoming file

    @Synchronized
    fun getIncomingFile(): IncomingFile? = assembler.currentState()

    // ------------------------------------------------------------------ history

    @Synchronized
    fun getHistory(): List<HistoryEntry> = parseHistory(prefs.getString(KEY_HISTORY, KEY_HISTORY_DEFAULT))

    @Synchronized
    fun clearHistory() {
        prefs.edit().putString(KEY_HISTORY, KEY_HISTORY_DEFAULT).apply()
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
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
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
            if (file != null && !file.completed) {
                val want = minOf(
                    TransferEnvelope.MAX_FILE_CHUNK.toLong(),
                    file.totalSize - file.sentOffset,
                ).toInt()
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
                } else {
                    readFailed = true
                }
            }
        } else {
            payload = TransferEnvelope.Payload.Text(getOutbox())
        }

        val bytes = try {
            TransferEnvelope.encode(TransferEnvelope.Envelope(ack, payload))
        } catch (_: IllegalArgumentException) {
            TransferEnvelope.encode(
                TransferEnvelope.Envelope(ack, TransferEnvelope.Payload.None),
            )
        }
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
    @Synchronized
    fun receiveFromPeer(
        session: OutgoingSession?,
        payload: ByteArray,
        now: Long = System.currentTimeMillis(),
    ): ReceiveSummary {
        val envelope = TransferEnvelope.decodeOrNull(payload)
        if (envelope == null) {
            if (TransferEnvelope.looksLikeEnvelope(payload)) {
                // Corrupted new-style envelope: never store it as text.
                return ReceiveSummary()
            }
            // Legacy v0.1 peer: raw UTF-8 text.
            val text = String(payload, Charsets.UTF_8)
            addReceivedTextInternal(text, now)
            return ReceiveSummary(legacy = true, textReceived = true, textBytes = payload.size)
        }

        // Reconcile the peer's acknowledgement of our outgoing file against
        // the offset this session was built from.
        if (session != null && session.fileTransferId != 0L) {
            val file = getOutgoingFile()
            if (file != null && file.transferId == session.fileTransferId) {
                val ack = envelope.ack
                if (ack.transferId == file.transferId && ack.offset < session.fileOffsetBefore) {
                    saveOutgoingFile(file.copy(sentOffset = ack.offset.coerceIn(0L, file.totalSize)))
                    session.advanceOnDelivered = false
                }
            }
        }

        return when (val payloadValue = envelope.payload) {
            TransferEnvelope.Payload.None -> ReceiveSummary()

            is TransferEnvelope.Payload.Text -> {
                addReceivedTextInternal(payloadValue.text, now)
                ReceiveSummary(
                    textReceived = true,
                    textBytes = payloadValue.text.toByteArray(Charsets.UTF_8).size,
                )
            }

            is TransferEnvelope.Payload.FileChunk -> {
                val result = assembler.receive(payloadValue)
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
                }
                ReceiveSummary(
                    fileEvent = result.event,
                    fileName = result.fileName,
                    fileReceived = result.received,
                    fileTotal = result.total,
                )
            }
        }
    }

    /**
     * Called after the tap succeeded (initiator) or the card saw BYE: advances
     * the outgoing file by the chunk that was delivered, unless an
     * acknowledgement rewound it during [receiveFromPeer].
     */
    @Synchronized
    fun completeOutgoingSession(session: OutgoingSession?) {
        if (session == null || !session.advanceOnDelivered) return
        if (session.fileTransferId == 0L || session.fileChunkLength <= 0) return
        val file = getOutgoingFile() ?: return
        if (file.transferId != session.fileTransferId) return
        if (file.sentOffset != session.fileOffsetBefore) return
        val next = (session.fileOffsetBefore + session.fileChunkLength)
            .coerceAtMost(file.totalSize)
        saveOutgoingFile(file.copy(sentOffset = next))
    }

    // ------------------------------------------------------------------ helpers

    private fun readUriRange(uriString: String, offset: Long, length: Int): ByteArray? {
        if (length <= 0) return null
        return try {
            resolver.openInputStream(Uri.parse(uriString))?.use { input ->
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
                val buffer = ByteArray(length)
                var read = 0
                while (read < length) {
                    val count = input.read(buffer, read, length - read)
                    if (count < 0) break
                    read += count
                }
                if (read == length) buffer else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun newTransferId(): Long {
        var id: Long
        do {
            id = random.nextLong()
        } while (id == 0L)
        return id
    }
}
