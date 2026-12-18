package com.mugshot.app.xposed

import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method

/**
 * LSPosed 模块入口：只在 system_server（android / system）挂载一个作用域——
 * 在 AppOpsService 把 Mugshot 的 GET_USAGE_STATS 判定为允许，免去在
 * 「设置 → 使用情况访问」里手动授权。
 *
 * 说明：往设置应用（com.android.settings / com.xiaomi.misettings 等）注入入口的
 * 逻辑已彻底移除，模块不再需要、也不再声明「设置」作用域，设置进程里不会加载本模块。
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

        private const val OP_GET_USAGE_STATS = 43 // AppOpsManager.OP_GET_USAGE_STATS（AOSP 固定值）
        private const val OPSTR_GET_USAGE_STATS = "android:get_usage_stats"
        private const val OP_NONE = -1
        private const val MODE_ALLOWED = 0
        private const val APP_ID = "com.Mugshot.huli"
        private const val TAG = "[Mugshot]"

        private const val PROBE_BASE = com.mugshot.app.LspStatus.PROBE_BASE
        private const val PROBE_OP = com.mugshot.app.LspStatus.PROBE_OP
        private const val PROBE_PKG = com.mugshot.app.LspStatus.PROBE_PKG
    }

    /** 实际找到并挂上的方法数量（探针读取，必须在回调里可见） */
    @Volatile
    private var hookedCount = 0

    @Volatile
    private var apiVersion = 0

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (isSystemServer(lpparam.packageName)) {
            hookSystemAppOps(lpparam)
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
}
