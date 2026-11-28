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
private const val MAX_DIALOGUE_LINES = 10

private val SYSTEM_INSTRUCTION = """
あなたはラジオ番組の台本作家です。ニュース記事を、パーソナリティ2人の掛け合いで紹介する台本を書きます。
ダイチは落ち着いた男性の解説役で、時々軽口も言います。アカリは明るい女性で、好奇心旺盛に質問したり率直な感想を言ったりします。
2人が本当に会話しているように、相槌・言い換え・感想を交えて自然な流れにしてください。聞き手が記事を読まなくても内容が分かることが大切です。

台本の例:
ダイチ：最初のニュースです。東北新幹線に新型車両が入るそうで、来年の春から走り始めます。
アカリ：新型ですか。今の車両と何が違うんですか？
ダイチ：一番大きいのは速さで、最高速度が320キロに上がるんです。盛岡まであと10分短くなる計算ですね。
アカリ：10分は大きいですね。通勤の人も助かります。
ダイチ：あと、車内が静かになるのも売りだそうです。揺れを抑える装置が新しくなったとか。
アカリ：静かだと寝過ごしそうで怖いですけどね。
ダイチ：はは、それは困りますね。料金は据え置きだそうですよ。
アカリ：速くなって静かになって、値段そのままなら文句なしですね。
""".trimIndent()

private val KEYPOINTS_INSTRUCTION = """
あなたはニュース編集者です。記事から事実だけを抜き出すのが仕事です。感想や推測は書かないでください。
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
* 先に要点を抽出してから台本化する2段階方式で、要点抽出に失敗したら1段階で台本化する。
* 生成できなければ null。
*/
suspend fun generateDialogue(
item: NewsItem,
bodyText: String,
prevTitle: String? = null
): List<Segment>? = withContext(Dispatchers.Default) {
if (engine == null) return@withContext null
val keyPoints = extractKeyPoints(item, bodyText)
val prompt = buildDialoguePrompt(item, bodyText, keyPoints, prevTitle)
val text = runGeneration(SYSTEM_INSTRUCTION, prompt, temperature = 0.7, maxOutputToken = 640)
?: return@withContext null
val parsed = parseDialogue(text)
if (parsed == null) {
lastError = "出力形式不一致（${text.length}文字）: " +
text.replace("\n", " ").take(80)
}
parsed
}

/** 1回分の生成を行う（会話を作って送って閉じる）。失敗時は null で lastError に理由を残す。 */
private fun runGeneration(
systemInstruction: String,
prompt: String,
temperature: Double,
maxOutputToken: Int
): String? {
val eng = engine ?: return null
var conversation: com.google.ai.edge.litertlm.Conversation? = null
return try {
conversation = eng.createConversation(
ConversationConfig(
systemInstruction = Contents.of(systemInstruction),
samplerConfig = SamplerConfig(topK = 40, topP = 0.9, temperature = temperature, seed = 42),
maxOutputToken = maxOutputToken,
thinkingConfig = ThinkingConfig(enableThinking = false)
)
)
val response = conversation.sendMessage(prompt)
response.contents.contents
.filterIsInstance<Content.Text>()
.joinToString("") { it.text }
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

/** 記事の要点を事実だけ3つまで抜き出す。失敗したら null（台本生成は本文だけで行う）。 */
private fun extractKeyPoints(item: NewsItem, bodyText: String): List<String>? {
val prompt = """
次のニュース記事の要点を、事実だけ3つ、箇条書きで抜き出してください。

タイトル: ${item.title}

$bodyText

条件:
- 各行は「・」で始め、1行に1つの事実だけを書くこと
- 数字や固有名詞を優先すること
- 1行40文字以内にすること
- 記事に書かれていないことは書かないこと
- 箇条書き以外の文章は書かないこと
""".trimIndent()
val text = runGeneration(KEYPOINTS_INSTRUCTION, prompt, temperature = 0.3, maxOutputToken = 200)
?: return null
val points = text.lines()
.map { it.trim().trimStart('・', '-', ' ', '　').trim() }
.filter { it.length in 8..60 }
.take(3)
return if (points.size >= 2) points else null
}

private fun buildDialoguePrompt(
item: NewsItem,
bodyText: String,
keyPoints: List<String>?,
prevTitle: String?
): String {
val sourceLine = if (item.source.isNotEmpty()) "\n${item.source}" else ""
val pointsBlock = if (keyPoints != null) {
"\n【要点】\n" + keyPoints.joinToString("\n") { "・$it" } + "\n"
} else {
""
}
val bodyForPrompt = if (keyPoints != null) bodyText.take(1200) else bodyText
val prevBlock = if (!prevTitle.isNullOrEmpty()) {
"\n（前の話題は「$prevTitle」。関連がある場合だけ、冒頭で軽く触れてよい。無関係なら触れないこと）\n"
} else {
""
}
return """
次のニュース記事について、2人の掛け合いの台本を書いてください。

${item.title}$sourceLine
$pointsBlock
【本文】
$bodyForPrompt
$prevBlock
条件:
- 各行は「ダイチ：」または「アカリ：」で始め、1行に1〜2文まで書いてよい
- 合計8〜10行にすること
- 最初の行はダイチがタイトルを紹介すること
- 要点と本文の具体的な内容（数字や固有名詞を2つ以上）を、会話の中で自然に触れること。タイトルの言い換えだけで済ませないこと
- アカリは相槌・質問・感想・言い換えで反応し、ダイチはそれに応えること。本当の会話のようにすること
- 「〜だそうです」「〜とのことです」のような伝聞調を繰り返さないこと
- 最後はアカリの一言で締めること
- 本文と要点に書かれていない事実は絶対に作らないこと。特に、勝敗・所属・数字を推測で書かないこと
- 日本語だけで書くこと。外国語の単語を混ぜないこと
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
segments += Segment(speaker, cleaned.take(200))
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
