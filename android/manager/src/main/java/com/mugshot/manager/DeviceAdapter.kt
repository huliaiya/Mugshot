package com.mugshot.manager

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class DeviceAdapter(
    private val onClick: (DeviceItem) -> Unit,
) : RecyclerView.Adapter<DeviceAdapter.VH>() {

    private val items = ArrayList<DeviceItem>()

    fun submit(list: List<DeviceItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val dot: ImageView = view.findViewById(R.id.device_dot)
        val name: TextView = view.findViewById(R.id.device_name)
        val status: TextView = view.findViewById(R.id.device_status)
        val line1: TextView = view.findViewById(R.id.device_line1)
        val line2: TextView = view.findViewById(R.id.device_line2)
        val time: TextView = view.findViewById(R.id.device_time)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_device, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val d = items[position]
        val ctx = h.itemView.context
        h.name.text = d.name
        h.dot.setImageResource(if (d.online) R.drawable.dot_green else R.drawable.dot_red)
        h.status.text = if (d.online) "在线" else "离线"
        h.status.setTextColor(ctx.getColor(if (d.online) R.color.green else R.color.red))

        // 第一行：电量 / 充电 / 网络 / 屏幕
        val sb = StringBuilder()
        sb.append(if (d.battery >= 0) "电量 ${d.battery}%" else "电量未知")
        if (d.charging) sb.append("·充电")
        if (d.networkType.isNotBlank()) sb.append("  ").append(networkLabel(d.networkType))
        sb.append(if (d.screenOn) "  亮屏" else "  息屏")
        h.line1.text = sb.toString()

        // 第二行：前台应用 / 手表 / 心率 / 步数
        val sb2 = StringBuilder()
        if (d.foregroundApp.isNotBlank()) sb2.append("前台：${d.foregroundApp}")
        if (d.watchConnected) {
            val wn = d.watchName.ifBlank { "已连接" }
            sb2.append("  手表 $wn")
        } else {
            sb2.append("  手表未绑定")
        }
        if (d.heartRate > 0) sb2.append("  心率 ${d.heartRate}")
        if (d.steps > 0) sb2.append("  步数 ${d.steps}")
        h.line2.text = sb2.toString().ifBlank { "暂无上报数据" }

        h.time.text = "最后上报 " + relativeTime(d.lastReportAt)
        h.itemView.setOnClickListener { onClick(d) }
    }

    override fun getItemCount() = items.size

    companion object {
        fun networkLabel(t: String) = when (t) {
            "wifi" -> "WiFi"
            "mobile" -> "移动网络"
            else -> "无网络"
        }

        fun relativeTime(ts: Long): String {
            if (ts <= 0) return "从未"
            val sec = (System.currentTimeMillis() - ts) / 1000
            return when {
                sec < 0 -> "刚刚"
                sec < 60 -> "${sec}秒前"
                sec < 3600 -> "${sec / 60}分钟前"
                sec < 86400 -> "${sec / 3600}小时前"
                else -> "${sec / 86400}天前"
            }
        }
    }
}
