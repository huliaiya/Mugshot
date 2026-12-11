package com.mugshot.app

import android.annotation.SuppressLint
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyManager

/**
 * 设备状态采集：
 *  - 前台应用：UsageStatsManager 查询最近事件流，取最后一次 ACTIVITY_RESUMED（需"使用情况访问权限"）
 *  - 屏幕状态：PowerManager.isInteractive
 *  - 电池：BatteryManager 容量 + ACTION_BATTERY_CHANGED 粘性广播（充电状态/来源）
 *  - 网络：ConnectivityManager 活动网络能力（Wi-Fi / 移动数据 / 无）
 */
object StatusCollector {

    // 采集缓存：24h 时长 2 分钟、打开次数 30 分钟。UsageStats 是跨进程 DB 查询，
    // 缩短轮询频率可明显减少 CPU 唤醒，同时不影响插件展示的时效。
    private const val USAGE_CACHE_MS = 2 * 60_000L
    private const val COUNT_CACHE_MS = 30 * 60_000L

    data class Snapshot(
        val screenOn: Boolean,
        val foregroundApp: String,
        val foregroundPackage: String,
        val foregroundApps: List<Pair<String, String>>, // 分屏/小窗等同时可见的应用，焦点在前，最多 5 个
        val foregroundActivity: String,                 // 焦点 Activity（package/class），Shizuku 授权或事件流可得
        val backgroundApps: List<Pair<String, String>>, // 最近 30 分钟内用过、当前不在前台的运行中应用，最多 5 个
        val batteryLevel: Int,
        val batteryStatus: String,   // charging | full | discharging | unknown
        val charging: Boolean,
        val chargingSource: String,  // ac | usb | wireless | none
        val batteryTempC: Double,    // 电池温度（摄氏度），-1 表示读不到
        val networkType: String,     // wifi | mobile | none
        val networkDetail: String,
        val deviceModel: String,
        val appVersion: String,
        val usage24h: List<UsageEntry> = emptyList(), // 最近 24 小时各应用前台时长（top 8，30 秒缓存）
        val foregroundSinceMs: Long = 0L,             // 当前前台应用最近一次进入前台的时间戳，0 表示未知
        val screenOn24hMin: Long = 0L,                // 最近 24 小时亮屏时长（分钟）
        val unlockCount24h: Long = 0L,                // 最近 24 小时解锁次数
        val launchCount24h: Long = 0L,                // 最近 24 小时应用打开总次数
    )

    /** 24 小时使用条目：包名、应用名、前台分钟数、打开次数（ACTIVITY_RESUMED 计数）、最后使用时间 */
    data class UsageEntry(
        val pkg: String,
        val app: String,
        val min: Long,
        val count: Long = 0,
        val lastUsedAt: Long = 0L,
    )

    /**
     * 24 小时事件流一次遍历得到的统计（30 分钟缓存）。
     * 事件流可能有上万条，合并成一次查询既省 CPU 也避免多次跨进程读库。
     */
    private data class EventStats(
        val launches: Map<String, Long> = emptyMap(),   // 包名 -> 打开次数（换应用才算一次）
        val lastResumeAt: Map<String, Long> = emptyMap(), // 包名 -> 最后一次进入前台时间
        val screenOnMs: Long = 0L,                        // 亮屏累计时长
        val unlockCount: Long = 0L,                       // 解锁次数
        val lastFgPkg: String = "",                       // 最后一次进入前台的包名
        val lastFgClass: String = "",                     // 对应的 Activity 类名
        val lastFgAt: Long = 0L,                          // 进入前台的时间戳
    )

    /**
     * 采集不到的字段及原因（供日志/界面提示）。空表示所有字段都能采集到。
     *  - 前台应用：未授予“使用情况访问权限”时返回空；或息屏期间事件流可能为空
     *  - 电池：部分设备读不到容量时为 -1
     *  - 网络：无活动网络时为 none
     */
    fun missingFields(ctx: Context, s: Snapshot): List<String> {
        val out = mutableListOf<String>()
        if (s.foregroundApp.isBlank() && s.foregroundPackage.isBlank()) {
            out += if (usageSources(ctx).isEmpty()) "前台应用：未授予「使用情况访问权限」且无 Shizuku，无法读取"
            else if (!s.screenOn) "前台应用：息屏期间事件流为空"
            else "前台应用：最近 5 分钟无前台切换记录"
        }
        if (s.batteryLevel < 0) out += "电池电量：本机读不到容量（部分设备不支持）"
        if (s.batteryStatus == "unknown") out += "充电状态：未知"
        if (s.networkType == "none") out += "网络：当前无活动网络"
        if (s.deviceModel.isBlank()) out += "设备型号：未获取"
        return out
    }

    /** 一行可读的上报摘要 + 缺失字段说明，供日志与界面共用 */
    fun describe(ctx: Context, s: Snapshot = collect(ctx)): String {
        val missing = missingFields(ctx, s)
        val app = if (s.foregroundApps.size >= 2) s.foregroundApps.joinToString(" / ") { it.first }
        else s.foregroundApp
        val temp = if (s.batteryTempC > 0) String.format("%.1f°C", s.batteryTempC) else "-"
        val base = "app=${app.ifBlank { "-" }} 电量=${if (s.batteryLevel >= 0) "${s.batteryLevel}%" else "-"} " +
            "温度=$temp 后台=${s.backgroundApps.size} 屏幕=${if (s.screenOn) "亮" else "灭"} 网络=${s.networkType}"
        return if (missing.isEmpty()) base else "$base | 缺失：${missing.joinToString("；")}"
    }

    /**
     * 采集当前设备状态。
     *
     * 加 @Synchronized：上报线程（WsClient 采集线程）、首页后台采集协程、WorkManager
     * 兜底 Worker 会并发调用，而 usageCache/foreground 等缓存字段是普通字段，
     * 串行化后既避免数据竞争，也避免同一时刻重复做跨进程 UsageStats 查询。
     */
    @Synchronized
    fun collect(ctx: Context): Snapshot {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenOn = pm.isInteractive

        val battery = batteryState(ctx)
        val network = networkState(ctx)
        val fg = foregroundApp(ctx)
        // 分屏/小窗里失焦的那半屏应用在事件流里是 ACTIVITY_PAUSED（未 STOPPED），单应用逻辑取不到；
        // 息屏时不采集（暂停状态会被误判为可见），低版本系统见 visibleApps 内的说明。
        val fgApps = if (screenOn) visibleApps(ctx) else emptyList()
        val bgApps = if (screenOn) {
            collectBackgroundApps(ctx, fg.second, fgApps.map { it.second }.toSet(), System.currentTimeMillis())
        } else {
            emptyList()
        }
        val stats = eventStats(ctx)

        return Snapshot(
            screenOn = screenOn,
            foregroundApp = fg.first,
            foregroundPackage = fg.second,
            foregroundApps = fgApps,
            // 焦点页面：优先用 Shizuku 的 dumpsys window（最准），否则用事件流里最后一次
            // ACTIVITY_RESUMED 自带的类名（API 29+，只需"使用情况访问权限"）
            foregroundActivity = when {
                !screenOn -> ""
                ShizukuHelper.hasPermission() -> ShizukuHelper.windowSnapshot().focusActivity
                stats.lastFgClass.isNotBlank() -> "${stats.lastFgPkg}/${stats.lastFgClass}"
                else -> ""
            },
            backgroundApps = bgApps,
            batteryLevel = battery.level,
            batteryStatus = battery.status,
            charging = battery.status == "charging" || battery.status == "full",
            chargingSource = battery.source,
            batteryTempC = battery.tempC,
            networkType = network.first,
            networkDetail = network.second,
            deviceModel = Build.MODEL ?: "",
            appVersion = appVersion(ctx),
            usage24h = collectUsage24h(ctx, screenOn),
            foregroundSinceMs = stats.lastResumeAt[fg.second] ?: 0L,
            screenOn24hMin = stats.screenOnMs / 60_000L,
            unlockCount24h = stats.unlockCount,
            launchCount24h = stats.launches.values.sum(),
        )
    }

    /**
     * 24 小时事件流一次遍历统计：各应用打开次数、最后进入前台时间、亮屏时长、解锁次数，
     * 以及最后一次进入前台的包名与 Activity 类名。
     * 事件流一次 24 小时窗口可能有上万条，缓存 30 分钟；API 29 以下事件 getter 不可用，返回空统计。
     */
    @SuppressLint("WrongConstant")
    private fun eventStats(ctx: Context): EventStats {
        val now = System.currentTimeMillis()
        if (now - statsCacheAt < COUNT_CACHE_MS) return statsCache
        val fresh = queryEventStats(ctx, now)
        // 只有真正取到数据才更新时间戳：权限未授予 / 查询异常时保留旧缓存并允许下次重试，
        // 否则重启后 Hook 稍晚才生效时，空结果会被钉死 30 分钟。
        if (fresh != null) {
            statsCache = fresh
            statsCacheAt = now
        }
        return statsCache
    }

    /** 返回 null 表示本次没取到（无权限 / 系统不支持 / 查询异常），调用方不得覆盖缓存 */
    @SuppressLint("WrongConstant")
    private fun queryEventStats(ctx: Context, now: Long): EventStats? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val events = queryEvents(ctx, now - 24 * 60 * 60_000L, now) ?: return null

        val launches = HashMap<String, Long>()
        val lastResume = HashMap<String, Long>()
        var screenOnMs = 0L
        var screenOnAt = 0L
        var unlocks = 0L
        var lastFgPkg = ""
        var lastFgClass = ""
        var lastFgAt = 0L
        var lastResumed = ""
        var rawEvents = 0
        val ev = UsageEvents.Event()
        try {
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                rawEvents++
                val type = ev.eventType
                val p = ev.packageName
                if (type == UsageEvents.Event.ACTIVITY_RESUMED) {
                    if (!p.isNullOrBlank()) {
                        lastResume[p] = ev.timeStamp
                        lastFgPkg = p
                        lastFgClass = ev.className ?: ""
                        lastFgAt = ev.timeStamp
                        // 同一应用内切换 Activity 也会产生 RESUMED，只有"换了应用"才算一次打开
                        if (p != lastResumed) {
                            launches[p] = (launches[p] ?: 0L) + 1
                            lastResumed = p
                        }
                    }
                } else if (type == UsageEvents.Event.SCREEN_INTERACTIVE) {
                    if (screenOnAt == 0L) screenOnAt = ev.timeStamp
                } else if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE) {
                    if (screenOnAt > 0L) {
                        screenOnMs += (ev.timeStamp - screenOnAt).coerceAtLeast(0L)
                        screenOnAt = 0L
                    }
                } else if (type == UsageEvents.Event.KEYGUARD_HIDDEN) {
                    unlocks++
                }
            }
        } catch (_: Exception) {
            // 个别 ROM 的事件流会在中途抛异常，返回已统计部分
        }
        // 至今仍亮屏：把最后一段算到当前时刻
        if (screenOnAt > 0L) screenOnMs += (now - screenOnAt).coerceAtLeast(0L)

        // 事件流一条都没读到：权限位也没放行时视为「这次没取到」，不覆盖缓存，
        // 避免重启后 Hook / 授权稍晚生效时空结果被钉死 30 分钟。
        if (launches.isEmpty() && lastResume.isEmpty()) {
            logUsageEmpty(ctx, "事件流 24 小时内没有任何活动事件（原始事件数=$rawEvents）")
            if (!hasUsageAccess(ctx)) return null
        }

        return EventStats(
            launches = launches,
            lastResumeAt = lastResume,
            screenOnMs = screenOnMs,
            unlockCount = unlocks,
            lastFgPkg = lastFgPkg,
            lastFgClass = lastFgClass,
            lastFgAt = lastFgAt,
        )
    }

    private var usageCache: List<UsageEntry> = emptyList()
    private var usageCacheAt = 0L
    private var statsCache = EventStats()
    private var statsCacheAt = 0L

    /**
     * 最近 24 小时各应用前台使用时长（全部有使用时长的应用，按时长倒序）。
     * 用 queryAndAggregateUsageStats 跨区间聚合，比 queryUsageStats 更贴近
     * “连续 24 小时”语义（后者按日切桶，凌晨会只剩当天零点后的数据）。
     * 30 秒缓存：上报间隔最短 2 秒，跨进程查询没必要每次都跑。
     * totalTimeInForeground 在 API 28 以下不可靠（常为 0），低版本直接不采集。
     * 未授予「使用情况访问权限」时返回空列表。
     */
    @SuppressLint("WrongConstant")
    private fun collectUsage24h(ctx: Context, screenOn: Boolean): List<UsageEntry> {
        val now = System.currentTimeMillis()
        if (now - usageCacheAt < USAGE_CACHE_MS) return usageCache
        // 息屏期间前台时长几乎不变，直接复用旧结果（最长 30 分钟），
        // 避免每次息屏上报都跨进程聚合 24 小时使用数据。
        if (!screenOn && usageCache.isNotEmpty() && now - usageCacheAt < 30 * 60_000L) return usageCache
        val fresh = queryUsage24h(ctx, now)
        // 同 eventStats：失败时保留旧缓存并允许下次重试，不把空结果钉死
        if (fresh != null) {
            usageCache = fresh
            usageCacheAt = now
        }
        return usageCache
    }

    /** 返回 null 表示本次没取到（无权限 / 系统不支持 / 查询异常），调用方不得覆盖缓存 */
    @SuppressLint("WrongConstant")
    private fun queryUsage24h(ctx: Context, now: Long): List<UsageEntry>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val usage = try {
            usm.queryAndAggregateUsageStats(now - 24 * 60 * 60_000L, now)
        } catch (_: Throwable) {
            null
        } ?: return null
        // 没有数据且权限位没放行：视为没取到，不覆盖缓存
        if (usage.isEmpty()) {
            logUsageEmpty(ctx, "24 小时使用时长统计为空")
            if (!hasUsageAccess(ctx)) return null
        }
        val stats = eventStats(ctx)
        return usage.values
            .asSequence()
            .filter { it.totalTimeInForeground > 0 }
            .map {
                UsageEntry(
                    it.packageName,
                    appLabel(ctx, it.packageName).ifBlank { it.packageName },
                    it.totalTimeInForeground / 60_000L,
                    stats.launches[it.packageName] ?: 0L,
                    it.lastTimeUsed,
                )
            }
            .filter { it.min > 0 }
            .sortedByDescending { it.min }
            .toList()
    }

    /** 电池：容量、充电状态、充电来源、温度（读不到时 level=-1、tempC=-1） */
    private data class BatteryState(
        val level: Int,
        val status: String,
        val source: String,
        val tempC: Double,
    )

    @Suppress("DEPRECATION")
    private fun batteryState(ctx: Context): BatteryState {
        val intent = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        var level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: -1
        // 部分 ROM 的 CAPACITY 属性会返回 -1，退回电池广播里的 level/scale（绝大多数机型都能读到）
        if (level < 0 && intent != null) {
            val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).takeIf { it > 0 } ?: 100
            if (raw in 0..scale) level = (raw * 100 / scale).coerceIn(0, 100)
        }
        // 广播也读不到时（极少数定制系统），用 Shizuku 的 dumpsys battery 兜底
        if (level < 0) level = ShizukuHelper.batteryLevel()

        var status = "unknown"
        var source = "none"
        var tempC = -1.0
        if (intent != null) {
            // EXTRA_TEMPERATURE 单位是 0.1 摄氏度；部分机型会带电池温度，读不到时为 0
            val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            if (rawTemp > 0) tempC = rawTemp / 10.0
            val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            source = when (plugged) {
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> "none"
            }
            status = when {
                st == BatteryManager.BATTERY_STATUS_FULL -> "full"
                st == BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                st == BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                else -> "unknown"
            }
            if (plugged != 0 && status == "unknown") status = "charging"
        }
        return BatteryState(level, status, source, tempC)
    }

    /** (type, detail) */
    private fun networkState(ctx: Context): Pair<String, String> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return Pair("none", "")
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Pair("wifi", "")
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                Pair("mobile", mobileDetail(tm))
            }
            else -> Pair("none", "")
        }
    }

    @Suppress("DEPRECATION")
    private fun mobileDetail(tm: TelephonyManager?): String {
        if (tm == null) return ""
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                tm.dataNetworkType
            } else {
                tm.networkType
            }
            when (type) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G"
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
                TelephonyManager.NETWORK_TYPE_HSPAP -> "3G"
                TelephonyManager.NETWORK_TYPE_EDGE,
                TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
                else -> ""
            }
        } catch (_: SecurityException) {
            ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 返回 (应用名, 包名)。按可用性依次尝试：事件流最后一次 ACTIVITY_RESUMED →
     * 无障碍窗口事件 → Shizuku dumpsys → 最近使用统计，谁先有结果用谁，都拿不到才返回空串。
     * 事件解析需要 API 29+（Event 的 getter 是 29 才加入的，minSdk 26 的
     * 低版本设备上调用会 NoSuchMethodError），低版本直接走后面的兜底。
     */
    @SuppressLint("WrongConstant")
    fun foregroundApp(ctx: Context): Pair<String, String> {
        val nowTs = System.currentTimeMillis()
        if (nowTs - fgCacheAt < 8_000L) return fgCache
        // 息屏后事件流基本不再产生前台切换：复用半小时内的结果，
        // 避免每次息屏上报都遍历 1 小时事件（CPU 唤醒的主要来源之一）。
        val interactive = (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        if (!interactive && fgCache.second.isNotBlank() && nowTs - fgCacheAt < 30 * 60_000L) return fgCache
        fgCacheAt = nowTs
        val now = System.currentTimeMillis()
        // 依次尝试各条获取方式，谁先给出结果就用谁（而不是先问权限再决定走哪条）：
        //  1. 使用情况事件流里最后一次 ACTIVITY_RESUMED（最准）
        //  2. 无障碍窗口事件（统计接口查不到数据时的兜底，需用户启用无障碍服务）
        //  3. Shizuku 读 dumpsys（只依赖 Shizuku 授权，与使用情况权限无关）
        //  4. 最近使用统计（事件流为空 / 低版本时兜底）
        var pkg = lastResumedPackage(ctx, now)
        if (pkg.isEmpty() && UsageAccessibilityService.isEnabled(ctx)) {
            pkg = UsageAccessibilityService.recentPackage()
        }
        if (pkg.isEmpty() && ShizukuHelper.hasPermission()) {
            pkg = ShizukuHelper.dumpsysForegroundPackage()
        }
        if (pkg.isEmpty()) {
            pkg = topUsagePackage(ctx, now)
        }
        if (pkg.isEmpty()) {
            fgCache = Pair("", "")
            return fgCache
        }
        fgCache = Pair(appLabel(ctx, pkg).ifBlank { pkg }, pkg)
        return fgCache
    }

    private var fgCacheAt = 0L
    private var fgCache = Pair("", "")

    /**
     * 同时可见的应用列表（分屏 / 小窗 / 自由窗口 / 多窗口）。
     *
     * 原理：按包名跟踪事件流里每个应用"最新"的活动状态——
     *  - 最新事件是 ACTIVITY_RESUMED：处于前台（含多窗口双焦点）
     *  - 最新事件是 ACTIVITY_PAUSED：已暂停但仍未被 ACTIVITY_STOPPED，
     *    分屏失焦半屏 / 小窗下的底层应用 / 画中画都属于这种状态，视为可见
     *  - 最新事件是 ACTIVITY_STOPPED / ACTIVITY_DESTROYED：已完全退出屏幕
     *
     * 排序按最后一次 ACTIVITY_RESUMED 的时间倒序（焦点应用在前），最多返回 3 个。
     * 需要 API 29+（事件流里才有 ACTIVITY_STOPPED/DESTROYED，低版本无法区分
     * "暂停但可见"与"已退后台"）；低版本返回空列表，前台应用仍走单应用逻辑。
     * 事件流读不到时仍会用 Shizuku 的任务栈与窗口列表补齐，不直接返回空。
     */
    @SuppressLint("WrongConstant")
    fun visibleApps(ctx: Context): List<Pair<String, String>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val nowTs = System.currentTimeMillis()
        if (nowTs - visibleCacheAt < 20_000L) return visibleCache
        visibleCacheAt = nowTs
        val now = nowTs
        val events = queryEvents(ctx, now - 60 * 60_000L, now)
        val state = HashMap<String, Int>()   // 包名 -> 最新活动事件类型
        val resumeTs = HashMap<String, Long>() // 包名 -> 最后一次 ACTIVITY_RESUMED 时间
        val ev = UsageEvents.Event()
        try {
            while (events != null && events.hasNextEvent()) {
                events.getNextEvent(ev)
                val p = ev.packageName
                if (p.isNullOrBlank()) continue
                val t = ev.eventType
                // 只关心活动生命周期事件，通知/键盘锁等其他事件不影响可见性判定。
                // ACTIVITY_DESTROYED(数值 4) 在公开 SDK 中是 @hide 常量，只能按数值引用；
                // 进程被杀等场景可能只发 DESTROYED 而没有 STOPPED，需要同样视为已离开屏幕
                if (t == UsageEvents.Event.ACTIVITY_RESUMED ||
                    t == UsageEvents.Event.ACTIVITY_PAUSED ||
                    t == UsageEvents.Event.ACTIVITY_STOPPED ||
                    t == 4
                ) {
                    if (t == UsageEvents.Event.ACTIVITY_RESUMED) resumeTs[p] = ev.timeStamp
                    state[p] = t
                }
            }
        } catch (_: Throwable) {
            // 个别 ROM 事件流中途抛异常，保留已读到的部分
        }
        val fromEvents = state.entries
            .filter {
                it.value == UsageEvents.Event.ACTIVITY_RESUMED || it.value == UsageEvents.Event.ACTIVITY_PAUSED
            }
            .sortedByDescending { resumeTs[it.key] ?: 0L }
            .map { it.key }
        // 事件流看不到的悬浮小窗/自由窗口，用 Shizuku 的任务栈与窗口列表补齐（已可见的排前面）
        val pkgs = LinkedHashSet(fromEvents)
        if (ShizukuHelper.hasPermission()) {
            pkgs.addAll(ShizukuHelper.taskPackages().visible)
            pkgs.addAll(ShizukuHelper.windowSnapshot().visible)
        }
        visibleCache = pkgs
            .take(5)
            .map { Pair(appLabel(ctx, it).ifBlank { it }, it) }
        return visibleCache
    }

    private var visibleCacheAt = 0L
    private var visibleCache: List<Pair<String, String>> = emptyList()

    /**
     * 后台应用：最近 30 分钟用过、当前不在前台/可见列表里的应用（按最后使用时间倒序）。
     * 事件流判定"最近用过"，Shizuku 任务栈补充"仍在最近任务里"的条目，两者合并去重。
     * 需要"使用情况访问权限"；没有该权限时只返回任务栈结果（可能为空）。
     */
    private fun collectBackgroundApps(
        ctx: Context,
        foregroundPkg: String,
        visiblePkgs: Set<String>,
        now: Long,
    ): List<Pair<String, String>> {
        if (now - bgCacheAt < 60_000L) return bgCache
        bgCacheAt = now
        val exclude = HashSet(visiblePkgs)
        exclude += foregroundPkg
        val result = LinkedHashSet<String>()
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        // 窗口逐级放宽（30 分钟 → 24 小时）：部分 ROM 短窗口查不到记录但长窗口有
        var stats: List<android.app.usage.UsageStats>? = null
        for (window in longArrayOf(30 * 60_000L, 24 * 60 * 60_000L)) {
            val list = try {
                usm?.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - window, now)
            } catch (_: Throwable) {
                null
            }
            if (!list.isNullOrEmpty()) {
                stats = list
                break
            }
        }
        stats?.asSequence()
            ?.filter { it.lastTimeUsed > 0 || it.totalTimeInForeground > 0 }
            ?.sortedWith(
                compareByDescending<android.app.usage.UsageStats> { it.lastTimeUsed }
                    .thenByDescending { it.totalTimeInForeground }
            )
            ?.take(20)
            ?.forEach { st ->
                val pkg = st.packageName ?: return@forEach
                if (result.size >= 5) return@forEach
                if (pkg in exclude) return@forEach
                result += pkg
            }
        if (ShizukuHelper.hasPermission()) {
            for (p in ShizukuHelper.taskPackages().background) {
                if (result.size >= 5) break
                if (p in exclude) continue
                result += p
            }
        }
        bgCache = result.take(5).map { Pair(appLabel(ctx, it).ifBlank { it }, it) }
        return bgCache
    }

    private var bgCacheAt = 0L
    private var bgCache: List<Pair<String, String>> = emptyList()

    /**
     * 包名 -> 应用名缓存。PM 查询是跨进程调用，每次上报都重复解析同一批包名
     * 既慢也偶发失败（binder 竞态、应用更新/卸载瞬间 NameNotFoundException、
     * 部分 ROM 的包可见性实现不稳）；失败时上层回退用包名展示。
     */
    private val labelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun appLabel(ctx: Context, pkg: String): String = try {
        val label = ctx.packageManager
            .getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0))
            .toString()
            .ifBlank { pkg }
        if (labelCache.size > 200) labelCache.clear() // 简单防膨胀：全清后下次自动重建
        labelCache[pkg] = label
        label
    } catch (_: Exception) {
        // 查询失败时优先用上次成功的名称，避免偶发失败导致展示退化成包名
        labelCache[pkg] ?: ""
    }

    /**
     * 事件流查询：系统不支持 / 没权限抛异常时返回 null（不抛给上层）。
     * 所有事件流读取都走这里，谁能用就用谁，不再先问权限再决定查不查。
     */
    private fun queryEvents(ctx: Context, begin: Long, end: Long): UsageEvents? = try {
        (ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager)
            ?.queryEvents(begin, end)
    } catch (err: Throwable) {
        lastQueryError = "${err.javaClass.simpleName}: ${err.message}"
        null
    }

    /** 事件流里最后一次 ACTIVITY_RESUMED 的包名（API 29+；低版本或无数据返回空串） */
    private fun lastResumedPackage(ctx: Context, now: Long): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        val events = queryEvents(ctx, now - 5 * 60_000L, now) ?: return ""
        var pkg = ""
        val ev = UsageEvents.Event()
        try {
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED && !ev.packageName.isNullOrBlank()) {
                    pkg = ev.packageName
                }
            }
        } catch (_: Throwable) {
            // 个别 ROM 事件流中途抛异常，保留已读到的部分
        }
        return pkg
    }

    /**
     * 统计兜底：取「最近一次被使用」的应用包名。
     * 窗口逐级放宽（5 分钟 → 6 小时 → 24 小时）：部分 ROM 短窗口查不到记录但长窗口有，
     * 宁可给出最近用过的应用，也不要直接显示未知。
     */
    private fun topUsagePackage(ctx: Context, now: Long): String {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return ""
        for (window in longArrayOf(5 * 60_000L, 6 * 60 * 60_000L, 24 * 60 * 60_000L)) {
            val stats = try {
                usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - window, now)
            } catch (_: Throwable) {
                null
            } ?: continue
            var best = ""
            var bestTime = 0L
            var bestFg = 0L
            var bestByFg = ""
            var bestFgOnly = 0L
            for (s in stats) {
                val used = s.lastTimeUsed
                // API 28+ 有前台使用时长；更低版本只能用最近使用时间
                val fg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) s.totalTimeInForeground else used
                if (used > bestTime || (used == bestTime && fg > bestFg)) {
                    bestTime = used
                    bestFg = fg
                    best = s.packageName ?: ""
                }
                // 个别 ROM 不填 lastTimeUsed（恒为 0），只能按前台使用时长挑
                if (fg > bestFgOnly) {
                    bestFgOnly = fg
                    bestByFg = s.packageName ?: ""
                }
            }
            if (best.isNotEmpty() && bestTime > 0L) return best
            if (bestByFg.isNotEmpty() && bestFgOnly > 0L) return bestByFg
        }
        return ""
    }

    /** 权限判定缓存：3 秒内复用，避免每次采集都做一次跨进程查询 */
    private const val USAGE_ACCESS_CACHE_MS = 3_000L

    @Volatile
    private var usageAccessCache = false

    @Volatile
    private var usageAccessAt = 0L

    /** AppOps 里 GET_USAGE_STATS 的当前模式；读不到时返回 MODE_ERRORED */
    private fun usageOpMode(ctx: Context): Int {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                ?: return android.app.AppOpsManager.MODE_ERRORED
            val uid = android.os.Process.myUid()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, uid, ctx.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, uid, ctx.packageName
                )
            }
        } catch (_: Throwable) {
            android.app.AppOpsManager.MODE_ERRORED
        }
    }

    /**
     * 实际查一次使用统计：查得到数据即视为已授权。
     * 未授权时系统返回空集（部分 ROM 直接抛 SecurityException），不会误判成已授权。
     */
    private fun canQueryUsage(ctx: Context): Boolean {
        return try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return false
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - 24 * 60 * 60_000L, now)
            if (events != null && events.hasNextEvent()) return true
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - 24 * 60 * 60_000L, now)
            !stats.isNullOrEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 是否已授予“使用情况访问权限”。
     *
     * AppOps 权限位是权威判定（开机后/统计服务刚被清理时查询会返回空集，用查询结果
     * 反推会把已授权误判成未授权）；但部分 ROM 在已授权时 AppOps 仍返回 MODE_DEFAULT
     * （厂商自有授权通道、appop 落在默认值），只认 MODE_ALLOWED 会把已授权误判成
     * 未授权，导致前台应用字段整体缺失。因此 AppOps 不是 MODE_ALLOWED 时回退到
     * 「实际查一次」，两种判定都通过才算已授权。
     */
    fun hasUsageAccess(ctx: Context): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val since = now - usageAccessAt
        if (since in 0 until USAGE_ACCESS_CACHE_MS) return usageAccessCache
        val granted = usageOpMode(ctx) == android.app.AppOpsManager.MODE_ALLOWED || canQueryUsage(ctx)
        usageAccessCache = granted
        usageAccessAt = now
        return granted
    }

    @Volatile
    private var usageEmptyLoggedAt = 0L

    /** 最近一次统计查询抛出的异常（用于运行日志定位 ROM 侧限制） */
    @Volatile
    private var lastQueryError: String = ""

    /**
     * 查询返回空时记一条运行日志（5 分钟最多一条），便于确认是不是 ROM 侧
     * 「权限已放行但查不到数据」的情况；带上权限位、异常与当前探测到的可用方式。
     */
    private fun logUsageEmpty(ctx: Context, what: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - usageEmptyLoggedAt in 0 until 300_000L) return
        usageEmptyLoggedAt = now
        val err = if (lastQueryError.isBlank()) "" else "；异常=$lastQueryError"
        LogStore.log(
            "usage",
            "查询为空：$what；权限位=${usageOpMode(ctx)}$err；可用获取方式：${describeUsageSources(ctx)}"
        )
    }

    /** 获取应用使用信息的几种方式；采集时谁实际可用就用谁 */
    enum class UsageSource(val label: String) {
        USAGE_EVENTS("使用情况事件流"),
        USAGE_STATS("使用情况时长统计"),
        ACCESSIBILITY("无障碍窗口事件"),
        SHIZUKU_DUMPSYS("Shizuku dumpsys"),
    }

    private const val SOURCES_CACHE_MS = 30_000L

    @Volatile
    private var sourcesCache: List<UsageSource> = emptyList()

    @Volatile
    private var sourcesAt = 0L

    /**
     * 探测当前实际可用的获取方式（30 秒缓存）。
     * 「可用」以能真的读到数据为准：权限位放行、或者实际查询有结果，任一成立即算。
     */
    fun usageSources(ctx: Context): List<UsageSource> {
        val now = android.os.SystemClock.elapsedRealtime()
        val since = now - sourcesAt
        if (since in 0 until SOURCES_CACHE_MS) return sourcesCache
        val opAllowed = usageOpMode(ctx) == android.app.AppOpsManager.MODE_ALLOWED
        val wall = System.currentTimeMillis()
        val out = mutableListOf<UsageSource>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val events = queryEvents(ctx, wall - 24 * 60 * 60_000L, wall)
            if (opAllowed || (events != null && events.hasNextEvent())) out += UsageSource.USAGE_EVENTS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val stats = try {
                (ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager)
                    ?.queryUsageStats(UsageStatsManager.INTERVAL_BEST, wall - 24 * 60 * 60_000L, wall)
            } catch (_: Throwable) {
                null
            }
            if (opAllowed || !stats.isNullOrEmpty()) out += UsageSource.USAGE_STATS
        }
        if (UsageAccessibilityService.isEnabled(ctx)) out += UsageSource.ACCESSIBILITY
        if (ShizukuHelper.hasPermission()) out += UsageSource.SHIZUKU_DUMPSYS
        sourcesCache = out
        sourcesAt = now
        return out
    }

    /** 供界面/日志展示的可用获取方式说明 */
    fun describeUsageSources(ctx: Context): String {
        val sources = usageSources(ctx)
        return if (sources.isEmpty()) "无可用方式" else sources.joinToString("、") { it.label }
    }

    fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }
}
