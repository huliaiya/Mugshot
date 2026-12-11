package com.mugshot.app.xposed

import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed 模块入口（务必只勾选「系统」作用域）。
 *
 * 作用：在 system_server 里把 Mugshot 的 GET_USAGE_STATS（op 43）判定为允许，
 * 从而不需要在「设置 → 使用情况访问（健康使用设备）」里手动授权，
 * UsageStatsManager 即可返回完整的使用统计。
 *
 * 安全边界：只对 Mugshot 的包名放行，其他应用不受影响；未安装 LSPosed
 * 或未勾选作用域时本类不会被加载，应用仍走原来的手动授权流程。
 */
class MugshotHook : IXposedHookLoadPackage {

    companion object {
        private const val SYSTEM_PACKAGE = "android"
        private const val OP_GET_USAGE_STATS = 43 // AppOpsManager.OP_GET_USAGE_STATS（AOSP 固定值）
        private const val OPSTR_GET_USAGE_STATS = "android:get_usage_stats"
        private const val OP_NONE = -1             // AppOpsManager.OP_NONE，只用于探针
        private const val MODE_ALLOWED = 0        // AppOpsManager.MODE_ALLOWED
        private const val APP_ID = "com.Mugshot.huli"
        private const val TAG = "[Mugshot]"

        /**
         * 探针返回值基址：App 用「op = -1 + 本包名」调用 checkOperation，
         * 拿到 >= PROBE_BASE 的返回值即证明 Hook 此刻正在 system_server 里生效。
         * 返回值 = PROBE_BASE + Xposed API 版本 * 100 + 挂载项数。
         * 常量直接引用 App 侧定义（const 编译期内联，不会触发类加载），两端不会写岔。
         */
        private const val PROBE_BASE = com.mugshot.app.LspStatus.PROBE_BASE

        /** 字符串形态的探针 op（部分 ROM 的 AppOpsManager 只有字符串重载） */
        private const val PROBE_OP = com.mugshot.app.LspStatus.PROBE_OP

        /** 探针专用包名：系统里不存在，App 用它发探针，Hook 只对它回传状态 */
        private const val PROBE_PKG = com.mugshot.app.LspStatus.PROBE_PKG
    }

    /** 挂载成功的 Hook 项数；探针要读，必须在回调里可见 */
    @Volatile
    private var hookedCount = 0

    /** 框架报告的 Xposed API 版本 */
    @Volatile
    private var apiVersion = 0

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != SYSTEM_PACKAGE) return
        apiVersion = try {
            XposedBridge.getXposedVersion()
        } catch (_: Throwable) {
            0
        }
        // 模块被框架加载即视为"已挂载"，先把状态写进系统属性，App 里可以读到
        publishStatus(0)
        val clazz = findAppOpsService(lpparam.classLoader)
        if (clazz == null) {
            XposedBridge.log("$TAG 未找到 AppOpsService，当前系统版本可能不支持")
            return
        }
        val callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                // 先处理探针：命中就直接改写返回值，不再走下面的权限放行逻辑
                val probe = probeResult(param.args)
                if (probe != null) {
                    param.result = probe
                    return
                }
                if (shouldAllow(param.thisObject, param.args)) {
                    param.result = MODE_ALLOWED
                }
            }
        }
        var hooked = 0
        // checkOperation 覆盖 hasUsageAccess 的查询；noteOperation 覆盖系统内部的 appop 校验；
        // checkOperationRaw / checkOperationUnchecked 是部分 ROM 的内部实现，同样要放行；
        // start/finishOperation 覆盖系统内部「先检查再记录」的路径，同时多两条探针通道
        for (name in arrayOf(
            "checkOperation",
            "checkOperationRaw",
            "checkOperationUnchecked",
            "noteOperation",
            "noteProxyOperation",
            "startOperation",
            "finishOperation",
        )) {
            try {
                XposedBridge.hookAllMethods(clazz, name, callback)
                hooked++
            } catch (t: Throwable) {
                XposedBridge.log("$TAG Hook $name 失败：${t.message}")
            }
        }
        hookedCount = hooked
        publishStatus(hooked)
        XposedBridge.log("$TAG 使用情况权限 Hook 已安装（$hooked 项，作用域=系统）")
    }

    /**
     * 探针应答：只有「本包名 + op = OP_NONE」这种不可能合法的调用才应答，
     * 返回值里带上 Xposed API 版本与挂载项数，App 侧据此判断 Hook 是否真实生效。
     */
    private fun probeResult(args: Array<out Any?>?): Int? {
        if (args == null || args.size < 3) return null
        val pkg = args[2] as? String ?: return null
        val op = args[0]
        // 路径 1：合法 op + 探针专用包名（系统里不存在，不会干扰任何真实权限判定）
        // 路径 2：本包名 + 非法 op（客户端 strOpToOp 后变成 OP_NONE）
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

    /**
     * 把模块状态写进系统属性（persist.* 任何应用都可读），供 App 首页展示
     * "已挂载 / 已生效"、Xposed API 版本与挂载的 Hook 项数。
     * 部分 ROM 的 SELinux 不允许 system_server 写自定义属性，写失败不影响 Hook 本身，
     * App 侧还有探针这条主判定路径。
     */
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

    /** Android 10 起在 com.android.server.appop，更早版本在 com.android.server 下 */
    private fun findAppOpsService(cl: ClassLoader): Class<*>? {
        val names = arrayOf(
            "com.android.server.appop.AppOpsService",
            "com.android.server.AppOpsService",
        )
        for (name in names) {
            try {
                return XposedHelpers.findClass(name, cl)
            } catch (_: Throwable) {
                // 尝试下一个候选
            }
        }
        return null
    }

    /** args = [op: Int 或 String, uid: Int, packageName: String?, ...] */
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
        // 系统内部校验可能不带包名：按 UID 反查
        val ctx = try {
            XposedHelpers.getObjectField(service, "mContext") as? Context
        } catch (_: Throwable) {
            null
        } ?: return false
        return try {
            ctx.packageManager.getPackagesForUid(uid)?.any { isMugshot(it) } == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isMugshot(pkg: String): Boolean = pkg == APP_ID || pkg == "$APP_ID.debug"
}
