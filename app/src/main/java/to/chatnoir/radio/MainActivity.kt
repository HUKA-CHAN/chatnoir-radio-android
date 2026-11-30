package to.chatnoir.radio

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var nowPlayingText: TextView
    private lateinit var logText: TextView
    private lateinit var toggleButton: Button
    private lateinit var voiceSwitch: Switch

    private var engine: RadioEngine? = null
    private var llm: LlmSummarizer? = null
    private var neuralTts: NeuralTts? = null
    private var programJob: Job? = null
    private var programRunning = false

    companion object {
        /** LLMで台本を作る記事数の上限（生成時間とのバランス）。残りはテンプレートで紹介する。 */
        private const val MAX_LLM_ITEMS = 6

        private const val PREFS_NAME = "radio_prefs"
        private const val KEY_USE_NEURAL_VOICE = "use_neural_voice"
    }

    /** AI音声を使うかどうか（オフなら軽い端末TTS）。初期値はオン。 */
    private fun useNeuralVoice(): Boolean =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_USE_NEURAL_VOICE, true)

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

        voiceSwitch = findViewById(R.id.voiceSwitch)
        voiceSwitch.isChecked = useNeuralVoice()
        voiceSwitch.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USE_NEURAL_VOICE, checked)
                .apply()
            if (programRunning) {
                appendLog("音声の設定は次回の再生から反映されます")
            }
        }

        llm = LlmSummarizer(this)
        neuralTts = NeuralTts(this)

        statusText.text = "音声合成を準備しています…"
        val radio = RadioEngine(
            context = this,
            onStatus = { msg ->
                runOnUiThread { statusText.text = msg }
            },
            onPlaySegment = { index, seg, _ ->
                runOnUiThread {
                    val who = if (seg.speaker == ScriptBuilder.HOST_F) "アカリ" else "ダイチ"
                    nowPlayingText.text = "▶ ${index + 1} [$who] ${seg.text}"
                    appendLog("[$who] ${seg.text}")
                }
            }
        )
        engine = radio
        radio.initTts { ok ->
            runOnUiThread {
                if (!ok) {
                    // 端末TTSが使えなくてもAI音声で放送できる場合があるので、そのまま始める
                    appendLog("端末TTSは使えません（AI音声を試します）")
                }
                // 起動したら自動で番組を始める（このアプリのコンセプト）
                startProgram()
            }
        }
    }

    private fun startProgram() {
        val radio = engine ?: return
        val summarizer = llm ?: return
        val neural = neuralTts ?: return
        if (programRunning) return
        programRunning = true
        toggleButton.text = "停止する"
        logText.text = ""
        nowPlayingText.text = ""

        programJob = lifecycleScope.launch {
            // 初回だけAIモデル（約977MB）をダウンロードする
            var modelReady = summarizer.isModelReady()
            if (!modelReady) {
                statusText.text = "AIモデルをダウンロードしています（初回のみ・約1GB）…"
                modelReady = summarizer.downloadModel { percent ->
                    statusText.text = "AIモデルをダウンロードしています（初回のみ・約1GB）… $percent%"
                }
                if (!modelReady) {
                    appendLog("AIモデルのダウンロードに失敗したため、見出し紹介モードで放送します")
                }
            }

            // AI音声モデル（約129MB）も初回だけダウンロードする。
            // 端末TTSが選ばれているときは、重いAI音声の準備を丸ごと省く
            var neuralReady = false
            if (useNeuralVoice()) {
                neuralReady = neural.isModelReady()
                if (!neuralReady) {
                    statusText.text = "AI音声モデルをダウンロードしています（初回のみ・約129MB）…"
                    neuralReady = neural.downloadModel { percent ->
                        statusText.text = "AI音声モデルを準備しています… $percent%"
                    }
                    if (!neuralReady) {
                        appendLog("AI音声モデルの準備に失敗したため、端末TTSで放送します")
                    }
                }
                if (neuralReady) {
                    statusText.text = "AI音声を準備しています…"
                    neuralReady = neural.initialize()
                }
            }
            if (neuralReady) {
                radio.setNeuralTts(neural)
                appendLog("音声: AI音声（Supertonic）")
            } else if (!useNeuralVoice()) {
                appendLog("音声: 端末TTS（軽量モード）")
            } else {
                appendLog("音声: 端末TTS" + (neural.lastError?.let { "（$it）" } ?: ""))
            }

            // オープニングは先に流し、裏でニュース取得とLLM初期化を進める
            radio.begin()
            radio.enqueue(ScriptBuilder.opening())
            statusText.text = "ニュースを取得しています…"

            val itemsDeferred = async(Dispatchers.IO) { NewsFetcher.fetchAll() }
            val llmDeferred = async {
                if (modelReady) {
                    statusText.text = "AIを準備しています…"
                    summarizer.initialize()
                } else {
                    false
                }
            }
            val items = itemsDeferred.await()
            val llmReady = llmDeferred.await()
            appendLog("ニュース ${items.size} 件を取得（AI要約: ${if (llmReady) "有効" else "無効"}）")

            if (items.isEmpty()) {
                radio.enqueue(ScriptBuilder.emptyNotice())
                radio.finish()
                return@launch
            }

            statusText.text = "再生中"
            var currentTheme: String? = null
            var reactionIndex = 0
            var llmCount = 0
            var prevTitle: String? = null
            for (item in items) {
                if (item.theme != currentTheme) {
                    currentTheme = item.theme
                    radio.enqueue(listOf(ScriptBuilder.themeIntro(item.theme)))
                }
                var segments: List<Segment>? = null
                if (llmReady && llmCount < MAX_LLM_ITEMS) {
                    statusText.text = "再生中（記事を要約しています ${llmCount + 1} 本目…）"
                    val body = withContext(Dispatchers.IO) {
                        ArticleFetcher.fetchBodyText(item.link)
                    }
                    if (body != null) {
                        segments = summarizer.generateDialogue(item, body, prevTitle)
                        if (segments != null) {
                            llmCount++
                            appendLog("AI台本: 『${item.title}』")
                        } else {
                            appendLog(
                                "AI台本生成できず: 『${item.title.take(24)}』 " +
                                    (summarizer.lastError ?: "")
                            )
                        }
                    } else {
                        appendLog("本文取得できず: 『${item.title.take(24)}』")
                    }
                    statusText.text = "再生中"
                }
                radio.enqueue(segments ?: ScriptBuilder.forItem(item, reactionIndex))
                reactionIndex++
                prevTitle = item.title
            }
            radio.enqueue(ScriptBuilder.closing())
            radio.finish()
        }
    }

    private fun stopProgram() {
        programRunning = false
        toggleButton.text = "再生する"
        programJob?.cancel()
        programJob = null
        engine?.stop()
    }

    private fun appendLog(line: String) {
        logText.append(line + "\n")
    }

    override fun onDestroy() {
        programJob?.cancel()
        llm?.close()
        llm = null
        engine?.shutdown()
        engine = null
        super.onDestroy()
    }
}
