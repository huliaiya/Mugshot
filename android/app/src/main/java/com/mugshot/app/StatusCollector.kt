package com.mugshot.app

import android.annotation.SuppressLint
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyManager

/**
 * 设备状态采集。
 *
 * 采集渠道按优先级互相独立、自动降级、互为补充：
 *  1. Root（dumpsys activity / window / processes、ps）
 *  2. Shizuku（shell 身份 dumpsys）
 *  3. 无障碍窗口事件
 *  4. UsageEvents 生命周期事件（短时窗口，避免陈旧事件冒充当前前台）
 *  5. UsageStats 最近使用统计（历史兜底）
 *
 * 权限位是否具备与数据源是否真的取到数据是两件事：诊断信息里分别展示，
 * 不允许 AppOps 放行就把一条实际返回空的数据源标记为可用。
 */
object StatusCollector {

    // 采集缓存：24h 时长 8 分钟、打开次数 30 分钟。UsageStats 是跨进程 DB 查询，
    // 缩短轮询频率可明显减少 CPU 唤醒，同时不影响插件展示的时效（24h 口径本身变化很慢）。
    private const val USAGE_CACHE_MS = 8 * 60_000L
    private const val COUNT_CACHE_MS = 30 * 60_000L

    /** usage_24h 上报条数上限：按前台时长降序取前 N，避免重度用户带出上百个应用撑大上报体 */
    private const val USAGE_REPORT_LIMIT = 30

    /** 前台事件流有效窗口：超过这个时长的 RESUMED 视为陈旧，不再当作当前前台 */
    private const val FRESH_EVENT_WINDOW_MS = 90_000L

    data class Snapshot(
        val screenOn: Boolean,
        val foregroundApp: String,
        val foregroundPackage: String,
        val foregroundApps: List<Pair<String, String>>, // 分屏/小窗等同时可见的应用，焦点在前，最多 5 个
        val foregroundActivity: String,                 // 焦点 Activity（package/class）
        val backgroundApps: List<Pair<String, String>>, // 最近用过、当前不在前台的应用（历史兜底）
        val backgroundProcesses: List<Pair<String, String>>, // 当前存活的第三方应用进程（Root/Shizuku）
        val batteryLevel: Int,
        val batteryStatus: String,   // charging | full | discharging | unknown
        val charging: Boolean,
        val chargingSource: String,  // ac | usb | wireless | none
        val batteryTempC: Double,    // 电池温度（摄氏度），-1 表示读不到
        val networkType: String,     // wifi | mobile | none
        val networkDetail: String,
        val deviceModel: String,
        val appVersion: String,
        val usage24h: List<UsageEntry> = emptyList(),
        val foregroundSinceMs: Long = 0L,
        val screenOn24hMin: Long = 0L,
        val unlockCount24h: Long = 0L,
        val launchCount24h: Long = 0L,
        /** 前台应用最终使用的采集渠道：root / shizuku / accessibility / usage_events / usage_stats */
        val dataSource: String = "",
        /** 各采集渠道的诊断信息（供首页与运行日志展示） */
        val diagnostics: List<SourceStatus> = emptyList(),
    )

    /** 24 小时使用条目：包名、应用名、前台分钟数、打开次数、最后使用时间 */
    data class UsageEntry(
        val pkg: String,
        val app: String,
        val min: Long,
        val count: Long = 0,
        val lastUsedAt: Long = 0L,
    )

    /** 单个采集渠道的诊断状态。granted=通道/权限是否具备；available=是否真的取到数据。 */
    data class SourceStatus(
        val source: String,
        val granted: Boolean,
        val available: Boolean,
        val detail: String,
        val elapsedMs: Long = 0L,
        val updatedAt: Long = 0L,
    )

    /** 采集渠道标识（与上报 dataSource 对齐） */
    object Source {
        const val ROOT = "root"
        const val SHIZUKU = "shizuku"
        const val ACCESSIBILITY = "accessibility"
        const val USAGE_EVENTS = "usage_events"
        const val USAGE_STATS = "usage_stats"
    }

    private data class EventStats(
        val launches: Map<String, Long> = emptyMap(),
        val lastResumeAt: Map<String, Long> = emptyMap(),
        val screenOnMs: Long = 0L,
        val unlockCount: Long = 0L,
        val lastFgPkg: String = "",
        val lastFgClass: String = "",
        val lastFgAt: Long = 0L,
    )

    fun missingFields(ctx: Context, s: Snapshot): List<String> {
        val out = mutableListOf<String>()
        if (s.foregroundApp.isBlank() && s.foregroundPackage.isBlank()) {
            out += when {
                s.diagnostics.none { it.available } -> "前台应用：所有渠道均无可用数据（Root / Shizuku / 无障碍 / 使用情况访问）"
                !s.screenOn -> "前台应用：息屏期间事件流为空"
                else -> "前台应用：最近 90 秒无前台切换记录"
            }
        }
        if (s.batteryLevel < 0) out += "电池电量：本机读不到容量（部分设备不支持）"
        if (s.batteryStatus == "unknown") out += "充电状态：未知"
        if (s.networkType == "none") out += "网络：当前无活动网络"
        if (s.deviceModel.isBlank()) out += "设备型号：未获取"
        return out
    }

    fun describe(ctx: Context, s: Snapshot = collect(ctx)): String {
        val missing = missingFields(ctx, s)
        val app = if (s.foregroundApps.size >= 2) s.foregroundApps.joinToString(" / ") { it.first }
        else s.foregroundApp
        val temp = if (s.batteryTempC > 0) String.format("%.1f°C", s.batteryTempC) else "-"
        val base = "app=${app.ifBlank { "-" }} 电量=${if (s.batteryLevel >= 0) "${s.batteryLevel}%" else "-"} " +
            "温度=$temp 后台进程=${s.backgroundProcesses.size} 后台=${s.backgroundApps.size} " +
            "屏幕=${if (s.screenOn) "亮" else "灭"} 网络=${s.networkType} 渠道=${s.dataSource.ifBlank { "-" }}"
        return if (missing.isEmpty()) base else "$base | 缺失：${missing.joinToString("；")}"
    }

    /** 最近一次采集结果：跨 Fragment 重建复用，避免回首页时卡片空白再刷新 */
    @Volatile
    var lastSnapshot: Snapshot? = null
        private set

    @Synchronized
    fun collect(ctx: Context): Snapshot {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenOn = pm.isInteractive

        val battery = batteryState(ctx)
        val network = networkState(ctx)

        val fg = resolveForeground(ctx, screenOn)
        val visibleApps = if (screenOn) fg.visible else emptyList()
        val bgApps = if (screenOn) {
            collectBackgroundApps(ctx, fg.pkg, visibleApps.map { it.second }.toSet(), System.currentTimeMillis())
        } else emptyList()
        val bgProcesses = if (screenOn) {
            collectRunningProcesses(ctx, fg.pkg, visibleApps.map { it.second }.toSet())
        } else emptyList()

        val stats = eventStats(ctx)
        val diagnostics = diagnose(ctx, fg.source)

        val snap = Snapshot(
            screenOn = screenOn,
            foregroundApp = fg.app,
            foregroundPackage = fg.pkg,
            foregroundApps = visibleApps,
            foregroundActivity = fg.activity,
            backgroundApps = bgApps,
            backgroundProcesses = bgProcesses,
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
            foregroundSinceMs = stats.lastResumeAt[fg.pkg] ?: 0L,
            screenOn24hMin = stats.screenOnMs / 60_000L,
            unlockCount24h = stats.unlockCount,
            launchCount24h = stats.launches.values.sum(),
            dataSource = fg.source,
            diagnostics = diagnostics,
        )
        lastSnapshot = snap
        return snap
    }

    // ---- 前台 / 可见应用解析 ----

    private data class FgResult(
        val app: String,
        val pkg: String,
        val activity: String,
        val visible: List<Pair<String, String>>,
        val source: String,
    )

    private fun resolveForeground(ctx: Context, screenOn: Boolean): FgResult {
        if (!screenOn) return FgResult("", "", "", emptyList(), "")

        // 1. Root：dumpsys 窗口 + Activity，最接近系统真实焦点（与可见应用共用一次采样）
        val rootSnap = RootHelper.foregroundWithVisible(ctx)
        rootSnap.focus?.let { focus ->
            val visible = rootSnap.visible
                .map { appLabel(ctx, it).ifBlank { it } to it }
            return FgResult(
                appLabel(ctx, focus.packageName).ifBlank { focus.packageName },
                focus.packageName,
                focus.activity,
                visible,
                Source.ROOT,
            )
        }

        // 2. Shizuku：shell 身份读 dumpsys，不依赖使用情况访问权限
        if (ShizukuHelper.hasPermission()) {
            val pkg = ShizukuHelper.dumpsysForegroundPackage()
            if (pkg.isNotBlank()) {
                val win = ShizukuHelper.windowSnapshot()
                val visible = LinkedHashSet(win.visible)
                visible += ShizukuHelper.taskPackages().visible
                return FgResult(
                    appLabel(ctx, pkg).ifBlank { pkg },
                    pkg,
                    win.focusActivity,
                    visible.map { appLabel(ctx, it).ifBlank { it } to it },
                    Source.SHIZUKU,
                )
            }
        }

        // 3. 无障碍：窗口状态变化事件（统计接口查不到数据时的兜底）
        val a11y = UsageAccessibilityService.recentPackage()
        if (a11y.isNotBlank()) {
            return FgResult(
                appLabel(ctx, a11y).ifBlank { a11y },
                a11y,
                "",
                emptyList(),
                Source.ACCESSIBILITY,
            )
        }

        // 4. UsageEvents：只接受最近窗口内的 RESUMED，陈旧事件不冒充当前前台
        val eventPkg = recentFreshResumedPackage(ctx)
        if (eventPkg.isNotBlank()) {
            val stats = eventStats(ctx)
            val cls = stats.lastFgClass.takeIf { stats.lastFgPkg == eventPkg } ?: ""
            return FgResult(
                appLabel(ctx, eventPkg).ifBlank { eventPkg },
                eventPkg,
                if (cls.isNotBlank()) "$eventPkg/$cls" else "",
                visibleFromEvents(ctx),
                Source.USAGE_EVENTS,
            )
        }

        // 5. UsageStats：最近使用统计兜底（可能是几分钟前用过的应用，仅作最后手段）
        val statsPkg = topUsagePackage(ctx, System.currentTimeMillis())
        if (statsPkg.isNotBlank()) {
            return FgResult(
                appLabel(ctx, statsPkg).ifBlank { statsPkg },
                statsPkg,
                "",
                emptyList(),
                Source.USAGE_STATS,
            )
        }
        return FgResult("", "", "", emptyList(), "")
    }

    /** 事件流里最近一次 RESUMED，且必须在 FRESH_EVENT_WINDOW_MS 之内；否则返回空串 */
    private fun recentFreshResumedPackage(ctx: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        val now = System.currentTimeMillis()
        val events = queryEvents(ctx, now - FRESH_EVENT_WINDOW_MS, now) ?: return ""
        var pkg = ""
        var at = 0L
        val ev = UsageEvents.Event()
        try {
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED && !ev.packageName.isNullOrBlank()) {
                    pkg = ev.packageName
                    at = ev.timeStamp
                }
            }
        } catch (_: Throwable) {
        }
        return if (at > 0 && now - at <= FRESH_EVENT_WINDOW_MS) pkg else ""
    }

    /** 事件流跟踪的可见应用（分屏 / 小窗 / 自由窗口）；供 UsageEvents 渠道使用 */
    private fun visibleFromEvents(ctx: Context): List<Pair<String, String>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val now = System.currentTimeMillis()
        val events = queryEvents(ctx, now - 60 * 60_000L, now) ?: return emptyList()
        val state = HashMap<String, Int>()
        val resumeTs = HashMap<String, Long>()
        val ev = UsageEvents.Event()
        try {
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                val p = ev.packageName ?: continue
                val t = ev.eventType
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
        }
        return state.entries
            .filter { it.value == UsageEvents.Event.ACTIVITY_RESUMED || it.value == UsageEvents.Event.ACTIVITY_PAUSED }
            .sortedByDescending { resumeTs[it.key] ?: 0L }
            .map { it.key }
            .map { appLabel(ctx, it).ifBlank { it } to it }
    }

    // ---- 后台进程 / 最近使用 ----

    /** 当前存活的第三方应用进程（Root / Shizuku 读到的真实进程，不含最近任务） */
    private fun collectRunningProcesses(
        ctx: Context,
        foregroundPkg: String,
        visiblePkgs: Set<String>,
    ): List<Pair<String, String>> {
        val exclude = HashSet(visiblePkgs)
        exclude += foregroundPkg
        val pkgs = LinkedHashSet<String>()
        if (RootHelper.isGranted(ctx)) pkgs += RootHelper.runningPackages(ctx)
        if (ShizukuHelper.hasPermission()) pkgs += ShizukuHelper.runningPackages(ctx)
        return pkgs
            .filter { it !in exclude }
            .map { appLabel(ctx, it).ifBlank { it } to it }
            .take(10)
    }

    /** 后台应用：最近用过、当前不在前台/可见列表里的应用（历史兜底，不等于正在运行） */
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
                    .thenByDescending { it.totalTimeInForeground },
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
        bgCache = result.take(5).map { appLabel(ctx, it).ifBlank { it } to it }
        return bgCache
    }

    private var bgCacheAt = 0L
    private var bgCache: List<Pair<String, String>> = emptyList()

    // ---- 24h 事件统计 / 使用时长 ----

    @SuppressLint("WrongConstant")
    private fun eventStats(ctx: Context): EventStats {
        val now = System.currentTimeMillis()
        if (now - statsCacheAt < COUNT_CACHE_MS) return statsCache
        val fresh = queryEventStats(ctx, now)
        if (fresh != null) {
            statsCache = fresh
            statsCacheAt = now
        }
        return statsCache
    }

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
        }
        if (screenOnAt > 0L) screenOnMs += (now - screenOnAt).coerceAtLeast(0L)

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

    @SuppressLint("WrongConstant")
    private fun collectUsage24h(ctx: Context, screenOn: Boolean): List<UsageEntry> {
        val now = System.currentTimeMillis()
        if (now - usageCacheAt < USAGE_CACHE_MS) return usageCache
        if (!screenOn && usageCache.isNotEmpty() && now - usageCacheAt < 30 * 60_000L) return usageCache
        val fresh = queryUsage24h(ctx, now)
        if (fresh != null) {
            usageCache = fresh
            usageCacheAt = now
        }
        return usageCache
    }

    @SuppressLint("WrongConstant")
    private fun queryUsage24h(ctx: Context, now: Long): List<UsageEntry>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val usage = try {
            usm.queryAndAggregateUsageStats(now - 24 * 60 * 60_000L, now)
        } catch (_: Throwable) {
            null
        } ?: return null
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
            .take(USAGE_REPORT_LIMIT)
            .toList()
    }

    // ---- 电池 / 网络 ----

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
        if (level < 0 && intent != null) {
            val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).takeIf { it > 0 } ?: 100
            if (raw in 0..scale) level = (raw * 100 / scale).coerceIn(0, 100)
        }
        if (level < 0) level = ShizukuHelper.batteryLevel()

        var status = "unknown"
        var source = "none"
        var tempC = -1.0
        if (intent != null) {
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
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) tm.dataNetworkType else tm.networkType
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

    // ---- 包名 / 标签 ----

    private val labelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun appLabel(ctx: Context, pkg: String): String {
        // 先读缓存：此前只写不读，每轮采集都要跨进程查一遍所有后台应用的 label，
        // 24 个后台应用就是 24 次 Binder 调用，既慢又费电
        labelCache[pkg]?.let { return it }
        return try {
            val label = ctx.packageManager
                .getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0))
                .toString()
                .ifBlank { pkg }
            if (labelCache.size > 200) labelCache.clear()
            labelCache[pkg] = label
            label
        } catch (_: Exception) {
            ""
        }
    }

    // ---- 查询与权限 ----

    private fun queryEvents(ctx: Context, begin: Long, end: Long): UsageEvents? = try {
        (ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager)
            ?.queryEvents(begin, end)
    } catch (err: Throwable) {
        lastQueryError = "${err.javaClass.simpleName}: ${err.message}"
        null
    }

    private fun topUsagePackage(ctx: Context, now: Long): String {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return ""
        for (window in longArrayOf(5 * 60_000L, 6 * 60_000L, 24 * 60 * 60_000L)) {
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
                val fg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) s.totalTimeInForeground else used
                if (used > bestTime || (used == bestTime && fg > bestFg)) {
                    bestTime = used
                    bestFg = fg
                    best = s.packageName ?: ""
                }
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

    private const val USAGE_ACCESS_CACHE_MS = 3_000L

    @Volatile
    private var usageAccessCache = false

    @Volatile
    private var usageAccessAt = 0L

    private fun usageOpMode(ctx: Context): Int {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                ?: return android.app.AppOpsManager.MODE_ERRORED
            val uid = android.os.Process.myUid()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, uid, ctx.packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, uid, ctx.packageName,
                )
            }
        } catch (_: Throwable) {
            android.app.AppOpsManager.MODE_ERRORED
        }
    }

    private fun canQueryUsage(ctx: Context): Boolean {
        return try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return false
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - 24 * 60 * 60_000L, now)
            if (events != null && events.hasNextEvent()) return true
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - 24 * 60 * 60_000L, now)
            !stats.isNullOrEmpty()
        } catch (_: Throwable) {
            false
        }
    }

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

    private var eventProbeAt = 0L
    private var eventProbeOk = false

    /** 诊断面板用：24 小时事件流是否非空。跨进程查询本身不便宜，90 秒内复用结果 */
    private fun hasEvents24h(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - eventProbeAt < 90_000L) return eventProbeOk
        eventProbeAt = now
        val events = queryEvents(ctx, now - 24 * 60 * 60_000L, now)
        eventProbeOk = events != null && events.hasNextEvent()
        return eventProbeOk
    }

    @Volatile
    private var lastQueryError: String = ""

    private fun logUsageEmpty(ctx: Context, what: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - usageEmptyLoggedAt in 0 until 300_000L) return
        usageEmptyLoggedAt = now
        val err = if (lastQueryError.isBlank()) "" else "；异常=$lastQueryError"
        LogStore.log(
            "usage",
            "查询为空：$what；权限位=${usageOpMode(ctx)}$err；可用获取方式：${describeUsageSources(ctx)}",
        )
    }

    // ---- 诊断：各渠道权限位与实际可用性分离 ----

    private fun diagnose(ctx: Context, finalSource: String): List<SourceStatus> {
        val out = mutableListOf<SourceStatus>()

        // Root
        runCatching {
            val granted = RootHelper.isGranted(ctx)
            val fg = if (granted) RootHelper.foreground(ctx) != null else false
            out += SourceStatus(
                Source.ROOT, granted, fg,
                when {
                    !granted -> "Root 未授权或不可用"
                    fg -> "已读取系统窗口与 Activity"
                    else -> "Root 已授权，但 dumpsys 未取到焦点应用"
                },
                updatedAt = System.currentTimeMillis(),
            )
        }

        // Shizuku
        runCatching {
            val running = ShizukuHelper.isRunning()
            val granted = ShizukuHelper.hasPermission()
            val fg = granted && ShizukuHelper.dumpsysForegroundPackage().isNotBlank()
            out += SourceStatus(
                Source.SHIZUKU, granted, fg,
                when {
                    !running -> "Shizuku 服务未运行"
                    !granted -> "Shizuku 未授权"
                    fg -> "已通过 shell 读取 dumpsys"
                    else -> "Shizuku 已授权，但 dumpsys 未取到焦点应用"
                },
                updatedAt = System.currentTimeMillis(),
            )
        }

        // 无障碍
        runCatching {
            val enabled = UsageAccessibilityService.isEnabled(ctx)
            val pkg = UsageAccessibilityService.recentPackage()
            out += SourceStatus(
                Source.ACCESSIBILITY, enabled, pkg.isNotBlank(),
                when {
                    !enabled -> "无障碍服务未启用"
                    pkg.isNotBlank() -> "已收到窗口状态事件"
                    else -> "无障碍已启用，但最近无窗口事件"
                },
                updatedAt = System.currentTimeMillis(),
            )
        }

        // UsageEvents
        runCatching {
            val opAllowed = usageOpMode(ctx) == android.app.AppOpsManager.MODE_ALLOWED
            val hasEvent = hasEvents24h(ctx)
            out += SourceStatus(
                Source.USAGE_EVENTS, opAllowed, hasEvent,
                when {
                    hasEvent -> "事件流可读且含活动事件"
                    opAllowed -> "权限位已放行，但事件流返回空"
                    else -> "使用情况访问未授权"
                },
                updatedAt = System.currentTimeMillis(),
            )
        }

        // UsageStats
        runCatching {
            val opAllowed = usageOpMode(ctx) == android.app.AppOpsManager.MODE_ALLOWED
            val stats = try {
                (ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager)
                    ?.queryUsageStats(UsageStatsManager.INTERVAL_BEST, System.currentTimeMillis() - 24 * 60 * 60_000L, System.currentTimeMillis())
            } catch (_: Throwable) {
                null
            }
            val hasStat = !stats.isNullOrEmpty()
            out += SourceStatus(
                Source.USAGE_STATS, opAllowed, hasStat,
                when {
                    hasStat -> "使用时长统计可读"
                    opAllowed -> "权限位已放行，但统计返回空"
                    else -> "使用情况访问未授权"
                },
                updatedAt = System.currentTimeMillis(),
            )
        }

        return out
    }

    /** 实际可用（取到数据）的获取方式，供界面 / 日志展示 */
    fun usageSources(ctx: Context): List<String> = diagnose(ctx, "").filter { it.available }.map { it.source }

    /** 各渠道诊断一行一条：渠道名 + 权限/可用性 + 说明，供首页与运行日志展示 */
    fun describeDiagnostics(ctx: Context): String {
        val labels = mapOf(
            Source.ROOT to "Root",
            Source.SHIZUKU to "Shizuku",
            Source.ACCESSIBILITY to "无障碍",
            Source.USAGE_EVENTS to "事件流",
            Source.USAGE_STATS to "使用统计",
        )
        return diagnose(ctx, "").joinToString("\n") { st ->
            val mark = when {
                st.available -> "✓"
                st.granted -> "△"
                else -> "✗"
            }
            "${mark} ${labels[st.source] ?: st.source}：${st.detail}"
        }
    }

    fun describeUsageSources(ctx: Context): String {
        val sources = usageSources(ctx)
        return if (sources.isEmpty()) "无可用方式" else sources.joinToString("、")
    }

    /** 权限 / 授权状态变化后调用：清空各渠道缓存，下次采集重新探测，不必重启 App */
    fun invalidateCaches() {
        RootHelper.invalidate()
        bgCacheAt = 0L
        statsCacheAt = 0L
        usageCacheAt = 0L
        usageAccessAt = 0L
        sourcesAt = 0L
    }

    @Volatile
    private var sourcesAt = 0L

    fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }
}
