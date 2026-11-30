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
あなたはラジオ番組の台本作家です。ニュース記事を、パーソナリティ2人の掛け合いで紹介する台本を書きます。
ダイチは落ち着いた男性の解説役で、時々軽口も言います。アカリは明るい女性で、好奇心旺盛に質問したり率直な感想を言ったりします。
2人が本当に会話しているように、相槌・言い換え・感想を交えて自然な流れにしてください。聞き手が記事を読まなくても内容が分かることが大切です。

台本の例:
ダイチ：最初のニュースです。東北新幹線に新型車両が入るそうで、来年の春から走り始めます。
アカリ：新型ですか。今の車両と何が違うんですか？
ダイチ：一番大きいのは速さで、最高速度が320キロに上がるんです。盛岡まであと10分短くなる計算ですね。
アカリ：10分は大きいですね。通勤の人も助かります。
ダイチ：あと、車内が静かになるのも売りだそうです。揺れを抑える装置が新しくなったとか。
アカリ：静かだと寝過ごしそうで怖いですけど、速くて静かで値段そのままなら文句なしですね。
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
// シードを記事ごとに変える。固定シードだと生成の言い回しが毎回同じ型に収束し、
// 記事が変わっても同じフレーズの繰り返しに聞こえるため。
val seed = (item.title.hashCode() and Int.MAX_VALUE) % 100000
val keyPoints = extractKeyPoints(item, bodyText, seed)
val prompt = buildDialoguePrompt(item, bodyText, keyPoints, prevTitle)
val text = runGeneration(SYSTEM_INSTRUCTION, prompt, temperature = 0.7, maxOutputToken = 460, seed = seed + 1)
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
maxOutputToken: Int,
seed: Int
): String? {
val eng = engine ?: return null
var conversation: com.google.ai.edge.litertlm.Conversation? = null
return try {
conversation = eng.createConversation(
ConversationConfig(
systemInstruction = Contents.of(systemInstruction),
samplerConfig = SamplerConfig(topK = 40, topP = 0.9, temperature = temperature, seed = seed),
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
private fun extractKeyPoints(item: NewsItem, bodyText: String, seed: Int): List<String>? {
// 要点抽出は冒頭だけ読めば足りることが多く、生成時間短縮のため入力を絞る
val prompt = """
次のニュース記事の要点を、事実だけ3つ、箇条書きで抜き出してください。

タイトル: ${item.title}

${bodyText.take(800)}

条件:
- 各行は「・」で始め、1行に1つの事実だけを書くこと
- 数字や固有名詞を優先すること
- 1行40文字以内にすること
- 記事に書かれていないことは書かないこと
- 箇条書き以外の文章は書かないこと
""".trimIndent()
val text = runGeneration(KEYPOINTS_INSTRUCTION, prompt, temperature = 0.3, maxOutputToken = 120, seed = seed)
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
// 要点が取れているときは本文は裏付け用なので短くし、生成時間を稼ぐ
val bodyForPrompt = if (keyPoints != null) bodyText.take(700) else bodyText.take(1200)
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
- 次の6行構成を厳密に守ること（会話のキャッチボールが目的。順番と役割を変えないこと）:
  1行目 ダイチ：ニュースの紹介。何が起きたかを具体的に言う
  2行目 アカリ：内容についての具体的な質問を1つ（数字・理由・違いなど、本文から答えられること）
  3行目 ダイチ：2行目の質問への直接の答え。本文の事実で答える
  4行目 アカリ：3行目の答えを受けた感想か、自分の言葉での言い換え
  5行目 ダイチ：まだ触れていない、もう1つの事実の補足（別の事実が本文にない場合は、5・6行目を作らず4行で終えること。無理に言い換えて埋めないこと）
  6行目 アカリ：締めの一言（5行目を作った場合のみ）
- 話者は必ず交互にすること。同じ話者が2行続くのは禁止
- アカリの質問にダイチが答えていない台本は禁止。質問と無関係な話題を始めないこと
- 同じ内容を言い換えて繰り返さないこと。同じ相槌や感想の言い回しを2回以上使わないこと
- 要点と本文の具体的な内容（数字や固有名詞を2つ以上）を、会話の中で自然に触れること。タイトルの言い換えだけで済ませないこと
- 「〜だそうです」「〜とのことです」のような伝聞調を繰り返さないこと
- 本文と要点に書かれていない事実は絶対に作らないこと。特に、勝敗・所属・数字を推測で書かないこと
- 日本語だけで書くこと。外国語の単語を混ぜないこと
- 台本以外の文章（前置き、説明、見出し、箇条書き）は書かないこと
""".trimIndent()
}

/** モデル出力を台本セグメントに変換する。形式が崩れていたら null。 */
private fun parseDialogue(raw: String): List<Segment>? {
val withoutThink = raw.replace("<think>[\\s\\S]*?</think>".toRegex(), "")
// モデルは話者名を **ダイチ** のように太字で出すことがあるので、強調記号を先に除く。
// また改行なしで話者が切り替わる出力にも耐えるよう、行単位ではなく
// 話者マーカーの位置で本文を分割する。
val flat = withoutThink.replace("*", "")
val marker = Regex("(ダイチ|アカリ)\\s*[：:]")
val matches = marker.findAll(flat).toList()
val parsed = mutableListOf<Segment>()
for ((index, match) in matches.withIndex()) {
val speaker = if (match.groupValues[1] == "ダイチ") ScriptBuilder.HOST_M else ScriptBuilder.HOST_F
val bodyStart = match.range.last + 1
val bodyEnd = matches.getOrNull(index + 1)?.range?.first ?: flat.length
val cleaned = flat.substring(bodyStart, bodyEnd).trim().trimStart('-', '・', ' ', '　').trim()
if (cleaned.length >= 4) {
parsed += Segment(speaker, cleaned.take(200))
}
if (parsed.size >= MAX_DIALOGUE_LINES + 2) break
}
// 会話として成立させるための整形:
// - 既出の行と内容がほぼ同じ行は落とす（言い換えの繰り返し対策）
// - 同じ話者が続いたら後ろの行を落とし、話者の交互を強制する（キャッチボール対策）
val segments = mutableListOf<Segment>()
for (seg in parsed) {
if (segments.any { isNearDuplicate(it.text, seg.text) }) continue
if (segments.lastOrNull()?.speaker == seg.speaker) continue
segments += seg
if (segments.size >= MAX_DIALOGUE_LINES) break
}
// 締めはアカリの行にしたいので、最後がダイチなら落とす
while (segments.size > 4 && segments.last().speaker == ScriptBuilder.HOST_M) {
segments.removeAt(segments.lastIndex)
}
// 質問→回答の組が1つもない台本は会話になっていないのでフォールバックさせる
val hasQuestionAnswer = segments.zipWithNext().any { (a, b) ->
a.speaker == ScriptBuilder.HOST_F && b.speaker == ScriptBuilder.HOST_M && isQuestion(a.text)
}
// 最低4行・合計80文字ないと台本として成立しないのでフォールバックさせる
val totalChars = segments.sumOf { it.text.length}
return if (segments.size >= 4 && totalChars >= 80 && hasQuestionAnswer) segments else null
}

private fun isQuestion(text: String): Boolean =
text.contains('？') || text.contains('?') ||
text.contains("ですか") || text.contains("ますか") || text.contains("でしょうか")

/** 句読点と空白を除いて正規化する（重複判定用）。 */
private fun normalizeForCompare(s: String): String =
s.filter { !it.isWhitespace() && it !in "、。！？・「」『』（）【】…ー~〜" }

/**
 * 2文がほぼ同じ内容か判定する。言い換えの繰り返しは言い回しが変わるため、
 * バイグラムの重なりに加えて、8文字以上の共通部分文字列がある場合も重複とみなす。
 */
private fun isNearDuplicate(a: String, b: String): Boolean {
val na = normalizeForCompare(a)
val nb = normalizeForCompare(b)
if (na.length < 2 || nb.length < 2) return a == b
fun bigrams(s: String): Set<String> =
(0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
val setA = bigrams(na)
val setB = bigrams(nb)
val overlap = setA.intersect(setB).size
if (overlap.toDouble() / minOf(setA.size, setB.size) >= 0.65) return true
return longestCommonSubstringLength(na, nb) >= 8
}

/** 2文字列の最長共通部分文字列の長さ（台本の行同士の比較用に単純なDPで十分）。 */
private fun longestCommonSubstringLength(a: String, b: String): Int {
if (a.isEmpty() || b.isEmpty()) return 0
var prev = IntArray(b.length + 1)
var best = 0
for (i in 1..a.length) {
val cur = IntArray(b.length + 1)
for (j in 1..b.length) {
if (a[i - 1] == b[j - 1]) {
cur[j] = prev[j - 1] + 1
if (cur[j] > best) best = cur[j]
}
}
prev = cur
}
return best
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
