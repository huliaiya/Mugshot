package com.mugshot.app

import android.content.Context
import android.content.pm.PackageManager
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Root 渠道采集（Magisk / KernelSU / APatch / 其他提供 su 的环境）。
 *
 * 与 UsageStats、无障碍、Shizuku 互相独立：Root 不可用时自动降级，不影响现有功能。
 *
 * 安全约束：
 *  - 只执行内置的固定命令（dumpsys / ps），不拼接外部输入；
 *  - 每条命令都有超时，超时强制销毁进程，防止永久阻塞；
 *  - 命令在调用方线程执行（采集本就在后台线程），不在 Root 里起轮询；
 *  - Root 授权由 Root 管理器弹窗完成，本工具不绕过用户授权。
 */
object RootHelper {

    enum class Status {
        /** 尚未检测 */
        UNKNOWN,
        /** 设备没有 su（无 Root） */
        NO_ROOT,
        /** su 存在，但用户在管理器处拒绝授权 */
        DENIED,
        /** Root 授权成功 */
        GRANTED,
        /** su 可执行但命令本身失败 */
        EXEC_FAILED,
        /** Root 管理器暂时不可用（su 起不来） */
        MANAGER_UNAVAILABLE,
    }

    /** Root 状态缓存 TTL：授权状态不会频繁变化，短 TTL 内复用，避免反复弹授权/ fork su */
    private const val STATUS_TTL_MS = 60_000L
    /** 前台焦点/可见应用缓存：su dumpsys 是 fork 进程的重操作，15 秒内的界面刷新直接复用 */
    private const val FG_TTL_MS = 15_000L
    private const val EXEC_TIMEOUT_MS = 8_000L
    private const val DETECT_TIMEOUT_MS = 5_000L

    @Volatile
    private var status: Status = Status.UNKNOWN

    @Volatile
    private var statusAt: Long = 0L

    /** Root 状态快照（供诊断界面展示） */
    data class RootState(
        val status: Status,
        val granted: Boolean,
        val foregroundOk: Boolean,
        val processesOk: Boolean,
    )

    @Volatile
    private var lastForeground: AppStateParser.Focus? = null

    @Volatile
    private var foregroundAt: Long = 0L

    @Volatile
    private var lastProcesses: List<String> = emptyList()

    @Volatile
    private var processesAt: Long = 0L

    /** 重新检测 Root 状态（TTL 内复用）。 */
    fun detect(ctx: Context): Status {
        val now = System.currentTimeMillis()
        if (status != Status.UNKNOWN && now - statusAt < STATUS_TTL_MS) return status
        status = probe()
        statusAt = now
        LogStore.log("root", "Root 检测结果：$status")
        return status
    }

    fun isGranted(ctx: Context): Boolean = detect(ctx) == Status.GRANTED

    /** 授权状态可能刚变化（用户在管理器改了授权），清空缓存下次重检 */
    fun invalidate() {
        status = Status.UNKNOWN
        statusAt = 0L
    }

    /** 实际执行 `su -c <command>`，返回 (退出码, 标准输出)；stderr 并入输出便于定位 */
    private fun exec(command: String, timeoutMs: Long): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder("su", "-c", command)
            pb.redirectErrorStream(false)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroyForcibly()
                return Pair(-1, "timeout after ${timeoutMs}ms")
            }
            val merged = listOf(out.trim(), err.trim()).filter { it.isNotEmpty() }.joinToString("; ")
            Pair(p.exitValue(), merged)
        } catch (e: IOException) {
            // su 起不来：无 su 或管理器不可用，交给 probe 归类
            throw e
        } catch (e: Exception) {
            Pair(-1, e.message ?: "exec failed")
        }
    }

    private fun probe(): Status = try {
        val (code, out) = exec("id", DETECT_TIMEOUT_MS)
        when {
            code == 0 && Regex("""uid=0\(root\)""").containsMatchIn(out) -> Status.GRANTED
            code == 0 -> Status.EXEC_FAILED
            else -> Status.DENIED
        }
    } catch (e: IOException) {
        // 找不到 su：优先判断是不是命令不存在；两类都归为无 Root / 管理器不可用
        val msg = e.message ?: ""
        if (msg.contains("No such file", ignoreCase = true)) Status.NO_ROOT else Status.MANAGER_UNAVAILABLE
    } catch (e: Exception) {
        Status.MANAGER_UNAVAILABLE
    }

    /** 执行固定的 dumpsys / ps 命令；Root 未授权时返回 null */
    private fun run(command: String, timeoutMs: Long = EXEC_TIMEOUT_MS): String? {
        if (!isGranted(MugshotApp.instance)) return null
        return try {
            val (code, out) = exec(command, timeoutMs)
            if (code == 0) out else null
        } catch (_: Exception) {
            null
        }
    }

    /** 焦点 + 可见应用的同一次采样结果 */
    data class FgSnapshot(val focus: AppStateParser.Focus?, val visible: List<String>)

    @Volatile
    private var fgSnap: FgSnapshot? = null

    @Volatile
    private var fgSnapAt = 0L

    /**
     * 前台焦点与屏幕可见应用：共用同两份 dumpsys 输出，只解析一次，15 秒内复用。
     * 之前 foreground / visiblePackages 各自 fork su，单次采集要起 4 个 su 进程，
     * 首页 5 秒刷新时是最大的耗电来源。
     */
    @Synchronized
    fun foregroundWithVisible(ctx: Context): FgSnapshot {
        val now = System.currentTimeMillis()
        fgSnap?.let { if (now - fgSnapAt < FG_TTL_MS) return it }
        if (!isGranted(ctx)) return FgSnapshot(null, emptyList())
        val activities = run("dumpsys activity activities") ?: return FgSnapshot(null, emptyList())
        val windows = run("dumpsys window windows") ?: return FgSnapshot(null, emptyList())
        val focus = AppStateParser.parseFocus(activities, windows).takeIf { !it.isEmpty }
        val visible = AppStateParser.parseVisiblePackages(activities, windows, installedPackages(ctx))
        val snap = FgSnapshot(focus, visible)
        fgSnap = snap
        fgSnapAt = now
        lastForeground = focus
        foregroundAt = now
        return snap
    }

    /** 当前焦点应用（包名 / Activity）；失败返回 null，由上层降级 */
    fun foreground(ctx: Context): AppStateParser.Focus? {
        val cached = lastForeground
        if (cached != null && System.currentTimeMillis() - foregroundAt < FG_TTL_MS) return cached
        return foregroundWithVisible(ctx).focus
    }

    /** 当前屏幕可见应用（分屏 / 小窗 / 自由窗口 / 画中画） */
    fun visiblePackages(ctx: Context): List<String> = foregroundWithVisible(ctx).visible

    /** 当前存活的第三方应用进程（不包含最近任务 / 最近使用记录） */
    fun runningPackages(ctx: Context): List<String> {
        val now = System.currentTimeMillis()
        if (now - processesAt < 60_000L) return lastProcesses
        if (!isGranted(ctx)) return emptyList()

        val processes = run("dumpsys activity processes")
        val ps = run("ps -A")
        lastProcesses = AppStateParser.parseRunningPackages(processes, ps, installedPackages(ctx))
        processesAt = now
        return lastProcesses
    }

    /** Root 下判断路径是否存在；Root 未授权返回 false（调用方需另作权限兜底） */
    fun pathExists(path: String): Boolean {
        if (!isGranted(MugshotApp.instance)) return false
        return try {
            val (code, _) = exec("[ -e '$path' ]", 3_000L)
            code == 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 一键后台保活 + 权限授权（Root 身份，幂等可重复执行）：
     *  - 使用情况访问：appops GET_USAGE_STATS allow
     *  - 后台运行：RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND allow
     *  - 电池/Doze 白名单、待机桶设为 active
     * 返回结果说明；Root 未授权返回提示。
     */
    fun applyBackgroundOptimizations(ctx: Context): String {
        if (!isGranted(ctx)) return "Root 未授权或不可用"
        val pkg = ctx.packageName
        val cmds = listOf(
            "appops set $pkg GET_USAGE_STATS allow",
            "appops set $pkg RUN_IN_BACKGROUND allow",
            "appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "dumpsys deviceidle whitelist +$pkg",
            "cmd deviceidle whitelist +$pkg",
            "am set-standby-bucket $pkg active",
        )
        val failed = mutableListOf<String>()
        for (c in cmds) {
            val (code, out) = exec(c, EXEC_TIMEOUT_MS)
            if (code != 0) failed += "$c => ${out.take(80)}"
        }
        return if (failed.isEmpty()) {
            "Root 后台保活优化已应用（${cmds.size} 项）"
        } else {
            "部分失败（${failed.size}/${cmds.size}）：" + failed.joinToString("；")
        }
    }

    /** 启动 / 开机后兜底：缺使用情况访问时用 Root 补齐；已具备则不重复执行。 */
    fun ensurePermissions(ctx: Context): String {
        if (!isGranted(ctx)) return "Root 未授权"
        if (StatusCollector.hasUsageAccess(ctx)) return "使用情况访问已具备"
        return applyBackgroundOptimizations(ctx)
    }

    /** 诊断快照 */
    fun state(ctx: Context): RootState {
        val granted = isGranted(ctx)
        val fg = if (granted) foreground(ctx) != null else false
        val procs = if (granted) runningPackages(ctx).isNotEmpty() else false
        return RootState(status = detect(ctx), granted = granted, foregroundOk = fg, processesOk = procs)
    }

    /** 已安装第三方应用包名（供解析器剔除系统进程）；拿不到时返回空集合，解析器按类包名兜底 */
    // 包列表变化很慢，缓存 5 分钟即可；GET_META_DATA 会额外解析每个应用的
    // meta-data，这里只需要包名，传 0 能省掉大量跨进程开销
    @Volatile private var installedAt = 0L
    @Volatile private var installedCache: Set<String> = emptySet()

    private fun installedPackages(ctx: Context): Set<String> {
        val now = System.currentTimeMillis()
        if (now - installedAt < 300_000L) return installedCache
        installedCache = try {
            ctx.packageManager.getInstalledApplications(0)
                .map { it.packageName }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
        installedAt = now
        return installedCache
    }
}
