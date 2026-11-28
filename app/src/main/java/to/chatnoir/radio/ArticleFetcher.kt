package to.chatnoir.radio

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * ニュース記事のリンク先ページから本文テキストを抽出する。
 * 取れない場合は null を返し、呼び出し側は見出しベースの台本にフォールバックする。
 */
object ArticleFetcher {

    private const val MIN_BODY_CHARS = 200

    /**
     * 記事本文を返す。Google News のリンクは配信元URLへ解決してから取得する。
     * 解決先で取れなければ元のURLでも試す。どちらも取れなければ null。
     */
    fun fetchBodyText(url: String, maxChars: Int = 1800): String? {
        if (url.isBlank()) return null
        val candidates = mutableListOf<String>()
        if (GoogleNewsResolver.isGoogleNewsUrl(url)) {
            GoogleNewsResolver.resolve(url)?.let { candidates.add(it) }
        }
        candidates.add(url)
        for (candidate in candidates.distinct()) {
            val text = fetchFromUrl(candidate, maxChars)
            if (text != null) return text
        }
        return null
    }

    private fun fetchFromUrl(url: String, maxChars: Int): String? {
        return try {
            val doc = Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36")
                .timeout(15000)
                .followRedirects(true)
                .get()
            doc.select("script, style, nav, header, footer, aside, form, iframe, noscript, svg, button").remove()

            val root = pickContentRoot(doc.body() ?: return null)
            val paragraphs = root.select("p")
                .map { it.text().trim() }
                .filter { it.length >= 30 }
            val text = if (paragraphs.isNotEmpty()) {
                paragraphs.joinToString("\n")
            } else {
                root.text().trim()
            }
            val cleaned = text.replace("[ \t]+".toRegex(), " ")
                .replace("\n{2,}".toRegex(), "\n")
                .trim()
            if (cleaned.length < MIN_BODY_CHARS) null else cleaned.take(maxChars)
        } catch (e: Exception) {
            null
        }
    }

    /** 本文らしい要素を選ぶ: article 要素を優先し、なければテキスト密度の高い div/section/main。 */
    private fun pickContentRoot(body: Element): Element {
        val article = body.selectFirst("article")
        if (article != null && article.text().length >= MIN_BODY_CHARS) return article
        val main = body.selectFirst("main")
        if (main != null && main.text().length >= MIN_BODY_CHARS) return main

        var best: Element? = null
        var bestScore = 0.0
        for (el in body.select("div, section")) {
            val textLength = el.text().length
            if (textLength < MIN_BODY_CHARS) continue
            val linkTextLength = el.select("a").sumOf { it.text().length }
            val score = textLength - linkTextLength * 1.5
            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }
        return best ?: body
    }
}
