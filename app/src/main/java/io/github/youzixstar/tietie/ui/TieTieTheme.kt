package io.github.youzixstar.tietie.ui

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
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

/**
 * 页面底色：开启 Monet 与深色模式时沿用原底色；
 * 关闭 Monet 的浅色模式下改用浅灰页面，避免白色卡片、底栏与背景融为一体。
 */
internal fun tieTiePageBackground(isDark: Boolean, monet: Boolean): Color {
    val monetActive = monet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    return when {
        isDark -> Color(0xFF0D0D0F)
        monetActive -> Color.White
        else -> Color(0xFFF2F3F5)
    }
}
