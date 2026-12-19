package io.github.youzixstar.tietie

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Bundle
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import io.github.youzixstar.tietie.protocol.FileEvent
import io.github.youzixstar.tietie.protocol.FileNames
import io.github.youzixstar.tietie.protocol.Initiator
import io.github.youzixstar.tietie.protocol.Protocol
import io.github.youzixstar.tietie.protocol.ProtocolException
import io.github.youzixstar.tietie.ui.TieTieApp
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * TieTie's single screen: a Miuix OS4 glass interface plus the NFC reader flow.
 *
 * One phone taps "去贴" and enters NFC reader mode; the other stays passive
 * and answers through [NfcCardService] (HCE). Every tap exchanges one envelope
 * in each direction: text, or one 32 KiB chunk of a file plus progress
 * acknowledgements.
 */
class MainActivity : ComponentActivity() {

    private lateinit var store: Store
    private var nfcAdapter: NfcAdapter? = null
    private var initialOutboxText: String = ""

    /** Guards [readerActive] and [exchanging] across UI and NFC threads. */
    private val readerLock = Any()

    @Volatile
    private var readerActive = false

    @Volatile
    private var exchanging = false

    private var uiState by mutableStateOf(TieTieUiState())

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refreshFromStore() }

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) handlePickedFile(uri)
        }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = Store.get(this)
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        initialOutboxText = store.getOutbox()
        refreshFromStore()

        setContent {
            TieTieApp(
                state = uiState,
                initialOutboxText = initialOutboxText,
                onOutboxTextChange = { text -> store.setOutbox(text) },
                onModeSelected = { mode -> store.setOutboxMode(mode) },
                onTapAction = { onTapPressed() },
                onPickFile = { openDocument.launch(arrayOf("*/*")) },
                onClearOutgoingFile = { store.clearOutgoingFile() },
                onRestartOutgoingFile = { store.restartOutgoingFile() },
                onClearHistory = {
                    store.clearHistory()
                    setStatus("记录已清空", StatusTone.NEUTRAL)
                    refreshFromStore()
                },
                onOpenFile = { entry -> openReceivedFile(entry) },
                onShareFile = { entry -> shareReceivedFile(entry) },
                onCopyText = { text -> copyText(text) },
                onOpenNfcSettings = { openNfcSettings() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        getSharedPreferences(Store.PREFS_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefsListener)
        refreshFromStore()
        val busy = synchronized(readerLock) { exchanging }
        if (readerActive) {
            setStatus("去贴中…把手机贴到对方背面", StatusTone.ACCENT)
        } else if (busy) {
            setStatus("碰到了 · 正在交换…", StatusTone.ACCENT)
        } else {
            refreshIdleStatus()
        }
        updateRuntime()
    }

    override fun onPause() {
        super.onPause()
        getSharedPreferences(Store.PREFS_NAME, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefsListener)
        synchronized(readerLock) { readerActive = false }
        disableReaderMode()
        keepScreenOn(false)
        updateRuntime()
    }

    override fun onDestroy() {
        disableReaderMode()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ state helpers

    private fun postUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            runOnUiThread(block)
        }
    }

    private fun refreshFromStore() {
        postUi {
            uiState = uiState.copy(
                history = store.getHistory(),
                outboxMode = store.getOutboxMode(),
                outgoingFile = store.getOutgoingFile(),
                incomingFile = store.getIncomingFile(),
                hasNfc = nfcAdapter != null,
                nfcEnabled = nfcAdapter?.isEnabled == true,
                scanning = readerActive,
                exchanging = exchanging,
            )
        }
    }

    private fun updateRuntime() {
        postUi {
            uiState = uiState.copy(
                scanning = readerActive,
                exchanging = exchanging,
                hasNfc = nfcAdapter != null,
                nfcEnabled = nfcAdapter?.isEnabled == true,
            )
        }
    }

    private fun setStatus(text: String, tone: StatusTone) {
        postUi { uiState = uiState.copy(statusText = text, statusTone = tone) }
    }

    private fun refreshIdleStatus() {
        val adapter = nfcAdapter
        when {
            adapter == null -> setStatus("这台手机没有 NFC，贴不了", StatusTone.DANGER)
            !adapter.isEnabled -> setStatus("NFC 未开启 · 点「去贴」去系统设置打开", StatusTone.ACCENT)
            else -> setStatus("准备就绪 · 等对方来贴", StatusTone.NEUTRAL)
        }
    }

    // ------------------------------------------------------------------ tap / reader mode

    private fun onTapPressed() {
        val scanning: Boolean
        val busy: Boolean
        synchronized(readerLock) {
            scanning = readerActive
            busy = exchanging
        }
        if (busy) return
        if (scanning) {
            cancelReading()
        } else {
            startReading()
        }
    }

    private fun startReading() {
        val adapter = nfcAdapter
        if (adapter == null) {
            setStatus("这台手机没有 NFC，贴不了", StatusTone.DANGER)
            return
        }
        if (!adapter.isEnabled) {
            setStatus("NFC 未开启 · 去系统设置把它打开", StatusTone.ACCENT)
            openNfcSettings()
            return
        }
        synchronized(readerLock) {
            if (readerActive || exchanging) return
            readerActive = true
        }
        updateRuntime()
        setStatus("去贴中…把手机贴到对方背面", StatusTone.ACCENT)
        keepScreenOn(true)
        hideKeyboard()
        try {
            adapter.enableReaderMode(
                this,
                { tag -> onTagDiscovered(tag) },
                NfcAdapter.FLAG_READER_NFC_A or
                    NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                null,
            )
        } catch (_: RuntimeException) {
            synchronized(readerLock) { readerActive = false }
            keepScreenOn(false)
            updateRuntime()
            setStatus("无法进入读卡模式 · 再试一次", StatusTone.DANGER)
        }
    }

    private fun cancelReading() {
        synchronized(readerLock) {
            if (exchanging) return
            readerActive = false
        }
        disableReaderMode()
        keepScreenOn(false)
        updateRuntime()
        setStatus("已取消 · 再点「去贴」重来", StatusTone.NEUTRAL)
    }

    /** Called on the NFC callback thread when a tag is discovered. */
    private fun onTagDiscovered(tag: Tag) {
        synchronized(readerLock) {
            if (!readerActive || exchanging) return
            exchanging = true
        }
        updateRuntime()
        setStatus("碰到了 · 正在交换…", StatusTone.ACCENT)

        val session = try {
            store.beginOutgoingSession()
        } catch (_: RuntimeException) {
            finishReading("读取本地内容失败 · 再试一次", null, null)
            return
        }

        Thread({
            var error: String? = null
            var summary: ReceiveSummary? = null
            var isoDep: IsoDep? = null
            try {
                val iso = IsoDep.get(tag) ?: throw IOException("tag has no IsoDep technology")
                isoDep = iso
                iso.connect()
                iso.setTimeout(5000)
                val received = Initiator { command -> iso.transceive(command) }.exchange(session.bytes)
                summary = store.receiveFromPeer(session, received)
                store.completeOutgoingSession(session)
            } catch (e: ProtocolException) {
                error = protocolErrorMessage(e.sw)
            } catch (_: IOException) {
                error = "贴得不够紧或中途断开了 · 移开重贴一次"
            } catch (_: RuntimeException) {
                error = "读卡出错 · 移开重贴一次"
            } finally {
                try {
                    isoDep?.close()
                } catch (_: IOException) {
                    // The tag is already gone; nothing useful to do.
                }
            }

            val finalError = error
            val finalSummary = summary
            postUi { finishReading(finalError, finalSummary, session) }
        }, "tietie-nfc-exchange").start()
    }

    /** UI-thread completion of one exchange attempt. */
    private fun finishReading(
        error: String?,
        summary: ReceiveSummary?,
        session: OutgoingSession?,
    ) {
        synchronized(readerLock) {
            readerActive = false
            exchanging = false
        }
        disableReaderMode()
        keepScreenOn(false)
        if (error != null) {
            setStatus(error, StatusTone.DANGER)
        } else {
            val readFailed = session?.readFailed == true
            setStatus(
                buildSuccessMessage(summary, readFailed),
                if (readFailed) StatusTone.DANGER else StatusTone.ACCENT,
            )
        }
        refreshFromStore()
        updateRuntime()
    }

    private fun buildSuccessMessage(summary: ReceiveSummary?, readFailed: Boolean): String {
        val parts = ArrayList<String>()
        if (summary?.textReceived == true) {
            parts += if (summary.textBytes == 0) {
                "收到空文字"
            } else {
                "收到文字 ${summary.textBytes} 字节"
            }
        }
        if (summary != null) {
            when (summary.fileEvent) {
                FileEvent.COMPLETED -> parts += "文件「${summary.fileName}」已收完"
                FileEvent.STARTED, FileEvent.PROGRESS ->
                    parts += "收到文件「${summary.fileName}」${formatBytes(summary.fileReceived)} / ${formatBytes(summary.fileTotal)}"
                FileEvent.GAP, FileEvent.REJECTED ->
                    parts += "文件分片顺序不对 · 下一贴会自动重试"
                else -> Unit
            }
        }
        if (readFailed) {
            parts += "读取本地文件失败，请重新选择文件"
        }

        val mode = store.getOutboxMode()
        val outgoing = store.getOutgoingFile()
        if (mode == OutboxMode.FILE && outgoing != null) {
            if (outgoing.completed) {
                parts += "文件「${outgoing.name}」已全部发出"
            } else {
                parts += "文件已发出 ${formatBytes(outgoing.sentOffset)} / ${formatBytes(outgoing.totalSize)}"
            }
        }
        if (parts.isEmpty()) {
            parts += "交换成功"
        }

        val outgoingPending =
            !readFailed && mode == OutboxMode.FILE && outgoing != null && !outgoing.completed
        val peerFilePending = summary != null && (
            summary.fileEvent == FileEvent.STARTED ||
                summary.fileEvent == FileEvent.PROGRESS ||
                summary.fileEvent == FileEvent.GAP ||
                summary.fileEvent == FileEvent.REJECTED
            )
        val text = parts.joinToString(" · ")
        return if (outgoingPending || peerFilePending) {
            "$text · 再贴一次继续"
        } else {
            "交换成功 · $text"
        }
    }

    private fun protocolErrorMessage(sw: Int): String = when (sw) {
        Protocol.SW_UNSUPPORTED, Protocol.SW_GENERIC ->
            "没对上 · 对方不是贴贴，或另一台没打开贴贴"
        Protocol.SW_TOO_LARGE -> "内容太大 · 超出对方能接收的上限"
        Protocol.SW_BAD_CRC, Protocol.SW_BAD_LENGTH,
        Protocol.SW_BAD_SEQUENCE, Protocol.SW_BAD_STATE -> "交换被打断 · 贴紧一点再试一次"
        else -> "交换失败（SW=" + String.format(Locale.US, "%04X", sw) + "）· 再试一次"
    }

    private fun disableReaderMode() {
        val adapter = nfcAdapter ?: return
        try {
            adapter.disableReaderMode(this)
        } catch (_: RuntimeException) {
            // Reader mode was not enabled or the adapter went away; safe to ignore.
        }
    }

    private fun keepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
    }

    private fun openNfcSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "请到系统设置里打开 NFC", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ------------------------------------------------------------------ file pick / open / share

    private fun handlePickedFile(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Some providers do not offer persistable grants; the current session still works.
        }
        val meta = queryFileMeta(uri)
        if (meta == null) {
            setStatus("读不到这个文件的信息 · 换一个试试", StatusTone.DANGER)
            return
        }
        var size = meta.second
        if (size < 0L) size = countStreamBytes(uri)
        if (size <= 0L) {
            setStatus("不能发送空文件 · 换一个文件", StatusTone.DANGER)
            return
        }
        if (size > Store.MAX_FILE_SIZE) {
            setStatus("文件太大 · 单文件上限 ${formatBytes(Store.MAX_FILE_SIZE)}", StatusTone.DANGER)
            return
        }
        val safeName = FileNames.sanitize(meta.first)
        try {
            store.setOutgoingFile(uri.toString(), safeName, size)
        } catch (_: RuntimeException) {
            setStatus("保存文件选择失败 · 再试一次", StatusTone.DANGER)
            return
        }
        setStatus("已选择文件「$safeName」· 点下方「去贴」开始发送", StatusTone.NEUTRAL)
        refreshFromStore()
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long>? {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return try {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)
                } else {
                    null
                }
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex)
                } else {
                    -1L
                }
                (name ?: "file") to size
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun countStreamBytes(uri: Uri): Long {
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > Store.MAX_FILE_SIZE) return Store.MAX_FILE_SIZE + 1
                }
                total
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun resolveReceivedUri(entry: HistoryEntry): Pair<Uri, String>? {
        val path = entry.filePath ?: return null
        val file = File(path)
        if (!file.isFile) return null
        return try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val mime = contentResolver.getType(uri)
                ?: MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(file.extension.lowercase(Locale.US))
                ?: "*/*"
            uri to mime
        } catch (_: Exception) {
            null
        }
    }

    private fun openReceivedFile(entry: HistoryEntry) {
        val resolved = resolveReceivedUri(entry)
        if (resolved == null) {
            setStatus("文件已不在本机", StatusTone.DANGER)
            return
        }
        val (uri, mime) = resolved
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            setStatus("没有可以打开这种文件的应用", StatusTone.NEUTRAL)
        }
    }

    private fun shareReceivedFile(entry: HistoryEntry) {
        val resolved = resolveReceivedUri(entry)
        if (resolved == null) {
            setStatus("文件已不在本机", StatusTone.DANGER)
            return
        }
        val (uri, mime) = resolved
        val intent = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(intent, "分享文件"))
        } catch (_: ActivityNotFoundException) {
            setStatus("没有可以分享文件的应用", StatusTone.NEUTRAL)
        }
    }

    private fun copyText(text: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (manager == null) return
        manager.setPrimaryClip(ClipData.newPlainText("贴贴", text))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }
}
