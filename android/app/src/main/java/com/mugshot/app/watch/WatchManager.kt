package com.mugshot.app.watch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.mugshot.app.LogStore
import com.mugshot.app.Prefs
import java.util.UUID

/**
 * HryFine 手表连接管理：扫描 → GATT 连接 → 读设备信息 → 绑定/校时 → 查询设置与健康数据。
 * 单例运行在应用进程内，前台服务与界面共用；数据只读，不改表端设置。
 */
object WatchManager {
    const val STATE_DISABLED = "disabled"
    const val STATE_SCANNING = "scanning"
    const val STATE_CONNECTING = "connecting"
    const val STATE_BINDING = "binding"
    const val STATE_CONNECTED = "connected"
    const val STATE_ERROR = "error"

    data class Candidate(val name: String, val address: String, val rssi: Int, val likelyWatch: Boolean = false)

    data class Snapshot(
        val enabled: Boolean = false,
        val state: String = STATE_DISABLED,
        val name: String = "",
        val address: String = "",
        val battery: Int = -1,
        val firmware: String = "",
        val project: String = "",
        val protocol: String = "",
        val features: String = "",
        val steps: Int = -1,
        val distanceM: Int = -1,
        val kcal: Int = -1,
        val heartRate: Int = -1,
        val bpSys: Int = -1,
        val bpDia: Int = -1,
        val spo2: Int = -1,
        val sleepMin: Int = -1,
        /** 浅睡/深睡/清醒（分钟），手表只回起止时间时为 -1 */
        val sleepLightMin: Int = -1,
        val sleepDeepMin: Int = -1,
        val sleepAwakeMin: Int = -1,
        /** 入睡/起床（当天第几分钟），未知为 -1 */
        val sleepStartMin: Int = -1,
        val sleepEndMin: Int = -1,
        /** 睡眠记录所属日期 yyyyMMdd，未知为 0 */
        val sleepDateKey: Int = 0,
        /** true 表示手表只回了起止时间，总时长按跨度推算 */
        val sleepEstimated: Boolean = false,
        /** 最近一次收到睡眠帧的时间戳 */
        val sleepAt: Long = 0,
        val sedentaryOn: Boolean? = null,
        val raiseWristOn: Boolean? = null,
        val detail: String = "",
        val updatedAt: Long = 0,
        val candidates: List<Candidate> = emptyList(),
    ) {
        val connected: Boolean get() = state == STATE_CONNECTED
    }

    private const val SCAN_TIMEOUT_MS = 15000L
    private const val CHUNK_SIZE = 20
    private const val WRITE_RETRY_MS = 80L
    private const val WRITE_TIMEOUT_MS = 400L
    private const val CONNECT_TIMEOUT_MS = 15000L
    /** autoConnect 模式下系统会一直等到手表可连，超时给足 45 秒 */
    private const val AUTO_CONNECT_TIMEOUT_MS = 45000L
    /** 同一地址连续多少次服务发现失败才认定「选错设备」并清空绑定 */
    private const val SERVICE_FAIL_LIMIT = 3
    private const val CANDIDATE_PUBLISH_MS = 400L
    /**
     * 测量通道占用时长：手表实际测量通常 20~40 秒，这段时间内不接受新的测量指令；
     * 超过就说明固件没回（或正在自己测），必须放开通道，否则后来者会连吃「忙」。
     * 之前这里是 120 秒，一次没回包的测量会把通道锁满两分钟，是「手表正在测量或同步」
     * 反复出现的直接原因。
     */
    private const val MEASURE_CHANNEL_BUSY_MS = 40_000L
    /** 测量结果的有效期：超时之后才到的读数视为过期，不再触发上报 */
    private const val MEASURE_TIMEOUT_MS = 90_000L
    private const val STEP_REFRESH_MS = 60_000L
    /** 睡眠监测窗口至少覆盖 11 小时，否则后半夜会被手表自己截断 */
    private const val MIN_SLEEP_WINDOW_MIN = 11 * 60
    /** 夜间睡眠数据超过这么久没更新，就重连补拉一次 */
    private const val SLEEP_PUMP_STALE_MS = 25 * 60_000L
    /** 两次补拉之间至少间隔这么久，避免整夜反复重连 */
    private const val SLEEP_PUMP_COOLDOWN_MS = 20 * 60_000L
    private val RECONNECT_DELAYS = longArrayOf(5_000, 10_000, 20_000, 40_000, 60_000)

    private val main = Handler(Looper.getMainLooper())
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Snapshot) -> Unit>()
    private val measureListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val syncListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    private lateinit var ctx: Context
    private var initialized = false

    @Volatile
    private var snap = Snapshot()

    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanning = false
    private var lastCandidatePublish = 0L
    private val candidates = LinkedHashMap<String, Candidate>()
    private var gatt: BluetoothGatt? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null

    private val reassembler = HryFineProtocol.Reassembler()
    private var version = 0x01
    private var features = HryFineProtocol.Features(false, false, false, false, false)
    private var health = HryFineProtocol.Health()
    private var settings: Map<Int, ByteArray> = emptyMap()
    private var lastFirmware = ""
    private var lastProject = ""
    private var bound = false
    private var connectedDevice: android.bluetooth.BluetoothDevice? = null
    private val writeQueue = ArrayDeque<Pair<ByteArray, String>>()
    private var writeBusy = false
    private var reconnectIdx = 0
    private var suppressReconnect = false
    private var reconnectScheduled = false
    private var quickDrops = 0
    private var connectedAt = 0L
    private var userStopped = false
    /** 直连失败后改用 autoConnect：手表息屏不广播时系统也会在它可连时自动连上（落盘，跨进程重启沿用） */
    private var preferAutoConnect: Boolean
        get() = Prefs.watchAutoConnect
        set(v) { Prefs.watchAutoConnect = v }
    /** 同一地址连续服务发现失败次数：偶发失败不再直接清空已保存的手表 */
    private var serviceFailCount = 0
    private var bluetoothReceiverRegistered = false
    private var readQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var readStarted = false
    private val readTimeout = Runnable { readNext() }
    private val connectTimeout = Runnable {
        if (snap.state == STATE_CONNECTING || snap.state == STATE_BINDING) {
            LogStore.log("watch", "连接超时，断开后重试")
            // 直连超时说明手表此刻没在广播，后续改用 autoConnect 交给系统等它可连
            preferAutoConnect = true
            failAndRetry("连接手表超时，请确认手表在附近并已开机")
        }
    }

    /** 蓝牙被重新打开后自动回连：启动时蓝牙关着也不会一直卡在错误态 */
    private val bluetoothReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state != BluetoothAdapter.STATE_ON) return
            if (!Prefs.watchEnabled || !Prefs.consent || userStopped) return
            LogStore.log("watch", "系统蓝牙已开启，自动回连手表")
            reconnectIdx = 0
            serviceFailCount = 0
            connectSavedOrScan()
        }
    }

    private val writeTick = Runnable {
        writeBusy = false
        pumpWrite()
    }

    private fun pumpWrite() {
        if (writeBusy) return
        val g = gatt
        val ch = writeChar
        if (g == null || ch == null) {
            writeQueue.clear()
            return
        }
        val item = writeQueue.removeFirstOrNull() ?: return
        writeBusy = true
        if (!writeBytes(g, ch, item.first, item.second)) {
            // 上一包还没写完，GATT 会拒绝新写入：放回队首，稍后重试，避免丢帧
            writeQueue.addFirst(item)
            main.postDelayed(writeTick, WRITE_RETRY_MS)
            return
        }
        // 正常情况等 onCharacteristicWrite 回调释放；部分设备不回回调，用超时兜底
        main.postDelayed(writeTick, WRITE_TIMEOUT_MS)
    }

    private fun failAndRetry(message: String) {
        // 不设 suppressReconnect：这里明确要继续重试，置位会让紧随其后的断开回调被当成主动断开
        disconnectGatt()
        setState(STATE_ERROR, message)
        // 每次失败都往后挪一档，避免服务发现反复失败时 5 秒一次的高频重连
        reconnectIdx = (reconnectIdx + 1).coerceAtMost(RECONNECT_DELAYS.lastIndex)
        scheduleReconnect()
    }

    fun init(context: Context) {
        if (initialized) return
        ctx = context.applicationContext
        initialized = true
        snap = snap.copy(enabled = Prefs.watchEnabled)
        registerBluetoothReceiver()
        if (Prefs.watchEnabled && Prefs.consent) startInternal(auto = true)
    }

    private fun registerBluetoothReceiver() {
        if (bluetoothReceiverRegistered) return
        bluetoothReceiverRegistered = true
        try {
            val filter = android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(bluetoothReceiver, filter)
            }
        } catch (e: Exception) {
            bluetoothReceiverRegistered = false
            LogStore.log("watch", "注册蓝牙状态监听失败：" + (e.message ?: "未知错误"))
        }
    }

    /**
     * 界面回到前台、权限刚授予、或蓝牙刚打开时调用：
     * 已启用但没连上、也没有重连任务在排队时，重新尝试回连。
     * 之前启动时缺权限/蓝牙关闭会直接停在错误态不再重试，必须手动重连。
     */
    fun retryIfNeeded() {
        if (!Prefs.watchEnabled || !Prefs.consent || userStopped) return
        if (snap.state == STATE_CONNECTED || snap.state == STATE_CONNECTING || snap.state == STATE_BINDING) {
            if (gatt != null) return
        }
        if (reconnectScheduled) return
        if (!hasPermissions()) return
        val adapter = adapter() ?: return
        if (!adapter.isEnabled) return
        LogStore.log("watch", "重试回连手表")
        reconnectIdx = 0
        connectSavedOrScan()
    }

    fun addListener(l: (Snapshot) -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
        l(snapshot())
    }

    fun removeListener(l: (Snapshot) -> Unit) {
        listeners.remove(l)
    }

    /** 测量完成回调（参数为「心率」「血压」「血氧」等指标名），用于即时上报 */
    fun addMeasureListener(l: (String) -> Unit) {
        if (!measureListeners.contains(l)) measureListeners.add(l)
    }

    fun removeMeasureListener(l: (String) -> Unit) {
        measureListeners.remove(l)
    }

    /** 健康数据同步完成回调：让上报服务立刻补一次上报，插件不必等下一轮定时上报 */
    fun addSyncListener(l: () -> Unit) {
        if (!syncListeners.contains(l)) syncListeners.add(l)
    }

    fun removeSyncListener(l: () -> Unit) {
        syncListeners.remove(l)
    }

    private fun notifySynced() {
        if (syncListeners.isEmpty()) return
        main.post { syncListeners.forEach { it() } }
    }

    /**
     * 按「睡眠实时监测」开关处理手表的睡眠设置。
     *
     * 手表是自己在窗口内统计睡眠的：开关关掉时它根本不生成睡眠记录，客户端要不到；
     * 窗口太窄（比如只到 06:00）则后半夜的记录会被截断。开关关闭时完全不碰手表设置，
     * 避免和官方 App 抢配置。
     */
    private fun applySleepMonitor(w: HryFineProtocol.SleepWindow) {
        if (!Prefs.watchSleepMonitor) {
            if (!sleepMonitorApplied) {
                sleepMonitorApplied = true
                LogStore.log("watch", "睡眠实时监测已关闭，不改动手表睡眠设置")
            }
            return
        }
        val span = HryFineProtocol.sleepWindowSpan(w.startMin, w.endMin)
        val tooNarrow = span < MIN_SLEEP_WINDOW_MIN
        if (w.enabled && !tooNarrow) {
            sleepMonitorApplied = true
            return
        }
        val start: Int
        val end: Int
        if (tooNarrow || (w.startMin == 0 && w.endMin == 0)) {
            start = HryFineProtocol.DEFAULT_SLEEP_START
            end = HryFineProtocol.DEFAULT_SLEEP_END
        } else {
            start = w.startMin
            end = w.endMin
        }
        writeFrame(HryFineProtocol.GROUP_GENERAL, 0x0F, HryFineProtocol.encodeSleepWindow(true, start, end))
        sleepWindow = HryFineProtocol.SleepWindow(true, start, end)
        sleepMonitorApplied = true
        LogStore.log(
            "watch",
            (if (w.enabled) "手表睡眠监测窗口过窄，已放宽到 " else "手表睡眠监测原本关闭，已开启 ") +
                "%02d:%02d-%02d:%02d".format(start / 60, start % 60, end / 60, end % 60),
        )
    }

    /** 用户改了「睡眠实时监测」开关：丢掉"已处理"标记，下次设置回包按新开关重来 */
    fun onSleepMonitorChanged() {
        sleepMonitorApplied = false
        LogStore.log("watch", if (Prefs.watchSleepMonitor) "睡眠实时监测已开启" else "睡眠实时监测已关闭")
        if (!Prefs.watchSleepMonitor) return
        val w = sleepWindow ?: return
        applySleepMonitor(w)
    }

    /**
     * 夜间补拉：睡眠窗口内、手表数据超过 25 分钟没更新时重连一次。
     * 手表只在新连接建立后推一次睡眠，重连是唯一能让它重推的办法；节流到 20 分钟一次，
     * 整夜最多十几次，对续航影响可忽略。
     */
    private fun maybePumpSleep() {
        if (!Prefs.watchSleepMonitor) return
        if (snap.state != STATE_CONNECTED || pendingMeasureLabel != null) return
        val w = sleepWindow ?: HryFineProtocol.SleepWindow(
            true,
            HryFineProtocol.DEFAULT_SLEEP_START,
            HryFineProtocol.DEFAULT_SLEEP_END,
        )
        if (!w.enabled) return
        val c = java.util.Calendar.getInstance()
        val minute = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
        if (!HryFineProtocol.inSleepWindow(w.startMin, w.endMin, minute)) return
        val now = System.currentTimeMillis()
        if (sleepFrameAt > 0 && now - sleepFrameAt < SLEEP_PUMP_STALE_MS) return
        if (now - lastSleepPumpAt < SLEEP_PUMP_COOLDOWN_MS) return
        lastSleepPumpAt = now
        lastSleepReconnectAt = now
        LogStore.log("watch", "睡眠实时监测：夜间睡眠数据超 25 分钟未更新，重连补拉")
        main.postDelayed({ restartForSleepSync() }, 500L)
    }

    fun snapshot(): Snapshot = snap.copy(enabled = Prefs.watchEnabled)

    fun setEnabled(enabled: Boolean) {
        Prefs.watchEnabled = enabled
        if (enabled) {
            startInternal(auto = false)
            refreshAutoSync()
        } else {
            stopAutoSync()
            stopInternal()
        }
        publish()
    }

    /** 立即同步一次（已连接则拉取健康数据，否则尝试回连/扫描） */
    fun refreshNow() {
        if (!Prefs.watchEnabled) return
        val g = gatt
        if (g != null && snap.state == STATE_CONNECTED) {
            requestBattery()
            // 手表只在连接后推一次睡眠，后续同步不会再给；睡眠缺失或超过 30 分钟没更新时，
            // 手动同步结束仍拿不到就重连一次，效果等同重进 App
            sleepReconnectCooldown = 5 * 60_000L
            wantSleepRefresh = snap.sleepMin < 0 ||
                System.currentTimeMillis() - sleepFrameAt > 30 * 60_000L
            syncHealth()
        } else {
            reconnectIdx = 0
            connectSavedOrScan()
        }
    }

    // ---- 自动同步（由上报服务驱动）----
    // 用主线程 Handler 定时：服务常驻期间按用户设置的间隔拉取健康数据，
    // 并按开关依次测量心率/血压/血氧。进程被回收后由服务重启重新注册。
    private val autoHandler = Handler(Looper.getMainLooper())
    private var autoScheduled = false
    private val autoTick = object : Runnable {
        override fun run() {
            autoScheduled = false
            autoSyncOnce()
            scheduleNextAuto(Prefs.watchAutoSyncMin * 60_000L)
        }
    }

    /** 上一次记录的自动同步配置，用于避免重复日志 */
    private var lastAutoKey = ""

    /** 设置变更或服务启动时调用：重建自动同步定时任务 */
    fun refreshAutoSync() {
        autoHandler.removeCallbacks(autoTick)
        autoScheduled = false
        val on = Prefs.watchEnabled && Prefs.watchAutoSync
        val key = if (!on) "off" else "on|${Prefs.watchAutoSyncMin}|${Prefs.watchAutoHeart}|${Prefs.watchAutoBp}|${Prefs.watchAutoSpo2}"
        if (key != lastAutoKey) {
            lastAutoKey = key
            if (on) {
                val items = buildList {
                    if (Prefs.watchAutoHeart) add("心率")
                    if (Prefs.watchAutoBp) add("血压")
                    if (Prefs.watchAutoSpo2) add("血氧")
                }.joinToString("、").ifEmpty { "不测量" }
                LogStore.log("watch", "手表自动同步已开启：每 ${Prefs.watchAutoSyncMin} 分钟，自动测量 $items")
            } else {
                LogStore.log("watch", "手表自动同步未启用")
            }
        }
        if (on) scheduleNextAuto(10_000L) // 开启后先尽快同步一次
    }

    fun stopAutoSync() {
        autoHandler.removeCallbacks(autoTick)
        autoScheduled = false
    }

    private fun scheduleNextAuto(delayMs: Long) {
        if (!Prefs.watchEnabled || !Prefs.watchAutoSync || autoScheduled) return
        autoScheduled = true
        autoHandler.postDelayed(autoTick, delayMs.coerceAtLeast(5_000L))
    }

    private fun autoSyncOnce() {
        if (!Prefs.watchEnabled || !Prefs.watchAutoSync) return
        if (snap.state != STATE_CONNECTED) {
            // 未连接时尝试回连；连接成功后本次同步由连接流程补做
            if (Prefs.watchAddress.isNotBlank() && !userStopped && !reconnectScheduled) {
                LogStore.log("watch", "自动同步：手表未连接，尝试回连")
                reconnectIdx = 0
                connectSavedOrScan()
            }
            return
        }
        LogStore.log("watch", "自动同步：拉取健康数据")
        // 睡眠超过 6 小时没更新（通常是早上还没拉过）时，允许这轮同步后重连一次补睡眠
        sleepReconnectCooldown = 60 * 60_000L
        wantSleepRefresh = snap.sleepMin < 0 ||
            System.currentTimeMillis() - sleepFrameAt > 6 * 3600_000L
        requestBattery()
        syncHealth()
        scheduleAutoMeasure()
    }

    private fun scheduleAutoMeasure() {
        val subs = ArrayList<Int>(3)
        if (Prefs.watchAutoHeart) subs.add(HryFineProtocol.SUB_MEASURE_HEART)
        if (Prefs.watchAutoBp) subs.add(HryFineProtocol.SUB_MEASURE_BP)
        if (Prefs.watchAutoSpo2) subs.add(HryFineProtocol.SUB_MEASURE_SPO2)
        if (subs.isEmpty()) return
        // 与 syncHealth 的多条请求错开：同步约 4 秒完成，之后每 30 秒测一项，
        // 避免上一项测量未回包就被下一项覆盖 pendingMeasureLabel。
        subs.forEachIndexed { i, sub ->
            main.postDelayed({
                if (Prefs.watchEnabled && Prefs.watchAutoSync && snap.state == STATE_CONNECTED) {
                    measure(sub)
                }
            }, 8_000L + i * 30_000L)
        }
    }

    fun shutdown() {
        if (Prefs.watchEnabled) {
            // 保持配置，仅断开本次连接（应用退出时由系统回收）
            disconnectGatt()
        }
    }

    private fun startInternal(auto: Boolean) {
        if (!Prefs.consent) return
        userStopped = false
        if (!hasPermissions()) {
            setState(STATE_ERROR, "缺少蓝牙权限，请在首页重新开启手表连接并授权")
            return
        }
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            setState(STATE_ERROR, "系统蓝牙未开启")
            return
        }
        if (auto) connectSavedOrScan() else {
            reconnectIdx = 0
            connectSavedOrScan()
        }
    }

    private fun stopInternal() {
        userStopped = true
        main.removeCallbacksAndMessages(null)
        autoScheduled = false
        stepTicking = false
        // 这些标志必须一起复位：残留的 reconnectScheduled 会让之后的 scheduleReconnect 全部失效，
        // 表现为「重新打开开关也再也不自动重连，只能手动连」
        reconnectScheduled = false
        reconnectIdx = 0
        serviceFailCount = 0
        preferAutoConnect = false
        stopScan()
        disconnectGatt()
        health = HryFineProtocol.Health()
        settings = emptyMap()
        lastFirmware = ""
        lastProject = ""
        candidates.clear()
        snap = snap.copy(candidates = emptyList())
        setState(STATE_DISABLED, "")
    }

    private fun adapter(): BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun hasPermissions(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun connectSavedOrScan() {
        if (!Prefs.watchEnabled || userStopped) return
        // 只有真的还有一条活的连接/连接尝试时才忽略重复触发；
        // 状态残留（CONNECTING/CONNECTED 但 gatt 已经没了）必须放行，否则会永久卡住不再重连
        if (gatt != null && snap.state in listOf(STATE_CONNECTING, STATE_BINDING, STATE_CONNECTED)) return
        if (!hasPermissions()) {
            setState(STATE_ERROR, "缺少蓝牙权限")
            return
        }
        val saved = Prefs.watchAddress
        if (saved.isNotEmpty()) {
            try {
                val dev = adapter()?.getRemoteDevice(saved)
                if (dev != null) {
                    connect(dev)
                    return
                }
            } catch (e: Exception) {
                LogStore.log("watch", "回连失败，改为扫描：" + (e.message ?: "未知错误"))
            }
        }
        startScan()
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        stopScan()
        val le = adapter()?.bluetoothLeScanner
        if (le == null) {
            setState(STATE_ERROR, "当前设备不支持 BLE 扫描")
            return
        }
        scanner = le
        scanning = true
        candidates.clear()
        lastCandidatePublish = 0
        snap = snap.copy(candidates = emptyList())
        setState(STATE_SCANNING, "正在扫描附近手表…")
        LogStore.log("watch", "开始扫描 BLE 设备（列表会显示附近可连接的设备）")
        try {
            le.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        } catch (e: Exception) {
            setState(STATE_ERROR, "启动扫描失败：" + (e.message ?: "未知错误"))
            return
        }
        main.postDelayed({
            if (scanning) {
                stopScan()
                publishCandidates()
                if (candidates.isEmpty()) {
                    setState(STATE_ERROR, "未发现蓝牙设备，请确认手表已开机并靠近手机")
                } else {
                    setState(STATE_SCANNING, "请选择要连接的手表")
                }
            }
        }, SCAN_TIMEOUT_MS)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            val name = safeName(result)
            val saved = result.device.address == Prefs.watchAddress
            val watch = looksLikeWatch(result)
            if (name.isBlank() && !saved && !watch) return
            val known = candidates.containsKey(result.device.address)
            candidates[result.device.address] = Candidate(name, result.device.address, result.rssi, watch)
            // 低延迟扫描回调很密集，节流后再刷新界面，避免按钮反复重建
            val now = System.currentTimeMillis()
            if (!known || now - lastCandidatePublish >= CANDIDATE_PUBLISH_MS) {
                lastCandidatePublish = now
                publishCandidates()
            }
            // 已保存的设备直接回连；首次使用则由用户在列表中手动选择
            if (saved) {
                LogStore.log("watch", "发现已保存的手表 $name (${result.device.address})")
                connectCandidate(result.device.address, name)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            setState(STATE_ERROR, "扫描失败（错误码 $errorCode）")
        }
    }

    private fun publishCandidates() {
        val ordered = candidates.values.sortedWith(
            compareByDescending<Candidate> { it.likelyWatch || it.address == Prefs.watchAddress }.thenByDescending { it.rssi },
        )
        snap = snap.copy(candidates = ordered.take(12))
        publish()
    }

    /** 用户在界面上手动选择设备后连接 */
    fun connectCandidate(address: String, name: String) {
        if (!Prefs.watchEnabled || userStopped) return
        val dev = try {
            adapter()?.getRemoteDevice(address)
        } catch (e: Exception) {
            LogStore.log("watch", "无法获取设备 $address：" + (e.message ?: "未知错误"))
            null
        } ?: return
        stopScan()
        reconnectIdx = 0
        // 用户手动选了设备：以这次选择为准，清掉之前的失败计数与 autoConnect 降级
        serviceFailCount = 0
        preferAutoConnect = false
        Prefs.watchAddress = address
        if (name.isNotBlank()) Prefs.watchName = name
        connect(dev)
    }

    fun rescan(disconnect: Boolean = false) {
        if (!Prefs.watchEnabled || userStopped) return
        reconnectIdx = 0
        if (disconnect) {
            suppressReconnect = true
            disconnectGatt()
        }
        startScan()
    }

    @SuppressLint("MissingPermission")
    private fun safeName(result: ScanResult): String =
        result.scanRecord?.deviceName ?: try {
            result.device.name
        } catch (_: Exception) {
            null
        } ?: ""

    private fun looksLikeWatch(result: ScanResult): Boolean {
        val record = result.scanRecord
        val uuids = record?.serviceUuids?.map { it.uuid.toString().lowercase() } ?: emptyList()
        if (uuids.contains(HryFineProtocol.SERVICE_UUID)) return true
        val name = safeName(result).lowercase()
        if (name.contains("watch") || name.contains("smart") || name.contains("手表")) return true
        if (name.startsWith("b0") || name.startsWith("h2") || name.startsWith("hy")) return true
        val md = record?.manufacturerSpecificData
        if (md != null) {
            for (i in 0 until md.size()) {
                val data = md.valueAt(i) ?: continue
                if (data.size >= 2 && (data[data.size - 2].toInt() and 0xFF) == 0x12 && (data[data.size - 1].toInt() and 0xFF) == 0x34) return true
            }
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        scanner = null
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: android.bluetooth.BluetoothDevice) {
        val current = gatt
        if (current != null && connectedDevice?.address == device.address &&
            snap.state in listOf(STATE_CONNECTING, STATE_BINDING, STATE_CONNECTED)
        ) return
        reconnectScheduled = false
        disconnectGatt()
        bound = false
        suppressReconnect = false
        connectedDevice = device
        val auto = preferAutoConnect && Prefs.watchAddress == device.address
        setState(STATE_CONNECTING, "正在连接 ${safeNameOf(device)}…" + if (auto) "（等待手表可连接）" else "")
        LogStore.log("watch", "连接手表 ${safeNameOf(device)} (${device.address})，autoConnect=$auto")
        try {
            gatt = device.connectGatt(ctx, auto, gattCallback, TRANSPORT_LE)
            main.postDelayed(connectTimeout, if (auto) AUTO_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            setState(STATE_ERROR, "连接失败：" + (e.message ?: "未知错误"))
            scheduleReconnect()
        }
    }

    private fun safeNameOf(device: android.bluetooth.BluetoothDevice): String = try {
        device.name ?: Prefs.watchName.ifBlank { "HryFine 手表" }
    } catch (_: Exception) {
        Prefs.watchName.ifBlank { "HryFine 手表" }
    }

    private const val TRANSPORT_LE = 2

    private fun statusText(status: Int): String = when (status) {
        0 -> "正常"
        8 -> "连接超时"
        19 -> "对端主动断开"
        22 -> "本机主动断开"
        133 -> "GATT 错误"
        257 -> "读取失败"
        else -> ""
    }

    private fun disconnectGatt() {
        val g = gatt
        gatt = null
        notifyChar = null
        writeChar = null
        batteryChar = null
        readQueue.clear()
        readStarted = false
        writeQueue.clear()
        writeBusy = false
        pendingMeasureLabel = null
        pendingMeasureDeadline = 0L
        measureChannelUntil = 0L
        main.removeCallbacks(writeTick)
        connectedDevice = null
        version = 0x01
        features = HryFineProtocol.Features(false, false, false, false, false)
        main.removeCallbacks(readTimeout)
        main.removeCallbacks(connectTimeout)
        reassembler.reset()
        try {
            g?.disconnect()
            g?.close()
        } catch (_: Exception) {
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            // 已被替换或主动关闭的旧连接，回调直接忽略
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                reconnectIdx = 0
                // 注意：不在这里把 preferAutoConnect 复位。手表休眠/息屏会主动断开（status 19），
                // 保留 autoConnect 才能让系统等它重新可连时自动接上，而不是每次都直连失败
                LogStore.log("watch", "GATT 已连接，发现服务")
                connectedAt = System.currentTimeMillis()
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val lived = if (connectedAt > 0) System.currentTimeMillis() - connectedAt else Long.MAX_VALUE
                connectedAt = 0
                quickDrops = if (lived < 4000) quickDrops + 1 else 0
                LogStore.log("watch", "手表连接断开（status=$status ${statusText(status)}，持续 ${lived}ms，连续快速断开 $quickDrops 次）")
                val fatal = suppressReconnect
                suppressReconnect = false
                // 连不上（超时/133）基本都是手表此刻没在广播：后续改用 autoConnect 交给系统等它
                if (status != 0 && status != 19) preferAutoConnect = true
                if (quickDrops >= 3) {
                    // 连续被手表断开：放慢重连节奏，避免高频占用蓝牙
                    reconnectIdx = RECONNECT_DELAYS.lastIndex
                }
                if (snap.state == STATE_BINDING) {
                    LogStore.log("watch", "同步阶段被手表断开")
                }
                disconnectGatt()
                if (Prefs.watchEnabled && !userStopped && !fatal) {
                    setState(STATE_CONNECTING, "手表已断开，准备重连…")
                    scheduleReconnect()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                LogStore.log("watch", "服务发现失败（$status）")
                failAndRetry("服务发现失败（$status），正在重试")
                return
            }
            val nus = g.getService(UUID.fromString(HryFineProtocol.SERVICE_UUID)) ?: run {
                // 偶发的服务发现不全（信号差、GATT 缓存）不能直接清掉已保存的手表，
                // 否则下次打开 App 又要重新扫描选择；连续多次失败才认定选错了设备
                if (++serviceFailCount >= SERVICE_FAIL_LIMIT) {
                    suppressReconnect = true
                    Prefs.watchAddress = ""
                    serviceFailCount = 0
                    disconnectGatt()
                    setState(STATE_ERROR, "该设备不是 HryFine 手表（缺少命令服务），请重新扫描并选择手表")
                } else {
                    LogStore.log("watch", "未找到命令服务（第 $serviceFailCount 次），保留绑定并重试")
                    failAndRetry("手表服务尚未就绪，正在重试（$serviceFailCount/$SERVICE_FAIL_LIMIT）")
                }
                return
            }
            writeChar = nus.getCharacteristic(UUID.fromString(HryFineProtocol.WRITE_UUID))
            notifyChar = nus.getCharacteristic(UUID.fromString(HryFineProtocol.NOTIFY_UUID))
            batteryChar = g.getService(UUID.fromString(HryFineProtocol.BATTERY_SERVICE_UUID))
                ?.getCharacteristic(UUID.fromString(HryFineProtocol.BATTERY_CHAR_UUID))
            val w = writeChar
            val n = notifyChar
            if (w == null || n == null) {
                if (++serviceFailCount >= SERVICE_FAIL_LIMIT) {
                    suppressReconnect = true
                    Prefs.watchAddress = ""
                    serviceFailCount = 0
                    disconnectGatt()
                    setState(STATE_ERROR, "手表命令通道不完整，请换一个设备试试")
                } else {
                    LogStore.log("watch", "命令通道不完整（第 $serviceFailCount 次），保留绑定并重试")
                    failAndRetry("手表命令通道尚未就绪，正在重试（$serviceFailCount/$SERVICE_FAIL_LIMIT）")
                }
                return
            }
            reassembler.reset()
            main.removeCallbacks(connectTimeout)
            val subscribed = try {
                g.setCharacteristicNotification(n, true)
            } catch (_: Exception) {
                false
            }
            if (!subscribed) LogStore.log("watch", "本地开启通知失败，仍尝试写入描述符")
            val desc = n.getDescriptor(DescriptorCccd)
            if (desc != null) {
                desc.value = notifyValueFor(n)
                val ok = try {
                    g.writeDescriptor(desc)
                } catch (_: Exception) {
                    false
                }
                if (!ok) {
                    LogStore.log("watch", "订阅通知描述符写入失败，直接读取设备信息")
                    startReads()
                }
            } else {
                startReads()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            main.removeCallbacks(writeTick)
            writeBusy = false
            pumpWrite()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt) return
            if (descriptor.uuid == DescriptorCccd) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    LogStore.log("watch", "通知订阅失败（$status），直接读取设备信息")
                }
                startReads()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            main.removeCallbacks(readTimeout)
            if (status == BluetoothGatt.GATT_SUCCESS) handleRead(ch.uuid, ch.value ?: ByteArray(0))
            readNext()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (g !== gatt) return
            handleNotify(ch.value ?: ByteArray(0))
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (g !== gatt) return
            main.removeCallbacks(readTimeout)
            if (status == BluetoothGatt.GATT_SUCCESS) handleRead(ch.uuid, value)
            readNext()
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (g !== gatt) return
            handleNotify(value)
        }
    }

    private val DescriptorCccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** 有 notify 属性用通知，只有 indicate 时用指示 */
    private fun notifyValueFor(ch: BluetoothGattCharacteristic): ByteArray =
        if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }

    private fun startReads() {
        if (readStarted) return
        readStarted = true
        setState(STATE_BINDING, "读取设备信息…")
        val g = gatt ?: return
        readQueue = ArrayDeque(
            listOfNotNull(
                g.getService(UUID.fromString(HryFineProtocol.DIS_SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(HryFineProtocol.CHAR_PROTOCOL)),
                g.getService(UUID.fromString(HryFineProtocol.DIS_SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(HryFineProtocol.CHAR_FEATURES)),
                g.getService(UUID.fromString(HryFineProtocol.DIS_SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(HryFineProtocol.CHAR_FIRMWARE)),
                g.getService(UUID.fromString(HryFineProtocol.DIS_SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(HryFineProtocol.CHAR_MODEL)),
                batteryChar,
            ),
        )
        readNext()
    }

    @SuppressLint("MissingPermission")
    private fun readNext() {
        val g = gatt ?: return
        val ch = readQueue.removeFirstOrNull()
        if (ch == null) {
            beginSession()
            return
        }
        main.removeCallbacks(readTimeout)
        val started = try {
            g.readCharacteristic(ch)
        } catch (e: Exception) {
            LogStore.log("watch", "读取 ${ch.uuid} 失败：" + (e.message ?: "未知错误"))
            false
        }
        if (started) main.postDelayed(readTimeout, 900) else main.postDelayed({ readNext() }, 60)
    }

    private fun handleRead(uuid: UUID, value: ByteArray) {
        when (uuid) {
            UUID.fromString(HryFineProtocol.CHAR_PROTOCOL) -> {
                val text = String(value, Charsets.UTF_8).trim()
                HryFineProtocol.parseProtocolVersion(text)?.let { version = it }
                snap = snap.copy(protocol = text)
            }
            UUID.fromString(HryFineProtocol.CHAR_FEATURES) -> features = HryFineProtocol.parseFeatures(value)
            UUID.fromString(HryFineProtocol.CHAR_FIRMWARE) -> {
                val text = printable(value)
                // 部分手表 2A26 存的是纯数字编号，真正的固件版本在 0xF3 设备信息里
                if (text.any { it.isLetter() || it == '.' || it == '-' }) lastFirmware = text
            }
            UUID.fromString(HryFineProtocol.CHAR_MODEL) -> lastProject = printable(value)
            UUID.fromString(HryFineProtocol.BATTERY_CHAR_UUID) -> snap = snap.copy(battery = value.firstOrNull()?.toInt()?.and(0xFF) ?: -1)
        }
        publish()
    }

    private fun beginSession() {
        if (snap.state == STATE_CONNECTED) return
        setState(STATE_BINDING, "正在同步手表数据…")
        // 该固件绑定不需要在手表上确认，也不强制要求绑定回包：
        // 设备信息读取成功就进入已连接，先只发只读请求，确认链路稳定后再补校时
        main.postDelayed({ if (gatt != null && snap.state == STATE_BINDING) finishSession() }, 300)
    }

    /** 手表主动确认/同意绑定（部分固件会在数据同步前后发来），只做记录与配对开关 */
    private fun onBound() {
        if (bound) return
        bound = true
        LogStore.log("watch", "手表确认绑定")
        writeFrame(HryFineProtocol.GROUP_GENERAL, HryFineProtocol.SUB_PAIRING, byteArrayOf(0x02))
        quickDrops = 0
        if (snap.state != STATE_CONNECTED) finishSession()
    }

    private fun finishSession() {
        if (snap.state == STATE_CONNECTED) return
        val dev = connectedDevice
        if (dev != null) {
            Prefs.watchAddress = dev.address
            val name = safeNameOf(dev)
            if (!Prefs.watchNameManual && name.isNotBlank()) Prefs.watchName = name
            snap = snap.copy(address = dev.address, name = Prefs.watchName)
        }
        // 连上过一次就说明绑定信息有效，清掉失败计数
        serviceFailCount = 0
        // 每次新连接都重新按开关核对一次手表睡眠设置（重连后设置可能已被手表还原）
        sleepMonitorApplied = false
        main.removeCallbacks(connectTimeout)
        setState(STATE_CONNECTED, "已连接")
        snap = snap.copy(updatedAt = System.currentTimeMillis())
        publish()
        requestBattery()
        main.postDelayed({ if (snap.state == STATE_CONNECTED) writeFrame(HryFineProtocol.GROUP_DEVICE_INFO, 0x00) }, 1200)
        main.postDelayed({ if (snap.state == STATE_CONNECTED) syncHealth() }, 2000)
        startStepTick()
        main.postDelayed({
            if (snap.state == STATE_CONNECTED) {
                writeFrame(HryFineProtocol.GROUP_SETTINGS, HryFineProtocol.SUB_SETTINGS_QUERY)
            }
        }, 5000)
        main.postDelayed({
            if (snap.state == STATE_CONNECTED) {
                writeFrame(HryFineProtocol.GROUP_GENERAL, HryFineProtocol.SUB_TIME_SYNC, HryFineProtocol.packDateTime(System.currentTimeMillis()))
            }
        }, 9000)
        main.postDelayed({ if (snap.state == STATE_CONNECTED) requestBattery() }, 12000)
    }

    private fun requestBattery() {
        val g = gatt ?: return
        val ch = batteryChar ?: return
        try {
            g.readCharacteristic(ch)
        } catch (_: Exception) {
        }
    }

    /** 当前是否已保存手表 */
    fun hasSavedDevice(): Boolean = Prefs.watchAddress.isNotBlank()

    /** 自定义手表名称：卡片、上报与插件展示都用这个名称 */
    fun renameWatch(name: String) {
        val trimmed = name.trim().take(24)
        if (trimmed.isEmpty()) return
        Prefs.watchName = trimmed
        Prefs.watchNameManual = true
        LogStore.log("watch", "手表名称改为 $trimmed")
        publish()
    }

    /** 解除绑定：通知手表解绑、取消系统配对，并清除本地保存的手表 */
    @SuppressLint("MissingPermission")
    fun unbind() {
        val dev = connectedDevice ?: try {
            Prefs.watchAddress.takeIf { it.isNotBlank() }?.let { adapter()?.getRemoteDevice(it) }
        } catch (_: Exception) {
            null
        }
        if (snap.state == STATE_CONNECTED) {
            writeFrame(HryFineProtocol.GROUP_UNBIND, 0x00)
            LogStore.log("watch", "已向手表发送解绑指令")
        }
        suppressReconnect = true
        connectedAt = 0
        quickDrops = 0
        serviceFailCount = 0
        preferAutoConnect = false
        reconnectScheduled = false
        main.postDelayed({
            try {
                if (dev != null && dev.bondState != BluetoothDevice.BOND_NONE) {
                    // removeBond 未暴露在公开 SDK，按反射调用
                    BluetoothDevice::class.java.getMethod("removeBond").invoke(dev)
                }
            } catch (e: Exception) {
                LogStore.log("watch", "取消系统配对失败：" + (e.message ?: "未知错误"))
            }
            Prefs.watchAddress = ""
            Prefs.watchName = ""
            bound = false
            disconnectGatt()
            setState(STATE_ERROR, "已解除绑定，可重新扫描选择手表")
        }, 700)
    }

    /** 触发手表测量：心率 / 血压 / 血氧 */
    fun measureHeartRate() = measure(HryFineProtocol.SUB_MEASURE_HEART)

    fun measureBloodPressure() = measure(HryFineProtocol.SUB_MEASURE_BP)

    fun measureSpo2() = measure(HryFineProtocol.SUB_MEASURE_SPO2)

    private var pendingMeasureLabel: String? = null
    /** 完整同步的占用截止时间：期间定时刷新让路，避免插进去的结束包截断数据流 */
    @Volatile private var syncBusyUntil = 0L
    /** 每轮同步的令牌，旧轮次的延时任务靠它自动作废 */
    private var syncToken = 0
    private var historyRequested = false
    private var syncFinished = false
    private var syncForceReport = true
    private var syncStepsBefore: Int? = null
    /** 最近一次收到睡眠帧的时间：手表只在连接后推一次睡眠，靠它判断数据是否过期 */
    private var sleepFrameAt = 0L
    /** 这轮同步是否在等睡眠：等不到就重连一次（手表连接后只推一次睡眠，重连才会重推） */
    private var wantSleepRefresh = false
    private var lastSleepReconnectAt = 0L
    /** 为避免频繁重连：手动同步 5 分钟一次，自动同步 1 小时一次 */
    private var sleepReconnectCooldown = 5 * 60_000L
    /** 手表回报的睡眠监测窗口（开关 + 起止分钟） */
    private var sleepWindow: HryFineProtocol.SleepWindow? = null
    /** 本次连接是否已经按开关处理过手表睡眠设置，避免反复写配置 */
    private var sleepMonitorApplied = false
    /** 夜间补拉的节流时间 */
    private var lastSleepPumpAt = 0L
    private var pendingMeasureDeadline = 0L
    /** 测量通道占用截止时间（只挡新测量，不挡结果回传） */
    @Volatile private var measureChannelUntil = 0L

    private fun measure(sub: Int): Boolean {
        // 只看「通道锁」：正在同步 或 上一条测量还在 40 秒占位期内。
        // 结果是否已回不影响能否发起新测量——真卡住的固件不该把通道锁死两分钟。
        if (snap.state != STATE_CONNECTED ||
            System.currentTimeMillis() < syncBusyUntil ||
            System.currentTimeMillis() < measureChannelUntil) return false
        val label = when (sub) {
            HryFineProtocol.SUB_MEASURE_HEART -> "心率"
            HryFineProtocol.SUB_MEASURE_BP -> "血压"
            HryFineProtocol.SUB_MEASURE_SPO2 -> "血氧"
            else -> "健康"
        }
        pendingMeasureLabel = label
        measureChannelUntil = System.currentTimeMillis() + MEASURE_CHANNEL_BUSY_MS
        pendingMeasureDeadline = System.currentTimeMillis() + MEASURE_TIMEOUT_MS
        val deadline = pendingMeasureDeadline
        main.postDelayed({
            if (pendingMeasureDeadline == deadline) pendingMeasureLabel = null
        }, MEASURE_TIMEOUT_MS)
        writeFrame(HryFineProtocol.GROUP_GENERAL, sub, byteArrayOf(0x01))
        LogStore.log("watch", "请求测量 sub=%02X（%s），完成后将即时上报".format(sub, label))
        return true
    }

    /** 测量结果落地后通知服务端补一次上报；超时未回则放弃，避免状态残留 */
    private fun notifyMeasuredIfPending(label: String) {
        val pending = pendingMeasureLabel ?: return
        if (pending != label) return
        if (System.currentTimeMillis() > pendingMeasureDeadline) {
            pendingMeasureLabel = null
            return
        }
        pendingMeasureLabel = null
        LogStore.log("watch", "测量结果已更新（$label），触发即时上报")
        main.post { measureListeners.forEach { it(label) } }
    }

    /** 跨天后先清掉昨天的步数/距离/消耗，避免手表未回包时把旧值继续当成今天的数据 */
    private var stepsDay = ""
    private fun resetIfNewDay() {
        val today = java.time.LocalDate.now().toString()
        if (stepsDay == today) return
        val first = stepsDay.isEmpty()
        stepsDay = today
        if (first) return
        snap = snap.copy(steps = -1, distanceM = -1, kcal = -1)
        health = health.copy(steps = null, distanceM = null, kcal = null, hourlySteps = null)
        LogStore.log("watch", "跨天，已清空昨日步数")
        publish()
    }

    /**
     * 完整同步，严格照官方的握手顺序：
     *   0x05/0x06（打开实时步数）→ 等手表 ACK cmd=6 → 0x05/0x01（请给全部历史）
     *   → 手表逐条推送（每条都要 ACK）→ 0x05/0x08（历史结束）
     * 官方是收到 ACK 才发 0x05/0x01 的，直接连发会让手表把 0x01 当成重复请求丢掉，
     * 表现为「有时候能同步到、有时候什么也没有」。
     */
    private fun syncHealth(forceReport: Boolean = true) {
        if (snap.state != STATE_CONNECTED || pendingMeasureLabel != null) return
        resetIfNewDay()
        // 每轮同步前清空活动类字段（步数/距离/消耗），保留心率血压等最近测量值。
        // 背景：整天总计（0x0C）并非每次都会回包，若不清空，上一轮的旧步数会一直
        // 挡住这一轮按小时汇总（0x02）算出的新值，表现为步数停在首次连接时的数字。
        health = health.copy(steps = null, distanceM = null, kcal = null, hourlySteps = null)
        val token = ++syncToken
        historyRequested = false
        syncFinished = false
        syncForceReport = forceReport
        syncStepsBefore = snap.steps
        // 一轮同步最长 16 秒，期间定时刷新与其它轮同步都让路
        syncBusyUntil = System.currentTimeMillis() + 25_000L
        writeFrame(HryFineProtocol.GROUP_SPORTS, HryFineProtocol.SUB_HEALTH_REALTIME_STEP, byteArrayOf(0x01))
        // 手表不回 ACK 时 1.5 秒兜底，避免个别固件因为没有 ACK 就永远不发起同步
        main.postDelayed({ requestHistory(token) }, 1_500L)
    }

    /** 发出「请给全部历史」，并安排本轮收尾；token 变化说明已发起新一轮，旧定时器作废 */
    private fun requestHistory(token: Int) {
        if (token != syncToken || historyRequested) return
        if (snap.state != STATE_CONNECTED) return
        historyRequested = true
        LogStore.log("watch", "开始拉取手表历史数据")
        writeFrame(HryFineProtocol.GROUP_SPORTS, HryFineProtocol.SUB_HEALTH_SYNC)
        // 步数/心率/血压再点名要一次：官方只靠 0x01 推送，个别固件漏推这几类时有个兜底。
        // 睡眠与血氧只能由手表在历史流里主动推（0x09/0x0E 是推送类型，不是请求），点发没有意义
        val nudges = listOf(
            HryFineProtocol.SUB_HEALTH_TODAY,
            HryFineProtocol.SUB_HEALTH_TODAY_TOTAL,
            HryFineProtocol.SUB_HEALTH_HOURLY,
            0x04,
            0x05,
            // 睡眠历史：官方 App 没用这个子命令，但个别固件支持它重推一次睡眠
            HryFineProtocol.SUB_HEALTH_SLEEP_HISTORY,
        )
        nudges.forEachIndexed { i, sub ->
            main.postDelayed({
                if (token == syncToken && !syncFinished && snap.state == STATE_CONNECTED) {
                    writeFrame(HryFineProtocol.GROUP_SPORTS, sub)
                }
            }, 1_200L + 500L * i)
        }
        main.postDelayed({ finishSync(token) }, 16_000L)
    }

    /** 本轮收尾：补结束包、刷新界面、按需上报。重复调用无副作用 */
    private fun finishSync(token: Int) {
        if (token != syncToken || syncFinished) return
        syncFinished = true
        if (snap.state == STATE_CONNECTED) {
            writeFrame(HryFineProtocol.GROUP_SPORTS, HryFineProtocol.SUB_HEALTH_END)
        }
        // 手表自己发过结束包就再等 1.5 秒收尾，让紧跟着的最后几帧也能落库
        snap = snap.copy(updatedAt = System.currentTimeMillis())
        publish()
        LogStore.log("watch", "手表数据同步完成：" + describe(snap))
        // 定时刷新只在步数变化时上报，避免把上报频率抬到 1 分钟一次
        if (syncForceReport || snap.steps != syncStepsBefore) notifySynced()
        // 手动同步在等睡眠却没等到：重连一次（手表每次连接只推一次睡眠）
        if (wantSleepRefresh) {
            wantSleepRefresh = false
            val now = System.currentTimeMillis()
            if (now - lastSleepReconnectAt > sleepReconnectCooldown) {
                lastSleepReconnectAt = now
                main.postDelayed({ restartForSleepSync() }, 1_000L)
            }
        }
    }

    /** 断开后立即重连：手表在每次连接建立后会重新推送睡眠，效果等同重进 App */
    private fun restartForSleepSync() {
        if (!Prefs.watchEnabled || userStopped) return
        val addr = Prefs.watchAddress
        if (addr.isBlank()) return
        val dev = try {
            adapter()?.getRemoteDevice(addr)
        } catch (e: Exception) {
            LogStore.log("watch", "重连取睡眠失败：" + (e.message ?: "未知错误"))
            null
        } ?: return
        LogStore.log("watch", "本轮同步没有拿到睡眠，重连手表重新拉取")
        val old = gatt
        gatt = null
        try {
            old?.disconnect()
        } catch (_: Exception) {
        }
        try {
            old?.close()
        } catch (_: Exception) {
        }
        main.postDelayed({
            if (Prefs.watchEnabled && !userStopped) connect(dev)
        }, 1_000L)
    }

    /** 昨天与今天的 yyyyMMdd，用于丢弃历史流里的旧日期记录 */
    private fun dateKey(daysAgo: Int): Int {
        val c = java.util.Calendar.getInstance()
        c.add(java.util.Calendar.DAY_OF_MONTH, -daysAgo)
        return c.get(java.util.Calendar.YEAR) * 10000 +
            (c.get(java.util.Calendar.MONTH) + 1) * 100 +
            c.get(java.util.Calendar.DAY_OF_MONTH)
    }

    @SuppressLint("MissingPermission")
    private fun writeFrame(group: Int, sub: Int, payload: ByteArray = ByteArray(0)) {
        if (gatt == null || writeChar == null) return
        val bytes = HryFineProtocol.encode(group, sub, payload, version)
        val label = "group=%02X sub=%02X".format(group, sub)
        LogStore.log("watch", "发送 $label 长度 ${payload.size}")
        var at = 0
        while (at < bytes.size) {
            val end = minOf(at + CHUNK_SIZE, bytes.size)
            writeQueue.addLast(bytes.copyOfRange(at, end) to label)
            at = end
        }
        pumpWrite()
    }

    private fun enqueueAck(frame: HryFineProtocol.Frame) {
        if (gatt == null || writeChar == null) return
        writeQueue.addLast(HryFineProtocol.ack(frame) to "ack group=%02X sub=%02X".format(frame.group, frame.sub))
        pumpWrite()
    }

    @SuppressLint("MissingPermission")
    private fun writeBytes(g: BluetoothGatt, ch: BluetoothGattCharacteristic, bytes: ByteArray, label: String): Boolean {
        return try {
            ch.writeType = writeTypeFor(ch)
            ch.value = bytes
            g.writeCharacteristic(ch)
        } catch (e: Exception) {
            LogStore.log("watch", "发送指令失败 $label：" + (e.message ?: "未知错误"))
            false
        }
    }

    /** 与参考实现一致：只有不支持无响应写时才用带响应写 */
    private fun writeTypeFor(ch: BluetoothGattCharacteristic): Int {
        val props = ch.properties
        val noResponse = props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val response = props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        return if (response && !noResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
    }

    private fun handleNotify(chunk: ByteArray) {
        // 蓝牙回调在 binder 线程，统一投递到主线程串行处理，避免重组与写队列竞争
        main.post { onChunk(chunk) }
    }

    private fun onChunk(chunk: ByteArray) {
        for (raw in reassembler.feed(chunk)) {
            val frame = HryFineProtocol.parse(raw) ?: continue
            onFrameMain(frame)
        }
    }

    private fun onFrameMain(frame: HryFineProtocol.Frame) {
        if (frame.isAck) {
            LogStore.log("watch", "收到 ACK %02X/%02X 状态 %d".format(frame.group, frame.sub, frame.payload.lastOrNull()?.toInt()?.and(0xFF) ?: -1))
        } else {
            enqueueAck(frame)
        }
        handleFrame(frame)
    }

    private fun handleFrame(frame: HryFineProtocol.Frame) {
        if (!frame.isAck) {
            // 测量/健康类帧把整段载荷都记下来：新指标（尿酸/血脂）字段布局要靠实测字节定位
            val full = frame.group == HryFineProtocol.GROUP_GENERAL || frame.group == HryFineProtocol.GROUP_SPORTS
            val hex = if (full) {
                frame.payload.joinToString("") { "%02X".format(it) }
            } else {
                frame.payload.take(24).joinToString("") { "%02X".format(it) }
            }
            LogStore.log("watch", "收到 %02X/%02X 长度 %d%s".format(frame.group, frame.sub, frame.payload.size, if (hex.isEmpty()) "" else " 数据 $hex"))
        }
        when (frame.group) {
            HryFineProtocol.GROUP_SETTINGS -> if (!frame.isAck && frame.sub == HryFineProtocol.SUB_SETTINGS_REPLY) {
                settings = HryFineProtocol.parseSettings(frame.payload)
                snap = snap.copy(
                    sedentaryOn = settings[0x03]?.firstOrNull()?.let { (it.toInt() and 0xFF) != 0 },
                    raiseWristOn = settings[0x07]?.firstOrNull()?.let { (it.toInt() and 0xFF) != 0 },
                )
                // 睡眠监测是手表自己按窗口统计的：开关关掉时手表不会生成任何睡眠记录，
                // 客户端再请求也拿不到，所以按用户开关决定是否替它打开/放宽窗口
                HryFineProtocol.parseSleepWindow(settings[0x05])?.let { w ->
                    sleepWindow = w
                    LogStore.log("watch", "手表睡眠监测 " + w.describe())
                    applySleepMonitor(w)
                }
                publish()
            }
            HryFineProtocol.GROUP_SPORTS -> {
                if (frame.isAck) {
                    // 官方流程：手表 ACK「实时步数」命令之后才发「同步全部历史」
                    if (frame.sub == HryFineProtocol.SUB_HEALTH_REALTIME_STEP) requestHistory(syncToken)
                } else if (frame.sub == HryFineProtocol.SUB_HEALTH_END) {
                    // 0x08 是手表自己发出的历史结束标记，收到就提前收尾
                    LogStore.log("watch", "手表历史数据流已结束")
                    val token = syncToken
                    main.postDelayed({ finishSync(token) }, 1_500L)
                } else {
                    val before = health.sleepLightMin ?: health.sleepEstimatedMin
                    health = HryFineProtocol.decodeHealth(frame.sub, frame.payload, health, dateKey(1))
                    if (frame.sub == 0x09 && (health.sleepLightMin != null || health.sleepEstimatedMin != null)) {
                        val after = health.sleepLightMin ?: health.sleepEstimatedMin
                        if (after != before) sleepFrameAt = System.currentTimeMillis()
                        wantSleepRefresh = false
                        LogStore.log("watch", "睡眠解析：" + describeSleep(health))
                    }
                    applyHealth()
                    // 只依据本帧实际包含的有效值完成测量，相同读数也属于新结果。
                    val measured = HryFineProtocol.decodeHealth(frame.sub, frame.payload)
                    if (measured.heartRate != null) notifyMeasuredIfPending("心率")
                    if (measured.bpSys != null && measured.bpDia != null) notifyMeasuredIfPending("血压")
                    if (measured.spo2 != null) notifyMeasuredIfPending("血氧")
                }
            }
            HryFineProtocol.GROUP_DEVICE_INFO -> if (!frame.isAck) {
                HryFineProtocol.parseDeviceInfo(frame.payload)?.let {
                    if (it.firmware.isNotBlank()) lastFirmware = it.firmware
                    if (it.project.isNotBlank()) lastProject = it.project
                    publish()
                }
            }
            HryFineProtocol.GROUP_BIND -> if (!bound && frame.isAck) {
                if ((frame.payload.lastOrNull()?.toInt()?.and(0xFF)) == 0x01) onBound()
            }
            HryFineProtocol.GROUP_BAND_INFO -> if (!frame.isAck) {
                LogStore.log("watch", "手表请求系统配对，开始创建绑定")
                val dev = connectedDevice
                if (dev != null) {
                    try {
                        if (dev.bondState != android.bluetooth.BluetoothDevice.BOND_BONDED) dev.createBond()
                    } catch (e: Exception) {
                        LogStore.log("watch", "创建系统配对失败：" + (e.message ?: "未知错误"))
                    }
                }
            }
            HryFineProtocol.GROUP_BUTTONS -> if (!frame.isAck) {
                when (frame.sub) {
                    HryFineProtocol.SUB_BIND_ACCEPT -> {
                        val first = frame.payload.firstOrNull()?.toInt()?.and(0xFF) == 0x01
                        LogStore.log("watch", "手表同意绑定" + if (first) "（首次绑定）" else "")
                        if (!bound) onBound()
                    }
                    HryFineProtocol.SUB_BIND_REJECT -> {
                        // 手表拒绝绑定：保留已保存的地址（不再因为一次拒绝就丢掉持久化），
                        // 只停止自动重连，交给用户决定是重新扫描还是在手表上同意
                        LogStore.log("watch", "手表拒绝绑定，已停止自动重连")
                        suppressReconnect = true
                        disconnectGatt()
                        setState(STATE_ERROR, "手表拒绝绑定，请在手表上同意后点「重新扫描」")
                    }
                    else -> {
                        val label = when (frame.sub) {
                            0x01 -> "查找手机"
                            0x02 -> "遥控拍照"
                            0x0A -> "音乐播放"
                            0x0B -> "音乐暂停"
                            0x0C -> "音乐上一首"
                            0x0D -> "音乐下一首"
                            else -> "按键事件 0x%02X".format(frame.sub)
                        }
                        LogStore.log("watch", "手表事件：$label")
                    }
                }
            }
        }
    }

    private fun applyHealth() {
        // 总时长：有分段就按分段相加，只有起止时间时用手表给的估算值
        val total = when {
            health.sleepLightMin != null -> (health.sleepLightMin ?: 0) + (health.sleepDeepMin ?: 0)
            health.sleepEstimatedMin != null -> health.sleepEstimatedMin
            else -> null
        }?.takeIf { it in 1..1440 }
        snap = snap.copy(
            steps = health.steps ?: health.hourlySteps ?: snap.steps,
            distanceM = health.distanceM ?: snap.distanceM,
            kcal = health.kcal ?: snap.kcal,
            heartRate = health.heartRate ?: snap.heartRate,
            bpSys = health.bpSys ?: snap.bpSys,
            bpDia = health.bpDia ?: snap.bpDia,
            spo2 = health.spo2 ?: snap.spo2,
            sleepMin = total ?: snap.sleepMin,
            sleepLightMin = if (health.sleepEstimatedMin != null) snap.sleepLightMin
                else (health.sleepLightMin ?: snap.sleepLightMin),
            sleepDeepMin = if (health.sleepEstimatedMin != null) snap.sleepDeepMin
                else (health.sleepDeepMin ?: snap.sleepDeepMin),
            sleepAwakeMin = health.sleepAwakeMin ?: snap.sleepAwakeMin,
            sleepStartMin = health.sleepStartMin ?: snap.sleepStartMin,
            sleepEndMin = health.sleepEndMin ?: snap.sleepEndMin,
            sleepDateKey = health.sleepDateKey ?: snap.sleepDateKey,
            sleepEstimated = when {
                health.sleepEstimatedMin != null -> true
                health.sleepLightMin != null -> false
                else -> snap.sleepEstimated
            },
            sleepAt = if (sleepFrameAt > 0) sleepFrameAt else snap.sleepAt,
        )
        publish()
    }

    /** 日志用：把一份睡眠数据描述成「总时长 + 分段 + 起止 + 日期」 */
    private fun describeSleep(h: HryFineProtocol.Health): String {
        val total = (h.sleepLightMin ?: 0) + (h.sleepDeepMin ?: 0)
        val head = if (h.sleepEstimatedMin != null) {
            "总 ${h.sleepEstimatedMin} 分（手表只回起止时间）"
        } else {
            "浅睡 ${h.sleepLightMin ?: 0} 分，深睡 ${h.sleepDeepMin ?: 0} 分，清醒 ${h.sleepAwakeMin ?: 0} 分，合计 $total 分"
        }
        val span = if (h.sleepStartMin != null && h.sleepEndMin != null) {
            " %02d:%02d-%02d:%02d".format(h.sleepStartMin / 60, h.sleepStartMin % 60, h.sleepEndMin / 60, h.sleepEndMin % 60)
        } else ""
        val day = h.sleepDateKey?.let { " ${it / 10000}-%02d-%02d".format((it / 100) % 100, it % 100) } ?: ""
        return head + span + day
    }

    /** 连接期间每分钟刷新一次步数/距离/消耗，避免只有首次连接时同步过一次 */
    private var stepTicking = false
    private val stepTick = object : Runnable {
        override fun run() {
            if (snap.state != STATE_CONNECTED) {
                stepTicking = false
                return
            }
            // 测量进行中先让路，避免请求交错导致回包被当成测量结果
            if (pendingMeasureLabel != null) {
                main.postDelayed(this, 15_000L)
                return
            }
            // 同步进行中先让路：插进去的请求会把正在推送的历史数据流打断
            if (System.currentTimeMillis() < syncBusyUntil) {
                main.postDelayed(this, 15_000L)
                return
            }
            syncHealth(forceReport = false)
            maybePumpSleep()
            main.postDelayed(this, STEP_REFRESH_MS)
        }
    }

    /** 只允许存在一条定时链，重连后重复调用不会叠加 */
    private fun startStepTick() {
        if (stepTicking) return
        stepTicking = true
        main.postDelayed(stepTick, STEP_REFRESH_MS)
    }

    private fun scheduleReconnect() {
        if (!Prefs.watchEnabled || userStopped) return
        if (reconnectScheduled) return
        reconnectScheduled = true
        val delay = RECONNECT_DELAYS[reconnectIdx.coerceAtMost(RECONNECT_DELAYS.lastIndex)]
        reconnectIdx++
        LogStore.log("watch", "${delay / 1000} 秒后重连手表")
        main.postDelayed({
            reconnectScheduled = false
            connectSavedOrScan()
        }, delay)
    }

    private fun setState(state: String, detail: String) {
        snap = snap.copy(state = state, detail = detail, enabled = Prefs.watchEnabled)
        publish()
    }

    private fun publish() {
        snap = snap.copy(
            enabled = Prefs.watchEnabled,
            name = Prefs.watchName,
            address = Prefs.watchAddress,
            firmware = lastFirmware.ifBlank { snap.firmware },
            project = lastProject.ifBlank { snap.project },
            protocol = if (snap.protocol.isBlank()) version.toString() else snap.protocol,
            features = describeFeatures(),
        )
        val s = snap
        main.post { listeners.forEach { it(s) } }
    }

    private fun describeFeatures(): String {
        if (!features.valid) return ""
        val list = mutableListOf<String>()
        if (features.sdk) list += "挑战绑定"
        if (features.deviceInfo) list += "设备信息"
        if (features.medicine) list += "吃药提醒"
        if (features.drinkWater) list += "喝水提醒"
        return list.joinToString("、")
    }

    private fun printable(bytes: ByteArray): String =
        String(bytes, Charsets.UTF_8).filter { it.code in 32..126 || it.code in 0x4E00..0x9FFF }.trim()

    private fun describe(s: Snapshot): String {
        val parts = mutableListOf<String>()
        if (s.battery >= 0) parts += "电量=${s.battery}%"
        if (s.steps >= 0) parts += "步数=${s.steps}"
        if (s.distanceM >= 0) parts += "距离=${s.distanceM}米"
        if (s.heartRate >= 0) parts += "心率=${s.heartRate}"
        if (s.spo2 >= 0) parts += "血氧=${s.spo2}%"
        if (s.sleepMin >= 0) parts += "睡眠=${s.sleepMin}分钟"
        return parts.joinToString(" ")
    }
}
