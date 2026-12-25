package io.github.youzixstar.tietie.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.formatBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.io.File

/** 诊断日志页：实时查看 NFC 与传输过程日志，支持复制、分享和清空。 */
@Composable
internal fun LogScreen(
    isDark: Boolean,
    pageBackground: Color,
    glassStyle: GlassStyle,
    pageBackdrop: Backdrop?,
    onClose: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    val backdrop = rememberTieTieBackdrop()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    var totalBytes by remember { mutableLongStateOf(0L) }
    var confirmClear by remember { mutableStateOf(false) }
    var followTail by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        while (true) {
            followTail = !listState.canScrollForward
            val snapshot = withContext(Dispatchers.IO) {
                Logs.recentLines() to Logs.totalBytes()
            }
            lines = snapshot.first
            totalBytes = snapshot.second
            delay(1000)
        }
    }

    LaunchedEffect(lines.size) {
        if (followTail && lines.isNotEmpty()) {
            listState.scrollToItem(lines.lastIndex)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdropIfAvailable(backdrop),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(pageBackground),
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = statusTop + 64.dp),
            ) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    colors = CardDefaults.defaultColors(
                        color = colors.surfaceContainerHighest,
                    ),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            text = "已记录 ${lines.size} 条 · 占用 ${formatBytes(totalBytes)}",
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                text = "复制",
                                onClick = {
                                    val text = Logs.exportText()
                                    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                        as? ClipboardManager
                                    if (manager == null) {
                                        Toast.makeText(context, "剪贴板不可用", Toast.LENGTH_SHORT).show()
                                    } else {
                                        manager.setPrimaryClip(
                                            ClipData.newPlainText("NekoShare 诊断日志", text),
                                        )
                                        Toast.makeText(
                                            context,
                                            "已复制 ${lines.size} 条日志",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        Logs.i("LOG", "log copied by user (~${text.length} chars)")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "分享",
                                onClick = { shareLog(context, scope) },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "清空",
                                onClick = { confirmClear = true },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .overScrollVertical(),
                    contentPadding = PaddingValues(
                        start = 12.dp,
                        end = 12.dp,
                        top = 10.dp,
                        bottom = 32.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    itemsIndexed(
                        items = lines,
                        key = { index, _ -> "logLine_$index" },
                    ) { _, line ->
                        Text(
                            text = line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = colors.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                        )
                    }
                    if (lines.isEmpty()) {
                        item(key = "logEmpty") {
                            Text(
                                text = "暂无日志，开始传输后会自动记录。",
                                style = MiuixTheme.textStyles.body2,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(top = 16.dp),
                            )
                        }
                    }
                    item(key = "logBottomSpacer") {
                        Spacer(Modifier.navigationBarsPadding())
                    }
                }
            }
        }

        val isContentScrolled by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
        GlassTopAppBar(
            title = "诊断日志",
            isContentScrolled = isContentScrolled,
            expandable = false,
            progressiveBlur = true,
            backdrop = backdrop,
            style = glassStyle,
            navigationIcon = {
                GlassIconButton(onClick = onClose) {
                    Icon(
                        imageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(),
                        contentDescription = "返回",
                        modifier = Modifier.size(24.dp),
                        tint = colors.onSurface,
                    )
                }
            },
        )
    }

    if (confirmClear) {
        GlassDialog(
            show = true,
            onDismissRequest = { confirmClear = false },
            backdrop = pageBackdrop,
            title = "清空日志？",
            summary = "删除本机日志，已导出的副本不受影响。",
            onDismissFinished = { confirmClear = false },
        ) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GlassDialogButton(
                    onClick = { confirmClear = false },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = "取消", style = MiuixTheme.textStyles.button)
                }
                GlassDialogButton(
                    onClick = {
                        Logs.clear()
                        Logs.i("LOG", "log cleared by user")
                        lines = Logs.recentLines()
                        totalBytes = Logs.totalBytes()
                        followTail = true
                        confirmClear = false
                    },
                    modifier = Modifier.weight(1f),
                    role = GlassDialogButtonRole.Primary,
                ) {
                    Text(text = "清空", style = MiuixTheme.textStyles.button)
                }
            }
        }
    }
}

private fun shareLog(context: Context, scope: CoroutineScope) {
    scope.launch {
        try {
            val uri = withContext(Dispatchers.IO) {
                val text = Logs.exportText(maxChars = 2_000_000)
                val dir = File(context.cacheDir, "shared_logs").apply { mkdirs() }
                val file = File(dir, "tietie-log.txt")
                file.writeText(text.ifEmpty { "(日志为空)" })
                FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            }
            val intent = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, "NekoShare 诊断日志")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, "分享诊断日志"))
        } catch (e: Exception) {
            Logs.e("LOG", "share log failed", e)
            Toast.makeText(context, "分享失败", Toast.LENGTH_SHORT).show()
        }
    }
}
