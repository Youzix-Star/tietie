package io.github.youzixstar.tietie.ui

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

@Composable
fun TieTieTheme(monet: Boolean = true, content: @Composable () -> Unit) {
    val useMonet = monet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val controller = remember(useMonet) {
        // Android 12+ 且开启 Monet 时跟随系统壁纸取色；否则使用 Miuix 默认的浅/深色配色。
        ThemeController(
            colorSchemeMode = if (useMonet) ColorSchemeMode.MonetSystem else ColorSchemeMode.System,
        )
    }
    MiuixTheme(controller = controller, content = content)
}
