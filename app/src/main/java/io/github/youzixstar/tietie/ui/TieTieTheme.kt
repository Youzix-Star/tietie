package io.github.youzixstar.tietie.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

@Composable
fun TieTieTheme(content: @Composable () -> Unit) {
    val controller = remember {
        // 不指定 keyColor：浅/深色控件配色交给系统动态取色（回退到 Miuix 默认配色），
        // 与纯白/近黑页面背景保持一致，不再带自定义黄绿的米色/橄榄色调。
        ThemeController(colorSchemeMode = ColorSchemeMode.MonetSystem)
    }
    MiuixTheme(controller = controller, content = content)
}
