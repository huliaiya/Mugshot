package com.mugshot.app

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * 无障碍兜底：系统统计接口查不到数据时（部分 ROM 权限位显示已放行，但
 * queryEvents / queryUsageStats 仍返回空），用窗口状态变化事件拿到前台应用。
 *
 * 只监听 TYPE_WINDOW_STATE_CHANGED，不读取窗口内容、不做点击等任何操作；
 * 事件只在进程内缓存最近一次前台包名，供 StatusCollector 采集使用。
 */
class UsageAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var lastPackage: String = ""
            private set

        @Volatile
        var lastAt: Long = 0L
            private set

        /** 服务是否已被用户在「设置 → 无障碍」中启用 */
        fun isEnabled(ctx: Context): Boolean {
            val expected = ComponentName(ctx, UsageAccessibilityService::class.java).flattenToString()
            val enabled = try {
                Settings.Secure.getString(
                    ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
            } catch (_: Throwable) {
                return false
            }
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }

        /** 最近一次窗口状态变化对应的包名；超过 timeoutMs 视为过期 */
        fun recentPackage(timeoutMs: Long = 5 * 60_000L): String {
            val pkg = lastPackage
            if (pkg.isBlank()) return ""
            return if (System.currentTimeMillis() - lastAt <= timeoutMs) pkg else ""
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        // 自己的悬浮层/通知窗口不算前台应用
        if (pkg.isEmpty() || pkg == packageName) return
        lastPackage = pkg
        lastAt = System.currentTimeMillis()
    }

    override fun onInterrupt() = Unit
}
