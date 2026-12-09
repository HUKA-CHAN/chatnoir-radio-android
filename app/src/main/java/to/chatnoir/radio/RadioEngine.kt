package to.chatnoir.radio

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/**
 * TTSでセグメントを音声ファイルに合成しながら、できた先頭から順に再生する。
 * セグメントは begin() のあと enqueue() で随時追加でき、台本生成と再生を並行させる。
 * 合成済みファイルはキャッシュに残し、同じ文は次回も再利用する。
 */
class RadioEngine(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onPlaySegment: (index: Int, segment: Segment, total: Int) -> Unit,
    private val onLog: (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var edgeTts: EdgeTts? = null
    private var voiceMale: Voice? = null
    private var voiceFemale: Voice? = null

    private var scope: CoroutineScope? = null
    private var mediaPlayer: MediaPlayer? = null

    // 逐次追加される台本キュー
    private val queueLock = Any()
    private val queue = mutableListOf<Segment>()
    private val queueFiles = mutableListOf<File>()
    private val available = MutableStateFlow(0)
    private val productionFinished = MutableStateFlow(false)
    private val readyCount = MutableStateFlow(0)

    @Volatile
    var isPlaying: Boolean = false
        private set

    private val pendingUtterances = mutableMapOf<String, (Boolean) -> Unit>()

    fun initTts(onReady: (Boolean) -> Unit) {
        tts = TextToSpeech(appContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.JAPAN
                pickVoices()
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let { id ->
                            synchronized(pendingUtterances) { pendingUtterances.remove(id) }?.invoke(true)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let { id ->
                            synchronized(pendingUtterances) { pendingUtterances.remove(id) }?.invoke(false)
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        utteranceId?.let { id ->
                            synchronized(pendingUtterances) { pendingUtterances.remove(id) }?.invoke(false)
                        }
                    }
                })
            }
            onReady(ttsReady)
        }
    }

    private fun pickVoices() {
        try {
            val jaVoices = tts?.voices?.filter { it.locale.language == "ja" }?.sortedBy { it.name } ?: emptyList()
            if (jaVoices.size >= 2) {
                voiceFemale = jaVoices[0]
                voiceMale = jaVoices[1]
            } else if (jaVoices.size == 1) {
                voiceFemale = jaVoices[0]
                voiceMale = jaVoices[0]
            }
        } catch (e: Exception) {
            // 音声リストが取れないエンジンではピッチ差で2役を演じ分ける
        }
    }

    /** AI音声合成（edge-tts）を設定する。準備できていれば端末TTSより優先する。 */
    fun setEdgeTts(edge: EdgeTts) {
        edgeTts = edge
    }

    /** 番組を開始する。セグメントは enqueue() で順次追加する。 */
    fun begin() {
        val engine = tts
        val edge = edgeTts?.takeIf { it.isReady }
        if ((engine == null || !ttsReady) && edge == null) {
            onStatus("音声合成の準備ができていません")
            return
        }
        stopInternal()
        synchronized(queueLock) {
            queue.clear()
            queueFiles.clear()
        }
        available.value = 0
        readyCount.value = 0
        productionFinished.value = false

        val job = SupervisorJob()
        val newScope = CoroutineScope(job + Dispatchers.Default)
        scope = newScope
        isPlaying = true

        // 合成ループ: キューに届いたセグメントから順に音声ファイルを作る
        newScope.launch {
            var index = 0
            var edgeOkReported = false
            while (true) {
                while (available.value <= index && !productionFinished.value) {
                    delay(100)
                }
                if (index >= available.value) break
                val seg = segmentAt(index) ?: break
                val file = fileAt(index) ?: break
                if (!(file.exists() && file.length() > 1024)) {
                    val who = if (seg.speaker == ScriptBuilder.HOST_F) "アカリ" else "ダイチ"
                    val edgeOk = edge != null &&
                        edge.synthesize(seg.text, seg.speaker, file) &&
                        file.exists() && file.length() > 1024
                    if (edge != null) {
                        if (edgeOk) {
                            if (!edgeOkReported) {
                                edgeOkReported = true
                                onLog("合成OK: AI音声（edge-tts）で合成しています")
                            }
                        } else {
                            onLog("合成失敗[$who]: ${edge.lastError ?: "原因不明"} → 端末TTSで代替")
                        }
                    }
                    if (!edgeOk && engine != null && ttsReady) {
                        synthesize(engine, seg, file, "seg$index")
                    }
                }
                readyCount.value = index + 1
                index++
            }
        }

        // 再生ループ: 合成できたセグメントから順に再生する
        newScope.launch {
            var index = 0
            while (true) {
                while (readyCount.value <= index && !(productionFinished.value && index >= available.value)) {
                    delay(100)
                }
                if (index >= available.value) break
                val seg = segmentAt(index) ?: break
                val file = fileAt(index) ?: break
                if (!file.exists()) {
                    index++
                    continue
                }
                onPlaySegment(index, seg, available.value)
                playFile(file)
                index++
            }
            isPlaying = false
            onStatus("再生が終わりました")
        }
    }

    /** 台本セグメントを追加する。begin() のあと、生成できた順に呼ぶ。 */
    fun enqueue(newSegments: List<Segment>) {
        if (newSegments.isEmpty()) return
        val segDir = File(appContext.cacheDir, "segments").apply { mkdirs() }
        synchronized(queueLock) {
            for (seg in newSegments) {
                val index = queue.size
                // 音声エンジンごとにキャッシュを分ける（AI音声と端末TTSで声が混ざらないように）
                // edge-tts は MP3、端末TTS は WAV を書くので拡張子もエンジンに合わせる
                val useEdge = edgeTts?.isReady == true
                val engineTag = if (useEdge) "v3f:" else "v2t:"
                val ext = if (useEdge) "mp3" else "wav"
                val hash = (engineTag + seg.speaker.toString() + ":" + seg.text).hashCode().toUInt().toString(16)
                queue += seg
                queueFiles += File(segDir, "seg_${index}_$hash.$ext")
            }
            available.value = queue.size
        }
    }

    /** これ以上セグメントが来ないことを知らせる。 */
    fun finish() {
        productionFinished.value = true
    }

    /** 一括で台本を渡して再生する（従来方式の互換用）。 */
    fun start(segments: List<Segment>) {
        begin()
        enqueue(segments)
        finish()
    }

    private fun segmentAt(index: Int): Segment? =
        synchronized(queueLock) { queue.getOrNull(index) }

    private fun fileAt(index: Int): File? =
        synchronized(queueLock) { queueFiles.getOrNull(index) }

    private suspend fun synthesize(engine: TextToSpeech, seg: Segment, file: File, utteranceId: String) {
        // 話者ごとに声を切り替える（声が1つしかない場合はピッチで演じ分ける）
        val femaleVoice = voiceFemale
        val maleVoice = voiceMale
        if (femaleVoice != null && maleVoice != null && femaleVoice.name != maleVoice.name) {
            engine.voice = if (seg.speaker == ScriptBuilder.HOST_F) femaleVoice else maleVoice
            engine.setPitch(1.0f)
        } else {
            if (femaleVoice != null) engine.voice = femaleVoice
            engine.setPitch(if (seg.speaker == ScriptBuilder.HOST_F) 1.15f else 0.85f)
        }
        engine.setSpeechRate(1.05f)
        suspendCancellableCoroutine { cont ->
            synchronized(pendingUtterances) {
                pendingUtterances[utteranceId] = { ok -> if (cont.isActive) cont.resume(ok) }
            }
            val result = engine.synthesizeToFile(seg.text, null, file, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                synchronized(pendingUtterances) { pendingUtterances.remove(utteranceId) }
                if (cont.isActive) cont.resume(false)
            }
            cont.invokeOnCancellation {
                synchronized(pendingUtterances) { pendingUtterances.remove(utteranceId) }
            }
        }
    }

    private suspend fun playFile(file: File) {
        suspendCancellableCoroutine { cont ->
            val player = MediaPlayer()
            mediaPlayer = player
            try {
                player.setDataSource(file.absolutePath)
                player.setOnCompletionListener {
                    it.release()
                    if (mediaPlayer === it) mediaPlayer = null
                    if (cont.isActive) cont.resume(Unit)
                }
                player.setOnErrorListener { mp, _, _ ->
                    mp.release()
                    if (mediaPlayer === mp) mediaPlayer = null
                    if (cont.isActive) cont.resume(Unit)
                    true
                }
                player.prepare()
                player.start()
            } catch (e: Exception) {
                try { player.release() } catch (_: Exception) {}
                if (mediaPlayer === player) mediaPlayer = null
                if (cont.isActive) cont.resume(Unit)
            }
            cont.invokeOnCancellation {
                try {
                    player.stop()
                } catch (_: Exception) {
                }
                try { player.release() } catch (_: Exception) {}
                if (mediaPlayer === player) mediaPlayer = null
            }
        }
    }

    fun stop() {
        stopInternal()
        isPlaying = false
        onStatus("停止しました")
    }

    private fun stopInternal() {
        scope?.cancel()
        scope = null
        tts?.stop()
        mediaPlayer?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        mediaPlayer = null
        synchronized(pendingUtterances) { pendingUtterances.clear() }
    }

    fun shutdown() {
        stopInternal()
        isPlaying = false
        tts?.shutdown()
        tts = null
        ttsReady = false
        edgeTts?.release()
        edgeTts = null
    }
}
