package to.chatnoir.radio

/** 読み上げ1セグメント。speaker: 0=ダイチ（男性役）, 1=アカリ（女性役） */
data class Segment(val speaker: Int, val text: String)

/**
 * ニュース一覧を、2人の掛け合い形式のラジオ台本に組み立てる。
 * ローカルLLMは使わず、テンプレート＋記事要約で構成する。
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

    fun build(items: List<NewsItem>): List<Segment> {
        val segments = mutableListOf<Segment>()
        segments += Segment(HOST_M, "こんにちは。AIお好みパーソナルラジオの時間です。パーソナリティのダイチです。")
        segments += Segment(HOST_F, "アカリです。今日も、気になるテーマの新着ニュースを拾ってお届けします。")

        if (items.isEmpty()) {
            segments += Segment(HOST_M, "すみません、今回は新しいニュースを取得できませんでした。通信環境を確認して、もう一度お試しください。")
            segments += Segment(HOST_F, "以上、AIお好みパーソナルラジオでした。")
            return segments
        }

        var reactionIndex = 0
        var currentTheme: String? = null
        for (item in items) {
            if (item.theme != currentTheme) {
                currentTheme = item.theme
                segments += Segment(HOST_F, "続いては、${item.theme}のニュースです。")
            }
            segments += Segment(HOST_M, "『${item.title}』。")
            if (item.summary.isNotEmpty()) {
                segments += Segment(HOST_F, item.summary)
            }
            if (item.source.isNotEmpty()) {
                segments += Segment(HOST_M, "${item.source}が報じています。")
            }
            segments += Segment(HOST_F, reactions[reactionIndex % reactions.size])
            reactionIndex++
        }

        segments += Segment(HOST_M, "今日のニュースは以上です。")
        segments += Segment(HOST_F, "以上、AIお好みパーソナルラジオでした。また次回お会いしましょう。")
        return segments
    }
}
