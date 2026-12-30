package me.happin.kmp.spike

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.runBlocking
import me.happin.kmp.shared.ApiClient
import me.happin.kmp.shared.Greeting

/**
 * KMP Spike Android 空壳：只验证三件事——
 * 1) 能引入 shared 模块并调用普通 Kotlin 方法（Greeting）
 * 2) 能通过 shared 里的 Ktor(OkHttp) 发起 HTTPS 请求（ApiClient.fetchZen）
 * 3) 能本地/CI 出 APK
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val statusView = TextView(this).apply {
            text = Greeting().greet()
            textSize = 16f
            gravity = Gravity.CENTER
        }
        val fetchButton = Button(this).apply {
            text = "Ktor GET api.github.com/zen"
        }
        fetchButton.setOnClickListener {
            statusView.text = "loading..."
            Thread {
                val result = try {
                    runBlocking { ApiClient().fetchZen() }
                } catch (t: Throwable) {
                    "ERR: ${t.javaClass.simpleName}: ${t.message}"
                }
                runOnUiThread { statusView.text = result }
            }.start()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            addView(statusView)
            addView(fetchButton)
        }
        setContentView(root)
    }
}