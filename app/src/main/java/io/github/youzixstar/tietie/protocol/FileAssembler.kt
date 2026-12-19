package io.github.youzixstar.tietie.protocol

import io.github.youzixstar.tietie.Logs
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Properties

/** State of one incoming file transfer on this phone. */
data class IncomingFile(
    val transferId: Long,
    val name: String,
    val totalSize: Long,
    val receivedOffset: Long,
    val partPath: String,
    val finalPath: String? = null,
) {
    val completed: Boolean get() = finalPath != null
}

enum class FileEvent { NONE, STARTED, PROGRESS, COMPLETED, DUPLICATE, GAP, REJECTED }

data class FileReceiveResult(
    val event: FileEvent,
    val fileName: String = "",
    val received: Long = 0L,
    val total: Long = 0L,
    val finalPath: String? = null,
)

/**
 * Assembles incoming file chunks inside an app-private directory tree:
 *
 * ```
 * <root>/incoming/part-<transferId>.bin   partial data while receiving
 * <root>/incoming/state.properties        persisted progress (for ACKs)
 * <root>/received/<name>                  completed files
 * ```
 *
 * Pure JVM code (no Android dependencies) so the chunking rules are unit
 * tested on the JVM. All methods are thread-safe.
 */
class FileAssembler(private val rootDir: File) {

    private val incomingDir = File(rootDir, "incoming")
    private val receivedDir = File(rootDir, "received")
    private val stateFile = File(incomingDir, "state.properties")

    @Synchronized
    fun currentState(): IncomingFile? {
        if (!stateFile.isFile) return null
        return try {
            val props = Properties()
            stateFile.inputStream().use { props.load(it) }
            val id = props.getProperty("id")?.toLongOrNull() ?: return null
            val name = props.getProperty("name") ?: return null
            val total = props.getProperty("total")?.toLongOrNull() ?: return null
            val offset = props.getProperty("offset")?.toLongOrNull() ?: return null
            val part = props.getProperty("part") ?: return null
            val final = props.getProperty("final")?.takeIf { it.isNotEmpty() }
            IncomingFile(id, name, total, offset, part, final)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Writes one incoming chunk. Duplicate and out-of-order chunks are
     * reported without corrupting the partial file so a later tap (guided by
     * the acknowledgement) can repair the transfer.
     */
    @Synchronized
    fun receive(chunk: TransferEnvelope.Payload.FileChunk): FileReceiveResult {
        val safeName = FileNames.sanitize(chunk.name)
        var incoming = currentState()
        Logs.d(
            TAG,
            "chunk in: id=${chunk.transferId} name='${safeName}' off=${chunk.offset} " +
                "len=${chunk.data.size}B total=${chunk.totalSize} current=" +
                (incoming?.let { "id=${it.transferId} off=${it.receivedOffset}/${it.totalSize} completed=${it.completed}" } ?: "none"),
        )

        if (incoming == null || incoming.transferId != chunk.transferId) {
            if (chunk.offset != 0L) {
                Logs.w(
                    TAG,
                    "GAP: new transfer id=${chunk.transferId} starts at off=${chunk.offset} " +
                        "(current=${incoming?.transferId} off=${incoming?.receivedOffset})",
                )
                return FileReceiveResult(
                    FileEvent.GAP,
                    incoming?.name ?: safeName,
                    incoming?.receivedOffset ?: 0L,
                    incoming?.totalSize ?: chunk.totalSize,
                )
            }
            Logs.i(
                TAG,
                "new incoming transfer id=${chunk.transferId} name='${safeName}' total=${chunk.totalSize}B" +
                    (incoming?.let { "; discarding previous id=${it.transferId} part=${it.partPath}" } ?: ""),
            )
            incoming?.partPath?.let { File(it).delete() }
            if (!incomingDir.exists() && !incomingDir.mkdirs()) {
                Logs.e(TAG, "REJECTED: cannot create incoming dir ${incomingDir.absolutePath}")
                return FileReceiveResult(FileEvent.REJECTED, safeName, 0L, chunk.totalSize)
            }
            val part = File(incomingDir, "part-${chunk.transferId}.bin")
            if (part.exists()) part.delete()
            incoming = IncomingFile(
                transferId = chunk.transferId,
                name = safeName,
                totalSize = chunk.totalSize,
                receivedOffset = 0L,
                partPath = part.absolutePath,
                finalPath = null,
            )
        }

        if (incoming.completed) {
            Logs.w(TAG, "DUPLICATE: transfer id=${chunk.transferId} already completed at ${incoming.finalPath}")
            return FileReceiveResult(
                FileEvent.DUPLICATE,
                incoming.name,
                incoming.receivedOffset,
                incoming.totalSize,
                incoming.finalPath,
            )
        }
        val offset = incoming.receivedOffset
        if (chunk.offset < offset) {
            Logs.w(TAG, "DUPLICATE: off=${chunk.offset} < received=$offset (id=${chunk.transferId})")
            return FileReceiveResult(
                FileEvent.DUPLICATE,
                incoming.name,
                incoming.receivedOffset,
                incoming.totalSize,
            )
        }
        if (chunk.offset > offset) {
            Logs.w(TAG, "GAP: off=${chunk.offset} > expected=$offset (id=${chunk.transferId})")
            return FileReceiveResult(
                FileEvent.GAP,
                incoming.name,
                incoming.receivedOffset,
                incoming.totalSize,
            )
        }
        if (incoming.totalSize != chunk.totalSize) {
            Logs.w(TAG, "REJECTED: total mismatch incoming=${incoming.totalSize} chunk=${chunk.totalSize}")
            return FileReceiveResult(
                FileEvent.REJECTED,
                incoming.name,
                incoming.receivedOffset,
                incoming.totalSize,
            )
        }
        val end = offset + chunk.data.size
        if (end > incoming.totalSize) {
            Logs.w(TAG, "REJECTED: chunk end=$end exceeds total=${incoming.totalSize}")
            return FileReceiveResult(
                FileEvent.REJECTED,
                incoming.name,
                incoming.receivedOffset,
                incoming.totalSize,
            )
        }

        try {
            RandomAccessFile(incoming.partPath, "rw").use { raf ->
                raf.seek(offset)
                raf.write(chunk.data)
            }
            Logs.d(TAG, "wrote off=$offset..$end to ${File(incoming.partPath).name}")
        } catch (e: IOException) {
            Logs.e(TAG, "REJECTED: write failed at off=$offset part=${incoming.partPath}", e)
            return FileReceiveResult(
                FileEvent.REJECTED,
                incoming.name,
                incoming.receivedOffset,
                incoming.totalSize,
            )
        }

        val updated = incoming.copy(receivedOffset = end)
        if (end >= incoming.totalSize) {
            Logs.i(TAG, "transfer id=${chunk.transferId} fully received (${updated.totalSize}B); finalizing")
            val finalFile = try {
                finalizeFile(updated)
            } catch (e: IOException) {
                Logs.e(TAG, "REJECTED: finalize failed for '${updated.name}'", e)
                saveState(updated)
                return FileReceiveResult(
                    FileEvent.REJECTED,
                    updated.name,
                    updated.receivedOffset,
                    updated.totalSize,
                )
            }
            val done = updated.copy(finalPath = finalFile.absolutePath)
            if (!saveState(done)) {
                Logs.e(TAG, "REJECTED: state save failed after finalize '${finalFile.absolutePath}'")
                return FileReceiveResult(
                    FileEvent.REJECTED,
                    done.name,
                    done.receivedOffset,
                    done.totalSize,
                )
            }
            Logs.i(TAG, "COMPLETED: '${finalFile.name}' ${done.totalSize}B -> ${finalFile.absolutePath}")
            return FileReceiveResult(
                FileEvent.COMPLETED,
                finalFile.name,
                done.totalSize,
                done.totalSize,
                finalFile.absolutePath,
            )
        }

        if (!saveState(updated)) {
            Logs.e(TAG, "REJECTED: state save failed at off=$end")
            return FileReceiveResult(
                FileEvent.REJECTED,
                updated.name,
                updated.receivedOffset,
                updated.totalSize,
            )
        }
        val event = if (chunk.offset == 0L) FileEvent.STARTED else FileEvent.PROGRESS
        Logs.d(TAG, "$event: '${updated.name}' ${updated.receivedOffset}/${updated.totalSize}B")
        return FileReceiveResult(
            event,
            updated.name,
            updated.receivedOffset,
            updated.totalSize,
        )
    }

    /** Deletes all received files, partial downloads and saved progress. */
    @Synchronized
    fun clear() {
        Logs.i(TAG, "clear all incoming/received files under ${rootDir.absolutePath}")
        stateFile.delete()
        incomingDir.listFiles()?.forEach { it.delete() }
        receivedDir.listFiles()?.forEach { it.delete() }
    }

    private fun finalizeFile(file: IncomingFile): File {
        if (!receivedDir.exists() && !receivedDir.mkdirs()) {
            throw IOException("cannot create received directory")
        }
        val target = FileNames.uniqueFile(receivedDir, file.name)
        val part = File(file.partPath)
        if (part.renameTo(target)) {
            Logs.i(TAG, "finalize: renamed ${part.name} -> ${target.name}")
            return target
        }
        Logs.w(TAG, "finalize: rename failed, copying ${part.name} -> ${target.name}")
        part.copyTo(target, overwrite = false)
        part.delete()
        Logs.i(TAG, "finalize: copied and removed part file -> ${target.name}")
        return target
    }

    private fun saveState(file: IncomingFile): Boolean {
        return try {
            if (!incomingDir.exists() && !incomingDir.mkdirs()) return false
            val props = Properties()
            props.setProperty("id", file.transferId.toString())
            props.setProperty("name", file.name)
            props.setProperty("total", file.totalSize.toString())
            props.setProperty("offset", file.receivedOffset.toString())
            props.setProperty("part", file.partPath)
            props.setProperty("final", file.finalPath ?: "")
            stateFile.outputStream().use { props.store(it, null) }
            true
        } catch (e: IOException) {
            Logs.e(TAG, "saveState failed for ${stateFile.absolutePath}", e)
            false
        }
    }

    private companion object {
        const val TAG = "FILE"
    }
}
