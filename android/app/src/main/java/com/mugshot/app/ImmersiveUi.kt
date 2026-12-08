package com.mugshot.app

import android.app.Activity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 应用内全屏：隐藏顶部时间/电量状态栏，保留底部手势条/导航栏。
 * 用户从屏幕顶部下滑可临时呼出状态栏，短暂停留后自动隐藏。
 */
object ImmersiveUi {

    fun hideStatusBar(activity: Activity) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }
}
