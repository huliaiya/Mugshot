package com.mugshot.app.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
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
 *  2. 设置应用（com.xiaomi.misettings / com.android.settings）：在设置主页
 *     「我的设备」那一行的**下面**插入一整行 Mugshot 入口，点击直接拉起 Mugshot。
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
        // 入口行插到这一行设置项的**下一行**；找不到该行时不注入。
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

    // ===================== 二、设置应用：我的设备行下方注入入口 =====================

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

        // onCreate 只跑一次，而设置主页在从子页面（WLAN、蓝牙…）返回时通常只走
        // onResume、Fragment 内容会重建，之前注入的行会跟着旧视图一起消失。
        // 这里在 onResume 后复查一次：没有就补挂，有就不动（attachEntryCard 自带去重）。
        val resumeCallback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (!isSettings(activity.packageName)) return
                if (!activity.isTaskRoot) return
                val decor = activity.window?.decorView as? ViewGroup ?: return
                if (decor.findViewWithTag<View>(ENTRY_TAG) != null) return
                decor.post { attachEntryCard(activity, decor) }
            }
        }
        try {
            XposedBridge.hookAllMethods(activityClass, "onResume", resumeCallback)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Hook 设置 onResume 失败：${t.message}")
        }
    }

    /**
     * 把入口作为「我的设备」下面的一整行挂上去。
     *
     * 设置页的卡片内部层级各 ROM 差异很大（行内还有文字容器、图标槽），
     * 直接取 anchor.parent 很容易把入口塞进文字容器里变成横排。这里改为：
     *   1. 从锚点向上找「整行」= 父容器垂直排列、且该子项占满父宽的行；
     *   2. 在该行之后插入一整行入口；
     *   3. 等一帧布局，用屏幕纵向区间校验入口是否和锚点落在同一行，
     *      重叠就说明层级选错，移除后向上再回溯一层重试。
     * 锚点还没渲染出来时按帧重试（最多约 4 秒）。
     */
    private fun attachEntryCard(activity: Activity, decor: ViewGroup, attempt: Int = 0) {
        if (decor.findViewWithTag<View>(ENTRY_TAG) != null) return

        val anchor = findTextView(decor, ANCHOR_TEXT)
        if (anchor == null) {
            // 设置主页的 Fragment 内容通常比 onCreate 晚几帧，短暂重试（约 4 秒）
            if (attempt < 10) {
                decor.postDelayed({ attachEntryCard(activity, decor, attempt + 1) }, 400)
                return
            }
            // 找不到锚点就什么都不插：插到列表顶部会压住状态栏，是已被否定的形态
            entryHierarchy = "no-anchor"
            XposedBridge.log("$TAG 未找到『$ANCHOR_TEXT』锚点，放弃注入")
            publishEntryStatus()
            return
        }
        insertAfterRow(activity, decor, anchor)
    }

    /**
     * 在「我的设备」所在行的下面插入一整行入口。
     *
     * 关键点：先解析出「锚点所在的整行」asRow，再只往 asRow 的**垂直父容器**里插，
     * 并且插入下标就是 asRow 的下一个兄弟位。这样物理上不可能插进行内变成横排
     * （之前几次失败都是被塞进了行内的水平容器，把「我的设备」文字挤没了）。
     *
     * 插入后用屏幕坐标校验：入口顶边必须 >= 行底边。不合格就移除换下一个候选，
     * 全部不合格宁可不插，也不退回顶部那种压状态栏的形态。
     */
    private fun insertAfterRow(activity: Activity, decor: ViewGroup, anchor: View) {
        // 向上再抬到「整张卡片」级别：设置页里「我的设备」常常是账号卡片的第二行，
        // 只插到卡片内部就会变成"卡片里多一行"，用户要的是卡片下面新起一整行。
        val row = liftToCardLevel(resolveAnchorRow(anchor, decor), decor)
        val points = buildInsertPoints(row)
        if (points.isEmpty()) {
            entryHierarchy = "no-point@" + row.javaClass.simpleName
            XposedBridge.log("$TAG 行容器 $entryHierarchy 没有可用的垂直父容器，放弃注入")
            publishEntryStatus()
            return
        }
        tryInsertPoint(activity, decor, row, points, 0)
    }

    /**
     * 从锚点文字往上找「整行」：父容器是垂直排列（或列表）的那一层节点。
     * 找不到垂直父时退化为宽度接近整列的最近节点。
     */
    private fun resolveAnchorRow(anchor: View, decor: ViewGroup): View {
        var node: View = anchor
        var wideRow: View? = null
        var guard = 0
        while (guard++ < 6) {
            val parent = node.parent as? ViewGroup ?: break
            if (isVerticalGroup(parent) || isRecyclerLike(parent)) return node
            if (wideRow == null && decor.width > 0 && node.width >= decor.width * 0.7f) {
                wideRow = node
            }
            node = parent
        }
        return wideRow ?: anchor
    }

    /**
     * 把「行」再抬一层到卡片级：当前行的父容器是**少子项**（≤4 个孩子）的垂直容器，
     * 且该容器的父级是垂直列表/RecyclerView 时，说明当前行只是卡片内的一行，
     * 真正该插的位置是整张卡片之后。最多抬两层，避免一路爬到列表根。
     */
    private fun liftToCardLevel(row: View, decor: ViewGroup): View {
        var node = row
        var guard = 0
        while (guard++ < 2) {
            val card = node.parent as? ViewGroup ?: break
            val list = card.parent as? ViewGroup ?: break
            if (!(isVerticalGroup(card) || isRecyclerLike(card))) break
            if (!(isVerticalGroup(list) || isRecyclerLike(list))) break
            // 卡片这一层子项很少（头像行 + 我的设备行…）；列表层子项通常很多
            if (card.childCount > 4) break
            if (list.childCount <= card.childCount) break
            // 只有接近整列宽的大卡片才抬；窄卡片（图标槽、小分块）直接跳过
            if (decor.width > 0 && card.width > 0 && card.width < decor.width * 0.7f) break
            XposedBridge.log("$TAG 入口上抬到卡片级：${card.javaClass.simpleName}（${card.childCount} 个子项）")
            node = card
        }
        return node
    }

    /** 候选插入点：只取「垂直父容器的下一个位置」，以及列表卡片内部的末尾。 */
    private fun buildInsertPoints(row: View): List<Pair<ViewGroup, Int>> {
        val out = ArrayList<Pair<ViewGroup, Int>>(3)
        var node: View = row
        var guard = 0
        while (guard++ < 5) {
            val parent = node.parent as? ViewGroup ?: break
            if (isRecyclerLike(parent)) {
                // RecyclerView 的 item 之间不能随便塞兄弟节点，改为追加到卡片内部
                (node as? ViewGroup)?.let { out += it to it.childCount }
                break
            }
            if (isVerticalGroup(parent)) {
                out += parent to (parent.indexOfChild(node) + 1).coerceIn(0, parent.childCount)
                break
            }
            node = parent
        }
        return out.distinct()
    }

    private fun tryInsertPoint(
        activity: Activity,
        decor: ViewGroup,
        row: View,
        points: List<Pair<ViewGroup, Int>>,
        index: Int,
    ) {
        if (decor.findViewWithTag<View>(ENTRY_TAG) != null) return
        if (index >= points.size) {
            entryHierarchy = "give-up"
            XposedBridge.log("$TAG 所有候选插入点都不合格，放弃注入（不退回顶部）")
            publishEntryStatus()
            return
        }
        val (host, rawIdx) = points[index]
        val at = rawIdx.coerceIn(0, host.childCount)
        val entry = buildEntryRow(activity)
        try {
            host.addView(entry, at, rowParams(host))
        } catch (t: Throwable) {
            XposedBridge.log("$TAG 候选 $index 插入失败：${t.message}")
            tryInsertPoint(activity, decor, row, points, index + 1)
            return
        }
        entryHierarchy = "p$index@${host.javaClass.simpleName}#$at"
        XposedBridge.log("$TAG 尝试候选 $index：$entryHierarchy")
        verifyPlacement(activity, decor, row, points, index, 0, entry)
    }

    /**
     * 落位校验。三态：0=合格，1=还没测量（等下一轮），2=不合格（换候选）。
     * 合格后还会在 600ms 再做一次复查，避免首帧尺寸为 0 时误放行。
     */
    private fun verifyPlacement(
        activity: Activity,
        decor: ViewGroup,
        row: View,
        points: List<Pair<ViewGroup, Int>>,
        index: Int,
        round: Int,
        entry: View,
    ) {
        val action: () -> Unit = {
            val v = decor.findViewWithTag<View>(ENTRY_TAG)
            if (v == null) {
                // 已被移除（例如宿主重建），从头再来
                if (round >= 3) attachEntryCard(activity, decor)
            } else {
                when (judgePlacement(row, v)) {
                    1 -> if (round < 4) {
                        entry.postDelayed(
                            { verifyPlacement(activity, decor, row, points, index, round + 1, entry) },
                            120L,
                        )
                    } else {
                        rejectPoint(activity, decor, row, points, index, "始终未完成布局")
                    }
                    2 -> rejectPoint(activity, decor, row, points, index, "落位不合格")
                    else -> {
                        if (round == 0) {
                            // 首轮合格：再等 600ms 复查一次，确认不是「尺寸还没算对就放行」
                            entry.postDelayed({
                                val again = decor.findViewWithTag<View>(ENTRY_TAG)
                                if (again != null && judgePlacement(row, again) == 2) {
                                    rejectPoint(activity, decor, row, points, index, "复查不合格")
                                } else {
                                    XposedBridge.log("$TAG 入口行落位通过（$entryHierarchy，宽 ${again?.width ?: 0}px）")
                                    publishEntryStatus()
                                }
                            }, 600L)
                        }
                    }
                }
            }
        }
        if (round == 0) afterNextLayout(entry, action) else entry.postDelayed(action, 0L)
    }

    private fun rejectPoint(
        activity: Activity,
        decor: ViewGroup,
        row: View,
        points: List<Pair<ViewGroup, Int>>,
        index: Int,
        why: String,
    ) {
        val v = decor.findViewWithTag<View>(ENTRY_TAG)
        XposedBridge.log("$TAG 候选 $index $why（宽 ${v?.width ?: 0}/${decor.width}），移除并换下一个")
        if (v != null) (v.parent as? ViewGroup)?.removeView(v)
        tryInsertPoint(activity, decor, row, points, index + 1)
    }

    /** 0=合格；1=未完成测量；2=不合格（太窄 / 不在锚点行下方）。 */
    private fun judgePlacement(row: View, entry: View): Int {
        if (entry.height <= 0 || entry.width <= 0) return 1
        if (row.width > 0 && entry.width < row.width * 0.8f) return 2
        if (row.height <= 0) return 0
        val pr = IntArray(2)
        val pe = IntArray(2)
        row.getLocationOnScreen(pr)
        entry.getLocationOnScreen(pe)
        // 入口顶边必须落在锚点行底边之下（2px 容差），才算「下面新起一行」
        return if (pe[1] >= pr[1] + row.height - 2) 0 else 2
    }

    private fun isVerticalGroup(v: ViewGroup): Boolean =
        (v as? LinearLayout)?.orientation == LinearLayout.VERTICAL

    private fun rowParams(host: ViewGroup): ViewGroup.LayoutParams =
        if (host is LinearLayout) {
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        } else {
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

    private fun isRecyclerLike(v: ViewGroup): Boolean =
        v.javaClass.name.contains("RecyclerView")

    /** 等下一次全局布局完成后执行（addView 当帧尺寸还是 0，必须等布局）。 */
    private fun afterNextLayout(v: View, action: () -> Unit) {
        val vto = v.viewTreeObserver
        if (!vto.isAlive) {
            v.post(action)
            return
        }
        vto.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (vto.isAlive) vto.removeOnGlobalLayoutListener(this)
                action()
            }
        })
        v.requestLayout()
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

    /**
     * 构造与系统设置行一致的整行入口：左图标 + 标题/副标题 + 右箭头，整行可点。
     * 不设背景、不加外边距：插在卡片内容里时与「我的设备」那行同缩进，视觉上就是它下面的一行。
     */
    private fun buildEntryRow(activity: Activity): View {
        val ctx: Context = activity
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        // 跟随系统深浅色：入口行没有自带背景，深色模式下必须换成浅色文字，否则看不见
        val night = (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val titleColor = if (night) 0xFFEDEDED.toInt() else 0xFF1A1A1A.toInt()
        val descColor = if (night) 0xFF9A9A9A.toInt() else 0xFF8A8A8A.toInt()
        val arrowColor = if (night) 0xFF7A7A7A.toInt() else 0xFFB0B0B0.toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = ENTRY_TAG
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(56)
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
            setTextColor(titleColor)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }
        // 副标题带上模块自身的版本名 + versionCode：dev 包的 versionName 由 CI 回落成固定值，
        // 只有 versionCode 每次递增，用户一眼就能判断手机上跑的是不是刚装的那个包
        val modInfo = runCatching { ctx.packageManager.getPackageInfo(APP_ID, 0) }.getOrNull()
        val modVer = modInfo?.versionName.orEmpty()
        val modCode = modInfo?.let { info ->
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        } ?: 0L
        val desc = TextView(ctx).apply {
            text = when {
                modVer.isEmpty() -> "设备状态远程上报"
                modCode > 0 -> "设备状态远程上报 · v$modVer($modCode)"
                else -> "设备状态远程上报 · v$modVer"
            }
            setTextColor(descColor)
            textSize = 13f
            setPadding(0, dp(3), 0, 0)
        }
        texts.addView(title)
        texts.addView(desc)

        // 右：箭头
        val arrow = TextView(ctx).apply {
            text = "›"
            setTextColor(arrowColor)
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
