package com.mugshot.app

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * LSPosed 模块状态检测。
 *
 * 判定分层，任一渠道失败都不直接下"未挂载"结论：
 *  1. 探针（最可靠）：Hook 在 AppOpsService 拦截探针专用调用，把 API 版本与挂载项数编码进返回值；
 *     拿到约定返回值即证明 Hook 此刻在 system_server 生效。
 *  2. 本进程注入自检：模块作用域含 Mugshot 自身时，App 进程里会出现 Xposed 桥接类。
 *  3. 系统属性 persist.mugshot.lsp.*（兜底）：必须校验时间戳是本次开机之后写入。
 *  4. 框架管理器 / 落盘文件：区分"没装框架"还是"装了但模块没启用"。
 *
 * 注意：普通应用直接 File.exists() 检查 /data/adb 会被 SELinux / 目录权限挡回 false，
 * 不能据此判定框架不存在；有 Root 时改用 su 复核，无 Root 时把"不可访问"与"不存在"分开记录。
 */
object LspStatus {

    const val PROBE_BASE = 100_000

    /** 探针可区分的状态阶段 */
    enum class Stage {
        /** 未检测到任何框架痕迹 */
        NOT_INSTALLED,
        /** 框架已安装，但 Mugshot 模块未启用 / 未勾选「系统」作用域 */
        MODULE_DISABLED,
        /** 模块已启用，但没有进入 system_server */
        NOT_IN_SERVER,
        /** 模块进入系统进程，但 Hook 没有挂上任何方法 */
        IN_SERVER_HOOK_FAILED,
        /** Hook 已挂载，但使用情况访问仍未生效 */
        HOOK_OPS_NOT_EFFECTIVE,
        /** Hook 正常生效，使用情况访问已放行 */
        HOOK_ACTIVE,
    }

    data class State(
        val stage: Stage,
        val hooked: Boolean,         // 探针命中：Hook 确实在系统进程里生效
        val probePath: String,
        val apiVersion: Int,
        val hooks: Int,
        val propActive: Boolean,
        val propFresh: Boolean,
        val updatedAt: Long,
        val managerName: String,
        val managerVersion: String,
        val frameworkFiles: Boolean,
        val filesAccessible: Boolean, // 框架目录是否可被当前身份读取（false=不可访问，不能当作不存在）
        val selfInjected: Boolean,
        val usageAccess: Boolean,
        val entryActive: Boolean = false,
        val entryFresh: Boolean = false,
        val entryHierarchy: String = "",
    )

    private val MANAGERS = listOf(
        "org.lsposed.manager" to "LSPosed",
        "org.lsposed.lspatch" to "LSPatch",
        "org.meowcat.edxposed.manager" to "EdXposed",
        "de.robv.android.xposed.installer" to "Xposed Installer",
    )

    private val FRAMEWORK_PATHS = listOf(
        "/data/adb/lspd",
        "/data/adb/modules/zygisk_lsposed",
        "/data/adb/modules/lsposed",
        "/data/adb/edxp",
    )

    private const val PROP_ACTIVE = "persist.mugshot.lsp.active"
    private const val PROP_HOOKS = "persist.mugshot.lsp.hooks"
    private const val PROP_VERSION = "persist.mugshot.lsp.version"
    private const val PROP_TIME = "persist.mugshot.lsp.time"

    // 设置主页快捷入口注入状态（由设置进程内的模块写入）
    private const val ENTRY_PROP_ACTIVE = "persist.mugshot.entry.active"
    private const val ENTRY_PROP_TIME = "persist.mugshot.entry.time"
    private const val ENTRY_PROP_HIERARCHY = "persist.mugshot.entry.hierarchy"

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private fun prop(key: String): String = try {
        val clz = Class.forName("android.os.SystemProperties")
        val m = clz.getMethod("get", String::class.java, String::class.java)
        (m.invoke(null, key, "") as? String).orEmpty()
    } catch (_: Throwable) {
        ""
    }

    /** 探针命中时返回 (apiVersion, hooks) 与命中路径；未命中返回 null */
    @Suppress("DEPRECATION")
    private fun probe(ctx: Context): Pair<Pair<Int, Int>, String>? {
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return null
        val uid = Process.myUid()
        val pkg = ctx.packageName
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val calls: List<Pair<String, () -> Int>> = listOf(
            "check/probe-pkg" to {
                if (modern) appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, PROBE_PKG)
                else appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, PROBE_PKG)
            },
            "check/probe-op" to {
                if (modern) appOps.unsafeCheckOpNoThrow(PROBE_OP, uid, pkg)
                else appOps.checkOpNoThrow(PROBE_OP, uid, pkg)
            },
            "note/probe-pkg" to { appOps.noteOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, PROBE_PKG) },
            "note/probe-op" to { appOps.noteOpNoThrow(PROBE_OP, uid, pkg) },
        )
        for ((path, call) in calls) {
            val mode = try { call() } catch (_: Throwable) { continue }
            if (mode < PROBE_BASE || mode >= PROBE_BASE + 100_000) continue
            val v = mode - PROBE_BASE
            return ((v / 100) to (v % 100)) to path
        }
        return null
    }

    private fun selfInjected(): Boolean = try {
        val clz = Class.forName("de.robv.android.xposed.XposedBridge")
        clz.getDeclaredMethod("getXposedVersion").invoke(null)
        true
    } catch (_: Throwable) {
        false
    }

    fun read(ctx: Context): State {
        var name = ""
        var version = ""
        for ((pkg, label) in MANAGERS) {
            try {
                val info = ctx.packageManager.getPackageInfo(pkg, 0)
                name = label
                version = info.versionName ?: ""
                break
            } catch (_: Throwable) {
            }
        }

        val hit = probe(ctx)
        val active = prop(PROP_ACTIVE) == "1"
        val updatedAt = prop(PROP_TIME).toLongOrNull() ?: 0L
        val bootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val fresh = active && updatedAt >= bootAt
        val propHooks = if (fresh) prop(PROP_HOOKS).toIntOrNull() ?: 0 else 0

        val entryActive = prop(ENTRY_PROP_ACTIVE) == "1"
        val entryTime = prop(ENTRY_PROP_TIME).toLongOrNull() ?: 0L
        val entryFresh = entryActive && entryTime >= bootAt
        val entryHierarchy = prop(ENTRY_PROP_HIERARCHY)

        val (frameworkFiles, filesAccessible) = detectFramework(ctx)
        val injected = selfInjected()
        val usageAccess = StatusCollector.hasUsageAccess(ctx)

        val stage = when {
            hit != null && hit.first.second > 0 && usageAccess -> Stage.HOOK_ACTIVE
            hit != null && hit.first.second > 0 -> Stage.HOOK_OPS_NOT_EFFECTIVE
            hit != null -> Stage.IN_SERVER_HOOK_FAILED
            fresh && propHooks > 0 -> Stage.IN_SERVER_HOOK_FAILED
            fresh || injected -> Stage.NOT_IN_SERVER
            name.isNotBlank() || frameworkFiles -> Stage.MODULE_DISABLED
            else -> Stage.NOT_INSTALLED
        }

        return State(
            stage = stage,
            hooked = hit != null,
            probePath = hit?.second ?: "",
            apiVersion = hit?.first?.first ?: if (fresh) prop(PROP_VERSION).toIntOrNull() ?: 0 else 0,
            hooks = hit?.first?.second ?: propHooks,
            propActive = active,
            propFresh = fresh,
            updatedAt = updatedAt,
            managerName = name,
            managerVersion = version,
            frameworkFiles = frameworkFiles,
            filesAccessible = filesAccessible,
            selfInjected = injected,
            usageAccess = usageAccess,
            entryActive = entryActive,
            entryFresh = entryFresh,
            entryHierarchy = entryHierarchy,
        )
    }

    /**
     * 框架落盘文件检测。
     * Root 可用时用 su 复核；无 Root 时 /data/adb 通常不可读，filesAccessible=false，
     * 此时 frameworkFiles=false 只代表"读不到"，不代表框架不存在。
     */
    private fun detectFramework(ctx: Context): Pair<Boolean, Boolean> {
        if (RootHelper.isGranted(ctx)) {
            val any = FRAMEWORK_PATHS.any { RootHelper.pathExists(it) }
            return any to true
        }
        var accessible = false
        var any = false
        for (p in FRAMEWORK_PATHS) {
            try {
                val f = File(p)
                val exists = f.exists()
                accessible = true
                if (exists) any = true
            } catch (_: Throwable) {
                accessible = false
            }
        }
        return any to accessible
    }

    fun describe(s: State): String {
        val manager = when {
            s.managerName.isBlank() && s.frameworkFiles -> "检测到框架文件，未安装管理器"
            s.managerName.isBlank() -> "未安装 LSPosed 管理器"
            s.managerVersion.isBlank() -> "已安装 ${s.managerName}"
            else -> "${s.managerName} ${s.managerVersion}"
        }
        val api = if (s.apiVersion > 0) "，Xposed API ${s.apiVersion}" else ""
        val head = when (s.stage) {
            Stage.HOOK_ACTIVE ->
                "已生效：Hook 正在系统进程中运行，挂载 ${s.hooks} 项$api，使用情况访问已放行"
            Stage.HOOK_OPS_NOT_EFFECTIVE ->
                "Hook 已挂载（${s.hooks} 项$api），但使用情况访问仍未生效，部分 ROM 可能需重启或重新授权"
            Stage.IN_SERVER_HOOK_FAILED ->
                "模块已进入系统进程，但 Hook 未挂上方法（系统版本可能不兼容）$api"
            Stage.NOT_IN_SERVER ->
                "模块已启用，但未进入 system_server；请确认作用域勾选「系统」后重启手机"
            Stage.MODULE_DISABLED ->
                "框架已安装，但本模块未启用：请在 LSPosed 中启用 Mugshot、按需勾选「系统 / 设置」作用域后重启"
            Stage.NOT_INSTALLED ->
                "未检测到 LSPosed 框架；模块需要在「系统 / 设置」作用域中启用"
        }
        val usage = if (s.usageAccess) "已放行" else "需手动授权"
        val stamp = if (s.updatedAt > 0) "，模块写入于 ${timeFmt.format(Date(s.updatedAt))}" else ""
        val via = if (s.probePath.isNotBlank()) "（探针 ${s.probePath}）" else ""
        val caveat = if (!s.filesAccessible && !s.frameworkFiles) "（框架目录当前不可读，不代表未安装）" else ""
        // 设置进程受 SELinux 限制通常写不了系统属性，读不到回执不代表没注入，
        // 这里不判定为「未注入」，避免误导去反复重装模块。
        val entry = if (s.entryFresh) {
            "设置入口：已注入"
        } else {
            "设置入口：未收到设置进程回执（打开系统设置首页查看是否出现）"
        }
        val hierarchy = if (s.entryHierarchy.isNotBlank()) "\n层级：${s.entryHierarchy}" else ""
        return "$head$via\n框架：$manager$caveat\n使用情况访问：$usage$stamp\n$entry$hierarchy"
    }

    const val PROBE_OP = "android:mugshot_probe"
    const val PROBE_PKG = "com.mugshot.lsp.probe"
}
