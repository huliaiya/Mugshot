package com.mugshot.manager

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 配置页：读取并远程修改服务器设置（全部热生效），支持一键轮换 Token。 */
class ConfigFragment : Fragment() {

    private lateinit var editListen: EditText
    private lateinit var editRate: EditText
    private lateinit var editRetention: EditText
    private lateinit var editTimeout: EditText
    private lateinit var editMirror: EditText
    private lateinit var switchAutoCheck: SwitchCompat
    private lateinit var tokenView: TextView
    private lateinit var progress: ProgressBar

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        val v = inflater.inflate(R.layout.fragment_config, container, false)
        editListen = v.findViewById(R.id.cfg_listen)
        editRate = v.findViewById(R.id.cfg_rate)
        editRetention = v.findViewById(R.id.cfg_retention)
        editTimeout = v.findViewById(R.id.cfg_timeout)
        editMirror = v.findViewById(R.id.cfg_mirror)
        switchAutoCheck = v.findViewById(R.id.cfg_autocheck)
        tokenView = v.findViewById(R.id.cfg_token)
        progress = v.findViewById(R.id.cfg_progress)

        v.findViewById<Button>(R.id.cfg_save).setOnClickListener { save() }
        v.findViewById<Button>(R.id.cfg_regen).setOnClickListener { regenToken() }
        return v
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        load()
    }

    private fun load() {
        progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try { ApiClient(Prefs.serverUrl, Prefs.token).config() } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            progress.visibility = View.GONE
            when (result) {
                is ServerConfig -> fill(result)
                is Exception -> Toast.makeText(requireContext(), "读取配置失败：${result.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun fill(c: ServerConfig) {
        editListen.setText(c.listen)
        editRate.setText(c.reportRatePerMin.toString())
        editRetention.setText(c.retentionDays.toString())
        editTimeout.setText(c.onlineTimeoutSec.toString())
        editMirror.setText(c.githubMirror)
        switchAutoCheck.isChecked = c.updateAutoCheck
        tokenView.text = c.token
    }

    private fun save() {
        val patch = JSONObject()
        val listen = editListen.text.toString().trim()
        if (listen.isNotBlank()) patch.put("listen", listen)
        editRate.text.toString().toIntOrNull()?.let { patch.put("report_rate_per_min", it) }
        editRetention.text.toString().toIntOrNull()?.let { patch.put("retention_days", it) }
        editTimeout.text.toString().toIntOrNull()?.let { patch.put("online_timeout_sec", it) }
        patch.put("github_mirror", editMirror.text.toString().trim())
        patch.put("update_auto_check", switchAutoCheck.isChecked)

        progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try { ApiClient(Prefs.serverUrl, Prefs.token).saveConfig(patch) } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            progress.visibility = View.GONE
            when (result) {
                is String -> Toast.makeText(requireContext(), result, Toast.LENGTH_LONG).show()
                is Exception -> Toast.makeText(requireContext(), "保存失败：${result.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun regenToken() {
        val newToken = java.util.UUID.randomUUID().toString().replace("-", "")
        AlertDialog.Builder(requireContext())
            .setTitle("重新生成 Token")
            .setMessage("将轮换为新 Token，旧 Token 立即失效，其他客户端需用新 Token 重新连接。\n\n$newToken")
            .setPositiveButton("轮换") { _, _ -> applyToken(newToken) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyToken(newToken: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try {
                    ApiClient(Prefs.serverUrl, Prefs.token).saveConfig(JSONObject().put("token", newToken))
                } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            when (result) {
                is String -> {
                    // 轮换成功后本机旧 token 已失效，更新为新 token 保持连接
                    Prefs.token = newToken
                    tokenView.text = newToken
                    Toast.makeText(requireContext(), "已轮换 Token 并更新本机连接", Toast.LENGTH_LONG).show()
                }
                is Exception -> Toast.makeText(requireContext(), "轮换失败：${result.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
