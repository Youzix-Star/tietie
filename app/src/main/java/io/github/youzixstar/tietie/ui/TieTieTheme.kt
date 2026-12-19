package io.github.youzixstar.tietie.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

@Composable
fun TieTieTheme(monet: Boolean = true, content: @Composable () -> Unit) {
    val controller = remember(monet) {
        // Monet 开启时跟随系统壁纸取色；关闭时使用 Miuix 默认的浅/深色配色。
        ThemeController(
            colorSchemeMode = if (monet) ColorSchemeMode.MonetSystem else ColorSchemeMode.System,
        )
    }
    MiuixTheme(controller = controller, content = content)
}
