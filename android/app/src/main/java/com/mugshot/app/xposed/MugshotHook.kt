package com.mugshot.app.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method

/**
 * LSPosed 模块入口，按进程分流挂载两类作用域：
 *
 *  1. system_server（android / system）：在 AppOpsService 把 Mugshot 的 GET_USAGE_STATS
 *     判定为允许，免去在「设置 → 使用情况访问」里手动授权。
 *  2. 设置应用（com.xiaomi.misettings / com.android.settings）：在设置主页顶部注入
 *     Mugshot 快捷入口卡片，点击直接拉起 Mugshot。
 *
 * 安全边界：
 *  - 只对 Mugshot 自身包名放行，其他应用不受影响；
 *  - 只改写 int 返回值的权限校验方法，void / 其他返回类型的方法不动返回值；
 *  - 未安装 LSPosed 或未勾选作用域时本类不会被加载。
 */
class MugshotHook : IXposedHookLoadPackage {

    companion object {
        // system_server 在不同框架版本里的包名：旧版 LSPosed 记为 android，
        // LSPosed 2.x 部分版本记为 system。两者都识别为系统进程。
        private const val SYSTEM_PACKAGE_ANDROID = "android"
        private const val SYSTEM_PACKAGE_SYSTEM = "system"

        // 设置应用：小米 / MIUI / 澎湃为 com.xiaomi.misettings，旧版 MIUI 为
        // com.miui.misettings，AOSP 及其他 ROM 为 com.android.settings。
        private val SETTINGS_PACKAGES = setOf(
            "com.xiaomi.misettings",
            "com.miui.misettings",
            "com.android.settings",
        )

        private const val OP_GET_USAGE_STATS = 43 // AppOpsManager.OP_GET_USAGE_STATS（AOSP 固定值）
        private const val OPSTR_GET_USAGE_STATS = "android:get_usage_stats"
        private const val OP_NONE = -1
        private const val MODE_ALLOWED = 0
        private const val APP_ID = "com.Mugshot.huli"
        private const val TAG = "[Mugshot]"

        private const val ENTRY_TAG = "mugshot_entry_card"
        // 入口行默认插到这一行设置项之后；不同 ROM/语言找不到时退到列表顶部。
        private const val ANCHOR_TEXT = "我的设备"
        private const val ENTRY_PROP_ACTIVE = "persist.mugshot.entry.active"
        private const val ENTRY_PROP_TIME = "persist.mugshot.entry.time"
        private const val ENTRY_PROP_HIERARCHY = "persist.mugshot.entry.hierarchy"

        private const val PROBE_BASE = com.mugshot.app.LspStatus.PROBE_BASE
        private const val PROBE_OP = com.mugshot.app.LspStatus.PROBE_OP
        private const val PROBE_PKG = com.mugshot.app.LspStatus.PROBE_PKG
    }

    /** 实际找到并挂上的方法数量（探针读取，必须在回调里可见） */
    @Volatile
    private var hookedCount = 0

    @Volatile
    private var apiVersion = 0

    /** 本次注入时记录的宿主层级（简单类名链），回传到 App 诊断区便于定位 ROM 结构 */
    @Volatile
    private var entryHierarchy = ""

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when {
            isSystemServer(lpparam.packageName) -> hookSystemAppOps(lpparam)
            isSettings(lpparam.packageName) -> hookSettingsEntry(lpparam)
            else -> return
        }
    }

    // ===================== 一、system_server：放行使用情况访问 =====================

    private fun hookSystemAppOps(lpparam: XC_LoadPackage.LoadPackageParam) {
        apiVersion = try {
            XposedBridge.getXposedVersion()
        } catch (_: Throwable) {
            0
        }
        publishStatus(0)

        val clazz = findAppOpsService(lpparam.classLoader)
        if (clazz == null) {
            XposedBridge.log("$TAG 未找到 AppOpsService，当前系统版本可能不支持")
            return
        }

        val callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                // 先处理探针：命中就直接改写返回值
                probeResult(param.args)?.let { param.result = it; return }

                if (!shouldAllow(param.thisObject, param.args)) return
                // 只对 int 返回值的校验方法放行；void / 其他返回类型不改写返回值，避免破坏框架
                val method = param.method as? Method ?: return
                if (method.returnType == Int::class.javaPrimitiveType) {
                    param.result = MODE_ALLOWED
                }
            }
        }

        // check/note 系列是权限校验入口；start/finish 不做放行改写（finish 为 void，
        // start 返回操作令牌），只在探针路径下应答。
        val methodNames = arrayOf(
            "checkOperation",
            "checkOperationRaw",
            "checkOperationUnchecked",
            "noteOperation",
            "noteProxyOperation",
        )
        var actual = 0
        for (name in methodNames) {
            try {
                val hooked = XposedBridge.hookAllMethods(clazz, name, callback)
                // 按实际挂到的 Method 数量计数；方法不存在时 hookAllMethods 不会抛异常
                actual += hooked.size
            } catch (t: Throwable) {
                XposedBridge.log("$TAG Hook $name 失败：${t.message}")
            }
        }
        hookedCount = actual
        publishStatus(actual)
        XposedBridge.log("$TAG 使用情况权限 Hook 已安装（$actual 项，作用域=系统）")
    }

    /** 识别 system_server：兼容旧版 android 与 LSPosed 2.x 的 system 两种包名 */
    private fun isSystemServer(pkg: String?): Boolean =
        pkg == SYSTEM_PACKAGE_ANDROID || pkg == SYSTEM_PACKAGE_SYSTEM

    /** 探针应答：返回 PROBE_BASE + apiVersion*100 + 实际挂载项数 */
    private fun probeResult(args: Array<out Any?>?): Int? {
        if (args == null || args.size < 3) return null
        val pkg = args[2] as? String ?: return null
        val op = args[0]
        val isProbe = when {
            pkg == PROBE_PKG -> true
            !isMugshot(pkg) -> false
            op is Int -> op == OP_NONE
            op is String -> op == PROBE_OP
            else -> false
        }
        if (!isProbe) return null
        return PROBE_BASE + apiVersion.coerceIn(0, 999) * 100 + hookedCount.coerceIn(0, 99)
    }

    private fun publishStatus(hooked: Int) {
        try {
            val sp = XposedHelpers.findClass("android.os.SystemProperties", javaClass.classLoader)
            val set = XposedHelpers.findMethodExact(sp, "set", String::class.java, String::class.java)
            set.invoke(null, "persist.mugshot.lsp.active", "1")
            set.invoke(null, "persist.mugshot.lsp.hooks", hooked.toString())
            set.invoke(null, "persist.mugshot.lsp.version", apiVersion.toString())
            set.invoke(null, "persist.mugshot.lsp.time", System.currentTimeMillis().toString())
        } catch (t: Throwable) {
            XposedBridge.log("$TAG 写入状态属性失败：${t.message}")
        }
    }

    private fun findAppOpsService(cl: ClassLoader): Class<*>? {
        val names = arrayOf(
            "com.android.server.appop.AppOpsService",
            "com.android.server.AppOpsService",
        )
        for (name in names) {
            try {
                return XposedHelpers.findClass(name, cl)
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** args = [op: Int 或 String, uid: Int, packageName: String?, ...]，仅放行 Mugshot 自身 */
    private fun shouldAllow(service: Any?, args: Array<out Any?>?): Boolean {
        if (args == null || args.size < 3) return false
        val op = args[0]
        val isUsageOp = when (op) {
            is Int -> op == OP_GET_USAGE_STATS
            is String -> op == OPSTR_GET_USAGE_STATS
            else -> false
        }
        if (!isUsageOp) return false
        val uid = args[1] as? Int ?: return false
        val pkg = args[2] as? String
        if (pkg != null) return isMugshot(pkg)
        // 系统内部校验可能不带包名：按 UID 反查（Context 字段名在不同版本可能不同）
        val ctx = contextOf(service) ?: return false
        return try {
            ctx.packageManager.getPackagesForUid(uid)?.any { isMugshot(it) } == true
        } catch (_: Throwable) {
            false
        }
    }

    /** 多字段名查找 AppOpsService 持有的 Context，兼容不同系统版本 */
    private fun contextOf(service: Any?): Context? {
        service ?: return null
        for (field in arrayOf("mContext", "context", "mPackageManager")) {
            try {
                val v = XposedHelpers.getObjectField(service, field)
                if (v is Context) return v
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun isMugshot(pkg: String): Boolean =
        pkg == APP_ID || pkg == "$APP_ID.debug" || pkg.startsWith("$APP_ID:")

    // ===================== 二、设置应用：顶部注入快捷入口卡片 =====================

    private fun isSettings(pkg: String?): Boolean = pkg != null && pkg in SETTINGS_PACKAGES

    private fun hookSettingsEntry(lpparam: XC_LoadPackage.LoadPackageParam) {
        val activityClass = try {
            XposedHelpers.findClass("android.app.Activity", lpparam.classLoader)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG 未找到 Activity 类：${t.message}")
            return
        }

        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (!isSettings(activity.packageName)) return
                // 只在任务根 Activity（设置主页）注入，避免二级页面重复出现
                if (!activity.isTaskRoot) return
                val decor = activity.window?.decorView as? ViewGroup ?: return

                // onCreate 时 Fragment 内容可能还没填充完，post 到下一帧再定位挂载，
                // 避免根布局还是空壳时把卡片挂错层级。
                decor.post { attachEntryCard(activity, decor) }
            }
        }

        try {
            XposedBridge.hookAllMethods(activityClass, "onCreate", callback)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Hook 设置 onCreate 失败：${t.message}")
        }
    }

    /**
     * 把入口作为独立卡片插到「我的设备」卡片之后；宿主层级不明时退回卡片内该行之后，
     * 仍找不到锚点则退到内容列表顶部。
     */
    private fun attachEntryCard(activity: Activity, decor: ViewGroup) {
        if (decor.findViewWithTag<View>(ENTRY_TAG) != null) return

        val anchor = findTextView(decor, ANCHOR_TEXT)
        var inserted = false
        entryHierarchy = ""
        if (anchor != null) {
            val row = anchor.parent as? ViewGroup
            val card = row?.parent as? ViewGroup
            val host = card?.parent as? ViewGroup
            val simple = { v: ViewGroup? -> v?.javaClass?.name?.substringAfterLast('.') ?: "?" }
            XposedBridge.log(
                "$TAG 锚点层级 anchor=${simple(anchor as? ViewGroup)} row=${simple(row)} " +
                    "card=${simple(card)} host=${simple(host)}"
            )

            // 优先：回到卡片列表层，把入口作为独立卡片插到「我的设备」所在卡片之后
            if (card != null && host != null && host !== card) {
                val cardIdx = host.indexOfChild(card)
                if (cardIdx >= 0) {
                    try {
                        val entry = buildEntryCard(activity, card.background?.constantState?.newDrawable())
                        host.addView(entry, cardIdx + 1)
                        inserted = true
                        entryHierarchy = "host=${simple(host)}>card=${simple(card)}>row=${simple(row)}"
                        XposedBridge.log("$TAG 入口卡片已插入 host 第 ${cardIdx + 1} 位")
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG 插入 host 失败：${t.message}")
                    }
                }
            }

            // 次选：宿主层级无法识别时，退回卡片内部该行之后
            if (!inserted && row != null && card != null) {
                val idx = card.indexOfChild(row)
                if (idx >= 0) {
                    val entry = buildEntryCard(activity, row.background?.constantState?.newDrawable())
                    card.addView(entry, idx + 1)
                    inserted = true
                    entryHierarchy = "card=${simple(card)}>row=${simple(row)}"
                    XposedBridge.log("$TAG 入口行已插入卡片内第 ${idx + 1} 位")
                }
            }
        }

        // 兜底：锚点缺失时挂到内容宿主顶部
        if (!inserted) {
            val content = decor.findViewById<ViewGroup>(android.R.id.content) ?: decor
            var root: ViewGroup? = null
            for (i in 0 until content.childCount) {
                val c = content.getChildAt(i)
                if (c is ViewGroup) { root = c; break }
            }
            val host = root ?: content
            val entry = buildEntryCard(activity, null)
            if (isLinearLayoutHost(host)) {
                host.addView(entry, 0)
            } else {
                content.addView(entry, content.childCount)
            }
            entryHierarchy = "fallback"
            XposedBridge.log("$TAG 未找到『$ANCHOR_TEXT』锚点，入口退到内容宿主顶部")
        }
        publishEntryStatus()
    }

    /** 递归在视图树里查找文本精确匹配的 TextView。 */
    private fun findTextView(root: View, text: String): TextView? {
        if (root is TextView && root.text?.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findTextView(root.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    /** 可线性排列多个子 View 的宿主：兜底插入时才需要判断。 */
    private fun isLinearLayoutHost(v: ViewGroup): Boolean {
        val name = v.javaClass.name
        return name.contains("LinearLayout") ||
            name.contains("ConstraintLayout") ||
            name.contains("GridLayout") ||
            name.contains("FlexboxLayout")
    }

    /**
     * 构造与系统设置项一致的白色卡片行：左图标 + 标题/副标题 + 右箭头，整行可点。
     * bg 复用量到的锚点行背景，深浅色自动跟随；拿不到时用默认浅灰圆角。
     */
    private fun buildEntryCard(activity: Activity, bg: Drawable?): View {
        val ctx: Context = activity
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = ENTRY_TAG
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = bg ?: GradientDrawable().apply {
                setColor(0xFFFAFAFA.toInt())
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.MarginLayoutParams.MATCH_PARENT,
                ViewGroup.MarginLayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                topMargin = dp(10)
                bottomMargin = dp(2)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { launchMugshot(ctx) }
        }

        // 左：圆角蓝底图标（首字母 M，避免跨进程取自身 APK 资源）
        val icon = TextView(ctx).apply {
            text = "M"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xFF1F6FEB.toInt())
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(14)
            }
        }

        // 中：标题 + 副标题
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(ctx).apply {
            text = "Mugshot"
            setTextColor(0xFF1A1A1A.toInt())
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }
        val desc = TextView(ctx).apply {
            text = "设备状态远程上报"
            setTextColor(0xFF8A8A8A.toInt())
            textSize = 13f
            setPadding(0, dp(3), 0, 0)
        }
        texts.addView(title)
        texts.addView(desc)

        // 右：箭头
        val arrow = TextView(ctx).apply {
            text = "›"
            setTextColor(0xFFB0B0B0.toInt())
            textSize = 22f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(10)
            }
        }

        root.addView(icon)
        root.addView(texts)
        root.addView(arrow)
        return root
    }

    private fun launchMugshot(ctx: Context) {
        val pm = ctx.packageManager
        val intent = listOf(APP_ID, "$APP_ID.debug")
            .firstNotNullOfOrNull { pm.getLaunchIntentForPackage(it) } ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    private fun publishEntryStatus() {
        try {
            val sp = XposedHelpers.findClass("android.os.SystemProperties", javaClass.classLoader)
            val set = XposedHelpers.findMethodExact(sp, "set", String::class.java, String::class.java)
            set.invoke(null, ENTRY_PROP_ACTIVE, "1")
            set.invoke(null, ENTRY_PROP_TIME, System.currentTimeMillis().toString())
            set.invoke(null, ENTRY_PROP_HIERARCHY, entryHierarchy.take(80))
        } catch (_: Throwable) {
            // 设置进程可能受 SELinux 限制写不了 persist 属性，静默忽略
        }
    }
}
