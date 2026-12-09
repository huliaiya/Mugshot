package com.mugshot.manager

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 启动页：填写服务器地址与统一 Token，验证通过后进入主界面。 */
class ConnectActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GlassUi.applyEdgeToEdge(window)
        setContentView(R.layout.activity_connect)
        GlassUi.applyBackdropBlur(findViewById(R.id.backdrop))
        GlassUi.applyContentInsets(findViewById(R.id.content_root))

        val forceEdit = intent.getBooleanExtra("force_edit", false)
        if (Prefs.isConfigured() && !forceEdit) {
            openMain()
            return
        }

        val urlInput = findViewById<EditText>(R.id.input_url)
        val tokenInput = findViewById<EditText>(R.id.input_token)
        val btn = findViewById<Button>(R.id.btn_connect)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val msg = findViewById<TextView>(R.id.connect_msg)

        urlInput.setText(Prefs.serverUrl)
        tokenInput.setText(Prefs.token)

        btn.setOnClickListener {
            val url = normalizeUrl(urlInput.text.toString())
            val token = tokenInput.text.toString().trim()
            if (url.isEmpty()) { msg.text = "请填写服务器地址"; return@setOnClickListener }
            if (token.isEmpty()) { msg.text = "请填写 Token"; return@setOnClickListener }

            btn.isEnabled = false
            progress.visibility = View.VISIBLE
            msg.text = "正在验证连接…"

            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    try {
                        val api = ApiClient(url, token)
                        api.health()  // 探活
                        api.config()  // 验证令牌（401 会抛异常）
                        null
                    } catch (e: Exception) {
                        e.message ?: "连接失败"
                    }
                }
                btn.isEnabled = true
                progress.visibility = View.GONE
                if (error == null) {
                    Prefs.serverUrl = url
                    Prefs.token = token
                    Toast.makeText(this@ConnectActivity, "连接成功", Toast.LENGTH_SHORT).show()
                    openMain()
                } else {
                    msg.text = "连接失败：$error"
                }
            }
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        /** 规范化服务器地址：补协议、去尾斜杠、容忍粘贴 .../ui 管理页地址。 */
        fun normalizeUrl(input: String): String {
            var u = input.trim()
            if (u.isEmpty()) return ""
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
            u = u.trimEnd('/')
            if (u.endsWith("/ui")) u = u.removeSuffix("/ui")
            return u
        }
    }
}
