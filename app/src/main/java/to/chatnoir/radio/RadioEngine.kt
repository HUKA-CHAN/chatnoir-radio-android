package to.chatnoir.radio

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/**
 * TTSでセグメントを音声ファイルに合成しながら、できた先頭から順に再生する。
 * 合成済みファイルはキャッシュに残し、同じ文は次回起動時に再利用する。
 */
class RadioEngine(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onPlaySegment: (index: Int, segment: Segment, total: Int) -> Unit
) {
    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var voiceMale: Voice? = null
    private var voiceFemale: Voice? = null

    private var scope: CoroutineScope? = null
    private var mediaPlayer: MediaPlayer? = null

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

    fun start(segments: List<Segment>) {
        val engine = tts
        if (engine == null || !ttsReady) {
            onStatus("音声合成の準備ができていません")
            return
        }
        stopInternal()
        val segDir = File(appContext.cacheDir, "segments").apply { mkdirs() }
        val files = segments.mapIndexed { index, seg ->
            val hash = (seg.speaker.toString() + ":" + seg.text).hashCode().toUInt().toString(16)
            File(segDir, "seg_${index}_$hash.wav")
        }
        // 今回の台本で使わない古いセグメントは掃除する
        val keep = files.map { it.name }.toSet()
        segDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("seg_") && f.name !in keep) f.delete()
        }

        val job = SupervisorJob()
        val newScope = CoroutineScope(job + Dispatchers.Default)
        scope = newScope
        isPlaying = true
        val readyCount = MutableStateFlow(0)

        // 合成ループ: 先頭から順に音声ファイルを作る
        newScope.launch {
            for ((index, seg) in segments.withIndex()) {
                val file = files[index]
                if (!(file.exists() && file.length() > 1024)) {
                    synthesize(engine, seg, file, "seg$index")
                }
                readyCount.value = index + 1
            }
        }

        // 再生ループ: できたセグメントから順に再生する
        newScope.launch {
            for ((index, seg) in segments.withIndex()) {
                readyCount.first { it > index }
                val file = files[index]
                if (!file.exists()) continue
                onPlaySegment(index, seg, segments.size)
                playFile(file)
            }
            isPlaying = false
            onStatus("再生が終わりました")
        }
    }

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
        // 合成待ちで止まらないよう少し待つ用途ではないため、遅延は置かない
    }

    fun shutdown() {
        stopInternal()
        isPlaying = false
        tts?.shutdown()
        tts = null
        ttsReady = false
    }
}
