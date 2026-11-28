package to.chatnoir.radio

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Google News の記事リンク（news.google.com/rss/articles/<id>）から
 * 配信元記事のURLを取り出す。
 *
 * Google News のリンクは配信元へリダイレクトせず、案内ページ（200）を返す。
 * 案内ページに埋め込まれた署名（data-n-a-sg / data-n-a-ts）を使い、
 * batchexecute API（Fbv4je / garturlreq）で配信元URLへ変換する。
 * 失敗したら null を返す（呼び出し側でフォールバックする）。
 */
object GoogleNewsResolver {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    private const val BATCHEXECUTE_URL = "https://news.google.com/_/DotsSplashUi/data/batchexecute"
    private const val TIMEOUT_MS = 15_000

    private val ID_REGEX = Regex("""news\.google\.com/(?:rss/)?(?:articles|read)/([^/?#]+)""")
    private val SG_REGEX = Regex("""data-n-a-sg="([^"]+)"""")
    private val TS_REGEX = Regex("""data-n-a-ts="([^"]+)"""")

    fun isGoogleNewsUrl(url: String): Boolean = ID_REGEX.containsMatchIn(url)

    /** 配信元URLを返す。解決できなければ null。 */
    fun resolve(googleUrl: String): String? {
        val id = ID_REGEX.find(googleUrl)?.groupValues?.get(1) ?: return null
        return try {
            val params = fetchParams(id) ?: return null
            batchexecute(id, params.first, params.second, params.third)
        } catch (e: Exception) {
            null
        }
    }

    /** 案内ページから (署名, タイムスタンプ, Cookie) を取る。リダイレクトは google 内だけ手動で追う。 */
    private fun fetchParams(id: String): Triple<String, String, String>? {
        var current = "https://news.google.com/rss/articles/$id?hl=ja&gl=JP&ceid=JP:ja"
        var hops = 0
        while (hops < 3) {
            val conn = openConnection(current)
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location") ?: return null
                val next = URL(URL(current), location)
                if (next.host != "news.google.com") return null
                current = next.toString()
                hops++
                continue
            }
            if (code != 200) return null
            val html = conn.inputStream.bufferedReader().use { it.readText() }
            val sg = SG_REGEX.find(html)?.groupValues?.get(1) ?: return null
            val ts = TS_REGEX.find(html)?.groupValues?.get(1) ?: return null
            val cookie = conn.headerFields["Set-Cookie"]
                ?.mapNotNull { it.substringBefore(';').takeIf { c -> c.contains('=') } }
                ?.joinToString("; ")
                .orEmpty()
            return Triple(sg, ts, cookie)
        }
        return null
    }

    private fun batchexecute(id: String, signature: String, timestamp: String, cookie: String): String? {
        val contextInner = JSONArray().apply {
            put("X"); put("X")
            put(JSONArray().apply { put("X"); put("X") })
            put(JSONObject.NULL); put(JSONObject.NULL); put(1); put(1); put("US:en")
            put(JSONObject.NULL); put(1)
            put(JSONObject.NULL); put(JSONObject.NULL); put(JSONObject.NULL)
            put(JSONObject.NULL); put(JSONObject.NULL); put(0); put(1)
        }
        val context = JSONArray().apply {
            put(contextInner); put("X"); put("X"); put(1)
            put(JSONArray().apply { put(1); put(1); put(1) })
            put(1); put(1); put(JSONObject.NULL); put(0); put(0); put(JSONObject.NULL); put(0)
        }
        val inner = JSONArray().apply {
            put("garturlreq")
            put(context)
            put(id)
            val tsLong = timestamp.toLongOrNull()
            if (tsLong != null) put(tsLong) else put(timestamp)
            put(signature)
        }
        val envelope = JSONArray().apply {
            put("Fbv4je"); put(inner.toString()); put(JSONObject.NULL); put("0")
        }
        val body = "f.req=" + URLEncoder.encode(
            JSONArray().apply { put(JSONArray().apply { put(envelope) }) }.toString(),
            "UTF-8"
        )

        val conn = (URL(BATCHEXECUTE_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            doOutput = true
        }
        OutputStreamWriter(conn.outputStream).use { it.write(body) }
        if (conn.responseCode != 200) return null
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        return parseDecodedUrl(text)
    }

    private fun parseDecodedUrl(text: String): String? {
        val start = text.indexOf("[[")
        if (start >= 0) {
            val jsonText = extractFirstJsonArray(text, start)
            if (jsonText != null) {
                try {
                    val rows = JSONArray(jsonText)
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONArray(i) ?: continue
                        if (row.optString(0) == "wrb.fr" || row.optString(1) == "Fbv4je") {
                            val payload = row.optString(2)
                            if (payload.isNotEmpty()) {
                                val arr = JSONArray(payload)
                                if (arr.optString(0) == "garturlres") {
                                    return arr.optString(1).takeIf { it.startsWith("http") }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    // フォールバックへ
                }
            }
        }
        // フォールバック: エスケープを戻してから正規表現で拾う
        val unescaped = text.replace("\\\"", "\"").replace("\\/", "/")
        return Regex("""garturlres","(https?://[^"]+)"""").find(unescaped)
            ?.groupValues?.get(1)
    }

    /** text の start 位置から始まる最初の JSON 配列を、括弧の対応を見て切り出す。 */
    private fun extractFirstJsonArray(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun openConnection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept-Language", "ja,en;q=0.8")
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
        }
}
