package com.mugshot.manager

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 关于页：服务器版本 / 运行状态 / 更新检查，以及更换服务器入口。 */
class AboutFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        val v = inflater.inflate(R.layout.fragment_about, container, false)
        v.findViewById<TextView>(R.id.about_server).text = "服务器：${Prefs.serverUrl}"
        v.findViewById<Button>(R.id.about_check).setOnClickListener { refresh() }
        v.findViewById<Button>(R.id.about_restart).setOnClickListener { confirmRestart() }
        v.findViewById<Button>(R.id.about_reconnect).setOnClickListener {
            // 更换服务器：保留当前值预填，回到连接页编辑
            val intent = Intent(requireContext(), ConnectActivity::class.java)
            intent.putExtra("force_edit", true)
            startActivity(intent)
            requireActivity().finish()
        }
        return v
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refresh()
    }

    private fun refresh() {
        val root = view ?: return
        val infoView = root.findViewById<TextView>(R.id.about_info)
        val latestView = root.findViewById<TextView>(R.id.about_latest)
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try {
                    val api = ApiClient(Prefs.serverUrl, Prefs.token)
                    Pair(api.health(), api.versionInfo())
                } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            when (result) {
                is Pair<*, *> -> {
                    val h = result.first as Health
                    val ver = result.second as JSONObject
                    infoView.text = buildString {
                        append("版本 ${h.version}")
                        if (h.commit.isNotBlank()) append(" (${h.commit})")
                        append("\nGo ${h.go}")
                        append("\n运行时长 ${formatUptime(h.uptimeSec)}")
                        append("\n设备 在线 ${h.devicesOnline} / 共 ${h.devicesTotal}")
                    }
                    val latest = ver.optString("latest")
                    val hasUpdate = ver.optBoolean("update")
                    latestView.text = when {
                        latest.isBlank() -> "最新版本：未知"
                        hasUpdate -> "发现新版本：$latest（当前 ${h.version}）"
                        else -> "已是最新（$latest）"
                    }
                }
                is Exception -> infoView.text = "加载失败：${result.message}"
            }
        }
    }

    /** 二次确认后重启服务端，并等它恢复。 */
    private fun confirmRestart() {
        AlertDialog.Builder(requireContext())
            .setTitle("重启服务端")
            .setMessage("服务端会立即重启，约几秒后恢复（由 systemd 自动拉起）。\n期间上报与查询会短暂中断，确定继续？")
            .setPositiveButton("重启") { _, _ -> doRestart() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doRestart() {
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try { ApiClient(Prefs.serverUrl, Prefs.token).restart() } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            when (result) {
                is String -> {
                    Toast.makeText(requireContext(), result, Toast.LENGTH_LONG).show()
                    waitForServerBack()
                }
                is Exception -> Toast.makeText(
                    requireContext(), "重启失败：${result.message}", Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** 重启后轮询 /health，最多等 30 秒。 */
    private fun waitForServerBack() {
        viewLifecycleOwner.lifecycleScope.launch {
            val back = withContext(Dispatchers.IO) {
                for (i in 0 until 20) {
                    delay(1500)
                    try {
                        ApiClient(Prefs.serverUrl, Prefs.token).health()
                        return@withContext true
                    } catch (_: Exception) {
                        // 服务还在重启中
                    }
                }
                false
            }
            if (view == null) return@launch
            Toast.makeText(
                requireContext(),
                if (back) "服务端已恢复" else "等待服务端恢复超时，请稍后刷新",
                Toast.LENGTH_LONG,
            ).show()
            refresh()
        }
    }

    private fun formatUptime(sec: Long): String {
        val d = sec / 86400
        val h = (sec % 86400) / 3600
        val m = (sec % 3600) / 60
        return when {
            d > 0 -> "${d}天${h}小时"
            h > 0 -> "${h}小时${m}分"
            m > 0 -> "${m}分钟"
            else -> "${sec}秒"
        }
    }
}
