package com.mugshot.manager

import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 毛玻璃外观辅助（与上报端一致）。
 *
 * 背景层是渐变 + 柔光斑（bg_glass_backdrop），半透明卡片叠在上面即呈磨砂质感。
 * API 31+ 再对背景层做一次实时模糊，让光斑更柔和；低版本靠半透明卡片降级。
 */
object GlassUi {

    /** 对背景层做模糊（仅 API 31+）。漏传/找不到 backdrop 时安全跳过。 */
    fun applyBackdropBlur(backdrop: View?) {
        if (backdrop == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        blur(backdrop)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun blur(view: View) {
        view.setRenderEffect(
            RenderEffect.createBlurEffect(28f, 28f, Shader.TileMode.MIRROR),
        )
    }

    /**
     * 窗口铺满全屏：状态栏与导航栏透明，内容自己按 inset 避让。
     * targetSdk 35 起系统强制 edge-to-edge，不处理的话内容会直接压在状态栏和手势条下面。
     */
    fun applyEdgeToEdge(window: Window) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    /**
     * 内容避开系统栏：content 顶部与左右按 inset 内缩；
     * bottomBar（底部导航）不整体上移，而是把 inset 加成它自己的下内边距，
     * 这样它的背景能一直铺到屏幕底边，不会和系统手势条叠成"上下两层"。
     */
    fun applyContentInsets(content: View, bottomBar: View? = null) {
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.setPadding(bars.left, bars.top, bars.right, 0)
            bottomBar?.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(content)
    }
}
