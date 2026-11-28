package to.chatnoir.radio

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
* LiteRT-LM 上の Qwen3-1.7B で、記事本文を2人の掛け合い台本に変換する。
* モデルは初回に Hugging Face から端末へダウンロードする（約977MB）。
* 失敗時は null を返し、呼び出し側はテンプレート台本にフォールバックする。
*/
class LlmSummarizer(context: Context) {

private val appContext = context.applicationContext
private var engine: Engine? = null

/** 直近の失敗理由（画面ログで原因を追えるようにするための診断情報）。 */
@Volatile
var lastError: String? = null
private set

companion object {
private const val MODEL_URL =
"https://huggingface.co/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm"
private const val MODEL_FILE_NAME = "qwen3-1.7b.litertlm"
private const val MODEL_MIN_BYTES = 900_000_000L
private const val MAX_DIALOGUE_LINES = 8

private val SYSTEM_INSTRUCTION = """
あなたはラジオ番組の台本作家です。ニュース記事を、パーソナリティ2人の掛け合いで紹介する短い台本を書きます。
ダイチは落ち着いた男性、アカリは明るい女性です。聞き手が記事を読まなくても内容が分かるようにしてください。

台本の例:
ダイチ：今日の最初のニュースです。市内の図書館が、夜間開館を始めるそうです。
アカリ：夜9時まで開くんですか？仕事帰りにも寄れますね。
ダイチ：そうなんです。蔵書も5万冊増えて、学習スペースが2倍になったそうです。
アカリ：それは嬉しいですね。学生さんも助かります。
ダイチ：試験期間中はさらに延長も検討しているそうですよ。
アカリ：図書館が身近になると、街の雰囲気も変わりそうですね。
""".trimIndent()
}

private fun modelFile(): File =
File(appContext.filesDir, "models/$MODEL_FILE_NAME")

fun isModelReady(): Boolean {
val f = modelFile()
return f.exists() && f.length() > MODEL_MIN_BYTES
}

/** モデルをダウンロードする。進捗は 0-100 のパーセントで通知する。 */
suspend fun downloadModel(onProgress: (Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
val target = modelFile()
target.parentFile?.mkdirs()
val part = File(target.parentFile, "$MODEL_FILE_NAME.part")
try {
val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
conn.connectTimeout = 30000
conn.readTimeout = 60000
conn.instanceFollowRedirects = true
conn.setRequestProperty("User-Agent", "ChatnoirRadio/1.0 (Android)")
val total = conn.contentLengthLong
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
val percent = (downloaded * 100 / total).toInt()
if (percent!= lastPercent) {
lastPercent = percent
withContext(Dispatchers.Main) { onProgress(percent)}
}
}
}
}
}
conn.disconnect()
if (part.length() > MODEL_MIN_BYTES) {
part.renameTo(target)
isModelReady()
} else {
part.delete()
false
}
} catch (e: Exception) {
part.delete()
false
}
}

/** エンジンを初期化する（モデル読み込みに数秒かかるためバックグラウンドで呼ぶ）。 */
suspend fun initialize(): Boolean = withContext(Dispatchers.Default) {
if (engine!= null) return@withContext true
if (!isModelReady()) return@withContext false
try {
Engine.setNativeMinLogSeverity(LogSeverity.ERROR)
val config = EngineConfig(
modelPath = modelFile().absolutePath,
backend = Backend.CPU(),
maxNumTokens = 4096,
cacheDir = appContext.cacheDir.absolutePath
)
val created = Engine(config)
created.initialize()
engine = created
true
} catch (e: Exception) {
lastError = "初期化失敗: ${e.javaClass.simpleName}: ${e.message}"
false
}
}

/**
* 記事1本分の掛け合い台本を生成する。会話は記事ごとに作り直して文脈を持ち越さない。
* 生成できなければ null。
*/
suspend fun generateDialogue(item: NewsItem, bodyText: String): List<Segment>? =
withContext(Dispatchers.Default) {
val eng = engine?: return@withContext null
val prompt = buildPrompt(item, bodyText)
var conversation: com.google.ai.edge.litertlm.Conversation? = null
try {
conversation = eng.createConversation(
ConversationConfig(
systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
samplerConfig = SamplerConfig(topK = 40, topP = 0.9, temperature = 0.7, seed = 42),
maxOutputToken = 512,
thinkingConfig = ThinkingConfig(enableThinking = false)
)
)
val response = conversation.sendMessage(prompt)
val text = response.contents.contents
.filterIsInstance<Content.Text>()
.joinToString("") { it.text}
val parsed = parseDialogue(text)
if (parsed == null) {
lastError = "出力形式不一致（${text.length}文字）: " +
text.replace("\n", " ").take(80)
}
parsed
} catch (e: Exception) {
lastError = "生成失敗: ${e.javaClass.simpleName}: ${e.message}"
null
} finally {
try {
conversation?.close()
} catch (e: Exception) {
// クローズ失敗は無視する
}
}
}

private fun buildPrompt(item: NewsItem, bodyText: String): String {
val sourceLine = if (item.source.isNotEmpty()) "\n${item.source}" else ""
return """
次のニュース記事について、2人の掛け合いの台本を書いてください。

${item.title}$sourceLine

$bodyText

条件:
- 各行は「ダイチ：」または「アカリ：」で始め、1行に1文だけ書くこと
- 合計6〜8行にすること
- 最初の行はダイチがタイトルを紹介すること
- 本文の具体的な内容（数字や固有名詞を2つ以上）を必ず盛り込むこと。タイトルの言い換えだけで済ませないこと
- アカリは内容について質問したり驚いたりして、会話の掛け合いにすること
- 最後はアカリの一言で締めること
- 本文に書かれていない事実は作らないこと
- 台本以外の文章（前置き、説明、見出し、箇条書き）は書かないこと
""".trimIndent()
}

/** モデル出力を台本セグメントに変換する。形式が崩れていたら null。 */
private fun parseDialogue(raw: String): List<Segment>? {
val withoutThink = raw.replace("<think>[\\s\\S]*?</think>".toRegex(), "")
val segments = mutableListOf<Segment>()
for (line in withoutThink.lines()) {
var text = line.trim().trimStart('-', '・', ' ', '　')
if (text.startsWith("**")) text = text.removePrefix("**")
val speaker: Int
val body: String
when {
text.startsWith("ダイチ：") || text.startsWith("ダイチ:") -> {
speaker = ScriptBuilder.HOST_M
body = text.substringAfter("：", "").ifEmpty { text.substringAfter(":")}
}
text.startsWith("アカリ：") || text.startsWith("アカリ:") -> {
speaker = ScriptBuilder.HOST_F
body = text.substringAfter("：", "").ifEmpty { text.substringAfter(":")}
}
else -> continue
}
val cleaned = body.trim().trim('*').trim()
if (cleaned.length >= 4) {
segments += Segment(speaker, cleaned.take(160))
}
if (segments.size >= MAX_DIALOGUE_LINES) break
}
// 最低4行・合計80文字ないと台本として成立しないのでフォールバックさせる
val totalChars = segments.sumOf { it.text.length}
return if (segments.size >= 4 && totalChars >= 80) segments else null
}

fun close() {
try {
engine?.close()
} catch (e: Exception) {
// 二重クローズ等は無視する
}
engine = null
}
}
