package to.chatnoir.radio

import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var nowPlayingText: TextView
    private lateinit var logText: TextView
    private lateinit var toggleButton: Button

    private var engine: RadioEngine? = null
    private var programRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        statusText = findViewById(R.id.statusText)
        nowPlayingText = findViewById(R.id.nowPlayingText)
        logText = findViewById(R.id.logText)
        toggleButton = findViewById(R.id.toggleButton)

        toggleButton.setOnClickListener {
            if (programRunning) {
                stopProgram()
            } else {
                startProgram()
            }
        }

        statusText.text = "音声合成を準備しています…"
        val radio = RadioEngine(
            context = this,
            onStatus = { msg ->
                runOnUiThread { statusText.text = msg }
            },
            onPlaySegment = { index, seg, total ->
                runOnUiThread {
                    val who = if (seg.speaker == ScriptBuilder.HOST_F) "アカリ" else "ダイチ"
                    nowPlayingText.text = "▶ ${index + 1}/$total [$who] ${seg.text}"
                    appendLog("[$who] ${seg.text}")
                }
            }
        )
        engine = radio
        radio.initTts { ok ->
            runOnUiThread {
                if (ok) {
                    // 起動したら自動で番組を始める（このアプリのコンセプト）
                    startProgram()
                } else {
                    statusText.text = "音声合成（TTS）が使えません。Google TTS等の日本語対応エンジンが必要です。"
                }
            }
        }
    }

    private fun startProgram() {
        val radio = engine ?: return
        if (programRunning) return
        programRunning = true
        toggleButton.text = "停止する"
        logText.text = ""
        nowPlayingText.text = ""
        statusText.text = "ニュースを取得しています…"
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { NewsFetcher.fetchAll() }
            val segments = ScriptBuilder.build(items)
            appendLog("ニュース ${items.size} 件から ${segments.size} セグメントの台本を作成")
            statusText.text = "再生中（音声を合成しながら再生します）"
            radio.start(segments)
        }
    }

    private fun stopProgram() {
        programRunning = false
        toggleButton.text = "再生する"
        engine?.stop()
    }

    private fun appendLog(line: String) {
        logText.append(line + "\n")
    }

    override fun onDestroy() {
        engine?.shutdown()
        engine = null
        super.onDestroy()
    }
}
