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
 * 安全边界：只对 Mugshot 的包名/UID 放行，其他应用不受影响；未安装 LSPosed
 * 或未勾选作用域时本类不会被加载，应用仍走原来的手动授权流程。
 */
class MugshotHook : IXposedHookLoadPackage {

    companion object {
        private const val SYSTEM_PACKAGE = "android"
        private const val OP_GET_USAGE_STATS = 43 // AppOpsManager.OP_GET_USAGE_STATS（AOSP 固定值）
        private const val OPSTR_GET_USAGE_STATS = "android:get_usage_stats"
        private const val MODE_ALLOWED = 0        // AppOpsManager.MODE_ALLOWED
        private const val APP_ID = "com.Mugshot.huli"
        private const val TAG = "[Mugshot]"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != SYSTEM_PACKAGE) return
        // 模块被框架加载即视为"已挂载"，先把状态写进系统属性，App 里可以读到
        publishStatus(0)
        val clazz = findAppOpsService(lpparam.classLoader)
        if (clazz == null) {
            XposedBridge.log("$TAG 未找到 AppOpsService，当前系统版本可能不支持")
            return
        }
        val callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (shouldAllow(param.thisObject, param.args)) {
                    param.result = MODE_ALLOWED
                }
            }
        }
        var hooked = 0
        // checkOperation 覆盖 hasUsageAccess 的查询；noteOperation 覆盖系统内部的 appop 校验；
        // checkOperationRaw 是部分 ROM 的内部实现，同样要放行
        for (name in arrayOf("checkOperation", "checkOperationRaw", "noteOperation")) {
            try {
                XposedBridge.hookAllMethods(clazz, name, callback)
                hooked++
            } catch (t: Throwable) {
                XposedBridge.log("$TAG Hook $name 失败：${t.message}")
            }
        }
        publishStatus(hooked)
        XposedBridge.log("$TAG 使用情况权限 Hook 已安装（$hooked 项，作用域=系统）")
    }

    /**
     * 把模块状态写进系统属性（persist.* 任何应用都可读），供 App 首页展示
     * "已挂载 / 已生效"、Xposed API 版本与挂载的 Hook 项数。
     */
    private fun publishStatus(hooked: Int) {
        try {
            val sp = XposedHelpers.findClass("android.os.SystemProperties", javaClass.classLoader)
            val set = XposedHelpers.findMethodExact(sp, "set", String::class.java, String::class.java)
            set.invoke(null, "persist.mugshot.lsp.active", "1")
            set.invoke(null, "persist.mugshot.lsp.hooks", hooked.toString())
            set.invoke(null, "persist.mugshot.lsp.version", XposedBridge.getXposedVersion().toString())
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
