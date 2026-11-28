package to.chatnoir.radio

import android.text.Html
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class NewsItem(
    val theme: String,
    val title: String,
    val summary: String,
    val source: String,
    val link: String
)

/**
 * Google News の RSS から、テーマごとの新着ニュースを取得する。
 * 起動時にだけ呼ばれる（常駐・定期実行はしない）。
 */
object NewsFetcher {

    private data class ThemeFeed(val theme: String, val url: String)

    private fun searchUrl(query: String): String {
        val q = URLEncoder.encode(query, "UTF-8")
        return "https://news.google.com/rss/search?q=$q&hl=ja&gl=JP&ceid=JP:ja"
    }

    private val feeds = listOf(
        ThemeFeed("総合", "https://news.google.com/rss?hl=ja&gl=JP&ceid=JP:ja"),
        ThemeFeed("通信・ネットワーク", searchUrl("光回線 ネットワーク 通信技術")),
        ThemeFeed("モバイル・キャリア", searchUrl("スマートフォン キャリア 料金プラン")),
        ThemeFeed("自作PC・Windows", searchUrl("自作PC Ryzen GeForce Windows")),
        ThemeFeed("Raspberry Pi・Linux", searchUrl("Raspberry Pi ラズベリーパイ Linux")),
        ThemeFeed("生成AI・開発", searchUrl("生成AI 日本語入力 IME")),
        ThemeFeed("レトロPC・ゲーム", searchUrl("レトロPC X68000 MSX レトロゲーム"))
    )

    private const val ITEMS_PER_THEME = 2
    private const val MAX_ITEMS = 14

    fun fetchAll(): List<NewsItem> {
        val result = mutableListOf<NewsItem>()
        val seenTitles = mutableSetOf<String>()
        for (feed in feeds) {
            if (result.size >= MAX_ITEMS) break
            val items = try {
                fetchFeed(feed)
            } catch (e: Exception) {
                emptyList()
            }
            var taken = 0
            for (item in items) {
                if (taken >= ITEMS_PER_THEME || result.size >= MAX_ITEMS) break
                val key = item.title.replace("\\s".toRegex(), "")
                if (key.isEmpty() || !seenTitles.add(key)) continue
                result.add(item)
                taken++
            }
        }
        return result
    }

    private fun fetchFeed(feed: ThemeFeed): List<NewsItem> {
        val conn = URL(feed.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ChatnoirRadio/1.0")
        val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()
        return parseRss(feed.theme, xml)
    }

    private fun parseRss(theme: String, xml: String): List<NewsItem> {
        val items = mutableListOf<NewsItem>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(StringReader(xml))
        var event = parser.eventType
        var inItem = false
        var title = ""
        var description = ""
        var source = ""
        var link = ""
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "item" -> {
                            inItem = true
                            title = ""
                            description = ""
                            source = ""
                            link = ""
                        }
                        "title" -> if (inItem) title = parser.nextText() ?: ""
                        "description" -> if (inItem) description = parser.nextText() ?: ""
                        "source" -> if (inItem) source = parser.nextText() ?: ""
                        "link" -> if (inItem) link = parser.nextText() ?: ""
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "item" && inItem) {
                        inItem = false
                        val (headline, outlet) = splitTitle(title.trim(), source.trim())
                        if (headline.isNotEmpty()) {
                            items.add(
                                NewsItem(
                                    theme = theme,
                                    title = headline,
                                    summary = cleanSummary(description, headline),
                                    source = outlet,
                                    link = link.trim()
                                )
                            )
                        }
                    }
                }
            }
            event = parser.next()
        }
        return items
    }

    /** Google News のタイトルは「見出し - 媒体名」形式。末尾の媒体名を分離する。 */
    private fun splitTitle(rawTitle: String, sourceTag: String): Pair<String, String> {
        val idx = rawTitle.lastIndexOf(" - ")
        return if (idx > 0) {
            val headline = rawTitle.substring(0, idx).trim()
            val outlet = rawTitle.substring(idx + 3).trim()
            headline to outlet.ifEmpty { sourceTag }
        } else {
            rawTitle to sourceTag
        }
    }

    /**
     * description は HTML で、関連見出しの羅列を含むことが多い。
     * タグを除去し、先頭の見出し繰り返しを取り除いて、読み上げに使える範囲だけ返す。
     * 使えそうにない場合は空文字を返す（台本側は見出しのみで進める）。
     */
    private fun cleanSummary(descriptionHtml: String, headline: String): String {
        if (descriptionHtml.isBlank()) return ""
        @Suppress("DEPRECATION")
        var text = Html.fromHtml(descriptionHtml).toString()
        text = text.replace("\\s+".toRegex(), " ").trim()
        // 先頭に同じ見出しが繰り返されている場合は取り除く
        val flatHeadline = headline.replace("\\s+".toRegex(), " ")
        if (text.startsWith(flatHeadline)) {
            text = text.substring(flatHeadline.length).trim()
        }
        if (text.length < 20) return ""
        // 長すぎる場合は文の切れ目で止める
        if (text.length > 130) {
            val cut = text.substring(0, 130)
            val lastPeriod = cut.lastIndexOf('。')
            text = if (lastPeriod >= 30) cut.substring(0, lastPeriod + 1) else cut
        }
        return text
    }
}
