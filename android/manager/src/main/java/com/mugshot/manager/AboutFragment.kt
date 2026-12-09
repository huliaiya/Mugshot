package com.mugshot.manager

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 关于页：服务器版本 / 运行状态 / 更新检查，以及更换服务器入口。 */
class AboutFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        val v = inflater.inflate(R.layout.fragment_about, container, false)
        val serverView = v.findViewById<TextView>(R.id.about_server)
        val infoView = v.findViewById<TextView>(R.id.about_info)
        val latestView = v.findViewById<TextView>(R.id.about_latest)

        serverView.text = "服务器：${Prefs.serverUrl}"

        fun refresh() {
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

        v.findViewById<Button>(R.id.about_check).setOnClickListener { refresh() }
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
