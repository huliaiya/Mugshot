package com.mugshot.manager

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设备页：设备卡片列表，下拉刷新 + 8 秒自动刷新（仅页面可见时），支持移除 / 删除设备。 */
class DevicesFragment : Fragment() {

    private lateinit var adapter: DeviceAdapter
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var summary: TextView
    private lateinit var empty: TextView

    @Volatile
    private var lastHealth: Health? = null

    @Volatile
    private var lastHealthAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            load(showSpinner = false)
            handler.postDelayed(this, 8000)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        val v = inflater.inflate(R.layout.fragment_devices, container, false)
        swipe = v.findViewById(R.id.swipe)
        summary = v.findViewById(R.id.devices_summary)
        empty = v.findViewById(R.id.devices_empty)
        val recycler = v.findViewById<RecyclerView>(R.id.devices_list)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        adapter = DeviceAdapter { showActions(it) }
        recycler.adapter = adapter
        swipe.setOnRefreshListener { load(showSpinner = true) }
        return v
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        load(showSpinner = true)
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.autoRefresh) handler.postDelayed(tick, 8000)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    private fun load(showSpinner: Boolean) {
        if (showSpinner) swipe.isRefreshing = true
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try {
                    val api = ApiClient(Prefs.serverUrl, Prefs.token)
                    // /health 只用于顶部"在线 x / 共 y"，每 60 秒取一次即可；
                    // 设备列表自身带在线标记，8 秒一次的轮询不必再打一个请求。
                    val now = System.currentTimeMillis()
                    val cached = lastHealth
                    val health = if (cached != null && now - lastHealthAt < 60_000L) cached else {
                        api.health().also { lastHealth = it; lastHealthAt = now }
                    }
                    Pair(health, api.devices())
                } catch (e: Exception) {
                    e
                }
            }
            if (view == null) return@launch
            swipe.isRefreshing = false
            when (result) {
                is Pair<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    val devices = result.second as List<DeviceItem>
                    val health = result.first as Health
                    summary.text = "在线 ${health.devicesOnline} / 共 ${health.devicesTotal} 台"
                    empty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
                    adapter.submit(devices)
                }
                is Exception -> {
                    if (showSpinner) {
                        Toast.makeText(requireContext(), "刷新失败：${result.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showActions(d: DeviceItem) {
        // 仅在手表已连接时提供心率/血压/血氧测量；未绑定/未连接手表不展示测量入口
        val items = mutableListOf<String>()
        val actions = mutableListOf<String>()
        if (d.watchConnected) {
            items.addAll(listOf("测心率", "测血压", "测血氧"))
            actions.addAll(listOf("heart_rate", "blood_pressure", "spo2"))
        }
        items.add("从列表移除（保留历史）")
        actions.add("hide")
        items.add("彻底删除")
        actions.add("delete")

        val builder = AlertDialog.Builder(requireContext()).setTitle(d.name)
        if (!d.watchConnected) {
            builder.setMessage("未连接手表，心率 / 血压 / 血氧测量不可用。")
        }
        builder.setItems(items.toTypedArray()) { _, which ->
            when (val act = actions[which]) {
                "heart_rate" -> doMeasure(d, act, "心率")
                "blood_pressure" -> doMeasure(d, act, "血压")
                "spo2" -> doMeasure(d, act, "血氧")
                "hide" -> doAction(d, act)
                "delete" -> confirmDelete(d)
            }
        }
        builder.setNegativeButton("取消", null).show()
    }

    // ---- 手表测量 ----

    private var progress: AlertDialog? = null

    private fun doMeasure(d: DeviceItem, kind: String, label: String) {
        progress?.dismiss()
        progress = AlertDialog.Builder(requireContext())
            .setMessage("正在让「${d.name}」的手表测量$label，请稍候…")
            .setCancelable(false)
            .show()
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    ApiClient(Prefs.serverUrl, Prefs.token).measure(d.id, kind)
                } catch (e: Exception) {
                    e
                }
            }
            progress?.dismiss()
            progress = null
            when (result) {
                is MeasureResult -> showMeasureResult(d, label, result)
                is Exception -> Toast.makeText(
                    requireContext(), "测量失败：${result.message}", Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showMeasureResult(d: DeviceItem, label: String, r: MeasureResult) {
        val lines = mutableListOf<String>()
        if (!r.watchConnected) {
            lines += "手表未连接，未取得本次测量读数。"
        } else {
            val watchName = r.watchName.ifBlank { "已连接" }
            lines += "手表：$watchName"
            if (r.heartRate > 0) lines += "心率：${r.heartRate} bpm"
            if (r.bpText.isNotBlank()) lines += "血压：${r.bpText}"
            if (r.spo2 > 0) lines += "血氧：${r.spo2}%"
        }
        if (!r.ok) {
            lines += "结果：${r.error.ifBlank { "未取得本次新读数（来源：${r.source.ifBlank { "无" }}）" }}"
        } else {
            lines += "数据来源：${r.source}"
        }
        AlertDialog.Builder(requireContext())
            .setTitle("测量结果 · ${d.name}（$label）")
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton("好", null)
            .show()
        load(showSpinner = false)
    }

    private fun confirmDelete(d: DeviceItem) {
        AlertDialog.Builder(requireContext())
            .setTitle("彻底删除")
            .setMessage("将删除 ${d.name} 及其全部历史数据，不可恢复。确定？")
            .setPositiveButton("删除") { _, _ -> doAction(d, "delete") }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doAction(d: DeviceItem, action: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    ApiClient(Prefs.serverUrl, Prefs.token).deviceAction(d.id, action)
                    null
                } catch (e: Exception) {
                    e.message
                }
            }
            if (err == null) {
                Toast.makeText(requireContext(), "已完成", Toast.LENGTH_SHORT).show()
                load(showSpinner = true)
            } else {
                Toast.makeText(requireContext(), "操作失败：$err", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
