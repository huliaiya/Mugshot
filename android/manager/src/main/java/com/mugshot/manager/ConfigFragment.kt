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
import java.net.URI

/** 配置页：读取并远程修改服务端全部设置（多数热生效），支持一键轮换 Token。 */
class ConfigFragment : Fragment() {

    private lateinit var editListen: EditText
    private lateinit var editDataDir: EditText
    private lateinit var editRate: EditText
    private lateinit var editFreshTimeout: EditText
    private lateinit var editFreshCooldown: EditText
    private lateinit var editRetention: EditText
    private lateinit var editTimeout: EditText
    private lateinit var editRepo: EditText
    private lateinit var editMirror: EditText
    private lateinit var switchAutoCheck: SwitchCompat
    private lateinit var switchAutoApply: SwitchCompat
    private lateinit var switchWebUi: SwitchCompat
    private lateinit var tokenView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var card: View
    private lateinit var errorView: TextView

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        val v = inflater.inflate(R.layout.fragment_config, container, false)
        card = v.findViewById(R.id.cfg_card)
        errorView = v.findViewById(R.id.cfg_error)
        errorView.setOnClickListener { load() }
        editListen = v.findViewById(R.id.cfg_listen)
        editDataDir = v.findViewById(R.id.cfg_datadir)
        editRate = v.findViewById(R.id.cfg_rate)
        editFreshTimeout = v.findViewById(R.id.cfg_fresh_timeout)
        editFreshCooldown = v.findViewById(R.id.cfg_fresh_cooldown)
        editRetention = v.findViewById(R.id.cfg_retention)
        editTimeout = v.findViewById(R.id.cfg_timeout)
        editRepo = v.findViewById(R.id.cfg_repo)
        editMirror = v.findViewById(R.id.cfg_mirror)
        switchAutoCheck = v.findViewById(R.id.cfg_autocheck)
        switchAutoApply = v.findViewById(R.id.cfg_autoapply)
        switchWebUi = v.findViewById(R.id.cfg_webui)
        tokenView = v.findViewById(R.id.cfg_token)
        progress = v.findViewById(R.id.cfg_progress)

        // 本机偏好：只写本地 Prefs，不随「保存设置」提交给服务端
        val switchLogAutoScroll = v.findViewById<SwitchCompat>(R.id.cfg_log_autoscroll)
        switchLogAutoScroll.setCheckedInstant(Prefs.logAutoScroll)
        switchLogAutoScroll.setOnCheckedChangeListener { _, checked -> Prefs.logAutoScroll = checked }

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
                is ServerConfig -> {
                    fill(result)
                    errorView.visibility = View.GONE
                    // 读取成功后再显示卡片：开关不会先以默认的"关"出现再跳成"开"
                    card.visibility = View.VISIBLE
                }
                is Exception -> {
                    errorView.text = "读取配置失败：${result.message}（点此重试）"
                    errorView.visibility = View.VISIBLE
                    Toast.makeText(requireContext(), "读取配置失败：${result.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun fill(c: ServerConfig) {
        editListen.setText(c.listen)
        editDataDir.setText(c.dataDir)
        editRate.setText(c.reportRatePerMin.toString())
        editFreshTimeout.setText(c.freshTimeoutMs.toString())
        editFreshCooldown.setText(c.freshCooldownMs.toString())
        editRetention.setText(c.retentionDays.toString())
        editTimeout.setText(c.onlineTimeoutSec.toString())
        editRepo.setText(c.githubRepo)
        editMirror.setText(c.githubMirror)
        switchAutoCheck.setCheckedInstant(c.updateAutoCheck)
        switchAutoApply.setCheckedInstant(c.updateAutoApply)
        switchWebUi.setCheckedInstant(c.webuiEnabled)
        tokenView.text = c.token
    }

    private fun save() {
        val patch = JSONObject()
        val listen = editListen.text.toString().trim()
        if (listen.isNotBlank()) patch.put("listen", listen)
        val dataDir = editDataDir.text.toString().trim()
        if (dataDir.isNotBlank()) patch.put("data_dir", dataDir)
        editRate.text.toString().toIntOrNull()?.let { patch.put("report_rate_per_min", it) }
        editFreshTimeout.text.toString().toIntOrNull()?.let { patch.put("fresh_timeout_ms", it) }
        editFreshCooldown.text.toString().toIntOrNull()?.let { patch.put("fresh_cooldown_ms", it) }
        editRetention.text.toString().toIntOrNull()?.let { patch.put("retention_days", it) }
        editTimeout.text.toString().toIntOrNull()?.let { patch.put("online_timeout_sec", it) }
        patch.put("github_repo", editRepo.text.toString().trim())
        patch.put("github_mirror", editMirror.text.toString().trim())
        patch.put("update_auto_check", switchAutoCheck.isChecked)
        patch.put("update_auto_apply", switchAutoApply.isChecked)
        patch.put("webui_enabled", switchWebUi.isChecked)

        progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try { ApiClient(Prefs.serverUrl, Prefs.token).saveConfig(patch) } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            progress.visibility = View.GONE
            when (result) {
                is SaveResult -> {
                    var msg = result.note
                    if (result.restartRequired) msg += "\n（数据目录与 Web 面板开关需重启服务后生效）"
                    // 端口热切换后本 App 要跟着换地址，否则会一直连不上
                    if (result.listenChanged && result.listen.isNotBlank()) {
                        applyListen(result.listen)
                        msg += "\n已自动改用新地址：${Prefs.serverUrl}"
                    }
                    Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                    load()
                }
                is Exception -> Toast.makeText(requireContext(), "保存失败：${result.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 把服务端新的监听端口套到本机保存的地址上（主机与协议保持不变）。 */
    private fun applyListen(listen: String) {
        val old = Prefs.serverUrl
        val port = listen.substringAfterLast(':')
        if (port.isBlank()) return
        val scheme = if (old.startsWith("https")) "https" else "http"
        val host = try {
            URI(old).host ?: "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
        Prefs.serverUrl = "$scheme://$host:$port"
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
                is SaveResult -> {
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
