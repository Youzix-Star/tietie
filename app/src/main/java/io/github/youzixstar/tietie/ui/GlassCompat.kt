package io.github.youzixstar.tietie.ui

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

/**
 * OS4 玻璃材质依赖 Android 13 (API 33) 的 RuntimeShader。
 * 旧系统或运行时不支持时返回 null，玻璃组件会退回纯色表面，背景采样层也不创建。
 */
val isGlassSupported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isRuntimeShaderSupported()

@Composable
fun rememberTieTieBackdrop(): LayerBackdrop? =
    if (isGlassSupported) rememberLayerBackdrop() else null

fun Modifier.layerBackdropIfAvailable(backdrop: LayerBackdrop?): Modifier =
    if (backdrop != null) layerBackdrop(backdrop) else this
