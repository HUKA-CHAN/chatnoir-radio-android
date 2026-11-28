package to.chatnoir.radio

/** 読み上げ1セグメント。speaker: 0=ダイチ（男性役）, 1=アカリ（女性役） */
data class Segment(val speaker: Int, val text: String)

/**
 * ラジオ台本のテンプレート部品。
 * 記事の紹介は原則ローカルLLM（LlmSummarizer）が本文から生成し、
 * 取れない場合のフォールバックとして forItem を使う。
 */
object ScriptBuilder {

    const val HOST_M = 0
    const val HOST_F = 1

    private val reactions = listOf(
        "これは気になりますね。",
        "続報にも注目です。",
        "要チェックですね。",
        "なるほど、そういう動きがあるんですね。",
        "あとで詳しく読んでおきたいニュースです。",
        "これは押さえておきたいところです。"
    )

    fun opening(): List<Segment> = listOf(
        Segment(HOST_M, "こんにちは。AIお好みパーソナルラジオの時間です。パーソナリティのダイチです。"),
        Segment(HOST_F, "アカリです。今日も、気になるテーマの新着ニュースを拾ってお届けします。")
    )

    fun closing(): List<Segment> = listOf(
        Segment(HOST_M, "今日のニュースは以上です。"),
        Segment(HOST_F, "以上、AIお好みパーソナルラジオでした。また次回お会いしましょう。")
    )

    fun themeIntro(theme: String): Segment =
        Segment(HOST_F, "続いては、${theme}のニュースです。")

    fun emptyNotice(): List<Segment> = listOf(
        Segment(HOST_M, "すみません、今回は新しいニュースを取得できませんでした。通信環境を確認して、もう一度お試しください。"),
        Segment(HOST_F, "以上、AIお好みパーソナルラジオでした。")
    )

    /** テンプレートによる記事紹介（LLMが使えないときのフォールバック）。 */
    fun forItem(item: NewsItem, reactionIndex: Int): List<Segment> {
        val segments = mutableListOf<Segment>()
        segments += Segment(HOST_M, "『${item.title}』。")
        if (item.summary.isNotEmpty()) {
            segments += Segment(HOST_F, item.summary)
        }
        if (item.source.isNotEmpty()) {
            segments += Segment(HOST_M, "${item.source}が報じています。")
        }
        segments += Segment(HOST_F, reactions[reactionIndex % reactions.size])
        return segments
    }

    /** 全記事をテンプレートだけで組み立てる（従来方式）。 */
    fun build(items: List<NewsItem>): List<Segment> {
        if (items.isEmpty()) return emptyNotice()
        val segments = mutableListOf<Segment>()
        segments += opening()
        var reactionIndex = 0
        var currentTheme: String? = null
        for (item in items) {
            if (item.theme != currentTheme) {
                currentTheme = item.theme
                segments += themeIntro(item.theme)
            }
            segments += forItem(item, reactionIndex)
            reactionIndex++
        }
        segments += closing()
        return segments
    }
}
