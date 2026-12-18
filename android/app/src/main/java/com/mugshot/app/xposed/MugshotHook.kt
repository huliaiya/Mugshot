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
import android.view.ViewParent
import android.widget.LinearLayout
import android.widget.TextView
import dalvik.system.DexClassLoader
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * LSPosed 模块入口，按进程分流挂载两类作用域：
 *
 *  1. system_server（android / system）：在 AppOpsService 把 Mugshot 的 GET_USAGE_STATS
 *     判定为允许，免去在「设置 → 使用情况访问」里手动授权。
 *  2. 设置应用（com.xiaomi.misettings / com.android.settings）：在设置主页
 *     「我的设备」所在卡片（账号卡片）的**下方**插入一张独立的 Mugshot 入口卡片，
 *     点击直接拉起 Mugshot。
 *     实现方式：只 Hook 设置主页列表 RecyclerView 的 Adapter（getItemCount /
 *     getItemViewType / onCreateViewHolder / onBindViewHolder / getItemId），
 *     在适配器数据里多合成一个条目位；不改动任何 View 树、不碰二级页面，
 *     因此「开发者选项」等子页面不会出现入口。
 *
 * 安全边界：
 *  - 只对 Mugshot 自身包名放行，其他应用不受影响；
 *  - 只改写 int 返回值的权限校验方法，void / 其他返回类型的方法不动返回值；
 *  - 未安装 LSPosed 或未勾选作用域时本类不会被加载。
 */
class MugshotHook : IXposedHookLoadPackage, IXposedHookZygoteInit {

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        modulePath = startupParam.modulePath.orEmpty()
    }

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
        private const val ENTRY_VIEW_TYPE = 0x4D47534F // 自定义 item viewType，避开宿主自带类型
        private const val ENTRY_ITEM_ID = -0x4D47534F
        private const val MAX_ATTACH_ATTEMPTS = 20
        private const val HOLDER_CLASS = "com.mugshot.app.xposed.MugshotEntryHolder"
        private const val ADAPTER_BASE = "androidx.recyclerview.widget.RecyclerView\$Adapter"
        private val ANCHOR_TEXTS = setOf("我的设备", "My device", "My Device", "About device", "About Device")
        private const val ENTRY_PROP_ACTIVE = "persist.mugshot.entry.active"
        private const val ENTRY_PROP_TIME = "persist.mugshot.entry.time"
        private const val ENTRY_PROP_HIERARCHY = "persist.mugshot.entry.hierarchy"

        /** 模块自身 APK 路径（initZygote 注入），用于 DexClassLoader 加载宿主类加载器下的 ViewHolder 壳类 */
        @Volatile
        private var modulePath = ""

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

    // ---- 设置入口（Adapter 注入）状态，全部只在设置进程的 UI 线程读写，@Volatile 防御性标注 ----
    @Volatile
    private var settingsHostCl: ClassLoader? = null

    @Volatile
    private var targetAdapter: WeakReference<Any>? = null

    @Volatile
    private var entryInsertPos = -1

    @Volatile
    private var entryHolderCtor: Constructor<*>? = null

    @Volatile
    private var entryHolderFailed = false

    private val hookedAdapterKeys = HashSet<String>()

    private val ADAPTER_HOOK_NAMES = setOf("getItemCount", "getItemViewType", "onCreateViewHolder", "onBindViewHolder", "getItemId")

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

    // ===================== 二、设置应用：我的设备卡片下方注入独立入口卡片 =====================

    private fun isSettings(pkg: String?): Boolean = pkg != null && pkg in SETTINGS_PACKAGES

    private fun hookSettingsEntry(lpparam: XC_LoadPackage.LoadPackageParam) {
        settingsHostCl = lpparam.classLoader
        val activityClass = try {
            XposedHelpers.findClass("android.app.Activity", lpparam.classLoader)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG 未找到 Activity 类：${t.message}")
            return
        }

        // 只在任务根 Activity（设置主页）注入；从子页面（开发者选项、WLAN…）返回时会走 onResume，
        // 需要复查一次确认入口项还在（列表适配器被替换时会重新挂）。
        // 二级页面如果有自己独立的 Activity / 适配器，根本不会命中这里的目标适配器，因此不会出现入口。
        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (!isSettings(activity.packageName)) return
                if (!activity.isTaskRoot) return
                val decor = activity.window?.decorView as? ViewGroup ?: return
                decor.post { attachEntry(decor, 0) }
            }
        }
        for (name in arrayOf("onCreate", "onResume")) {
            try {
                XposedBridge.hookAllMethods(activityClass, name, callback)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG Hook 设置 Activity#$name 失败：${t.message}")
            }
        }
    }

    /**
     * 定位设置主页的列表：找到「我的设备」文字 → 向上找到承载列表的 RecyclerView →
     * 取该 item 的适配器位置 → 在它后面（pos + 1）合成一个入口条目。
     *
     * 适配器层面注入的好处：
     *  - 入口是一张真正独立的列表卡片（和账号卡片同级、有外边距圆角），不会被塞进行内；
     *  - 只影响这一个适配器实例，子页面不受影响；
     *  - 列表滚动/复用由 RecyclerView 自己管理，不会有视图树错位。
     */
    private fun attachEntry(decor: ViewGroup, attempt: Int) {
        val anchor = findAnchorTextView(decor)
        if (anchor == null) {
            if (attempt < MAX_ATTACH_ATTEMPTS) {
                decor.postDelayed({ attachEntry(decor, attempt + 1) }, 300L)
                return
            }
            entryHierarchy = "no-anchor"
            XposedBridge.log("$TAG 未找到『我的设备』锚点，放弃注入")
            publishEntryStatus()
            return
        }
        val rv = findAncestorRecyclerView(anchor)
        if (rv == null) {
            if (attempt < MAX_ATTACH_ATTEMPTS) {
                decor.postDelayed({ attachEntry(decor, attempt + 1) }, 300L)
                return
            }
            entryHierarchy = "no-rv"
            XposedBridge.log("$TAG 锚点不在 RecyclerView 中，放弃注入（不退回旧的行内插入）")
            publishEntryStatus()
            return
        }
        val child = childOf(rv, anchor)
        val adapter = rvGetAdapter(rv)
        val pos = if (child != null) rvChildAdapterPosition(rv, child) else -1
        if (child == null || adapter == null || pos < 0) {
            if (attempt < MAX_ATTACH_ATTEMPTS) {
                decor.postDelayed({ attachEntry(decor, attempt + 1) }, 300L)
                return
            }
            entryHierarchy = "not-ready"
            publishEntryStatus()
            return
        }
        installAdapterHooks(adapter)
        val insertPos = pos + 1
        val prev = targetAdapter?.get()
        if (prev === adapter) {
            val old = entryInsertPos
            if (old != insertPos && old >= 0) {
                entryInsertPos = insertPos
                try {
                    adapter.javaClass
                        .getMethod("notifyItemMoved", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        .invoke(adapter, old, insertPos)
                } catch (_: Throwable) {
                }
            }
        } else {
            // 顺序很重要：先让 Hook 生效并把目标指针切过去，再通知无效/插入
            entryInsertPos = insertPos
            targetAdapter = WeakReference(adapter)
            val ok = adapterNotifyInserted(adapter, insertPos)
            XposedBridge.log("$TAG 入口卡片已挂到设置列表 ${adapter.javaClass.name} 第 $insertPos 位（notify=${if (ok) "ok" else "fail"}）")
        }
        entryHierarchy = "rv@${rv.javaClass.simpleName}#$insertPos"
        publishEntryStatus()
    }

    private fun findAnchorTextView(root: View): TextView? {
        val hits = ArrayList<TextView>(4)
        collectAnchorTextViews(root, hits)
        var first: TextView? = null
        for (tv in hits) {
            if (first == null) first = tv
            if (findAncestorRecyclerView(tv) != null) return tv
        }
        return first
    }

    private fun collectAnchorTextViews(root: View, out: MutableList<TextView>) {
        if (out.size >= 8) return
        if (root is TextView && root.visibility == View.VISIBLE) {
            val t = root.text?.toString()?.trim()
            if (t != null && t in ANCHOR_TEXTS) out += root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collectAnchorTextViews(root.getChildAt(i), out)
        }
    }

    private fun findAncestorRecyclerView(v: View): ViewGroup? {
        var p: ViewParent? = v.parent
        var guard = 0
        while (p != null && guard++ < 64) {
            if (p is ViewGroup && isRecyclerViewClass(p.javaClass)) return p
            p = p.parent
        }
        return null
    }

    /** 兼容 androidx RecyclerView 与 miuix.recyclerview.widget.RecyclerView（后者的超类链里包含前者） */
    private fun isRecyclerViewClass(c: Class<*>): Boolean {
        var k: Class<*>? = c
        var guard = 0
        while (k != null && guard++ < 16) {
            if (k.name == "androidx.recyclerview.widget.RecyclerView") return true
            k = k.superclass
        }
        return false
    }

    /** 取 RecyclerView 的直接子项（即 itemView 根视图） */
    private fun childOf(rv: ViewGroup, v: View): View? {
        var n: View? = v
        var guard = 0
        while (n != null && guard++ < 64) {
            val p = n.parent
            if (p === rv) return n
            n = p as? View
        }
        return null
    }

    private fun rvGetAdapter(rv: View): Any? = try {
        rv.javaClass.getMethod("getAdapter").invoke(rv)
    } catch (_: Throwable) {
        null
    }

    private fun rvChildAdapterPosition(rv: View, child: View): Int {
        for (name in arrayOf("getChildAdapterPosition", "getChildLayoutPosition")) {
            try {
                val r = rv.javaClass.getMethod(name, View::class.java).invoke(rv, child)
                val p = (r as? Int) ?: -1
                if (p >= 0) return p
            } catch (_: Throwable) {
            }
        }
        return -1
    }

    private fun adapterNotifyInserted(adapter: Any, pos: Int): Boolean = try {
        adapter.javaClass.getMethod("notifyItemInserted", Int::class.javaPrimitiveType).invoke(adapter, pos)
        true
    } catch (t: Throwable) {
        XposedBridge.log("$TAG notifyItemInserted 失败：${t.message}")
        false
    }

    // ---- 适配器方法 Hook ----

    /**
     * 同一个适配器类族上的多个实现（子类 override + super 调用、ListAdapter 中间层…）
     * 可能层层嵌套。重入深度 > 0 说明当前是某次已处理调用的内部 super/委托调用，
     * 入参或返回值已经被外层改写过了，直接放行，避免同一个 position 被减两次 / count 被加两次。
     */
    private val adapterHookDepth: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

    private val adapterHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val self = param.thisObject ?: return
            if (self !== targetAdapter?.get()) return
            val depth: Int = adapterHookDepth.get() ?: 0
            if (depth > 0) {
                adapterHookDepth.set(depth + 1)
                return
            }
            val pos = entryInsertPos
            if (pos < 0) return
            val name = (param.method as? Method)?.name ?: return
            if (name !in ADAPTER_HOOK_NAMES) return
            adapterHookDepth.set(1)
            when (name) {
                "getItemViewType" -> {
                    val p = (param.args.getOrNull(0) as? Int) ?: return
                    if (p == pos) param.result = ENTRY_VIEW_TYPE
                    else if (p > pos) param.args[0] = p - 1
                }
                "onCreateViewHolder" -> {
                    if (param.args.size < 2) return
                    val vt = (param.args[1] as? Int) ?: return
                    if (vt == ENTRY_VIEW_TYPE) {
                        val parent = param.args[0] as? ViewGroup ?: return
                        val holder = createEntryHolder(parent)
                        if (holder != null) {
                            param.result = holder
                        } else {
                            // 壳类创建失败：撤销注入位并跳过宿主原方法（viewType 是本模块私有的，宿主不认识）
                            entryInsertPos = -1
                            param.result = null
                        }
                    }
                }
                "onBindViewHolder" -> {
                    // 只 Hook 带 payloads 的 3 参版本：RecyclerView.bindViewHolder 一定走它，
                    // 默认实现再转发 2 参 onBindViewHolder（2 参不 Hook，避免同一个 position 被减两次）。
                    if (param.args.size != 3) return
                    val p = (param.args.getOrNull(1) as? Int) ?: return
                    if (p == pos) param.result = null // 跳过宿主原有绑定（否则会把我们的视图当它自己的 item 改掉）
                    else if (p > pos) param.args[1] = p - 1
                }
                "getItemId" -> {
                    val p = (param.args.getOrNull(0) as? Int) ?: return
                    if (p == pos) param.result = ENTRY_ITEM_ID
                    else if (p > pos) param.args[0] = p - 1
                }
            }
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            val self = param.thisObject ?: return
            if (self !== targetAdapter?.get()) return
            val depth: Int = adapterHookDepth.get() ?: 0
            if (depth <= 0) return
            val d = depth - 1
            adapterHookDepth.set(d)
            if (d != 0) return
            if ((param.method as? Method)?.name != "getItemCount") return
            if (param.throwable != null || entryInsertPos < 0) return
            val base = (param.result as? Int) ?: return
            param.result = base + 1
        }
    }

    /** 对目标适配器类族声明的方法挂 Hook（含 androidx RecyclerView.Adapter 基类与中间基类） */
    private fun installAdapterHooks(adapter: Any) {
        var c: Class<*>? = adapter.javaClass
        var guard = 0
        while (c != null && c != Any::class.java && guard++ < 24) {
            val methods = try {
                c!!.declaredMethods
            } catch (_: Throwable) {
                emptyArray<Method>()
            }
            for (m in methods) {
                if (m.name !in ADAPTER_HOOK_NAMES) continue
                if (m.isSynthetic || m.isBridge) continue
                // 2 参 onBindViewHolder 不挂（由 3 参版本统一改写，见 adapterHook）
                if (m.name == "onBindViewHolder" && m.parameterTypes.size != 3) continue
                val mod = m.modifiers
                if (Modifier.isAbstract(mod) || Modifier.isStatic(mod)) continue
                val key = "${c!!.name}#${m.name}(${m.parameterTypes.joinToString(",") { it.name }})"
                val fresh = synchronized(hookedAdapterKeys) {
                    if (hookedAdapterKeys.contains(key)) false else {
                        hookedAdapterKeys.add(key)
                        true
                    }
                }
                if (!fresh) continue
                try {
                    XposedBridge.hookMethod(m, adapterHook)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG Hook 适配器方法 $key 失败：${t.message}")
                }
            }
            if (c != null && c.name == ADAPTER_BASE) break
            c = c?.superclass
        }
    }

    // ---- 入口 ViewHolder 壳：必须由「父加载器 = 设置进程宿主加载器」的独立 DexClassLoader 加载 ----
    // 模块类加载器看不到设置 APK 里的 androidx.recyclerview，直接继承会拿到另一个类对象，
    // 返回给适配器时会 ClassCastException。壳类编译在模块 APK 内（compileOnly recyclerview），
    // 运行时从模块 APK 用 DexClassLoader 重新加载，父类就解析为宿主自己的 ViewHolder。

    private fun createEntryHolder(parent: ViewGroup): Any? {
        val ctor = entryHolderCtor ?: loadEntryHolderCtor(parent.context) ?: return null
        return try {
            ctor.newInstance(buildEntryCard(parent.context))
        } catch (t: Throwable) {
            XposedBridge.log("$TAG 创建入口 ViewHolder 失败：${t.message}")
            null
        }
    }

    private fun loadEntryHolderCtor(ctx: Context): Constructor<*>? {
        if (entryHolderFailed) return null
        synchronized(this) {
            if (entryHolderCtor != null) return entryHolderCtor
            if (entryHolderFailed) return null
            val host = settingsHostCl
            val path = resolveModuleApk(ctx)
            if (host == null || path.isNullOrBlank()) {
                entryHolderFailed = true
                XposedBridge.log("$TAG 无法定位模块 APK 或宿主加载器，入口注入失败")
                return null
            }
            val ctor = try {
                val cl = DexClassLoader(path, ctx.codeCacheDir?.absolutePath, null, host)
                cl.loadClass(HOLDER_CLASS).getConstructor(View::class.java)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG 加载 $HOLDER_CLASS 失败：${t.message}")
                entryHolderFailed = true
                return null
            }
            entryHolderCtor = ctor
            return ctor
        }
    }

    private fun resolveModuleApk(ctx: Context): String? {
        if (modulePath.isNotBlank()) return modulePath
        try {
            val loc = MugshotHook::class.java.protectionDomain?.codeSource?.location?.path
            if (!loc.isNullOrBlank()) return loc
        } catch (_: Throwable) {
        }
        for (pkg in listOf(APP_ID, "$APP_ID.debug")) {
            try {
                val info = ctx.packageManager.getApplicationInfo(pkg, 0)
                if (info.sourceDir.isNotBlank()) return info.sourceDir
            } catch (_: Throwable) {
            }
        }
        return null
    }

    // ---- 入口卡片视图（独立卡片：圆角背景 + 图标 + 标题/副标题 + 箭头） ----

    private fun buildEntryCard(ctx: Context): View {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val night = (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val cardColor = if (night) 0xFF242424.toInt() else 0xFFFFFFFF.toInt()
        val titleColor = if (night) 0xFFEDEDED.toInt() else 0xFF1A1A1A.toInt()
        val descColor = if (night) 0xFF9A9A9A.toInt() else 0xFF8A8A8A.toInt()
        val arrowColor = if (night) 0xFF7A7A7A.toInt() else 0xFFB0B0B0.toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = ENTRY_TAG
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(64)
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(18).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { launchMugshot(ctx) }
        }
        // 卡片外边距需要宿主类加载器下的 RecyclerView.LayoutParams（MarginLayoutParams 子类）
        recyclerLayoutParams(ctx, dp(10), dp(6), dp(10), dp(6))?.let { root.layoutParams = it }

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
        val modInfo = listOf(APP_ID, "$APP_ID.debug")
            .firstNotNullOfOrNull { runCatching { ctx.packageManager.getPackageInfo(it, 0) }.getOrNull() }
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

    /** 构造宿主类加载器里的 RecyclerView.LayoutParams（带外边距）；失败返回 null 时交给 RecyclerView 默认参数 */
    private fun recyclerLayoutParams(ctx: Context, l: Int, t: Int, r: Int, b: Int): ViewGroup.LayoutParams? {
        val host = settingsHostCl ?: return null
        return try {
            val lpCls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView\$LayoutParams", host)
            val ctor = lpCls.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val lp = ctor.newInstance(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            try {
                lpCls.getMethod(
                    "setMargins",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(lp, l, t, r, b)
            } catch (_: Throwable) {
            }
            lp as? ViewGroup.LayoutParams
        } catch (_: Throwable) {
            null
        }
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
