package com.mugshot.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.mugshot.app.watch.WatchManager

/**
 * 设备状态上报前台服务（specialUse 类型）。
 *
 * 使用 specialUse 而非 dataSync：Android 15 的 dataSync 有每日约 6 小时配额，
 * 超时会被系统停止，典型表现是"滑到后台一段时间就断开"；specialUse 无此配额。
 * 另外三重保活：
 *  - START_STICKY + onTaskRemoved 重新拉起
 *  - 每 30 分钟看门狗闹钟（WatchdogReceiver）检查服务存活
 *  - Shizuku 已授权时应用 Doze 白名单 / 待机桶 active / 后台运行放行
 * 服务被停后仍有 WorkManager HTTP 兜底上报（ReportWorker → POST /api/v1/report）。
 */
class ReportService : Service(), WsClient.Listener {

    companion object {
        const val CHANNEL_ID = "mugshot_status"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.mugshot.app.START"
        const val ACTION_STOP = "com.mugshot.app.STOP"

        /** 手表忙时最多排队等这么久（服务端默认等 130 秒，这里留足余量） */
        private const val MEASURE_QUEUE_BUDGET_MS = 60_000L
        /** 排队重试间隔 */
        private const val MEASURE_RETRY_INTERVAL_MS = 2_500L
        /** 触发成功后等手表回结果的上限：手表测量锁 45 秒，再留 30 秒余量 */
        private const val MEASURE_RESULT_TIMEOUT_MS = 75_000L

        @Volatile
        var isRunning = false
            private set

        // 当前活跃的服务实例：供 companion 直接操作服务内的 WS 客户端
        @Volatile
        private var activeService: ReportService? = null

        /** 服务内 WS 客户端当前连接状态（供首页直接读取） */
        @Volatile
        var currentState: String = WsClient.STATE_OFFLINE
            private set

        // 界面订阅者：服务连接状态变化时实时回调，首页无需等到 onResume 才刷新。
        // 回调可能来自 WS 的后台线程，订阅方自行切回主线程。
        private val listeners = java.util.concurrent.CopyOnWriteArrayList<WsClient.Listener>()

        fun addListener(l: WsClient.Listener) {
            if (!listeners.contains(l)) listeners.add(l)
        }

        fun removeListener(l: WsClient.Listener) {
            listeners.remove(l)
        }

        fun start(ctx: Context) {
            val intent = Intent(ctx, ReportService::class.java).setAction(ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (e: Exception) {
                // 后台拉起前台服务在部分系统上会被限制，失败不应导致崩溃
                LogStore.log("service", "拉起上报服务失败：" + (e.message ?: "未知错误"))
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, ReportService::class.java))
            } catch (e: Exception) {
                LogStore.log("service", "停止上报服务失败：" + (e.message ?: "未知错误"))
            }
        }

        /** App 回到前台时调用：服务 WS 若在退避等待则跳过剩余等待立即重连 */
        fun reconnectNow() {
            activeService?.wsClient?.reconnectNow()
        }
    }

    private var wsClient: WsClient? = null

    /** 服务端测量命令的 request_id：结果落地后带着它上报，服务端据此把结果返回给调用方 */
    private val measureHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingMeasureRequestId: String? = null
    private var pendingMeasureLabel: String? = null
    // 手表忙碌（自己正在测量/同步）时的排队状态：不立刻拒绝服务端命令，
    // 而是每 2.5 秒重试一次，直到手表空闲或超出等待预算
    private var queuedMeasureRequestId: String? = null
    private var queuedMeasureLabel: String? = null

    /** 手表测量完成回调：服务存活时立刻补一次上报，界面是否在前台都不影响 */
    private val measuredListener: (String) -> Unit = { label ->
        val rid = if (pendingMeasureLabel == label) pendingMeasureRequestId else null
        if (rid != null) {
            pendingMeasureRequestId = null
            pendingMeasureLabel = null
        }
        wsClient?.reportNow("手表${label}测量完成", rid)
    }

    /** 手表健康数据同步完成回调：同步拿到新步数后立即上报，插件无需等下一轮定时上报 */
    private val syncedListener: () -> Unit = {
        wsClient?.reportNow("手表数据同步完成")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        activeService = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LogStore.log("service", "收到停止指令（startId=$startId）")
            stopSelf()
            return START_NOT_STICKY
        }
        // null intent = 系统重启服务（START_STICKY），或首次启动：都直接初始化
        if (!Prefs.consent) {
            LogStore.log("service", "未同意隐私政策，不启动上报")
            stopSelf()
            return START_NOT_STICKY
        }
        val alreadyRunning = isRunning
        if (!alreadyRunning) {
            LogStore.markRestart(
                if (intent == null) "启动（系统重建，START_STICKY）" else "启动（第 $startId 次）"
            )
        }
        val notif = buildNotification(getString(R.string.service_connecting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        scheduleWatchdog()
        applyShizukuOptimizationsOnce()

        if (alreadyRunning && wsClient != null) return START_STICKY
        wsClient?.stop()
        wsClient = WsClient(applicationContext, this).also {
            it.onMeasureRequest = { kind, rid -> handleMeasureRequest(kind, rid) }
            it.start()
        }
        scheduleFallbackWork()
        isRunning = true
        currentState = WsClient.STATE_CONNECTING
        WatchManager.addMeasureListener(measuredListener)
        WatchManager.addSyncListener(syncedListener)
        WatchManager.refreshAutoSync()
        // START_STICKY：进程被杀后系统重建服务（intent 为 null），上面已处理
        return START_STICKY
    }

    /** 服务端下发测量命令：触发手表测量，结果落地后带原 request_id 上报 */
    private fun handleMeasureRequest(kind: String, requestId: String) {
        measureHandler.post {
            if (requestId.isEmpty()) return@post
            val label = when (kind) {
                "heart_rate" -> "心率"
                "blood_pressure" -> "血压"
                "spo2" -> "血氧"
                else -> {
                    wsClient?.reportMeasureError(requestId, "未知测量项：$kind")
                    return@post
                }
            }
            if (!WatchManager.snapshot().connected) {
                wsClient?.reportMeasureError(requestId, "手表未连接，无法测量$label")
                return@post
            }
            if (pendingMeasureRequestId != null || queuedMeasureRequestId != null) {
                wsClient?.reportMeasureError(requestId, "已有测量进行中，请稍后重试")
                return@post
            }
            // 手表自己在后台测量/同步时锁住通道是常态（一轮同步最长 25 秒）。
            // 以前这里直接回「忙，请稍后重试」，插件拿到失败就整单作废；
            // 现在改成排队等待，手表一空闲立刻补发。
            startMeasureWithRetry(
                kind,
                requestId,
                label,
                System.currentTimeMillis() + MEASURE_QUEUE_BUDGET_MS,
            )
        }
    }

    /**
     * 触发测量；手表忙就按间隔重试，直到成功触发或超出等待预算。
     * 预算内成功触发后转由 pendingMeasureRequestId 跟踪结果上报。
     */
    private fun startMeasureWithRetry(
        kind: String,
        requestId: String,
        label: String,
        deadline: Long,
    ) {
        if (pendingMeasureRequestId != null && pendingMeasureRequestId != requestId) return
        if (queuedMeasureRequestId != null && queuedMeasureRequestId != requestId) return
        if (System.currentTimeMillis() > deadline) {
            if (queuedMeasureRequestId == requestId) {
                queuedMeasureRequestId = null
                queuedMeasureLabel = null
            }
            LogStore.log("service", "等待手表空闲超时，测量$label 放弃")
            wsClient?.reportMeasureError(
                requestId,
                "手表一直在自动测量/同步，等待 ${MEASURE_QUEUE_BUDGET_MS / 1000} 秒仍未空闲",
            )
            return
        }
        if (!WatchManager.snapshot().connected) {
            if (queuedMeasureRequestId == requestId) {
                queuedMeasureRequestId = null
                queuedMeasureLabel = null
            }
            wsClient?.reportMeasureError(requestId, "手表未连接，无法测量$label")
            return
        }
        val started = when (kind) {
            "heart_rate" -> WatchManager.measureHeartRate()
            "blood_pressure" -> WatchManager.measureBloodPressure()
            else -> WatchManager.measureSpo2()
        }
        if (started) {
            queuedMeasureRequestId = null
            queuedMeasureLabel = null
            pendingMeasureRequestId = requestId
            pendingMeasureLabel = label
            measureHandler.postDelayed({
                if (pendingMeasureRequestId == requestId) {
                    pendingMeasureRequestId = null
                    pendingMeasureLabel = null
                    wsClient?.reportMeasureError(requestId, "手表测量$label 超时，未收到有效结果")
                }
            }, MEASURE_RESULT_TIMEOUT_MS)
            LogStore.log("service", "已按服务端请求触发手表测量：$label")
            return
        }
        if (queuedMeasureRequestId == null) {
            queuedMeasureRequestId = requestId
            queuedMeasureLabel = label
            LogStore.log("service", "手表正在自动测量/同步，排队等待后重试测量$label")
        }
        measureHandler.postDelayed(
            { startMeasureWithRetry(kind, requestId, label, deadline) },
            MEASURE_RETRY_INTERVAL_MS,
        )
    }

    override fun onDestroy() {
        LogStore.log("service", "上报服务停止（isRunning=${isRunning}）")
        WatchManager.removeMeasureListener(measuredListener)
        WatchManager.removeSyncListener(syncedListener)
        measureHandler.removeCallbacksAndMessages(null)
        pendingMeasureRequestId = null
        pendingMeasureLabel = null
        queuedMeasureRequestId = null
        queuedMeasureLabel = null
        // 只有在"用户撤销同意 / 配置被清空"这种真正该停的情况下才停自动同步；
        // 其余情况（改配置时 stop+start、系统回收服务）保持自动同步继续跑，
        // 否则设置页开关还开着、实际定时任务却已经停了，状态与界面不一致。
        if (!Prefs.consent || !Prefs.isConfigured()) {
            WatchManager.stopAutoSync()
        }
        wsClient?.stop()
        wsClient = null
        if (activeService === this) activeService = null
        isRunning = false
        currentState = WsClient.STATE_OFFLINE
        for (l in listeners) l.onStateChanged(WsClient.STATE_OFFLINE)
        super.onDestroy()
    }

    // 从最近任务里划掉后仍保持上报：已同意隐私且配置完整时，重新拉起前台服务。
    // 部分厂商杀进程较激进，配合 START_STICKY 与电池优化白名单可显著提升存活率。
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Prefs.consent && Prefs.isConfigured()) {
            LogStore.log("service", "任务被划掉，重新拉起上报服务")
            start(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    // ---- WsClient.Listener ----

    override fun onStateChanged(state: String) {
        currentState = state
        val text = when (state) {
            WsClient.STATE_ONLINE -> getString(R.string.service_online)
            WsClient.STATE_CONNECTING -> getString(R.string.service_connecting)
            WsClient.STATE_ERROR -> getString(R.string.service_error)
            else -> getString(R.string.service_offline)
        }
        LogStore.log("state", text)
        updateNotification(text)
        for (l in listeners) l.onStateChanged(state)
    }

    override fun onServiceDegraded(reason: String) {
        LogStore.log("service", reason)
        updateNotification(reason)
        for (l in listeners) l.onServiceDegraded(reason)
    }

    /** 每 30 分钟检查服务存活：被激进 ROM 杀掉后由 WatchdogReceiver 重新拉起。
     *  用非唤醒闹钟（ELAPSED_REALTIME）：设备休眠时不主动唤醒 CPU，只在已醒时执行检查。 */
    private fun scheduleWatchdog() {
        try {
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                this,
                1,
                Intent(this, WatchdogReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + 30 * 60_000L,
                30 * 60_000L,
                pi,
            )
        } catch (e: Exception) {
            LogStore.log("service", "看门狗闹钟设置失败：" + (e.message ?: "未知错误"))
        }
    }

    /** Shizuku 已授权时应用一次后台保活命令（幂等，放后台线程，失败不影响上报） */
    private fun applyShizukuOptimizationsOnce() {
        if (!ShizukuHelper.hasPermission()) return
        Thread {
            try {
                ShizukuHelper.applyBackgroundOptimizations(applicationContext)
            } catch (_: Throwable) {
                // 保活优化失败不影响正常上报
            }
        }.start()
    }

    // ---- notification ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_desc)
                setShowBadge(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        // 点击通知直接回到主界面，常驻通知同时也是进入应用的快捷入口
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mugshot)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    // ---- WorkManager HTTP 兜底上报（WS 不可用 / 服务被杀后仍然工作） ----

    private fun scheduleFallbackWork() {
        val request = PeriodicWorkRequestBuilder<ReportWorker>(15, java.util.concurrent.TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "mugshot_http_report",
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
        LogStore.log("service", "HTTP 兜底上报已注册（每 15 分钟，网络可用时执行）")
    }
}
