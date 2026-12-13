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
        v.findViewById<Button>(R.id.about_update).setOnClickListener { checkThenUpdate() }
        v.findViewById<Button>(R.id.about_sudo).setOnClickListener { editSudoPassword() }
        syncSudoButton()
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
                        append("版本 ${if (h.release.isNotBlank()) "v${h.release.trimStart('v')}" else h.version}")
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

    private fun syncSudoButton() {
        val btn = view?.findViewById<Button>(R.id.about_sudo) ?: return
        btn.text = if (Prefs.hasSudoPassword()) "服务器 sudo 密码（已设置）" else "服务器 sudo 密码（未设置）"
    }

    // ---- 服务端更新 ----

    /** 先查最新版本，把版本变化和说明摆给用户确认，再执行更新。 */
    private fun checkThenUpdate() {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try {
                    ApiClient(Prefs.serverUrl, Prefs.token).updateCheck()
                } catch (e: Exception) { e }
            }
            if (view == null) return@launch
            when (result) {
                is JSONObject -> {
                    val latest = result.optString("latest")
                    val hasUpdate = result.optBoolean("update_available")
                    if (!hasUpdate) {
                        Toast.makeText(requireContext(), "服务端已是最新（$latest）", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val notes = result.optString("notes").trim().take(600)
                    AlertDialog.Builder(requireContext())
                        .setTitle("更新服务端到 $latest")
                        .setMessage(
                            "当前 ${result.optString("current")} → $latest\n" +
                                (if (notes.isNotBlank()) "\n$notes\n" else "") +
                                "\n更新会下载并校验新二进制，然后重启服务端（约几秒），" +
                                "期间设备上报和查询会短暂中断。",
                        )
                        .setPositiveButton("更新") { _, _ -> doUpdate() }
                        .setNegativeButton("取消", null)
                        .show()
                }
                is Exception -> Toast.makeText(
                    requireContext(), "检查更新失败：${result.message}", Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun doUpdate() {
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try {
                    ApiClient(Prefs.serverUrl, Prefs.token).updateServer(Prefs.sudoPassword)
                } catch (e: ApiException) {
                    e
                } catch (e: Exception) {
                    e
                }
            }
            if (view == null) return@launch
            when (result) {
                is JSONObject -> {
                    if (result.optBoolean("pending")) {
                        // 标准 systemd 安装：服务端已暂存并提交更新请求，
                        // 由 root 侧的 mugshot-update.path 单元替换并重启，这里等版本真正变化
                        val to = result.optString("to")
                        Toast.makeText(
                            requireContext(),
                            "已提交更新到 $to，等待系统更新助手执行…",
                            Toast.LENGTH_LONG,
                        ).show()
                        waitForServerBack(expectTag = to)
                        return@launch
                    }
                    if (!result.optBoolean("updated", true)) {
                        Toast.makeText(requireContext(), result.optString("note", "已是最新版本"), Toast.LENGTH_LONG).show()
                        refresh()
                        return@launch
                    }
                    Toast.makeText(
                        requireContext(),
                        "已更新到 ${result.optString("to")}，服务端正在重启…",
                        Toast.LENGTH_LONG,
                    ).show()
                    waitForServerBack()
                }
                is ApiException -> {
                    val canSudo = result.json?.optBoolean("can_sudo") == true
                    val looksLikeSudo = result.message?.startsWith("提权更新失败") == true
                    // 服务端明确说"要 sudo 才能装"或提权本身失败：直接弹密码框，填完重试
                    if (canSudo && (result.code == 403 || looksLikeSudo)) {
                        editSudoPassword(
                            reason = result.json?.optString("error").orEmpty(),
                            thenUpdate = true,
                        )
                    } else {
                        Toast.makeText(requireContext(), "更新失败：${result.message}", Toast.LENGTH_LONG).show()
                    }
                }
                is Exception -> Toast.makeText(
                    requireContext(), "更新失败：${result.message}", Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** 编辑 sudo 密码（空值表示清除）。thenUpdate=true 时保存后直接重试更新。 */
    private fun editSudoPassword(reason: String = "", thenUpdate: Boolean = false) {
        val ctx = requireContext()
        val input = android.widget.EditText(ctx).apply {
            hint = "服务器上运行 mugshot 用户的 sudo 密码"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText("")
        }
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(android.widget.TextView(ctx).apply {
                text = if (reason.isNotBlank()) "上次失败原因：$reason" else
                    "安装目录属 root 时更新需要 sudo 提权。密码用本机密钥加密保存，只发给当前配置的服务器。"
                textSize = 13f
            })
            addView(input)
        }
        AlertDialog.Builder(ctx)
            .setTitle("服务器 sudo 密码")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                Prefs.sudoPassword = input.text.toString()
                syncSudoButton()
                Toast.makeText(ctx, if (Prefs.hasSudoPassword()) "已保存" else "已清除", Toast.LENGTH_SHORT).show()
                if (thenUpdate) doUpdate()
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("清除") { _, _ ->
                Prefs.sudoPassword = ""
                syncSudoButton()
                Toast.makeText(ctx, "已清除 sudo 密码", Toast.LENGTH_SHORT).show()
            }
            .show()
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

    /** 重启后轮询 /health，最多等 30 秒；expectTag 非空时还要等版本真正切到该 tag。 */
    private fun waitForServerBack(expectTag: String = "") {
        viewLifecycleOwner.lifecycleScope.launch {
            val back = withContext(Dispatchers.IO) {
                var sawExpected = expectTag.isBlank()
                // 有期望版本时多等一会儿（助手单元 + 重启），最多约 90 秒
                val rounds = if (sawExpected) 20 else 60
                for (i in 0 until rounds) {
                    delay(1500)
                    try {
                        val v = ApiClient(Prefs.serverUrl, Prefs.token).versionInfo()
                        if (expectTag.isNotBlank()) {
                            val want = expectTag.trimStart('v')
                            val release = v.optString("release").trimStart('v')
                            if (release.isNotBlank()) {
                                if (release == want) {
                                    sawExpected = true
                                    break
                                }
                            } else if (!v.optBoolean("update", true) &&
                                v.optString("latest").trimStart('v') == want
                            ) {
                                // 旧版服务端没有 release 字段：用"已是最新"当判据
                                sawExpected = true
                                break
                            }
                        }
                    } catch (_: Exception) {
                        // 服务还在重启中
                    }
                }
                sawExpected
            }
            if (view == null) return@launch
            Toast.makeText(
                requireContext(),
                when {
                    back && expectTag.isNotBlank() -> "服务端已更新到 $expectTag"
                    back -> "服务端已恢复"
                    expectTag.isNotBlank() -> "等待超时：版本还没变。请确认服务端 unit 已随本次升级更新（systemctl status mugshot-update.path）"
                    else -> "等待服务端恢复超时，请稍后刷新"
                },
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
