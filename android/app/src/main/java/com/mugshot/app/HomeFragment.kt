package com.mugshot.app

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.mugshot.app.watch.WatchManager
import rikka.shizuku.Shizuku

/**
 * 首页：连接状态卡（实时）、设备信息卡（2 秒自动刷新）、权限引导面板。
 * 后台服务运行时直接读服务端当前连接状态；未运行时起临时 WS 探测。
 */
class HomeFragment : Fragment(), WsClient.Listener {

    private var probeWs: WsClient? = null
    private var lastState: String = WsClient.STATE_OFFLINE
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private lateinit var statusView: TextView
    private lateinit var statusDetail: TextView
    private lateinit var stateDot: View
    private lateinit var permPanel: LinearLayout
    private lateinit var probeBtn: Button
    private lateinit var shizukuStatus: TextView
    private lateinit var shizukuBtn: Button
    private lateinit var lspStatus: TextView
    private lateinit var rootStatus: TextView
    private lateinit var rootBtn: Button
    private lateinit var sourceStatus: TextView
    private lateinit var watchSwitch: Switch
    private lateinit var watchTitle: TextView
    private lateinit var watchStatus: TextView
    private lateinit var watchBody: LinearLayout
    private lateinit var watchUnbind: Button
    private lateinit var btnNotification: Button
    private lateinit var btnBluetooth: Button
    private lateinit var btnInstall: Button

    private val watchListener: (WatchManager.Snapshot) -> Unit = { s ->
        if (view != null) renderWatch(s)
    }

    // Shizuku 授权结果回调（授权成功后立刻应用后台保活命令）
    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == ShizukuHelper.REQUEST_CODE) {
            val activityRef = activity
            val appCtx = activityRef?.applicationContext
            val granted = result == PackageManager.PERMISSION_GRANTED
            // 授权状态变化后清空采集缓存，下次采集重新探测，不必重启 App
            StatusCollector.invalidateCaches()
            activityRef?.runOnUiThread {
                if (granted) {
                    Toast.makeText(activityRef, getString(R.string.shizuku_toast_applying), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activityRef, "Shizuku 授权被拒绝", Toast.LENGTH_SHORT).show()
                }
            }
            if (granted && appCtx != null) {
                Thread {
                    ShizukuHelper.applyBackgroundOptimizations(appCtx)
                    activityRef?.runOnUiThread { refreshShizuku() }
                }.start()
            } else {
                activityRef?.runOnUiThread { refreshShizuku() }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        statusView = view.findViewById(R.id.status_view)
        statusDetail = view.findViewById(R.id.status_detail)
        stateDot = view.findViewById(R.id.state_dot)
        permPanel = view.findViewById(R.id.perm_panel)
        probeBtn = view.findViewById(R.id.btn_probe)
        shizukuStatus = view.findViewById(R.id.shizuku_status)
        shizukuBtn = view.findViewById(R.id.btn_shizuku)
        shizukuBtn.setOnClickListener { onShizukuClicked() }
        lspStatus = view.findViewById(R.id.lsp_status)
        rootStatus = view.findViewById(R.id.root_status)
        rootBtn = view.findViewById(R.id.btn_root_apply)
        sourceStatus = view.findViewById(R.id.source_status)
        rootBtn.setOnClickListener { onRootClicked() }

        watchSwitch = view.findViewById(R.id.watch_switch)
        watchTitle = view.findViewById(R.id.watch_title)
        watchStatus = view.findViewById(R.id.watch_status)
        watchBody = view.findViewById(R.id.watch_body)
        watchUnbind = view.findViewById(R.id.btn_watch_unbind)
        watchUnbind.setOnClickListener { confirmUnbind() }
        watchSwitch.setCheckedInstant(Prefs.watchEnabled)
        watchSwitch.setOnCheckedChangeListener { _, checked -> setWatchEnabled(checked) }
        view.findViewById<Button>(R.id.btn_watch_connect).setOnClickListener {
            startActivity(Intent(requireContext(), WatchConnectActivity::class.java))
        }
        view.findViewById<Button>(R.id.btn_measure_heart).setOnClickListener { measure { WatchManager.measureHeartRate() } }
        view.findViewById<Button>(R.id.btn_measure_bp).setOnClickListener { measure { WatchManager.measureBloodPressure() } }
        view.findViewById<Button>(R.id.btn_measure_spo2).setOnClickListener { measure { WatchManager.measureSpo2() } }
        view.findViewById<Button>(R.id.btn_watch_sync).setOnClickListener {
            if (Prefs.watchEnabled) {
                WatchManager.refreshNow()
                Toast.makeText(requireContext(), R.string.btn_watch_sync, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(requireContext(), R.string.watch_need_enable, Toast.LENGTH_SHORT).show()
            }
        }
        WatchManager.addListener(watchListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermListener)

        probeBtn.setOnClickListener { probeConnection() }
        view.findViewById<Button>(R.id.btn_usage).setOnClickListener { VendorHelper.openUsageAccessSettings(requireActivity()) }
        view.findViewById<Button>(R.id.btn_battery).setOnClickListener { VendorHelper.requestIgnoreBatteryOptimizations(requireActivity()) }
        view.findViewById<Button>(R.id.btn_autostart).setOnClickListener { VendorHelper.openAutostartSettings(requireActivity()) }

        btnNotification = view.findViewById(R.id.btn_notification)
        btnBluetooth = view.findViewById(R.id.btn_bluetooth)
        btnInstall = view.findViewById(R.id.btn_install)
        btnNotification.setOnClickListener { VendorHelper.requestNotificationPermission(requireActivity(), REQ_NOTIFICATION) }
        btnBluetooth.setOnClickListener {
            val missing = VendorHelper.missingBluetoothPermissions(requireContext())
            if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_BLUETOOTH)
        }
        btnInstall.setOnClickListener { VendorHelper.openUnknownSourceSettings(requireActivity()) }

        // 先回显最近一次缓存，避免卡片空白；后台轮询随后刷新为最新数据
        renderCached()

        // 设备信息 8 秒轮询刷新：采集放到后台线程，主线程只负责渲染，
        // 避免 UsageStats 跨进程查询阻塞 UI（滚动/点击卡顿的主要来源）。
        // repeatOnLifecycle(RESUMED)：页面不可见（切后台/切页）时自动停止轮询，省电。
        val appCtx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var tick = 0
                while (isActive) {
                    val s = withContext(Dispatchers.Default) {
                        runCatching { StatusCollector.collect(appCtx) }.getOrNull()
                    }
                    if (s != null && view != null) renderDeviceInfo(appCtx, s)
                    // LSPosed / Root / 渠道诊断每 16 秒复查一次：重启后框架可能比 App 晚加载，
                    // 只在 onResume 读一次会一直停在"未挂载"
                    if (tick++ % 2 == 0) {
                        refreshLsp()
                        refreshRoot()
                        refreshSources()
                    }
                    delay(8000)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 回到前台时 Root / Shizuku 授权状态可能在系统侧变化，清空缓存重新探测
        StatusCollector.invalidateCaches()
        renderCached()
        refreshPermPanel()
        refreshShizuku()
        refreshLsp()
        refreshRoot()
        refreshSources()
        refreshProbeState()
        // 回到前台时补一次回连：进程重启后若当时缺权限/蓝牙没开/手表没广播，
        // 这里会用最新状态再试一次，不必等用户手动进连接页重连
        WatchManager.retryIfNeeded()
        ReportService.removeListener(this)
        if (ReportService.isRunning) {
            // 服务在跑：订阅服务的连接状态，实时刷新（不必等 onResume）
            probeWs?.stop()
            probeWs = null
            ReportService.addListener(this)
            // 回前台：服务 WS 若在退避等待则立即重连，避免"已断开正在重连"长时间挂着
            ReportService.reconnectNow()
            lastState = ReportService.currentState
            renderState(lastState, getString(R.string.home_detail_service))
        } else if (Prefs.isConfigured()) {
            probeConnection()
        } else {
            renderState(WsClient.STATE_OFFLINE, getString(R.string.state_detail_empty))
        }
    }

    override fun onDestroyView() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        WatchManager.removeListener(watchListener)
        super.onDestroyView()
    }

    override fun onPause() {
        ReportService.removeListener(this)
        probeWs?.stop()
        probeWs = null
        super.onPause()
    }

    // ---- 状态渲染 ----

    private fun renderState(state: String, detail: String) {
        if (view == null) return
        statusView.text = when (state) {
            WsClient.STATE_ONLINE -> getString(R.string.state_online)
            WsClient.STATE_CONNECTING -> getString(R.string.state_connecting)
            WsClient.STATE_ERROR -> getString(R.string.state_error)
            else -> getString(R.string.state_offline)
        }
        statusDetail.text = detail
        stateDot.setBackgroundResource(
            when (state) {
                WsClient.STATE_ONLINE -> R.drawable.dot_green
                WsClient.STATE_CONNECTING -> R.drawable.dot_yellow
                else -> R.drawable.dot_red
            },
        )
    }

    // ---- 设备信息卡 ----

    private fun renderDeviceInfo(ctx: android.content.Context, s: StatusCollector.Snapshot) {
        setRow(R.id.row_battery, R.string.label_battery, batteryText(s.batteryLevel, s.batteryStatus, s.chargingSource))
        setRow(
            R.id.row_temperature,
            R.string.label_temperature,
            if (s.batteryTempC > 0) String.format("%.1f°C", s.batteryTempC) else getString(R.string.value_unknown),
        )
        setRow(R.id.row_network, R.string.label_network, networkText(s.networkType, s.networkDetail))
        setRow(R.id.row_screen, R.string.label_screen, getString(if (s.screenOn) R.string.value_screen_on else R.string.value_screen_off))
        setRow(R.id.row_foreground, R.string.label_foreground, foregroundText(ctx, s))
        setRow(R.id.row_background, R.string.label_background, backgroundText(s))
        setRow(R.id.row_device_model, R.string.label_device_model, s.deviceModel.ifBlank { getString(R.string.value_unknown) })
        setRow(R.id.row_android_ver, R.string.label_android_ver, "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        setRow(R.id.row_device_name, R.string.label_device_name, Prefs.deviceName)
        setRow(R.id.row_device_id, R.string.label_device_id, Prefs.deviceId.take(8) + "…")
        setRow(R.id.row_report_interval, R.string.label_report_interval, getString(R.string.interval_value, Prefs.reportIntervalSec))
        setRow(
            R.id.row_last_report,
            R.string.label_last_report,
            if (Prefs.lastReportTs > 0) timeFmt.format(Date(Prefs.lastReportTs)) else getString(R.string.value_never),
        )
        setRow(R.id.row_server, R.string.label_server, Prefs.serverUrl.ifBlank { "—" })
    }

    /** 前台应用：拿不到时给出可操作的说明，而非笼统的“未知” */
    private fun foregroundText(ctx: android.content.Context, s: StatusCollector.Snapshot): String {
        if (s.foregroundApp.isNotBlank()) return s.foregroundApp
        if (s.foregroundPackage.isNotBlank()) return s.foregroundPackage
        return when {
            StatusCollector.usageSources(ctx).isEmpty() -> "未获取（需授权“使用情况访问”或 Shizuku）"
            !s.screenOn -> "未获取（息屏中）"
            else -> getString(R.string.value_unknown)
        }
    }

    /** 后台应用（含小窗/悬浮窗）：按包名去重，最多展示 3 个，其余省略；拿不到显示 — */
    private fun backgroundText(s: StatusCollector.Snapshot): String {
        val merged = LinkedHashMap<String, String>()
        for ((label, pkg) in s.backgroundApps) merged[pkg] = label
        for ((label, pkg) in s.foregroundApps) {
            if (pkg != s.foregroundPackage && !merged.containsKey(pkg)) merged[pkg] = label
        }
        return appsText(merged.map { it.value to it.key })
    }

    /** 应用列表：最多展示 3 个，其余省略；拿不到显示 — */
    private fun appsText(apps: List<Pair<String, String>>): String {
        if (apps.isEmpty()) return DASH
        return apps.take(3).joinToString("、") { it.first.ifBlank { it.second } }
    }

    /** 回显最近一次缓存：Fragment 重建后先渲染旧数据，避免卡片空白再刷新 */
    private fun renderCached() {
        StatusCollector.lastSnapshot?.let { renderDeviceInfo(requireContext(), it) }
    }

    private fun setRow(rowId: Int, labelRes: Int, value: String) {
        val row = view?.findViewById<LinearLayout>(rowId) ?: return
        val label = row.findViewById<TextView>(R.id.info_label)
        // 值没变就不碰 TextView：每 8 秒刷新时避免无意义的重排与重绘
        if (label.tag != labelRes) {
            label.setText(labelRes)
            label.tag = labelRes
        }
        val valueView = row.findViewById<TextView>(R.id.info_value)
        if (valueView.text.toString() != value) valueView.text = value
    }

    private fun batteryText(level: Int, status: String, source: String): String {
        val stateText = when {
            status == "full" -> getString(R.string.value_battery_full)
            status == "charging" -> getString(
                when (source) {
                    "usb" -> R.string.value_charging_usb
                    "wireless" -> R.string.value_charging_wireless
                    else -> R.string.value_charging_ac
                },
            )
            status == "discharging" -> getString(R.string.value_discharging)
            else -> getString(R.string.value_unknown)
        }
        return "$level% · $stateText"
    }

    private fun networkText(type: String, detail: String): String = when (type) {
        "wifi" -> getString(R.string.value_net_wifi) + (if (detail.isNotBlank()) " · $detail" else "")
        "mobile" -> getString(R.string.value_net_mobile) + (if (detail.isNotBlank()) " · $detail" else "")
        else -> getString(R.string.value_net_none)
    }

    // ---- 权限面板 ----

    private fun refreshPermPanel() {
        val missing = mutableListOf<String>()
        if (!StatusCollector.hasUsageAccess(requireContext())) missing.add(getString(R.string.perm_name_usage))
        if (!VendorHelper.isIgnoringBatteryOptimizations(requireContext())) missing.add(getString(R.string.perm_name_battery))
        val needNotification = VendorHelper.needsNotificationPermission(requireActivity())
        if (needNotification) missing.add(getString(R.string.perm_name_notification))
        val missingBluetooth = VendorHelper.missingBluetoothPermissions(requireContext())
        if (missingBluetooth.isNotEmpty()) missing.add(getString(R.string.perm_name_bluetooth))
        val needInstall = !VendorHelper.canRequestPackageInstalls(requireContext())
        if (needInstall) missing.add(getString(R.string.perm_name_install))

        permPanel.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
        view?.findViewById<TextView>(R.id.perm_hint)?.text =
            if (missing.isEmpty()) getString(R.string.perm_all_ok)
            else getString(R.string.perm_missing, missing.joinToString("、"))
        if (missing.isNotEmpty()) {
            view?.findViewById<TextView>(R.id.perm_vendor_hint)?.text = VendorHelper.vendorHint(requireContext())
        }

        // 各入口按对应权限是否缺失显隐
        btnNotification.visibility = if (needNotification) View.VISIBLE else View.GONE
        btnBluetooth.visibility = if (missingBluetooth.isNotEmpty()) View.VISIBLE else View.GONE
        btnInstall.visibility = if (needInstall) View.VISIBLE else View.GONE
    }

    private fun refreshProbeState() {
        probeBtn.text = if (Prefs.isConfigured()) getString(R.string.btn_retest) else getString(R.string.btn_configure_first)
    }

    // ---- Shizuku 增强 ----

    private fun refreshShizuku() {
        if (view == null) return
        val ctx = requireContext().applicationContext
        val installed = ShizukuHelper.isInstalled(ctx)
        val running = installed && ShizukuHelper.isRunning()
        val granted = running && ShizukuHelper.hasPermission()
        when {
            granted -> {
                shizukuStatus.text = getString(R.string.shizuku_granted)
                shizukuBtn.text = getString(R.string.btn_shizuku_apply)
                shizukuBtn.isEnabled = true
            }
            running -> {
                shizukuStatus.text = getString(R.string.shizuku_ready)
                shizukuBtn.text = getString(R.string.btn_shizuku_grant)
                shizukuBtn.isEnabled = true
            }
            else -> {
                shizukuStatus.text = getString(R.string.shizuku_not_running)
                shizukuBtn.text = getString(R.string.btn_shizuku_need_app)
                shizukuBtn.isEnabled = installed
            }
        }
    }

    /** 刷新 LSPosed 模块状态：只展示模块/Hook 自身状态，渠道诊断移到"应用获取渠道"区块。 */
    private fun refreshLsp() {
        if (view == null) return
        val ctx = requireContext().applicationContext
        lspStatus.text = LspStatus.describe(LspStatus.read(ctx))
    }

    /** 刷新 Root 状态：授权状态 + Root 渠道可读性；按钮按是否授权启用。 */
    private fun refreshRoot() {
        if (view == null) return
        val ctx = requireContext().applicationContext
        val state = RootHelper.state(ctx)
        rootStatus.text = when {
            state.granted -> getString(R.string.root_granted)
            RootHelper.detect(ctx) == RootHelper.Status.DENIED -> getString(R.string.root_denied)
            else -> getString(R.string.root_not_granted)
        }
        rootBtn.isEnabled = state.granted
    }

    private fun onRootClicked() {
        val ctx = requireContext()
        Toast.makeText(ctx, R.string.root_toast_applying, Toast.LENGTH_SHORT).show()
        Thread {
            val msg = RootHelper.applyBackgroundOptimizations(ctx.applicationContext)
            activity?.runOnUiThread {
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                StatusCollector.invalidateCaches()
                refreshRoot()
                refreshSources()
            }
        }.start()
    }

    /** 刷新"应用获取渠道"诊断：各识别渠道权限位与实际可用性。 */
    private fun refreshSources() {
        if (view == null) return
        val ctx = requireContext().applicationContext
        sourceStatus.text = StatusCollector.describeDiagnostics(ctx)
    }

    private fun onShizukuClicked() {
        val ctx = requireContext()
        when {
            !ShizukuHelper.isInstalled(ctx) -> {
                Toast.makeText(ctx, R.string.shizuku_toast_install, Toast.LENGTH_SHORT).show()
            }
            !ShizukuHelper.isRunning() -> {
                Toast.makeText(ctx, R.string.shizuku_toast_start, Toast.LENGTH_SHORT).show()
            }
            !ShizukuHelper.hasPermission() -> {
                if (!ShizukuHelper.requestPermission()) {
                    Toast.makeText(ctx, R.string.shizuku_toast_start, Toast.LENGTH_SHORT).show()
                }
            }
            else -> {
                Toast.makeText(ctx, R.string.shizuku_toast_applying, Toast.LENGTH_SHORT).show()
                val appCtx = ctx.applicationContext
                Thread {
                    val msg = ShizukuHelper.applyBackgroundOptimizations(appCtx)
                    activity?.runOnUiThread {
                        Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                        refreshShizuku()
                    }
                }.start()
            }
        }
    }


    // ---- 蓝牙手表 ----

    private fun setWatchEnabled(on: Boolean) {
        if (!on) {
            WatchManager.setEnabled(false)
            return
        }
        if (!Prefs.consent) {
            watchSwitch.setCheckedInstant(false)
            Toast.makeText(requireContext(), R.string.watch_need_consent, Toast.LENGTH_SHORT).show()
            return
        }
        val missing = missingWatchPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_WATCH)
            return
        }
        WatchManager.setEnabled(true)
    }

    private fun missingWatchPermissions(): List<String> =
        VendorHelper.missingBluetoothPermissions(requireContext())

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_WATCH) {
            val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (granted) {
                WatchManager.setEnabled(true)
            } else {
                watchSwitch.setCheckedInstant(false)
                Toast.makeText(requireContext(), R.string.watch_perm_denied, Toast.LENGTH_LONG).show()
            }
            refreshPermPanel()
            return
        }
        if (requestCode == REQ_BLUETOOTH || requestCode == REQ_NOTIFICATION) {
            refreshPermPanel()
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    private fun renderWatch(s: WatchManager.Snapshot) {
        watchSwitch.setOnCheckedChangeListener(null)
        watchSwitch.setCheckedInstant(s.enabled)
        watchSwitch.setOnCheckedChangeListener { _, checked -> setWatchEnabled(checked) }
        watchTitle.text = if (s.connected && s.name.isNotBlank()) s.name else getString(R.string.watch_title_off)
        watchTitle.isClickable = s.enabled
        watchTitle.setOnClickListener { if (s.enabled) showRenameWatch() }
        watchStatus.text = when {
            !s.enabled -> getString(R.string.watch_status_off)
            s.state == WatchManager.STATE_SCANNING -> s.detail.ifBlank { getString(R.string.watch_status_scanning) }
            s.state == WatchManager.STATE_CONNECTING -> getString(R.string.watch_status_connecting)
            s.state == WatchManager.STATE_BINDING -> s.detail.ifBlank { getString(R.string.watch_status_connecting) }
            s.connected -> getString(R.string.watch_status_connected)
            else -> s.detail.ifBlank { getString(R.string.watch_status_off) }
        }
        watchBody.visibility = if (s.enabled) View.VISIBLE else View.GONE
        watchUnbind.visibility = if (s.enabled && (s.address.isNotBlank() || s.connected)) View.VISIBLE else View.GONE
        setWatchRow(R.id.row_watch_battery, R.string.label_watch_battery, if (s.battery >= 0) "${s.battery}%" else DASH)
        setWatchRow(
            R.id.row_watch_steps,
            R.string.label_watch_steps,
            if (s.steps >= 0) getString(R.string.watch_steps_value, s.steps, s.kcal.coerceAtLeast(0), s.distanceM.coerceAtLeast(0)) else DASH,
        )
        setWatchRow(R.id.row_watch_heart, R.string.label_watch_heart, if (s.heartRate > 0) getString(R.string.watch_heart_value, s.heartRate) else DASH)
        setWatchRow(R.id.row_watch_sleep, R.string.label_watch_sleep, sleepSummary(s))
        setWatchRow(R.id.row_watch_spo2, R.string.label_watch_spo2, if (s.spo2 > 0) "${s.spo2}%" else DASH)
        setWatchRow(
            R.id.row_watch_bp,
            R.string.label_watch_bp,
            if (s.bpSys > 0 && s.bpDia > 0) "${s.bpSys}/${s.bpDia} mmHg" else DASH,
        )
        setWatchRow(R.id.row_watch_firmware, R.string.label_watch_firmware, s.firmware.ifBlank { DASH })
        setWatchRow(
            R.id.row_watch_sync,
            R.string.label_watch_sync,
            if (s.updatedAt > 0) timeFmt.format(Date(s.updatedAt)) else getString(R.string.value_never),
        )
    }

    /** 手表改名：改完立即生效，上报与插件展示同步使用新名称 */
    private fun showRenameWatch() {
        val ctx = requireContext()
        val input = android.widget.EditText(ctx).apply {
            setText(Prefs.watchName.ifBlank { WatchManager.snapshot().name })
            setSingleLine(true)
            setSelection(text.length)
            setHint(R.string.watch_rename_hint)
        }
        val wrap = android.widget.FrameLayout(ctx).apply {
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle(R.string.watch_rename_title)
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(ctx, R.string.watch_rename_empty, Toast.LENGTH_SHORT).show()
                } else {
                    WatchManager.renameWatch(name)
                    Toast.makeText(ctx, R.string.watch_renamed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmUnbind() {
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.watch_unbind_title)
            .setMessage(R.string.watch_unbind_msg)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                WatchManager.unbind()
                Toast.makeText(requireContext(), R.string.watch_unbind_done, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun measure(action: () -> Unit) {
        if (WatchManager.snapshot().connected) {
            action()
            Toast.makeText(requireContext(), R.string.watch_measure_tip, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(requireContext(), R.string.watch_need_connect, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setWatchRow(rowId: Int, labelRes: Int, value: String) {
        val row = view?.findViewById<LinearLayout>(rowId) ?: return
        row.findViewById<TextView>(R.id.info_label).setText(labelRes)
        row.findViewById<TextView>(R.id.info_value).text = value
    }

    /** 时长文本：7 小时 20 分 / 40 分 */
    private fun durationText(min: Int): String {
        if (min <= 0) return "0 分"
        val h = min / 60
        val m = min % 60
        return if (h > 0) "$h 小时 $m 分" else "$m 分"
    }

    /** 当天第几分钟 → HH:mm */
    private fun clockText(minuteOfDay: Int): String =
        "%02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)

    /**
     * 睡眠行：总时长 + 入睡-起床 + 浅睡/深睡分段。
     * 手表只回起止时间时没有分段；数据超过 12 小时没更新会标「非昨夜」，
     * 避免把前两天的旧睡眠当成今天的结果。
     */
    private fun sleepSummary(s: WatchManager.Snapshot): String {
        if (s.sleepMin <= 0) return DASH
        val sb = StringBuilder(durationText(s.sleepMin))
        if (s.sleepStartMin >= 0 && s.sleepEndMin >= 0) {
            sb.append("  ").append(clockText(s.sleepStartMin)).append("-").append(clockText(s.sleepEndMin))
        }
        if (!s.sleepEstimated && s.sleepLightMin >= 0 && s.sleepDeepMin >= 0) {
            sb.append("（浅 ").append(durationText(s.sleepLightMin))
                .append(" / 深 ").append(durationText(s.sleepDeepMin)).append("）")
        }
        if (s.sleepAt > 0 && System.currentTimeMillis() - s.sleepAt > 12 * 3600_000L) {
            sb.append("  非昨夜")
        }
        return sb.toString()
    }

    private companion object {
        const val REQ_WATCH = 2101
        const val REQ_BLUETOOTH = 2102
        const val REQ_NOTIFICATION = 2103
        const val DASH = "—"
    }

    // ---- 连接探测（服务未运行时） ----

    private fun probeConnection() {
        if (!Prefs.isConfigured()) {
            Toast.makeText(requireContext(), R.string.watch_need_consent, Toast.LENGTH_SHORT).show()
            (activity as? MainActivity)?.openSettings()
            return
        }
        probeWs?.stop()
        lastState = WsClient.STATE_CONNECTING
        renderState(WsClient.STATE_CONNECTING, getString(R.string.probe_testing))
        probeWs = WsClient(requireContext().applicationContext, this).also { it.start() }
        // 8 秒内没连上就按失败展示
        viewLifecycleOwner.lifecycleScope.launch {
            delay(8000)
            if (probeWs != null && lastState != WsClient.STATE_ONLINE) {
                renderState(WsClient.STATE_ERROR, getString(R.string.probe_timeout))
                probeWs?.stop()
                probeWs = null
            }
        }
    }

    override fun onStateChanged(state: String) {
        lastState = state
        val detail = when (state) {
            WsClient.STATE_ONLINE ->
                "已连接 ${Prefs.serverUrl}\n设备 ID：${Prefs.deviceId.take(8)}…\n设备名：${Prefs.deviceName}"
            WsClient.STATE_CONNECTING -> getString(R.string.probe_testing)
            WsClient.STATE_ERROR -> "连接失败，请检查服务器地址与设备令牌"
            else -> getString(R.string.state_offline)
        }
        lifecycleScope.launch(Dispatchers.Main) { renderState(state, detail) }
    }

    // 首页探测客户端不会收到降级回调（仅前台服务使用），空实现即可
    override fun onServiceDegraded(reason: String) {}
}
