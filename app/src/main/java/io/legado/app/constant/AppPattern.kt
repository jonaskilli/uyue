package io.legado.app.constant

import java.util.regex.Pattern

@Suppress("RegExpRedundantEscape", "unused")
object AppPattern {
    val JS_PATTERN: Pattern =
        Pattern.compile("<js>([\\w\\W]*?)</js>|@js:([\\w\\W]*)", Pattern.CASE_INSENSITIVE)
    val EXP_PATTERN: Pattern = Pattern.compile("\\{\\{([\\w\\W]*?)\\}\\}")

    //匹配格式化后的图片格式
    val imgPattern: Pattern = Pattern.compile("<img[^>]*src=\"([^\"]*(?:\"[^>]+\\})?)\"[^>]*>")

    //匹配自定义html格式字符串
    val useHtmlRegex = Regex("<usehtml>.*?</usehtml>", RegexOption.DOT_MATCHES_ALL) //.包含换行

    //匹配html字符串中的head
    val htmlHeadRegex = Regex("<head[^>]*>",RegexOption.IGNORE_CASE)

    //dataURL图片类型
    val dataUriRegex = Regex("^data:.*?;base64,(.*)")
    //提取标题中的段评
    val imgRegex = Regex("(.*)((?:data|https?):[\\s\\S]+)$")
    //匹配章节信息中的字数
    val wordCountRegex = Regex("(?:^|字数[：:、]?|\\s+)([0-9万千百\\.]{1,6}字)")

    //正文不计入字数的字符
    val noWordCountRegex = Regex("[\\s\\u200B-\\u200F\\uFEFF]")

    //提取链接中的域名
    val domainRegex = Regex("^https?://([^:/]+)",RegexOption.IGNORE_CASE)

    val nameRegex = Regex("\\s+作\\s*者.*|\\s+\\S+\\s+著")
    val authorRegex = Regex("^\\s*作\\s*者[:：\\s]+|\\s+著")
    val fileNameRegex = Regex("[\\\\/:*?\"<>|.]")
    val fileNameRegex2 = Regex("[\\\\/:*?\"<>|]")
    val splitGroupRegex = Regex("[,;，；]")
    val titleNumPattern: Pattern = Pattern.compile("(第)(.+?)(章)")

    //书源调试信息中的各种符号
    val debugMessageSymbolRegex = Regex("[⇒◇┌└≡]")

    //本地书籍支持类型
    val bookFileRegex = Regex(".*\\.(txt|epub|umd|pdf|mobi|azw3|azw)", RegexOption.IGNORE_CASE)
    //压缩文件支持类型
    val archiveFileRegex = Regex(".*\\.(zip|rar|7z)$", RegexOption.IGNORE_CASE)

    /**
     * 所有标点
     */
    val bdRegex = Regex("(\\p{P})+")

    /**
     * 换行
     */
    val rnRegex = Regex("[\\r\\n]")

    /**
     * 可读字符：有字母或数字才算「有东西可念」。
     * （12-22 与 UTTS 的 `UnspeakableText` 同一判据；UTTS 端还有第二道闸兜底。）
     */
    private val readableCharRegex = Regex("[\\p{L}\\p{N}]")

    // ===== 12-22：纯符号判据必须对「剥掉标签后的文字」判，不能对原文判 =====
    //
    // 现场（12-22 08:05，第66/78 段连续 15 次失败）：原文是
    //   `　　……<img src="idata:88e2….jpg,{"click":"showPara('https://…paragraph-comments…')","style":"text"}">`
    // 即「纯符号 + 番茄段评标签」。旧判（整串是符号的正则）对**原文**判，标签里的
    // `img/src/idata/jpg/click/showPara/https/style/text` 全是字母数字 ⇒ 判不出纯符号
    // ⇒ 原样提交引擎。UTTS 在请求前把我们的 HTML 剥掉（debug.log 的 start request
    // 文本已是 `……`），本悦读线路对这种空语义文本返回空音频，报
    // 「阶段=音频；没有返回音频」→ 走兜底音色，用户听到的是兜底声。
    //
    // 所以判据要先剥成「真正会念出来的字」，再判纯符号。剥法与提交口口径一致：
    // 标签 + 书源内嵌 JSON 参数 + HTML 实体 + 宿主占位符（袮/꧁）。
    //
    // 12-22 更正：那段现场日志里「UTTS 请求前已把 HTML 剥掉」不是 UTTS 内置行为，
    // 而是 UTTS 侧用户导入的替换规则（`<img…>` 等 5 条）顺手剥的——App 若没装那组规则，
    // 标签会连同内嵌 JSON 一起进引擎。现在系统 TTS 三处、`TTS.speak`，以及 HTTP 线路的
    // 主播放/stream 播放（规则入参）与两处预下载（送引擎前）都在 stripToSpeakable 之后
    // 才交出去，标签不再出 App；UTTS 那组替换规则只对直连的第三方 App 还有兜底意义。
    private val htmlTagRegex = Regex("<[a-zA-Z/!][^>]*>")
    private val inlineJsonRegex = Regex("\\{\\s*\"[^{}]*\\}")
    private val htmlEntityRegex = Regex("&[a-zA-Z#0-9]+;")
    private val hostPlaceholderRegex = Regex("[袮꧁]")

    /** 剥掉标签与内嵌参数，只留会被念出来的文字。 */
    fun stripToSpeakable(text: String): String = text
        .replace(htmlTagRegex, "")
        .replace(inlineJsonRegex, "")
        .replace(htmlEntityRegex, "")
        .replace(hostPlaceholderRegex, "")

    /**
     * 整段不发音（纯符号/空白/纯标签）。
     *
     * 三段判，逐级变贵，绝大多数段落停在第一或第二级：
     * ① 原文里一个字母/数字都没有 → 直接 true（无标签的 `……`「——」走这里）；
     * ② 原文不含任何「要剥的东西」（`<` `{` `&` 占位符都没有）→ false，**不跑正则**
     *    （这是热路径：翻段循环每次都会问一遍，别让普通正文付剥标签的钱）；
     * ③ 含要剥的东西 → 剥完再判，只有「剥完一个字母/数字都不剩」才算纯符号段。
     *    剥完是空串（整段只有一张配图/一个段评标签）同样不发音。
     */
    fun isNotReadAloud(text: String): Boolean {
        // ① 原文就没有字母数字（纯符号、空白、空串）→ 不发音。
        if (!readableCharRegex.containsMatchIn(text)) return true
        // ② 含标签/内嵌参数 → 剥完再判（`<b>……</b>` 里的 b 是标签的，不能算可读）。
        var mayHaveMarkup = false
        for (c in text) {
            if (c == '<' || c == '{' || c == '&' || c == '\u88ae' || c == '\ua9c1') {
                mayHaveMarkup = true
                break
            }
        }
        if (!mayHaveMarkup) return false
        return !readableCharRegex.containsMatchIn(stripToSpeakable(text))
    }

    val xmlContentTypeRegex = "(application|text)/\\w*\\+?xml.*".toRegex()

    val semicolonRegex = ";".toRegex()

    val equalsRegex = "=".toRegex()

    val spaceRegex = "\\s+".toRegex()

    val regexCharRegex = "[{}()\\[\\].+*?^$\\\\|]".toRegex()

    val LFRegex = "\n".toRegex()
}
