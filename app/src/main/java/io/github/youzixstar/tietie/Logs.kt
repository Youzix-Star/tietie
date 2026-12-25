package io.github.youzixstar.tietie

import io.github.youzixstar.tietie.protocol.Apdus
import io.github.youzixstar.tietie.protocol.Protocol
import io.github.youzixstar.tietie.protocol.TransferEnvelope
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Detailed on-device diagnostic log shared by the UI process, the NFC reader
 * thread and the HCE service.
 *
 * - Pure JVM (no Android dependencies) so protocol code and unit tests can log
 *   safely; [init] is optional and is called by the Activity/Store with the
 *   app's files directory.
 * - Writes to `<files>/logs/tietie.log`, rotating to `tietie.log.1` once the
 *   file exceeds [MAX_FILE_BYTES]; at most two files (~4 MiB) are kept.
 * - The most recent [MEMORY_LIMIT] entries are also kept in memory so the
 *   in-app log viewer can refresh without reading the file every time.
 * - Log messages deliberately record metadata (sizes, ids, offsets, CRCs,
 *   file names) and full APDU hex, but never the text content itself.
 */
object Logs {

    const val FILE_NAME = "tietie.log"
    const val MAX_FILE_BYTES = 2L * 1024 * 1024
    const val MEMORY_LIMIT = 2500

    private val lock = Any()
    private val entries = ArrayDeque<String>()
    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var crashHandlerInstalled = false

    private var writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tietie-log").apply { isDaemon = true }
    }

    /** Points the logger at [dir] (usually `context.filesDir` + "logs"). Idempotent. */
    fun init(dir: File) {
        if (logDir == dir) return
        synchronized(lock) {
            if (logDir == dir) return
            try {
                dir.mkdirs()
            } catch (_: Exception) {
                // Keep logging to memory even if the directory cannot be created.
                return
            }
            logDir = dir
            preload(dir)
        }
    }

    /** Absolute path of the current log file, or null before [init]. */
    fun currentFile(): File? = logDir?.let { File(it, FILE_NAME) }

    /** Total bytes currently used by both the active and rotated log files. */
    fun totalBytes(): Long {
        val dir = logDir ?: return 0L
        return File(dir, FILE_NAME).length() + File(dir, "$FILE_NAME.1").length()
    }

    fun v(tag: String, message: String) = log('V', tag, message, null)
    fun d(tag: String, message: String) = log('D', tag, message, null)
    fun i(tag: String, message: String) = log('I', tag, message, null)
    fun w(tag: String, message: String, throwable: Throwable? = null) =
        log('W', tag, message, throwable)
    fun e(tag: String, message: String, throwable: Throwable? = null) =
        log('E', tag, message, throwable)

    fun log(level: Char, tag: String, message: String, throwable: Throwable? = null) {
        try {
            val entry = formatEntry(level, tag, message, throwable)
            synchronized(lock) {
                entries.addLast(entry)
                while (entries.size > MEMORY_LIMIT) entries.removeFirst()
                val dir = logDir ?: return
                try {
                    writer.execute { appendToDisk(dir, entry) }
                } catch (_: RuntimeException) {
                    // Executor unavailable (e.g. during shutdown): memory log still works.
                }
            }
        } catch (_: Throwable) {
            // Logging must never take the app down.
        }
    }

    private fun formatEntry(
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable?,
        now: Date = Date(),
    ): String = buildString {
        append(timeFormat.get()!!.format(now))
        append(' ')
        append(level)
        append('/')
        append(tag)
        append('[')
        append(Thread.currentThread().name)
        append("] ")
        append(message)
        if (throwable != null) {
            append('\n')
            append(throwable.stackTraceToString())
        }
    }

    /**
     * Installs a process-wide uncaught exception handler that writes the crash
     * stack synchronously to the log before the process dies, so a crash that
     * happens before any UI is shown can still be inspected on the next launch
     * via "关于 → 诊断日志". Safe to call multiple times.
     */
    fun installCrashHandler(dir: File) {
        init(dir)
        synchronized(lock) {
            if (crashHandlerInstalled) return
            crashHandlerInstalled = true
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val entry = formatEntry(
                    level = 'E',
                    tag = "CRASH",
                    message = "UNCAUGHT on thread '${thread.name}' " +
                        "(${throwable.javaClass.name}: ${throwable.message})",
                    throwable = throwable,
                )
                synchronized(lock) {
                    entries.addLast(entry)
                    while (entries.size > MEMORY_LIMIT) entries.removeFirst()
                    // Write synchronously: the process may be killed right after this.
                    appendToDisk(dir, entry)
                }
            } catch (_: Throwable) {
                // Never let the crash logger mask the original crash.
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Snapshot of the most recent entries, oldest first. */
    fun recentLines(maxLines: Int = MEMORY_LIMIT): List<String> = synchronized(lock) {
        if (entries.size <= maxLines) entries.toList() else entries.toList().takeLast(maxLines)
    }

    /** Text ready for copying/sharing, newest entry last. */
    fun exportText(maxChars: Int = 300_000): String {
        val text = recentLines().joinToString("\n")
        return if (text.length <= maxChars) text else text.takeLast(maxChars)
    }

    /** Deletes both log files and clears the in-memory tail. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            val dir = logDir ?: return
            writer.execute {
                quietly { File(dir, FILE_NAME).delete() }
                quietly { File(dir, "$FILE_NAME.1").delete() }
            }
        }
    }

    /**
     * Human-readable summary of a TTE1 envelope payload without exposing any
     * user text or file bytes.
     */
    fun envelopeSummary(bytes: ByteArray): String {
        val envelope = TransferEnvelope.decodeOrNull(bytes)
        if (envelope == null) {
            val crc = String.format(Locale.US, "%08X", Protocol.crc32(bytes))
            return if (TransferEnvelope.looksLikeEnvelope(bytes)) {
                "TTE1(invalid size=${bytes.size}B crc=$crc)"
            } else {
                "legacy/raw size=${bytes.size}B crc=$crc"
            }
        }
        val payload = when (val value = envelope.payload) {
            TransferEnvelope.Payload.None -> "NONE"
            is TransferEnvelope.Payload.Text ->
                "TEXT(${value.text.toByteArray(Charsets.UTF_8).size}B)"
            is TransferEnvelope.Payload.FileChunk ->
                "FILE(id=${value.transferId} name=${value.name} total=${value.totalSize} " +
                    "off=${value.offset} chunk=${value.data.size}B " +
                    "crc=${String.format(Locale.US, "%08X", Protocol.crc32(value.data))})"
            is TransferEnvelope.Payload.HotspotInvite ->
                "HOTSPOT(ssid=${value.ssid} port=${value.port} security=${value.security})"
        }
        return "ack=(id=${envelope.ack.transferId} off=${envelope.ack.offset}) payload=$payload"
    }

    /** Short hex dump helper for non-APDU byte blobs (tag ids, history bytes). */
    fun hex(bytes: ByteArray?): String = if (bytes == null) "null" else Apdus.hex(bytes)

    private fun appendToDisk(dir: File, entry: String) {
        try {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, FILE_NAME)
            FileOutputStream(file, true).use { out ->
                out.write((entry + "\n").toByteArray(Charsets.UTF_8))
            }
            if (file.length() > MAX_FILE_BYTES) {
                val rotated = File(dir, "$FILE_NAME.1")
                if (rotated.exists()) rotated.delete()
                file.renameTo(rotated)
            }
        } catch (_: Exception) {
            // Logging must never break the transfer path.
        }
    }

    private fun preload(dir: File) {
        val loaded = ArrayList<String>()
        for (name in listOf("$FILE_NAME.1", FILE_NAME)) {
            val file = File(dir, name)
            if (!file.isFile) continue
            try {
                val tail = file.readLines(Charsets.UTF_8)
                loaded.addAll(tail.takeLast(MEMORY_LIMIT))
            } catch (_: Exception) {
                // Corrupt or unreadable log: keep whatever else loaded.
            }
        }
        entries.clear()
        for (line in loaded.takeLast(MEMORY_LIMIT)) entries.addLast(line)
    }
}
