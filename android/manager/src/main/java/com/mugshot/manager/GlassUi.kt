package com.mugshot.manager

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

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
}
