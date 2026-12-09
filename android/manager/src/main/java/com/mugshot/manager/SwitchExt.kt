package com.mugshot.manager

import android.animation.ValueAnimator
import android.widget.CompoundButton
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 程序化设置开关状态且不播放滑块动画。
 *
 * Switch / SwitchCompat 在视图已布局时对 setChecked 会播放滑块动画，
 * 异步数据到达或页面切换时就会看到"先关后开"的闪烁。
 * 这里在设置后取消动画并把滑块直接跳到目标位置；反射失败时保留默认动画，不影响功能。
 */
fun CompoundButton.setCheckedInstant(checked: Boolean) {
    if (isChecked == checked) return
    isChecked = checked
    if (!isLaidOut) return // 未布局时本来就没有动画
    try {
        cancelPositionAnimator(this)
        val setter = findFloatMethod(this.javaClass, "setThumbPosition")
            ?: findFloatMethod(this.javaClass, "setThumbPos")
        setter?.invoke(this, if (checked) 1f else 0f)
    } catch (_: Throwable) {
        // 保留默认动画
    }
    invalidate()
}

private fun cancelPositionAnimator(view: CompoundButton) {
    var cls: Class<*>? = view.javaClass
    while (cls != null) {
        val field: Field? = try {
            cls.getDeclaredField("mPositionAnimator")
        } catch (_: NoSuchFieldException) {
            null
        }
        if (field != null) {
            field.isAccessible = true
            (field.get(view) as? ValueAnimator)?.cancel()
            return
        }
        cls = cls.superclass
    }
}

private fun findFloatMethod(start: Class<*>, name: String): Method? {
    var cls: Class<*>? = start
    while (cls != null) {
        try {
            val m = cls.getDeclaredMethod(name, Float::class.javaPrimitiveType)
            m.isAccessible = true
            return m
        } catch (_: NoSuchMethodException) {
            cls = cls.superclass
        }
    }
    return null
}
