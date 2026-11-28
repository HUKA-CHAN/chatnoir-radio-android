package to.chatnoir.radio

import android.content.Context
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * sherpa-onnx + Supertonic 3 によるローカルニューラル音声合成。
 * モデル（int8、約129MB）は初回にダウンロードして展開する。
 * 話者はアカリ=sid 0（女性）、ダイチ=sid 5（男性）。
 * 初期化や合成に失敗した場合は呼び出し側が端末TTSにフォールバックする。
 */
class NeuralTts(context: Context) {

    private val appContext = context.applicationContext
    private var tts: OfflineTts? = null
    private val synthLock = Any()

    @Volatile
    var lastError: String? = null
        private set

    val isReady: Boolean
        get() = tts != null

    companion object {
        private const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                "sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2"
        private const val MODEL_DIR_NAME = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
        private const val MODEL_MIN_BYTES = 120_000_000L
        private const val SID_FEMALE = 0
        private const val SID_MALE = 5

        private val REQUIRED_FILES = listOf(
            "duration_predictor.int8.onnx",
            "text_encoder.int8.onnx",
            "vector_estimator.int8.onnx",
            "vocoder.int8.onnx",
            "tts.json",
            "unicode_indexer.bin",
            "voice.bin"
        )
    }

    private fun modelDir(): File = File(appContext.filesDir, "supertonic3/$MODEL_DIR_NAME")

    private fun archiveFile(): File = File(appContext.filesDir, "supertonic3/model.tar.bz2")

    fun isModelReady(): Boolean {
        val dir = modelDir()
        return REQUIRED_FILES.all { File(dir, it).exists() }
    }

    /** モデルをダウンロードして展開する。進捗は 0-100 のパーセントで通知する。 */
    suspend fun downloadModel(onProgress: (Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val archive = archiveFile()
        archive.parentFile?.mkdirs()
        try {
            if (!archive.exists() || archive.length() < MODEL_MIN_BYTES) {
                val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 30000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "ChatnoirRadio/1.0 (Android)")
                val total = conn.contentLengthLong
                val part = File(archive.parentFile, "model.tar.bz2.part")
                conn.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var downloaded = 0L
                        var lastPercent = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (total > 0) {
                                val percent = (downloaded * 50 / total).toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    withContext(Dispatchers.Main) { onProgress(percent) }
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                if (part.length() < MODEL_MIN_BYTES) {
                    part.delete()
                    lastError = "音声モデルのダウンロードが不完全です"
                    return@withContext false
                }
                part.renameTo(archive)
            }
            // tar.bz2 を展開する（ダウンロード50%→展開50%として進捗を出す）
            val destRoot = File(appContext.filesDir, "supertonic3")
            val destCanonical = destRoot.canonicalPath
            archive.inputStream().buffered().use { raw ->
                BZip2CompressorInputStream(raw).use { bz ->
                    TarArchiveInputStream(bz).use { tar ->
                        val totalSize = archive.length()
                        var consumed = 0L
                        var lastPercent = -1
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            consumed += entry.size
                            val outFile = File(destRoot, entry.name)
                            // 展開先がモデルフォルダの外に出ないことを確認する
                            if (!outFile.canonicalPath.startsWith(destCanonical)) continue
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                outFile.outputStream().use { out -> tar.copyTo(out) }
                            }
                            val percent = 50 + (consumed * 50 / (totalSize * 2)).toInt()
                            if (percent != lastPercent && percent <= 100) {
                                lastPercent = percent
                                withContext(Dispatchers.Main) { onProgress(percent) }
                            }
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) { onProgress(100) }
            isModelReady()
        } catch (e: Exception) {
            lastError = "音声モデルの準備に失敗: ${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    /** エンジンを初期化する（バックグラウンドで呼ぶ）。 */
    suspend fun initialize(): Boolean = withContext(Dispatchers.Default) {
        if (tts != null) return@withContext true
        if (!isModelReady()) return@withContext false
        try {
            val dir = modelDir().absolutePath
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    supertonic = OfflineTtsSupertonicModelConfig(
                        durationPredictor = "$dir/duration_predictor.int8.onnx",
                        textEncoder = "$dir/text_encoder.int8.onnx",
                        vectorEstimator = "$dir/vector_estimator.int8.onnx",
                        vocoder = "$dir/vocoder.int8.onnx",
                        ttsJson = "$dir/tts.json",
                        unicodeIndexer = "$dir/unicode_indexer.bin",
                        voiceStyle = "$dir/voice.bin"
                    ),
                    numThreads = 4,
                    debug = false,
                    provider = "cpu"
                )
            )
            // ファイルパスでモデルを読むので AssetManager は null
            tts = OfflineTts(null, config)
            true
        } catch (e: Exception) {
            lastError = "音声合成の初期化に失敗: ${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    /** 1セグメント分の音声を WAV ファイルに合成する。成功したら true。 */
    fun synthesize(text: String, speaker: Int, outFile: File): Boolean {
        val engine = tts ?: return false
        return try {
            synchronized(synthLock) {
                val genConfig = GenerationConfig()
                genConfig.sid = if (speaker == ScriptBuilder.HOST_F) SID_FEMALE else SID_MALE
                genConfig.speed = 1.0f
                genConfig.numSteps = 8
                genConfig.extra = mapOf("lang" to "ja")
                val audio = engine.generateWithConfig(text, genConfig)
                if (audio.samples.isEmpty()) {
                    lastError = "音声合成が空を返しました"
                    false
                } else {
                    audio.save(outFile.absolutePath)
                }
            }
        } catch (e: Exception) {
            lastError = "音声合成に失敗: ${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    fun release() {
        try {
            tts?.release()
        } catch (e: Exception) {
            // 解放失敗は無視する
        }
        tts = null
    }
}
