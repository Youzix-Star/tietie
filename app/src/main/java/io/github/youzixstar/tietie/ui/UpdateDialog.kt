package io.github.youzixstar.tietie.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import io.github.youzixstar.tietie.BuildConfig
import io.github.youzixstar.tietie.UpdateInfo
import io.github.youzixstar.tietie.quietly
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Shows a newer GitHub Release with its notes. The only action is opening
 * the release page on GitHub; the APK is never downloaded inside the app.
 */
@Composable
internal fun UpdateDialog(
    info: UpdateInfo,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    GlassDialog(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "发现新版本 v${info.version}",
        summary = "当前版本 v${BuildConfig.VERSION_NAME}",
        onDismissFinished = onDismiss,
    ) {
        if (info.notes.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = info.notes,
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 12,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(12.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "稍后", style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = { openRelease(context, info.releaseUrl) },
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "GitHub Release", style = MiuixTheme.textStyles.button)
            }
        }
    }
}

private fun openRelease(context: Context, url: String) {
    if (url.isBlank()) return
    quietly {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    }
}
