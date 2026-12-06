package com.hgfs7273.geniexserver

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var logView: TextView
    private var server: ServerApi? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = ScrollView(this)
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val title = TextView(this).apply { text = "GenieX LLM Server (POC)" }
        val btnStart = Button(this).apply { text = "1. 拉模型 + 載入（自動 NPU→GPU→CPU）+ 啟動伺服器" }
        logView = TextView(this).apply { setTextSize(12f) }
        layout.addView(title)
        layout.addView(btnStart)
        layout.addView(logView)
        root.addView(layout)
        setContentView(root)

        btnStart.setOnClickListener {
            logView.text = ""
            btnStart.isEnabled = false
            scope.launch(Dispatchers.IO) {
                try {
                    log("init SDK ...")
                    if (!LlmEngine.init(this@MainActivity) { log(it) }) {
                        log("INIT FAILED — abort")
                        btnStart.post { btnStart.isEnabled = true }
                        return@launch
                    }

                    if (!LlmEngine.isPulled()) {
                        log("pulling ${LlmEngine.modelName} ${LlmEngine.precision} ...")
                        val ok = LlmEngine.pullModel { log(it) }
                        if (!ok) {
                            log("PULL FAILED — abort")
                            btnStart.post { btnStart.isEnabled = true }
                            return@launch
                        }
                    } else {
                        log("model already cached")
                    }

                    log("loading model (nCtx=${LlmEngine.nCtx}) ...")
                    if (!LlmEngine.load { log(it) }) {
                        log("LOAD FAILED — abort")
                        btnStart.post { btnStart.isEnabled = true }
                        return@launch
                    }

                    if (server == null) {
                        server = ServerApi(18182) { log(it) }.apply { start(10_000) }
                        log("HTTP server listening on 0.0.0.0:18182")
                        log("OpenAI base URL: http://127.0.0.1:18182/v1")
                    } else {
                        log("server already running on 18182")
                    }

                    // Foreground service so the server survives backgrounding/screen lock.
                    runOnUiThread {
                        startForegroundService(Intent(this@MainActivity, ServerService::class.java))
                        log("foreground service started (background-safe)")
                    }
                } catch (e: Exception) {
                    log("EXCEPTION: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    btnStart.post { btnStart.isEnabled = true }
                }
            }
        }
    }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append("\n[${timeFmt.format(Date())}] $msg")
            (logView.parent as? ScrollView)?.post { (logView.parent as? ScrollView)?.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }
}
