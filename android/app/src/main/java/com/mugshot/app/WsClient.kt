package com.mugshot.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 设备端 WebSocket 客户端。
 * 协议（与 mugshot-server hub.go 对齐）：
 *  1. 连接 ws(s)://host/ws/device?token=xxx 后首条消息必须 register
 *  2. 服务端回 register_ok 后进入正常收发
 *  3. 每 60s 发 heartbeat；每 reportIntervalSec 发定时 report
 *  4. 收到 request_report（带 request_id）立即采集上报，request_id 原样带回
 *  5. 断线指数退避重连（1s 起，最长 1 分钟）；网络恢复/切换时立即重连；
 *     App 回到前台时跳过剩余退避立即重连（后台被 Doze/网络切换断开后，回前台秒连）
 */
class WsClient(
    private val context: android.content.Context,
    private val listener: Listener? = null,
) {
    interface Listener {
        fun onStateChanged(state: String)   // connecting | online | offline | error
        fun onServiceDegraded(reason: String)
    }

    companion object {
        const val STATE_CONNECTING = "connecting"
        const val STATE_ONLINE = "online"
        const val STATE_OFFLINE = "offline"
        const val STATE_ERROR = "error"
        private val BACKOFF = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000)
        // 心跳/协议 ping 60s：服务端 90s 无 pong 才判离线，60s 留足余量；
        // 相比 25s 可少唤醒约 60% 的射频，息屏状态省电更明显。
        private const val HEARTBEAT_MS = 60_000L
        private const val REQUEST_DEDUP_MS = 2_000L

        // 采集 / 组包 / 发送专用单线程：UsageStats 跨进程查询、包名解析、Shizuku dumpsys
        // 都是重活，必须在后台串行执行，绝不能占用主线程（卡顿/ANR 的根因）。
        // 所有 WsClient 实例共用一条线程，既天然串行化采集，也避免探活客户端反复建线程。
        private val REPORTER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mugshot-report").apply { isDaemon = true }
        }

        // 进程级共享：每个 WsClient 实例各自 new 一个 OkHttpClient 会各带一套
        // Dispatcher 线程池与连接池，服务/探活客户端反复创建后线程与连接会一直累积。
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // websocket 长连接不设读超时
                .pingInterval(60, TimeUnit.SECONDS)    // OkHttp 协议层 ping，保持 NAT
                .build()
        }
    }

    private val client = sharedClient

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var state = STATE_OFFLINE
    private var backoffIdx = 0

    @Volatile
    private var closed = false

    @Volatile
    private var heartbeatTask: Runnable? = null

    @Volatile
    private var reportFuture: java.util.concurrent.ScheduledFuture<*>? = null
    private var lastRequestTs = 0L
    private var lastSnapshot: StatusCollector.Snapshot? = null
    private var sessionStartTs = 0L   // 本次连接建立时间（心跳行计算在线时长）
    private var heartbeatSeq = 0      // 应用层心跳序号
    private var reportSeq = 0         // 本次连接的上报序号（仅采集线程读写）

    // 网络状态监听：网络恢复/切换时立即重连，不必等指数退避计时
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var netSeenOnce = false
    private var reconnectRunnable: Runnable? = null

    fun start() {
        if (!Prefs.isConfigured()) {
            LogStore.log("ws", "未配置服务器，跳过连接")
            listener?.onStateChanged(STATE_ERROR)
            return
        }
        LogStore.log(
            "ws", "启动连接：服务器=${hostOf()} 设备=${Prefs.deviceName} " +
                "上报间隔=${Prefs.reportIntervalSec}s"
        )
        closed = false
        netSeenOnce = false
        connect()
        registerNetworkCallback()
    }

    fun stop() {
        closed = true
        cancelReconnect()
        unregisterNetworkCallback()
        cancelTimers()
        ws?.close(1000, "client stop")
        ws = null
        setState(STATE_OFFLINE)
    }

    private fun wsUrl(): String {
        val raw = Prefs.serverUrl.trim().trimEnd('/')
        val base = when {
            raw.startsWith("https://") || raw.startsWith("wss://") -> raw
            raw.startsWith("http://") || raw.startsWith("ws://") -> raw
            // 无 scheme（如 `1.2.3.4:8080`、`mugshot.example.com`）：缺省按 https 处理，
            // 否则 OkHttp 收到的 URL 不合法会直接连不上
            else -> "https://$raw"
        }
        val url = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            base.startsWith("wss://") -> base
            base.startsWith("ws://") -> base
            else -> base
        }
        return "$url/ws/device?token=" + java.net.URLEncoder.encode(Prefs.deviceToken, "UTF-8")
    }

    /** 日志用的脱敏 URL：Token 不落日志，避免截图分享时泄露 */
    private fun maskedUrl(): String {
        val raw = Prefs.serverUrl.trim().trimEnd('/')
        val host = raw
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("wss://").removePrefix("ws://")
        val scheme = if (raw.startsWith("http://") || raw.startsWith("ws://")) "ws" else "wss"
        return "$scheme://$host/ws/device?token=***"
    }

    private fun hostOf(): String {
        val raw = Prefs.serverUrl.trim().trimEnd('/')
        return raw.removePrefix("https://").removePrefix("http://")
            .removePrefix("wss://").removePrefix("ws://")
    }

    private fun connect() {
        if (closed) return
        setState(STATE_CONNECTING)
        LogStore.log("ws", "正在连接 ${maskedUrl()}（连接超时 10s）")
        val req = Request.Builder().url(wsUrl()).build()
        ws = client.newWebSocket(req, deviceListener)
    }

    private val deviceListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws) return
            val register = JSONObject().apply {
                put("type", "register")
                put("device_id", Prefs.deviceId)
                put("device_name", Prefs.deviceName)
                put("model", android.os.Build.MODEL ?: "")
                put("app_version", StatusCollector.appVersion(context))
            }
            webSocket.send(register.toString())
            sessionStartTs = System.currentTimeMillis()
            heartbeatSeq = 0
            reportSeq = 0
            LogStore.log("ws", "已连接 ${maskedUrl()}（HTTP ${response.code}，已发送注册 device_id=${Prefs.deviceId.take(8)}****）")
            backoffIdx = 0
            // 定时器与 ONLINE 状态都等 register_ok：令牌被服务端拒绝时，
            // 界面不能显示在线，reportNow 也不该提前发送
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            try {
                val msg = JSONObject(text)
                when (msg.optString("type")) {
                    "register_ok" -> {
                        LogStore.log("ws", "注册成功，设备已上线")
                        if (state != STATE_ONLINE) {
                            startTimers(webSocket)
                            setState(STATE_ONLINE)
                        }
                    }
                    "request_report" -> {
                        val rid = msg.optString("request_id")
                        LogStore.log("ws", "收到服务器主动采集请求（request_id=" + (if (rid.isEmpty()) "无" else "已脱敏") + "），立即采集上报")
                        handleRequestReport(webSocket, msg)
                    }
                    "request_measure" -> {
                        val rid = msg.optString("request_id")
                        val kind = msg.optString("measure")
                        LogStore.log(
                            "ws",
                            "收到服务器测量请求（$kind，request_id=" + (if (rid.isEmpty()) "无" else "已脱敏") + "）"
                        )
                        val handler = onMeasureRequest
                        if (handler == null) {
                            LogStore.log("ws", "测量请求无处转发（上报服务未就绪），忽略")
                        } else {
                            handler(kind, rid)
                        }
                    }
                    else -> LogStore.log("ws", "忽略服务端消息 type=${msg.optString("type")}")
                }
            } catch (e: Exception) {
                LogStore.log("ws", "无法解析服务端消息（${text.length} 字节）：${e.message ?: "格式错误"}")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== ws) return
            cancelTimers()
            val detail = buildString {
                append(t.javaClass.simpleName.ifBlank { "Throwable" })
                append("：")
                append(t.message ?: "未知错误")
                response?.let { append("（HTTP ").append(it.code).append("）") }
            }
            LogStore.log("ws", "连接失败：$detail")
            setState(STATE_ERROR)
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws) return
            cancelTimers()
            LogStore.log("ws", "连接关闭 code=$code reason=$reason")
            setState(STATE_OFFLINE)
            scheduleReconnect()
        }
    }

    /** request_report：立即采集并上报；2 秒内的重复请求复用上次采集结果（仍带各自 request_id） */
    private fun handleRequestReport(webSocket: WebSocket, msg: JSONObject) {
        val requestId = msg.optString("request_id")
        if (requestId.isEmpty()) return
        // onMessage 跑在 OkHttp 网络线程：采集交给专用线程，避免长时间占用网络回调
        REPORTER.execute {
            if (closed || webSocket !== ws) return@execute
            val now = System.currentTimeMillis()
            val cached = lastSnapshot
            // 2 秒内的重复请求视为同一场景：直接复用上次快照，避免重复跨进程采集
            if (now - lastRequestTs < REQUEST_DEDUP_MS && cached != null) {
                LogStore.log("ws", "2 秒内重复采集请求，复用上次采集结果（省电）")
                sendReport(webSocket, requestId, cached)
                return@execute
            }
            lastRequestTs = now
            if (!StatusCollector.hasUsageAccess(context)) {
                LogStore.log(
                    "ws",
                    "提示：未授予「使用情况访问权限」，前台应用字段可能为空；可到 设置→使用情况访问 授权。" +
                        "当前可用获取方式：${StatusCollector.describeUsageSources(context)}"
                )
            }
            try {
                val snapshot = StatusCollector.collect(context)
                lastSnapshot = snapshot
                sendReport(webSocket, requestId, snapshot)
            } catch (e: Throwable) {
                // 采集异常不能让服务器一直等到超时：回一条错误，服务端立即降级返回缓存
                LogStore.log("ws", "按需采集失败：" + (e.message ?: e.javaClass.simpleName))
                reportMeasureError(requestId, "采集失败：" + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /**
     * 服务端测量命令（request_measure）的转发入口：由上报服务接到后触发手表测量，
     * 测量结果落地后再用同一个 request_id 上报，服务端据此返回给调用方。
     */
    @Volatile
    var onMeasureRequest: ((kind: String, requestId: String) -> Unit)? = null

    /**
     * 立即上报一次（手表测量完成、刷新按钮等场景）：
     * 未连接时不排队，避免断开期间堆积；下次定时上报仍会带上最新数据。
     * 带 requestId 时用于响应服务端的测量命令。
     */
    fun reportMeasureError(requestId: String, error: String) {
        ws?.send(JSONObject().apply {
            put("type", "measure_error")
            put("request_id", requestId)
            put("error", error)
        }.toString())
    }

    fun reportNow(reason: String, requestId: String? = null) {
        val socket = ws
        if (closed || socket == null || state != STATE_ONLINE) {
            LogStore.log("ws", "$reason：服务端未连接，跳过即时上报（下次定时上报会带上最新数据）")
            return
        }
        // 调用方可能是主线程（手表回调），采集转后台线程执行
        REPORTER.execute {
            if (closed || socket !== ws) return@execute
            val s = StatusCollector.collect(context)
            lastSnapshot = s
            sendReport(socket, requestId, s, reason)
        }
    }

    private fun sendReport(
        webSocket: WebSocket,
        requestId: String?,
        s: StatusCollector.Snapshot,
        immediateReason: String? = null,
    ) {
        val t0 = System.currentTimeMillis()
        val payload = ReportPayloadBuilder.build(context, s)
        val report = JSONObject().apply {
            put("type", "report")
            if (!requestId.isNullOrEmpty()) put("request_id", requestId)
            put("timestamp", System.currentTimeMillis())
            put("payload", payload)
        }
        val body = report.toString()
        // send() 返回 false 表示连接已关闭/发送队列满，报文实际没进发送队列：
        // 此时不能更新 lastReportTs，否则 WorkManager 的「10 分钟内新鲜就跳过」
        // 会把兜底上报也跳过，最坏约 25 分钟没有任何数据。
        val sent = webSocket.send(body)
        if (sent) Prefs.lastReportTs = System.currentTimeMillis()
        reportSeq++
        val collectMs = System.currentTimeMillis() - t0
        val kind = when {
            !immediateReason.isNullOrEmpty() -> "即时上报($immediateReason)"
            !requestId.isNullOrEmpty() -> "按需上报(响应服务器要求)"
            else -> "定时上报"
        }
        if (sent) {
            LogStore.log(
                "ws", "$kind #$reportSeq ${body.length}B 采集+发送 ${collectMs}ms：" +
                    StatusCollector.describe(context, s)
            )
        } else {
            LogStore.log("ws", "$kind #$reportSeq 发送失败（连接已关闭或队列已满），交由 HTTP 兜底重试")
        }
    }

    private fun startTimers(webSocket: WebSocket) {
        cancelTimers()
        heartbeatTask = object : Runnable {
            override fun run() {
                if (closed || webSocket !== ws) return
                heartbeatSeq++
                webSocket.send(JSONObject().put("type", "heartbeat").toString())
                // 每 10 次心跳记一行（约 10 分钟）：证明链路存活又不至于刷屏
                if (heartbeatSeq % 10 == 0) {
                    val up = (System.currentTimeMillis() - sessionStartTs) / 1000
                    LogStore.log("ws", "心跳 #${heartbeatSeq}（连续在线 ${up / 60} 分 ${up % 60} 秒）")
                }
                main.postDelayed(this, HEARTBEAT_MS)
            }
        }
        main.postDelayed(heartbeatTask!!, HEARTBEAT_MS)

        // 首报与后续定时上报都投递到采集线程执行（collect 是重活）
        scheduleReport(webSocket, 1_000L) // register_ok 后尽快发一次首报
        LogStore.log("ws", "定时器已启动：心跳每 ${HEARTBEAT_MS / 1000}s，首报 1s 后")
    }

    private fun scheduleReport(webSocket: WebSocket, delayMs: Long) {
        if (closed) return
        reportFuture = REPORTER.schedule({ runReport(webSocket) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun runReport(webSocket: WebSocket) {
        if (closed || webSocket !== ws) return
        // 采集链是「一次成功后 schedule 下一次」的链式任务：一旦 collect() 抛出异常
        // （跨进程查询权限被收回、厂商 API 抛 SecurityException 等），异常会被
        // ScheduledFuture 吞掉，链条就断了——定时上报静默停止，直到下次重连才恢复。
        // 所以这里必须兜底，异常也要继续排下一轮。
        try {
            val s = StatusCollector.collect(context)
            lastSnapshot = s
            sendReport(webSocket, null, s)
            if (closed || webSocket !== ws) return
            reportFuture = REPORTER.schedule(
                { runReport(webSocket) },
                nextReportDelay(s),
                TimeUnit.MILLISECONDS,
            )
        } catch (e: Throwable) {
            LogStore.log("ws", "定时上报异常，将于 ${Prefs.reportIntervalSec}s 后重试：" + (e.message ?: e.javaClass.simpleName))
            if (closed || webSocket !== ws) return
            reportFuture = REPORTER.schedule(
                { runReport(webSocket) },
                Prefs.reportIntervalSec * 1000L,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /**
     * 定时上报间隔：息屏且未充电时退避到 5 分钟，其余情况用用户设置值。
     * 息屏期间数据变化少，拉长间隔可显著减少 CPU 唤醒与射频唤醒；
     * 服务器主动 request_report 不受影响，仍会立即采集回复。
     */
    private fun nextReportDelay(s: StatusCollector.Snapshot): Long {
        val base = Prefs.reportIntervalSec * 1000L
        if (!s.screenOn && !s.charging) return maxOf(base, 5 * 60_000L)
        return base
    }

    private fun cancelTimers() {
        heartbeatTask?.let { main.removeCallbacks(it) }
        heartbeatTask = null
        reportFuture?.cancel(false)
        reportFuture = null
    }

    /**
     * 立即尝试重连（App 回到前台时调用）：
     * 已在线/正在连接则不动；处于断开或退避等待期则取消剩余等待立刻重连。
     */
    fun reconnectNow() {
        if (closed || state == STATE_ONLINE || state == STATE_CONNECTING) return
        LogStore.log("ws", "应用回到前台，跳过剩余退避立即重连")
        forceReconnect()
    }

    private fun scheduleReconnect() {
        if (closed) return
        cancelReconnect()
        val delay = BACKOFF[backoffIdx.coerceAtMost(BACKOFF.size - 1)]
        val attempt = backoffIdx + 1
        backoffIdx = (backoffIdx + 1).coerceAtMost(BACKOFF.size - 1)
        LogStore.log("ws", "第 $attempt 次重连将在 ${delay / 1000} 秒后（最长退避 ${BACKOFF.last() / 1000}s）")
        val r = Runnable {
            reconnectRunnable = null
            connect()
        }
        reconnectRunnable = r
        main.postDelayed(r, delay)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { main.removeCallbacks(it) }
        reconnectRunnable = null
    }

    // ---- 网络状态监听 ----

    private fun registerNetworkCallback() {
        if (netCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    if (closed) return@post
                    if (!netSeenOnce) {
                        // 首次回调只是注册时的当前网络快照：仅当尚未连上时才触发重连
                        netSeenOnce = true
                        if (state == STATE_OFFLINE || state == STATE_ERROR) forceReconnect()
                        return@post
                    }
                    LogStore.log("ws", "网络已恢复，立即重连")
                    forceReconnect()
                }
            }
        }
        netCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            netCallback = null
            LogStore.log("ws", "网络状态监听注册失败：" + (e.message ?: "未知错误"))
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    /** 立即重连：取消等待中的退避计时、复位退避；若已有连接则先关闭旧连接。 */
    private fun forceReconnect() {
        if (closed) return
        cancelReconnect()
        backoffIdx = 0
        val old = ws
        ws = null
        old?.close(1000, "network change")
        cancelTimers()
        connect()
    }

    private fun setState(s: String) {
        if (state == s) return
        state = s
        listener?.onStateChanged(s)
    }
}
