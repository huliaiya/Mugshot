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
 * LSPosed 模块状态。
 *
 * 判定分层，从可靠到兜底：
 *  1. 探针（最可靠）：Hook 会在 AppOpsService 里拦截「探针专用包名」或「本包名 + 非法 op」
 *     这种不可能合法的调用，并把 Xposed API 版本与挂载项数编码进返回值。App 主动发探针调用，
 *     拿到约定返回值就说明 Hook 此刻真的在 system_server 里生效，不受属性写入权限、
 *     重启后残留旧值等影响。不同 ROM 走到的 AppOpsService 方法不一样（check / note），
 *     因此 check 与 note 两条 IPC 路径都发一次探针。
 *  2. 本进程注入自检：模块若把 Mugshot 自身也加入作用域，App 进程里会出现 Xposed 桥接类，
 *     这是不依赖探针与属性的独立信号。
 *  3. 系统属性 persist.mugshot.lsp.*（兜底）：模块被框架加载时写入；写入可能因 SELinux
 *     被拒，所以只作辅助，并且必须校验时间戳是「本次开机之后」写的，否则重启后
 *     会一直显示上次开机留下的"已挂载"。
 *  4. 框架管理器识别：只用来区分"没装框架"还是"装了但没勾作用域"。
 */
object LspStatus {

    /** 探针返回值基址：checkOperation 返回 >= 该值的 int 即表示 Hook 生效 */
    const val PROBE_BASE = 100_000

    data class State(
        val hooked: Boolean,        // 探针命中：Hook 确实在系统进程里生效
        val probePath: String,      // 命中的探针路径（未命中为空）
        val apiVersion: Int,        // 探针上报的 Xposed API 版本（未命中时取属性值）
        val hooks: Int,             // 成功挂载的 Hook 项数
        val propActive: Boolean,    // 属性里记着"已加载"
        val propFresh: Boolean,     // 属性是本次开机之后写的
        val updatedAt: Long,        // 属性写入时间（毫秒）
        val managerName: String,    // 识别到的框架管理器名称，空表示没装
        val managerVersion: String, // 管理器版本号
        val frameworkFiles: Boolean,// 设备上存在 LSPosed/EdXposed 的框架文件
        val selfInjected: Boolean,  // 本进程被 Xposed 注入（模块作用域含 Mugshot 自身）
        val usageAccess: Boolean,   // 使用情况访问当前是否已放行
    )

    private val MANAGERS = listOf(
        "org.lsposed.manager" to "LSPosed",
        "org.meowcat.edxposed.manager" to "EdXposed",
        "de.robv.android.xposed.installer" to "Xposed Installer",
    )

    /** 框架落盘路径：只做存在性探测，读不到（权限不足）时按不存在处理 */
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

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    /** 读系统属性（隐藏 API，用反射；读不到时返回空串）。 */
    private fun prop(key: String): String = try {
        val clz = Class.forName("android.os.SystemProperties")
        val m = clz.getMethod("get", String::class.java, String::class.java)
        (m.invoke(null, key, "") as? String).orEmpty()
    } catch (_: Throwable) {
        ""
    }

    /**
     * 向 AppOpsService 发探针调用，命中 Hook 时返回 PROBE_BASE + apiVersion * 100 + hooks。
     *
     * 每个 (op, 包名, IPC 方法) 组合都试一遍（不同 ROM 的 AppOpsManager 重载与
     * AppOpsService 入口不一样，哪条能走到被 Hook 的方法就用哪条）：
     *  - op 用合法的 GET_USAGE_STATS + 探针专用包名 PROBE_PKG：这个包名永远不存在，
     *    不会干扰任何真实权限判定，客户端也不会拦。
     *  - op 用非法字符串 PROBE_OP + 本包名：客户端经 strOpToOp 转成 OP_NONE(-1) 后照常走 IPC。
     * 没有 Hook 时系统返回 MODE_IGNORED 之类的小整数（或抛异常），不会落到 PROBE_BASE 之上。
     */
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
            val mode = try {
                call()
            } catch (_: Throwable) {
                continue
            }
            if (mode < PROBE_BASE || mode >= PROBE_BASE + 100_000) continue
            val v = mode - PROBE_BASE
            return ((v / 100) to (v % 100)) to path
        }
        return null
    }

    /** 本进程是否被 Xposed 注入（模块作用域包含 Mugshot 自身时成立） */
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
                // 没装这个管理器，继续试下一个
            }
        }
        val hit = probe(ctx)
        val active = prop(PROP_ACTIVE) == "1"
        val updatedAt = prop(PROP_TIME).toLongOrNull() ?: 0L
        // persist.* 会跨重启保留：只有"本次开机之后"写的时间戳才算数
        val bootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val fresh = active && updatedAt >= bootAt
        return State(
            hooked = hit != null,
            probePath = hit?.second ?: "",
            apiVersion = hit?.first?.first ?: if (fresh) prop(PROP_VERSION).toIntOrNull() ?: 0 else 0,
            hooks = hit?.first?.second ?: if (fresh) prop(PROP_HOOKS).toIntOrNull() ?: 0 else 0,
            propActive = active,
            propFresh = fresh,
            updatedAt = updatedAt,
            managerName = name,
            managerVersion = version,
            frameworkFiles = FRAMEWORK_PATHS.any { try { File(it).exists() } catch (_: Throwable) { false } },
            selfInjected = selfInjected(),
            usageAccess = StatusCollector.hasUsageAccess(ctx),
        )
    }

    /** 状态文案：优先按探针结果判定，避免被重启残留的旧属性误导。 */
    fun describe(s: State): String {
        val manager = when {
            s.managerName.isBlank() && s.frameworkFiles -> "检测到框架文件，未安装管理器"
            s.managerName.isBlank() -> "未安装 LSPosed 管理器"
            s.managerVersion.isBlank() -> "已安装 ${s.managerName}"
            else -> "${s.managerName} ${s.managerVersion}"
        }
        val api = if (s.apiVersion > 0) "，Xposed API ${s.apiVersion}" else ""
        val head = when {
            s.hooked && s.hooks > 0 ->
                "已生效：Hook 正在系统进程中运行，挂载 ${s.hooks} 项$api"
            s.hooked ->
                "已挂载但未生效：Hook 已被系统进程加载，但没有挂上任何方法$api"
            s.selfInjected ->
                "已挂载：检测到 Xposed 注入本应用，但系统进程探针未命中（Hook 可能未生效或已被回收）"
            s.propFresh && s.hooks > 0 ->
                "已加载：模块本次开机已加载（挂载 ${s.hooks} 项$api），探针未命中，Hook 可能已被系统回收"
            s.propFresh ->
                "已挂载但未生效：模块本次开机已加载，没有挂上 Hook（系统版本可能不兼容）$api"
            s.propActive ->
                "未挂载：只有上次开机留下的旧记录，本次开机模块没有被框架加载"
            s.managerName.isNotBlank() || s.frameworkFiles ->
                "未检测到 Hook：框架已安装，但系统进程里没有本模块的 Hook；" +
                    "请确认模块已启用、作用域勾选「系统」，改完重启手机后再看"
            else ->
                "未挂载：模块未在「系统」作用域中启用"
        }
        val usage = if (s.usageAccess) "已放行" else "需手动授权"
        val stamp = if (s.updatedAt > 0) "，模块写入于 ${timeFmt.format(Date(s.updatedAt))}" else ""
        val via = if (s.probePath.isNotBlank()) "（探针 ${s.probePath}）" else ""
        return "$head$via\n框架：$manager\n使用情况访问：$usage$stamp"
    }

    /** 字符串形态的非法 op：部分 ROM 的 AppOpsManager 只有字符串重载 */
    const val PROBE_OP = "android:mugshot_probe"

    /** 探针专用包名：系统里永远不存在，Hook 只对这个包名回传状态，不干扰任何真实判定 */
    const val PROBE_PKG = "com.mugshot.lsp.probe"
}
