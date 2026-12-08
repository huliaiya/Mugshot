package com.mugshot.app

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

/**
 * 毛玻璃外观辅助。
 *
 * 背景层本身是渐变 + 柔光斑（bg_glass_backdrop），半透明卡片叠在上面就是磨砂质感。
 * API 31+ 再对背景层做一次实时模糊，让光斑更柔和、边缘更"糊"，接近原生毛玻璃；
 * 低版本不做处理，靠半透明卡片降级，观感一致且没有性能负担。
 */
object GlassUi {

    /** 对背景层做模糊（仅 API 31+）。漏传/找不到 backdrop 时安全跳过。 */
    fun applyBackdropBlur(backdrop: View?) {
        if (backdrop == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        blur(backdrop)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun blur(view: View) {
        // 半径适中即可：只是把静态渐变糊开，过大反而看不出层次且更吃 GPU
        view.setRenderEffect(
            RenderEffect.createBlurEffect(28f, 28f, Shader.TileMode.MIRROR),
        )
    }
}
