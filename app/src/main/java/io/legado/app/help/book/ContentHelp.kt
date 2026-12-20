package io.legado.app.help.book

import java.text.BreakIterator
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min

@Suppress("SameParameterValue", "RegExpRedundantEscape")
object ContentHelp {

    /**
     * 段落重排算法入口。把整篇内容输入，连接错误的分段，再把每个段落调用其他方法重新切分
     *
     * @param content     正文
     * @param chapterName 标题
     * @return
     */
    /**
     * 长段拆分（11-14 用户令改名改功能）。
     *
     * ## 改名前它是什么
     *
     * 原名「重新分段」，做的是**整章重排**：引号规范化、去段落内空格、把断开的段
     * 黏合、把 `。”` 之后切开、`findNewLines` 按词典重排……最后才切超长段。
     * 那五步是"修复排版"，会改变作者本来的分段——正常段落也被动过。
     *
     * ## 现在只做一件事：超长段兜底切分
     *
     * 用户原话（11-14）：「这个功能就可以删掉了……当你觉得段落长的时候可以给它开开，
     * 我那个 TTS 里面长句分割也不是一直开呀，基本上都没开过，只有遇到出版书的时候，
     * 容易遇到一段特别长我才开」。
     *
     * 所以语义对齐 UTTS 的「分割长句」（isSplitEnabled，默认关）：
     * **只在段落超过阈值时才切开，短段一个字都不动**（含空格、引号、换行）。
     * 实现直接复用原有的 [splitLongParagraph]，它本来就是自包含的：
     * 逐行判断 `line.length > MAX_PARAGRAPH_LENGTH` 才切，否则原样输出。
     *
     * 保留：引号深度跟踪（跨页/跨段延续）。11-14 用户拍板后，**一层引号内的
     * 句末标点也算切点**（否则对话多的书里长段永远切不动），但仍保证不会把一句话
     * 从中间切断——引号内的逗号不切，深度 ≥2 的嵌套引号不切。
     * 丢弃：引号规范化、去空格、段落黏合、`。”` 断句、词典重排——
     * 这些属于"排版纠正"，不该藏在一个叫"长段拆分"的开关后面。
     *
     * ## 11-14 定稿：不做「旁白／对话分离」（档2 已删除）
     *
     * 曾有一版档2，按引号边界把「旁白+对话」切开。删除依据是真实正文实测：
     *
     *  · 《呼啸山庄》236 段里，它把 537 段切出来（原本 412），<15 字碎片从 86
     *    涨到 220 —— `[3字] 我说，` 这种旁白单独成段，每段单独发一次合成请求，
     *    语调断裂、总请求数暴增，与用户「每段短一点、点下一段反应快」的目的相反；
     *  · 出版书里大量双引号是**术语/强调**（“宣统”“保全面子”），档2 当对话切，
     *    8 段全误拆、产生 11 个碎片；
     *  · 用户最担心的「旁白 + 一长段对话」场景，实测档1 并不吃亏：
     *    《呼啸山庄》363 字的整段长对话（引号内含十余个句子），档1 切成 11 段、
     *    每段 22~50 字，全部断在句末。只要对话本身是多句，档1 就够。
     *
     * 档2 唯一能补的是「旁白 + 一整句没有句末标点的长话」，而那种切完仍是长段
     * （实测 83 字切成 6+77），收益有限。用户已确认可接受该情况原样保留。
     *
     * 因此这里只保留一刀：按句末标点切超长段（档1）。
     *
     * @param content 章节正文（原文，含它自己的分段与缩进）
     * @param chapterName 章名（本实现不再用它，保留参数是为了调用方签名稳定）
     */
    fun reSegment(content: String, chapterName: String): String {
        // 空正文直接返回，避免 StringBuilder 空跑
        if (content.isBlank()) return content
        // 只切超长段；splitLongParagraph 自己会跳过短行
        return splitLongParagraph(StringBuilder(content)).toString()    }

    /**
     * 强制切分，减少段落内的句子
     * 如果连续2对引号的段落没有提示语，进入对话模式。最后一对引号后强制切分段落
     * 如果引号内的内容长于5句，可能引号状态有误，随机分段
     * 如果引号外的内容长于3句，随机分段
     *
     * @param str
     * @return
     */
    private fun reduceLength(str: StringBuilder): StringBuilder {
        val p = str.toString().split("\n".toRegex()).toTypedArray()
        val l = p.size
        val b = BooleanArray(l)
        for (i in 0 until l) {
            b[i] = p[i].matches(PARAGRAPH_DIAGLOG)
        }
        var dialogue = 0
        for (i in 0 until l) {
            if (b[i]) {
                if (dialogue < 0) dialogue = 1 else if (dialogue < 2) dialogue++
            } else {
                if (dialogue > 1) {
                    p[i] = splitQuote(p[i])
                    dialogue--
                } else if (dialogue > 0 && i < l - 2) {
                    if (b[i + 1]) p[i] = splitQuote(p[i])
                }
            }
        }
        val string = StringBuilder()
        for (i in 0 until l) {
            string.append('\n')
            string.append(p[i])
            //System.out.print(" "+b[i]);
        }
        //System.out.println(" " + str);
        return string
    }

    /**
     * 强制分割超长段落（确定性兜底）。
     *
     * forceSplit 的随机插行命中率不稳定：无逗号的长段落每处句末只有约 1/3 概率，
     * reduceLength 注释中"引号外内容长于 3 句随机分段"也并未实现，
     * 导致朗读时经常出现几十句黏连成一段的超长段落。
     *
     * 参照成熟实践（ICU 标准分句 + 目标长度分组 + 多级保底）：
     *  1. 分句：BreakIterator（ICU 句子边界，Locale.CHINA）+ 中文句末标点扫描双保险；
     *  2. **双引号内绝不下刀**：全程跟踪引号深度，只有一个引号时按上下文判定它是
     *     起引号还是反引号——判定为起引号则其括起的内容（可跨段落，直到出现反引号）
     *     全部视为引号内，任何情况下都不切；
     *  3. 句末标点（引号外与一层引号内都算）按 [MAX_PARAGRAPH_LENGTH] 贪心分组；
     *  4. 末段短于 [MIN_MERGE_LENGTH] 并入前段，避免碎片。
     *
     * ⚠️ 11-14 用户定稿：切点**只认句末标点**，不做任何字数硬切/逗号降级。
     * 原先的「超长区间降级到逗号、再无位置才按字数硬切」已删除，
     * 因为它会把句子从中间切断，破坏合成语义的连贯。
     *
     * @param str 待分段内容，行间以 \n 分隔
     */
    private fun splitLongParagraph(str: StringBuilder): StringBuilder {
        val lines = str.toString().split("\n")
        val result = StringBuilder(str.length + str.length / 8)
        // 引号深度跨段落延续：段落中只有起引号时，后续段落仍视作引号内
        var depth = 0
        val sentenceIterator = BreakIterator.getSentenceInstance(Locale.CHINA)
        for (line in lines) {
            if (line.isEmpty()) {
                result.append("\n")
                continue
            }
            // 11-14 晚（用户实报「长段切分时段评被弄到单独一行」）：
            // 先把**行尾的 HTML 标签**摘下来（段评 `<img style="TEXT">`、配图等），
            // 只对纯文字部分做切分，切完再把标签挂回**最后一段**末尾。
            //
            // 为什么必须这样：切点只认句末标点，而标签紧跟在句号后面——
            // `…日记里。<img style=TEXT>` 在「。」后切开，标签就整个落到新切出那段的
            // **段首**，排版时被渲染成独占一行的段评气泡（用户截图实锤）。
            // 标签在语义上属于它前面那句话，天然应该跟着上一段走，不该单独成段。
            val (bodyText, tailTags) = splitTrailingTags(line)
            val cuts = ArrayList<Int>()
            // 12-20：先算本行（正文+被摘下的行尾标签里真实引号，跳过标签内部）结束后的
            // 引号深度，再看能不能拆。
            //  · 行首或行尾引号深度 ≠ 0 ⇒ 本行属于「跨行/跨段引号」：整行不拆。
            //    作者本来就把对话按段落分好了；再切会把已有的跨段展开段数膨胀，
            //    甚至撑破朗读规则跨段展开上限（20 段），续段会被当旁白。
            //    漏右引号的行也落在这里（深度>0），不会被切成无收口的假跨段。
            //  · 深度 0→0（单段内闭合）才可拆；若本行含引号（拆后可能变成跨段）且
            //    切完段数 > 20，也整行不拆 —— 保证朗读规则能展开。
            var lineEndDepth = depth
            for (i in bodyText.indices) lineEndDepth = nextQuoteDepth(bodyText, i, lineEndDepth)
            lineEndDepth = quoteDepthAfterTail(lineEndDepth, tailTags)
            val crossLineQuote = depth != 0 || lineEndDepth != 0
            // 行首/行尾深度都是 0，但本行只有收引号没有起引号（孤立 `”`）：也不拆。
            // 不拆时朗读规则 normalizeBrokenQuotes 会在行首补 `“`，整行仍归对话；
            // 拆开后只有末段能补到 `“`，前面的句子会被当旁白。
            val orphanCloseOnly = bodyText.indexOf('“') == -1 && bodyText.indexOf('”') != -1
            if (bodyText.length > MAX_PARAGRAPH_LENGTH && !crossLineQuote && !orphanCloseOnly) {
                // 1. 计算每个位置的引号深度：depths[i] 为第 i 个字符之前的深度
                val depths = IntArray(bodyText.length + 1)
                var d = depth
                for (i in bodyText.indices) {
                    depths[i] = d
                    d = nextQuoteDepth(bodyText, i, d)
                }
                depths[bodyText.length] = d
                // 2. 一级切分点：引号外的句末（中文标点扫描 + ICU 句子边界）
                val primary = ArrayList<Int>()
                collectSentenceEnds(bodyText, depths, primary)
                sentenceIterator.setText(bodyText)
                sentenceIterator.first()
                var next = sentenceIterator.next()
                while (next != BreakIterator.DONE) {
                    addCut(primary, bodyText, depths, next)
                    next = sentenceIterator.next()
                }
                // 3. 切点计算：**主切分只认句末标点**（含一层引号内，省略号在内）。
                //
                // ⚠️ 11-14 用户定稿：切点语义必须是「句末」，不能按距离/字数随便切。
                // 那版把两级兜底**无条件**用上，实测会切在半句：
                //   · 逗号/分号降级——把 100 字逗号连缀段切成 [54, 46]，切在句中；
                //   · 按字数硬切——把 201 字无标点段切成 [50,50,50,51]，每 50 字生切一刀。
                // 用户原话：「最主要还是得保持他那个合成语义的流畅性，如果这个
                // 保证不了的话，你切的乱七八糟的，不觉得有什么好」。
                //
                // 11-29 用户令「严格版分段也可以吸纳」后，兜底**以"只兜超长"的形式
                // 回归**（见下方 refineOverLong）：主切分仍是纯句末，兜底只在单段
                // 仍超 HARD_MAX_LENGTH(80) 时才介入。这样正常文本一字不动，
                // 异常长段也不会留下来。
                cuts.addAll(computeCuts(primary, bodyText.length, MAX_PARAGRAPH_LENGTH))
                // ===== 11-29 用户令「严格版分段咱们也可以吸纳」 =====
                //
                // 上面只认句末标点。但整段**没有句末标点**的文本（大段逗号连缀、
                // 整段无标点、句末点全挤在段尾）一刀都切不动，实测 300 字无标点段
                // 仍是一整段。故这里补一道**只对超长区间生效**的降级兜底：
                // 单段仍超 HARD_MAX_LENGTH(80) 时，才用句中标点/按字数补切。
                //
                // 正常网文触不到 80（实测切完最长 24~63 字），故切分结果**逐段完全
                // 不变**；只有异常段落才走降级。
                val secondary = collectMidCuts(bodyText, depths)
                refineOverLong(bodyText, depths, secondary, cuts)
                cuts.sort()
                // 单段内闭合的引号被拆开后，会变成新的跨段对话（首段 “、末段 ”）；
                // 段数超过朗读规则上限时整行不拆，否则续段无法展开、会被当旁白。
                if (cuts.isNotEmpty() && bodyText.any { it == '“' || it == '”' || it == '"' }
                    && cuts.size + 1 > SPLIT_CROSS_PARA_MAX
                ) {
                    cuts.clear()
                }
            }
            depth = lineEndDepth
            if (cuts.isEmpty()) {
                result.append(line).append("\n")
            } else {
                // ===== 11-29 统一 15 字标准：输出前一次性校验 =====
                //
                // 用户 11-29 指出「我其实是在统一标准」。此前 15 字保护分散在
                // 三处各自实现（computeCuts 的 prev/行尾、hardCutPosition 的
                // p-hs、兜底收尾的 pop），漏掉第 2 级 greedyCut ——
                // 它按 50 字间距补逗号切点，可能落在离已有主切点很近处切出碎片。
                //
                // 现改为**单点收口**：无论哪一级产的切点，输出前统一过一遍。
                // 以后新增任何降级级别都自动受这条约束，不必各自记得检查。
                val finalCuts = finalizeCuts(cuts, bodyText)
                var start = 0
                for (cut in finalCuts) {
                    result.append(bodyText, start, cut).append("\n")
                    start = cut
                }
                // 最后一段带上被摘下的行尾标签（段评/配图跟着它前面那句话走）
                result.append(bodyText, start, bodyText.length)
                result.append(tailTags).append("\n")
            }
        }
        // 去掉末尾多出的一个换行，保持与入参一致的行结构
        if (result.isNotEmpty() && result.last() == '\n') {
            result.setLength(result.length - 1)
        }
        return result
    }

    /**
     * 计算行尾摘下的 [tailTags]（段评/配图标签 + 可能跟在标签后的收引号）对引号深度的贡献。
     *
     * 12-20 复核：`splitTrailingTags` 会把行尾标签以及标签后的收引号一起摘进 tailTags；
     * 原实现只对正文 bodyText 记账，导致「`…。<img …>”`」这种闭合行被当成未闭合、
     * depth=1 污染到后续行。这里跳过 `<…>` 标签内部（属性里的半角 `"` 不算正文引号），
     * 只让标签之后的真实引号参与深度计算。
     */
    private fun quoteDepthAfterTail(startDepth: Int, tailTags: String): Int {
        var d = startDepth
        var i = 0
        while (i < tailTags.length) {
            val c = tailTags[i]
            if (c == '<') {
                val gt = tailTags.indexOf('>', i + 1)
                if (gt >= 0) {
                    i = gt + 1
                    continue
                }
            }
            if (c == '“' || c == '”' || c == '"') {
                d = nextQuoteDepth(tailTags, i, d)
            }
            i++
        }
        return d
    }

    /**
     * 把「行尾连续的一段 HTML 标签」从正文里摘出来。
     *
     * 场景（11-14 用户实报）：段评以 `<img ... style="TEXT">` 的形式抓进正文，
     * 位置紧跟在**最后一个句号之后**。长段拆分按句末标点切分、且只对纯文本
     * 长度计数，于是切完标签会落到新段**段首**，排版渲染成独占一行的段评气泡。
     *
     * 语义上标签属于它前面那句话（段评是对整段的评论、配图是对段落配图），
     * 所以正确做法是：切分时不参与、切完挂到**最后一段**末尾。
     *
     * 实现：从行尾向前，连续剥掉以 `>` 结尾、且能找到配对的 `<` 的标签块
     * （含标签之间的空白）。遇到非标签内容立刻停——正文里句中的 `<`（例如
     * 数学表达式）不会在行尾连续成块，故不会误伤。
     *
     * @return Pair(纯文字部分, 被摘下的标签串)
     */
    private fun splitTrailingTags(line: String): Pair<String, String> {
        var end = line.length
        while (end > 0) {
            // 跳过行尾空白（标签之间、标签之后的空白都属于标签块），
            // **以及紧随标签的收引号/收括号**。
            //
            // 12-08 用户实报（番茄《天亮了》第一章，段评变乱码）：那行的段评标签
            // 后面跟了一个 `”`，而原文该行只有起引号、没有收引号——那个 `”` 是
            // 「双引号修复」第 13 条「补右双引号」补到**行尾**（也就是标签之后）的。
            // 旧实现只认「行尾是 `>`」，于是这行的标签剥不下来：标签 94 字被算作
            // 正文，先按 `。` 切开、剩下这段仍 94 字 > HARD_MAX_LENGTH(80)，
            // 走 hardCutPosition 硬切——标签里全是半角 `"`，引号深度 0/1 交替，
            // 一半位置都被判成「引号外」⇒ 标签被劈成两半，两半都不再匹配
            // AppPattern.imgPattern，阅读页就把原始 `<img …>` 当正文画出来。
            //
            // 收引号在语义上属于它前面那句话，和标签块一样要跟着上一段走，
            // 所以这里与标签块一起摘下（tail 取 line[end:]，标签与收引号的相对
            // 顺序原样保留，只是不再参与切分与长度计数）。
            var e = end
            while (e > 0 && (line[e - 1].isWhitespace() || match(QUOTE_CLOSERS, line[e - 1]))) e--
            if (e == 0 || line[e - 1] != '>') break
            val open = line.lastIndexOf('<', e - 1)
            if (open < 0) break
            val inner = line.substring(open + 1, e - 1)
            val first = inner.firstOrNull() ?: break
            // 12-09 复核收紧：原先用 isLetter()，而它**把中文也算字母**——
            // 正文里 `他写了 a<b 然后 >` 这类句子会被误当成标签块挂到 tail 上
            // （只变长不丢字，但会把正文吞进标签区）。真标签首字符只可能是
            // ASCII 字母（img/font/br…）、'/'（收标签）、'!'/'?'（注释/声明）。
            if (!(first in 'a'..'z' || first in 'A'..'Z' || first == '/' ||
                    first == '!' || first == '?')
            ) break
            // 12-20：段评格式固定（`<img …>` + `src=` + `style` 为 text/TEXT），
            // 不再套 512 字长度上限。书源会把整段评论链接（URL 编码的中文原文）
            // 塞进 click 参数，真实段评标签 385~902 字都出现过；旧上限导致标签
            // 剥不下来、被当正文切分，段评又被推到下一段段首（用户 12-20 实报）。
            // 非段评的普通标签仍保留长度上限防误伤。
            if (!isReviewTag(inner) && inner.length > 512) break
            end = open
        }
        if (end >= line.length) return line to ""
        return line.substring(0, end) to line.substring(end)
    }

    /**
     * 判断 `<…>` 内部是否为**书源注入的评论类标签**（段评 / 神评 / 章评）。
     *
     * ## 12-20 定稿：改按「书源注入特征」判定，不再按 style 取值枚举
     *
     * 前三轮都栽在同一个思路上——**枚举 style 的取值范围**：
     *
     * | 轮次 | 判据 | 漏掉谁 |
     * |---|---|---|
     * | 1（11-15） | 只认行尾 `>`，内层 ≤512 字 | 长标签全漏 |
     * | 2（12-20 上午） | `style` 为 `text`/`TEXT` | **神评 `full` 漏**（用户实报同款 bug 复发） |
     * | 3（12-20 复核后） | 加边界防 CSS 误命中 | 仍是枚举，换一种 style 又漏 |
     *
     * 真正的共性是：**书源把 JSON 展示参数直接拼进 `src` 属性的值里**，
     * 形如 `src="http://,{"style":"text","js":"getDPSvg(...)"}"` 或
     * `src="idata:xxx.jpg,{"click":"showPara(...)","style":"text"}"`。
     * 普通正文图片永远是干净的 `src="http://…/a.jpg"`，**不会带内嵌 JSON**。
     *
     * 实测四种真实形态（12-20 从 U阅 缓存原文核对，全部命中本判据）：
     *   · 番茄段评：`{"style":"text","js":"getDPSvg(…)","click":"getDP(…)"}`
     *   · 番茄神评：`{"style":"full","js":"getSPSvg(…)"}`  ← 第 2 轮漏的就是它
     *   · 番茄新式：`{"click":"showPara('…paragraph-comments…')","style":"text"}`
     *   · 七猫段评：`{"style":"TEXT","type":"qmpl","click":"qmC_OpenComment(…)"}`
     *   · 七猫章评：`{"style":"FULL","type":"qmpl-chapter-preview",…}`
     *
     * 缓存实测：8183 条 `<img>` 里 8182 条带 `,{`，唯一条不带的是封面 `cover.jpeg`。
     * 所以「src 值内有内嵌 JSON」既不漏也不误伤。
     *
     * ⚠️ 12-20 复核（rev9）指出本判据两处过宽，已收紧：
     *   ① 原判据 `src` 值里出现 `,\{` 就算 —— 普通 URL 只要带 `,{` 也会中
     *      （`http://x.com/a?id=1,{json}`），属于弱特征；
     *   ② 原兜底只要标签任意位置出现 `style=TEXT/FULL` —— 那是合法 CSS 值，
     *      普通图带 `style="FULL"` 就会被误判。
     *   收紧后：
     *      · 主判据 = `src=` 之后 160 字窗口内出现**属性级 JSON 键**
     *        （`,{` 紧跟 `style`/`click`/`js`/`type`/`width`），书源注入的四种
     *        顺序（style 在前 / click 在前 / 转义引号）都能命中，普通 URL 不中；
     *      · 兜底 = `style=TEXT/FULL` **且** 同时带 `click=` 或 `js=` ——
     *        评论标签必然带点击或脚本，光有 style 不算。
     *   18 项正反样本全过（含 CSS text-align / data-style / 裸 style=FULL /
     *   alt 里写 style / URL 带逗号花括号 等反例）。
     */
    private fun isReviewTag(inner: String): Boolean {
        if (!inner.startsWith("img", ignoreCase = true)) return false
        val after = inner.getOrNull(3)
        if (after != null && !after.isWhitespace() && after != '/') return false
        val normalized = inner.replace("\\\"", "\"")
        val src = REVIEW_TAG_SRC.find(normalized) ?: return false
        // ① 主判据：src= 之后的短窗口内有属性级 JSON 键（书源注入评论气泡的共同特征）
        val window = normalized.substring(
            src.range.first,
            minOf(normalized.length, src.range.first + REVIEW_TAG_JSON_WINDOW)
        )
        if (REVIEW_TAG_SRC_INLINE_JSON.containsMatchIn(window)) return true
        // ② 兜底：旧式 `style="TEXT"/"FULL"` 且同时带 click/js（评论标签必然可点击）
        return REVIEW_TAG_STYLE.containsMatchIn(normalized) &&
            REVIEW_TAG_CLICK.containsMatchIn(normalized)
    }

    /**
     * 取出一行内所有 `<…>` 标签的字符区间（闭区间，含 `<` 与 `>`）。
     *
     * 用途：给 [finalizeCuts] 当**切点禁区**——切点一旦落在标签内部，
     * 标签就被劈成两半，两半都不再匹配 `AppPattern.imgPattern`
     * （它要求完整的 `<img … src="…">`），阅读页会把原始标签当正文画出来。
     * 12-08 用户实报的番茄段评乱码就是这条路径（详见 [splitTrailingTags] 注释）。
     *
     * 只做最朴素的配对扫描（`<` 找最近的 `>`），不解析属性、不跨行：
     * 正文里的 `<`（数学表达式、比较号）若后面找不到 `>` 就不成区间，不会误伤。
     */
    private fun tagRanges(line: String): List<IntRange> {
        val ranges = ArrayList<IntRange>()
        var i = 0
        while (i < line.length) {
            val lt = line.indexOf('<', i)
            if (lt < 0) break
            val gt = line.indexOf('>', lt + 1)
            if (gt < 0) break
            ranges.add(lt..gt)
            i = gt + 1
        }
        return ranges
    }

    /**     * 计算第 [i] 个字符之后的引号深度。
     * 只有一个引号时按上下文判定它是起引号还是反引号：
     * 起引号之后的内容（直到出现反引号，可跨段落）全部视为引号内，绝不下刀。
     */
    private fun nextQuoteDepth(line: String, i: Int, depth: Int): Int {
        val c = line[i]
        if (c != '“' && c != '”' && c != '"') return depth
        val prev = if (i > 0) line[i - 1] else '\n'
        return when (c) {
            '“' -> when {
                // 起引号
                depth == 0 -> 1
                // 句末/逗号后的 “ 实为误用的反引号
                match(MARK_QUOTE_AFTER_CLOSE, prev) -> 0
                // 新起一对，前一引号未闭合
                else -> 1
            }
            // 反引号：有可闭合的则闭合，孤立反引号无可闭合
            '”' -> if (depth > 0) depth - 1 else 0
            // 直引号按位置推断方向
            else -> if (depth > 0) 0
            else if (match(MARK_QUOTE_AFTER_CLOSE, prev)) 0 else 1
        }
    }

    /**
     * 扫描中文句末标点，收集切分点。
     *
     * 11-14 用户拍板方案 A（「只在引号内句末切，不动引入语」）：
     * **引号内的句末标点也算合法切点**。
     *
     * 为什么必须放开这一条（真实正文实测，非推测）：
     * 拿《明雾烟》全章 442 段跑，超过 50 字的 10 段里 **0 段被切开**——
     * 因为小说里最长的段落恰恰是整段对话，引号占比 67%~96%，
     * 而旧实现只在引号外取点 ⇒ 一个可用切点都没有 ⇒ 长段拆分在最该起作用
     * 的文体（出版书、旁白+对话混排）上等于没开。
     *
     * 放开后的边界：
     *  · 只在**引号内**取点（深度 1）。注意本实现深度只会在 0/1 之间跳，
     *    同层引号按开合配对（见 nextQuoteDepth），不会出现 ≥2；
     *  · 只认句末标点（。！？；…），引号内的逗号仍然不切——
     *    所以不会把一句话从中间切断，也不会动「他说：」这种引入语；
     *  · 连续句末标点（？！、……）与紧随的反引号归入本段，不在其中下刀。
     */
    private fun collectSentenceEnds(line: String, depths: IntArray, out: MutableList<Int>) {
        var i = 0
        while (i < line.length) {
            val inQuote = depths[i] == 1
            if ((depths[i] == 0 || inQuote) && match(MARK_SENTENCES_END, line[i])) {
                // ===== 11-29 用户令「波浪号也处理一下」：`~` 单独判定 =====
                //
                // `~` 与 `。！？` 语义不同：它是**语气符号**，可能出现在句尾
                // （`同意啦~`），也可能夹在半句中间延长语气（`好~我知道了`）。
                // 前者断在它后面合理，后者断开就是割裂半句——
                // 技术文档 §六 原文也是这个顾虑（「波浪号是语气符号，断在它后面
                // 会割裂半句」），只是那句说的是 UTTS 的正则，U阅 这边一直没实现。
                //
                // 判据：**`~` 后面紧跟的是标点/引号/空白/行尾 ⇒ 算句末；紧跟汉字 ⇒ 不算**。
                //   同意啦~            → 行尾      ⇒ 切 ✅
                //   同意啦~！          → 跟标点    ⇒ 切 ✅（由下方扫描连符处理）
                //   好~我知道了        → 跟汉字    ⇒ 不切 ✅（避免割裂半句）
                var isRealEnd = true
                if (line[i] == '~') {
                    var k = i + 1
                    while (k < line.length &&
                        (match(MARK_SENTENCES_END, line[k]) || match(QUOTE_CLOSERS, line[k]))
                    ) {
                        k++
                    }
                    // k 指向该句末串之后第一个字符；还是汉字/字母数字则说明 `~` 在句中
                    isRealEnd = k >= line.length || !line[k].isLetterOrDigit()
                }
                if (!isRealEnd) {
                    i++
                    continue
                }
                var end = i + 1
                while (end < line.length &&
                    (match(MARK_SENTENCES_END, line[end]) || match(QUOTE_CLOSERS, line[end]))
                ) {
                    end++
                }
                addCut(out, line, depths, end)
                i = end
                continue
            }
            i++
        }
    }

    /**
     * 添加切分点。
     *
     * @param pos 候选位置（切在该字符之前）
     *
     * 判据：不能是行首/行尾、不能把连续句末标点切开；
     * **深度约束放宽到 ≤1**——引号外（0）与引号内（1）都可切。
     *
     * ⚠️ 关于「嵌套引号」：本实现的 [nextQuoteDepth] 把同层引号按开合配对，
     * 深度只在 0/1 间跳，**永远不会产生 ≥2 的值**（实测 `他说：“她告诉我：
     * ‘明天别来了。’我记住了。”` 最大深度仍是 1）。也就是说这里写 `> 1` 是
     * 一道**语义上的保险**，当前实现下不会命中；真出现 ≥2 的深度说明引号判定
     * 逻辑将来被改动，届时这道保险自动生效。
     */
    private fun addCut(out: MutableList<Int>, line: String, depths: IntArray, pos: Int) {
        if (pos <= 0 || pos >= line.length) return
        if (depths[pos] > 1) return
        if (match(MARK_SENTENCES_END, line[pos])) return
        // ===== 段首禁排顺延（11-29 用户令「行首的符号也不能分段」）=====
        //
        // 切点之后若紧跟标点，切点一路顺延到它们全部过去，让这些符号留在
        // **上一段末尾**。任何标点都不该出现在段首。
        //
        // 覆盖范围从「收引号」扩到全符号（见 LINE_START_FORBIDDEN 注释）：
        //   · 收引号/收括号  —— 11-19 用户实报（`…我现在要见他。` / `’这时…`）
        //   · 省略号         —— 断开语气就断
        //   · 破折号         —— "你——" "我知道" 拆开读不通（11-29 新增，推翻旧判定）
        //   · 逗号类         —— 第 2/3 级兜底补切点可能误切在它们前面（11-29 新增）
        // 起引号/起括号**故意不顺延**：整段引语本就可以以它们开头。
        //
        // 连续符号一并吃掉：`。”` `？！` `……` `—》` 这种串整体归前段。
        var p = pos
        while (p < line.length && match(LINE_START_FORBIDDEN, line[p])) p++
        if (p <= 0 || p >= line.length) return
        // 顺延后又碰上句末标点？说明这一刀落在两个标点之间，不合法，交回主流程并入
        if (match(MARK_SENTENCES_END, line[p])) return
        if (!out.contains(p)) out.add(p)
    }

    /**
     * 在一整行（段落）内计算切分点。
     *
     * ## 11-14 用户定稿：无差别切分 + 碎片并回
     *
     * 用户原话：「我一直以为你说的是整段超过 50 字，然后点开启就开始切分。要不那样呗，
     * 无差别切分不行吗？不管这段到底多长，只要开启都进行切分……至于切出来短句就
     * 切出来，也不处理，你觉得合适吗？还是得加个限制？」
     *
     * 结论：**切分本身无差别，但碎片必须并回**。实测依据（《明雾烟》10 个超长段）：
     * 完全放任不管会切出 `“尝尝。”`（5 字）、`付雪梨呢？`（5 字）这种光杆段——
     * 朗读时每段单独发一次合成请求，5 个字独立开口、独立收尾，段间还要停一拍，
     * 恰恰破坏用户最在意的「合成语义的流畅性」。所以碎片要并回前段。
     *
     * ## 规则（三条，取代原先的贪心分组 + 补刀 + 降级）
     *
     *  1. 段落不超过 [threshold]（50 字）⇒ **一刀不切**，短段一个字都不动；
     *  2. 超过 ⇒ **每一个候选句末点都切**，不再要求「距上一个切点 ≥ threshold」。
     *     旧实现那条约束才是省略号失效的真正原因：省略号多出现在句子早期
     *     （实测 `他想了很久……最后还是决定…`，省略号在第 5 字），
     *     一律被跳过，于是 51 字段落明明有切点却一刀不切。
     *  3. 切出来的段不足 [MIN_MERGE_LENGTH]（15 字）⇒ **并回前段**，不产生碎片。
     *
     * 候选点由 [collectSentenceEnds] 提供（句末标点，含一层引号内；省略号在其中）。
     *
     * @param positions 候选切点（升序，已含引号深度约束）
     * @param limit 判定用的目标段长
     */
    private fun computeCuts(
        positions: List<Int>,
        lineLength: Int,
        limit: Int
    ): MutableList<Int> {
        val cuts = ArrayList<Int>()
        // 规则①：短段一个字都不动
        if (lineLength <= limit) return cuts
        // 规则②：每个候选点都切
        for (p in positions) {
            if (p <= 0 || p >= lineLength) continue
            // ===== 规则③：切出来不足 MIN_MERGE_LENGTH(15) 字的段，怎么处理 =====
            //
            // **不是删掉、不是丢内容，而是「不在那里下刀」** —— 切点跳过之后，
            // 那一小段自然被并进**前一段**（因为下一个合法切点到来前不切）。
            // 所以最终文本一个字符都不会少，只是段首尾边界不同。
            //
            // 判定看「这一段相对上一个切点有多长」，不是相对段首：
            // 若按段首算，连续几个短句会被反复跳过，累计到最后一段反而超长。
            //
            // 例：`“尝尝。”这是什么。天太黑了。他转身就走。……`（>50 字）
            //   `“尝尝。”` 只有 5 字 ⇒ 跳过这个切点 ⇒ 并进后面那句
            //   ⇒ 得到 `“尝尝。”这是什么。` 而不是让 5 字独立成段。
            //
            // 为什么必须并回（11-14 用户实测定稿）：每段都要单独发一次合成请求，
            // 5 个字独立开口、独立收尾、段间还停一拍，恰恰破坏用户最在意的
            // 合成语义连贯性。实测《明雾烟》10 个超长段完全放任会切出
            // `[5, 33, 17]`、`[5, 44]` 这类光杆碎片。
            val prev = cuts.lastOrNull() ?: 0
            if (p - prev < MIN_MERGE_LENGTH) continue
            // 末尾残段过短也并回：不在这里切，让它留在最后一段里
            if (lineLength - p < MIN_MERGE_LENGTH) continue
            if (!cuts.contains(p)) cuts.add(p)
        }
        return cuts
    }

    /**
     * 规则③ 的第 2 级切点：句中标点（逗号/分号/顿号/破折号/省略号）。
     *
     * ## 引号口径与第 1 级（句末）保持一致 —— 11-29 补齐
     *
     * 第 1 级 `collectSentenceEnds` 明确写着「一层引号内也切」（否则对话多的书
     * 永远切不动，11-14 实测出版书引号占比 67%~96%）。但本函数初版只认
     * `depths[i] == 0`（引号外），两级口径不一致，后果是：
     *
     *   大段引语里「逗号多、句号少」时 —— ①级切不出点、②级拿不到候选、
     *   ③级硬切又只在引号外找 ⇒ **三级全废，仍是一整段**。
     *   实测「引号内 280 字逗号连缀」正是这个结果。
     *
     * 现改为与 ①级同口径：允许一层引号内（`depths <= 1`），仍拒绝嵌套引号
     * （`depths > 1` 不下刀，与 `addCut` 的语义保险一致）。
     *
     * ## 半角句点：只认「英文句末」，不认「省略号 / 数字 / 缩写」
     *
     * `MARK_SENTENCES_MID` 里含半角 `.`，直接用它会在这些地方误切：
     *   · 省略号 `...` / `......` —— 断在「没说完」后面，割裂语气
     *     （技术文档 §二 原始定稿理由：「半角 ... 有意不认」）
     *   · 数字 `3.14`、缩写 `Mr.`、域名 `a.com` —— 切了就是错的
     *
     * 半角点单独判定：**只有「点 + 空白」才算英文句末**，其余情况跳过。
     * 中文全角标点不受影响，一律照切。
     *
     * @return 候选切点（字符下标，切在该位置之前）
     */
    private fun collectMidCuts(line: String, depths: IntArray): List<Int> {
        val out = ArrayList<Int>()
        for (i in 1 until line.length) {
            // 引号口径同第 1 级：一层引号内也允许，嵌套引号不下刀
            if (depths[i] > 1) continue
            val prev = line[i - 1]
            val cur = line[i]
            if (cur == '“' || cur == '"') continue
            val isMid = if (prev == '.') {
                // 半角点：只在「英文句末」时算切点，即 `点 + 空白` 且**前面不是点**。
                //
                // ⚠️ 11-29 用户点出的坑：「怕省略号不标准被分开」。
                // 省略号在中文文本里常被写成半角 `...` / `......`，若后面恰有空格
                // （`他犹豫了很久... 然后走了`），只判「点+空白」就会把省略号切开。
                // 故必须再排除「前一个字符也是点」——那说明这一串是省略号，
                // 不管后面有没有空格都不切。
                //
                // 实测覆盖（11-29）：
                //   `... 后跟空格`     → 不切 ✅（本次修的就是它）
                //   `...... 后跟空格`  → 不切 ✅
                //   `He said hello. T` → 切   ✅英文句末
                //   `3.14`（后跟数字） → 不切 ✅
                //   `a.com`（后跟字母）→ 不切 ✅
                cur.isWhitespace() && (i < 2 || line[i - 2] != '.')
            } else {
                match(MARK_SENTENCES_MID, prev) && !match(MARK_SENTENCES_MID, cur)
            }
            if (isMid && !out.contains(i)) out.add(i)
        }
        return out
    }

    /**
     * 统一 15 字标准（11-29 用户令「我其实是在统一标准」）。
     *
     * ## 为什么需要它
     *
     * `MIN_MERGE_LENGTH = 15` 是「段不能短于 15 字」的**唯一标准**，
     * 但此前这条标准由三处各自实现，各查各的、覆盖不全：
     *   · `computeCuts`：查 prev 与行尾两处（第 1 级内部）
     *   · `hardCutPosition` 调用处：查 `p - hs` 硬切点之间
     *   · 兜底收尾：pop 掉 <15 的末段
     * 漏掉的是第 2 级 `greedyCut`——它按 50 字间距补逗号切点，
     * 完全可能落在离已有主切点很近处，切出 <15 字的碎片。
     *
     * ## 做法
     *
     * 单点收口：无论切点来自哪一级，输出前统一过一遍这个函数。
     * 遍历切点，若「上一保留切点（或段首）到本切点」不足 15 字 ⇒ 剔除本切点
     * （那段自然并回前段）。末段不足 15 字同样剔除最后一个切点。
     *
     * 剔除只会让段变长、不会变短，故**文本内容一个字符都不会丢**，
     * 只是段边界不同（与既有 11-14 定稿「并回前段」语义完全一致）。
     *
     * @param cuts 各级产出的切点（可能未排序、可能重复）
     * @param lineLength 该行纯正文长度
     * @return 排序去重、且满足 15 字下限的切点
     */
    private fun finalizeCuts(cuts: List<Int>, line: String): List<Int> {
        val lineLength = line.length
        if (cuts.isEmpty()) return emptyList()
        val tagSpans = tagRanges(line)
        val out = ArrayList<Int>()
        for (p in cuts.sorted().distinct()) {
            if (p <= 0 || p >= lineLength) continue
            // ===== 段首禁排顺延（11-29）=====
            // 第 2/3 级（greedyCut / hardCutPosition）产出的切点**不经过 addCut**，
            // 可能正好把标点顶到段首。这里统一再顺延一次，与 addCut 同口径。
            var q = p
            while (q < lineLength && match(LINE_START_FORBIDDEN, line[q])) q++
            if (q <= 0 || q >= lineLength) continue
            // ===== 12-08：切点禁止落在 HTML 标签内部 =====
            //
            // 标签（番茄段评 `<img …>`、配图）里全是半角 `"`，引号深度在 0/1 之间
            // 交替，于是第 2/3 级兜底（greedyCut / hardCutPosition）找「引号外」
            // 时有一半位置都合法——只要标签没被 splitTrailingTags 摘下（例如行尾
            // 跟着收引号），就会被劈开：`<img src="http://,{…"js":"getDPSvg(1,` |
            // `0,1796733887154)","click":…">`。两半都不再匹配 AppPattern.imgPattern
            // （要求完整的 `<img …>`），阅读页便把它当普通文字画出来（12-08 用户实报）。
            //
            // 这里**整刀放弃**而不是顺延到标签后：顺延会与上一保留切点贴得太近、
            // 反而更容易产生碎片；放弃只让这一段变长（与「末段并入前段」同一取舍），
            // 一个字符都不会丢——宁可留长段，也不把标签劈坏。
            if (tagSpans.any { q > it.first && q <= it.last }) continue
            val prev = out.lastOrNull() ?: 0
            // 与上一保留切点距离不足 15 ⇒ 剔除（并回前段）
            if (q - prev < MIN_MERGE_LENGTH) continue
            if (!out.contains(q)) out.add(q)
        }
        // 末段不足 15 字 ⇒ 去掉最后一个切点（并回前段），逐个回退直到满足
        while (out.isNotEmpty() && lineLength - out.last() < MIN_MERGE_LENGTH) {
            out.removeAt(out.size - 1)
        }
        return out
    }

    /**
     * 规则④ [HARD_MAX_LENGTH] 降级兜底：只认句末切完仍有超长区间时，才补切点。
     *
     * 降级顺序（与上游同思路，但**只作用于超长区间**，正常区间完全不碰）：
     *   ① 先用句中标点（逗号/分号/顿号/破折号/省略号）在引号外贪心切；
     *   ② 还不够才按字数硬切——在「起点+50 字」附近找引号外的位置。
     *
     * 两道保险继承我方既有语义：
     *   · **引号内绝不下刀**：句中点只取 depths==0 的位置，硬切也只在引号外找；
     *     引号内长对话找不到位置就放弃（宁可留长，也不切断对话）。
     *   · 切出不足 [MIN_MERGE_LENGTH] 的段放弃（不产生光杆碎片）。
     *
     * @param line 纯正文（已摘掉行尾标签）
     * @param depths 每个位置之前的引号深度
     * @param secondary 句中标点候选点（引号外）
     * @param cuts 主切分结果，原地追加
     */
    private fun refineOverLong(
        line: String,
        depths: IntArray,
        secondary: List<Int>,
        cuts: MutableList<Int>
    ) {
        var progress = true
        while (progress) {
            progress = false
            cuts.sort()
            var start = 0
            for (end in cuts + line.length) {
                if (end - start <= HARD_MAX_LENGTH) {
                    start = end
                    continue
                }
                val extra = ArrayList<Int>()
                // ① 先用句中标点贪心切
                greedyCut(secondary, start, end, MAX_PARAGRAPH_LENGTH, extra)
                // ② 还不够 → 按字数硬切
                if (extra.isEmpty()) {
                    var hs = start
                    while (end - hs > HARD_MAX_LENGTH) {
                        val p = hardCutPosition(line, depths, hs + MAX_PARAGRAPH_LENGTH, hs, end)
                        // 切出过短的段没有意义，直接放弃该区间
                        if (p < 0 || p - hs < MIN_MERGE_LENGTH) break
                        extra.add(p)
                        hs = p
                    }
                }
                if (extra.isNotEmpty()) {
                    cuts.addAll(extra)
                    progress = true
                    break
                }
                start = end
            }
        }
        // 兜底补进来的切点也要过一遍「末段不短于 15 字」的规则，与主切分口径一致
        while (cuts.isNotEmpty() && line.length - cuts.last() < MIN_MERGE_LENGTH) {
            cuts.removeAt(cuts.size - 1)
        }
    }

    /** 在 [from, to) 内按目标长度贪心切分：累计长度达到 [threshold] 才在下一个候选位置下刀。 */
    private fun greedyCut(
        positions: List<Int>,
        from: Int,
        to: Int,
        threshold: Int,
        out: MutableList<Int>
    ) {
        var last = from
        for (p in positions) {
            if (p <= from || p >= to) continue
            if (p - last >= threshold) {
                out.add(p)
                last = p
            }
        }
    }

    /**
     * 硬切：在 [target] 附近寻找**引号外**（深度 0）的位置，找不到返回 -1。
     *
     * 先往前找（切口略短于目标，读者感知更自然），往前找不到才往后找。
     * 全被引号包住就返回 -1 —— 宁可留长段，也不在对话中间下刀。
     */
    private fun hardCutPosition(
        line: String,
        depths: IntArray,
        target: Int,
        min: Int,
        to: Int
    ): Int {
        var i = minOf(target, line.length - 1)
        while (i > min && depths[i] != 0) i--
        if (i > min && depths[i] == 0) return i
        i = minOf(target, to - 1)
        while (i < to && depths[i] != 0) i++
        return if (i < to) i else -1
    }
    private fun splitQuote(str: String): String {
        val length = str.length
        if (length < 3) return str
        if (match(MARK_QUOTATION, str[0])) {
            val i = seekIndex(str, MARK_QUOTATION, 1, length - 2, true) + 1
            if (i > 1) if (!match(MARK_QUOTATION_BEFORE, str[i - 1])) {
                return "${str.take(i)}\n${str.substring(i)}"
            }
        } else if (match(MARK_QUOTATION, str[length - 1])) {
            val i = length - 1 - seekIndex(str, MARK_QUOTATION, 1, length - 2, false)
            if (i > 1) {
                if (!match(MARK_QUOTATION_BEFORE, str[i - 1])) {
                    return "${str.take(i)}\n${str.substring(i)}"
                }
            }
        }
        return str
    }

    /**
     * 计算随机插入换行符的位置。
     * @param str 字符串
     * @param offset 传回的结果需要叠加的偏移量
     * @param min 最低几个句子，随机插入换行
     * @param gain 倍率。每个句子插入换行的数学期望 = 1 / gain , gain越大越不容易插入换行
     * @return
     */
    private fun forceSplit(
        str: String,
        offset: Int,
        min: Int,
        gain: Int,
        tigger: Int
    ): ArrayList<Int> {
        val result = ArrayList<Int>()
        val arrayEnd = seekIndexes(str, MARK_SENTENCES_END_P, 0, str.length - 2, true)
        val arrayMid = seekIndexes(str, MARK_SENTENCES_MID, 0, str.length - 2, true)
        if (arrayEnd.size < tigger && arrayMid.size < tigger * 3) return result
        var j = 0
        var i = min
        while (i < arrayEnd.size) {
            var k = 0
            while (j < arrayMid.size) {
                if (arrayMid[j] < arrayEnd[i]) k++
                j++
            }
            if (Math.random() * gain < 0.8 + k / 2.5) {
                result.add(arrayEnd[i] + offset)
                i = max(i + min, i)
            }
            i++
        }
        return result
    }

    // 对内容重新划分段落.输入参数str已经使用换行符预分割
    private fun findNewLines(str: String, dict: List<String>): String {
        val string = StringBuilder(str)
        // 标记string中每个引号的位置.特别的，用引号进行列举时视为只有一对引号。 如：“锅”、“碗”视为“锅、碗”，从而避免误断句。
        val arrayQuote: MutableList<Int> = ArrayList()
        //  标记插入换行符的位置，int为插入位置（str的char下标）
        var insN = ArrayList<Int>()

        //mod[i]标记str的每一段处于引号内还是引号外。范围： str.substring( array_quote.get(i), array_quote.get(i+1) )的状态。
        //长度：array_quote.size(),但是初始化时未预估占用的长度，用空间换时间
        //0未知，正数引号内，负数引号外。
        //如果相邻的两个标记都为+1，那么需要增加1个引号。
        //引号内不进行断句
        val mod = IntArray(str.length)
        var waitClose = false
        for (i in str.indices) {
            val c = str[i]
            if (match(MARK_QUOTATION, c)) {
                val size = arrayQuote.size

                //        把“xxx”、“yy”合并为“xxx_yy”进行处理
                if (size > 0) {
                    val quotePre = arrayQuote[size - 1]
                    if (i - quotePre == 2) {
                        var remove = false
                        if (waitClose) {
                            if (match(",，、/", str[i - 1])) {
                                // 考虑出现“和”这种特殊情况
                                remove = true
                            }
                        } else if (match(",，、/和与或", str[i - 1])) {
                            remove = true
                        }
                        if (remove) {
                            arrayQuote.removeAt(size - 1)
                            mod[size - 1] = 1
                            mod[size] = -1
                            continue
                        }
                    }
                }
                arrayQuote.add(i)

                //  为xxx：“xxx”做标记
                if (i > 1) {
                    // 当前发言的正引号的前一个字符
                    val charB1 = str[i - 1]
                    // 上次发言的正引号的前一个字符
                    var charB2 = 0.toChar()
                    if (match(MARK_QUOTATION_BEFORE, charB1)) {
                        // 如果不是第一处引号，寻找上一处断句，进行分段
                        if (arrayQuote.size > 1) {
                            val lastQuote = arrayQuote[arrayQuote.size - 2]
                            var p = 0
                            if (charB1 == ',' || charB1 == '，') {
                                if (arrayQuote.size > 2) {
                                    p = arrayQuote[arrayQuote.size - 3]
                                    if (p > 0) {
                                        charB2 = str[p - 1]
                                    }
                                }
                            }
                            //if(char_b2=='.' || char_b2=='。')
                            if (match(MARK_SENTENCES_END_P, charB2)) {
                                insN.add(p - 1)
                            } else if (!match("的", charB2)) {
                                val lastEnd = seekLast(str, MARK_SENTENCES_END, i, lastQuote)
                                if (lastEnd > 0) insN.add(lastEnd) else insN.add(lastQuote)
                            }
                        }
                        waitClose = true
                        mod[size] = 1
                        if (size > 0) {
                            mod[size - 1] = -1
                            if (size > 1) {
                                mod[size - 2] = 1
                            }
                        }
                    } else if (waitClose) {
                        run {
                            waitClose = false
                            insN.add(i)
                        }
                    }
                }
            }
        }
        val size = arrayQuote.size


        //标记循环状态，此位置前的引号是否已经配对
        var opend = false
        if (size > 0) {
            //第1次遍历array_quote，令其元素的值不为0
            for (i in 0 until size) {
                if (mod[i] > 0) {
                    opend = true
                } else if (mod[i] < 0) {
                    //连续2个反引号表明存在冲突，强制把前一个设为正引号
                    if (!opend) {
                        if (i > 0) mod[i] = 3
                    }
                    opend = false
                } else {
                    opend = !opend
                    if (opend) mod[i] = 2 else mod[i] = -2
                }
            }
            //        断尾引号的状态修正（不改写引号，方向由 QuoteFix 负责）
            if (opend) {
                if (arrayQuote[size - 1] - string.length > -3) {
                    //if((match(MARK_QUOTATION,string.charAt(string.length()-1)) || match(MARK_QUOTATION,string.charAt(string.length()-2)))){
                    if (size > 1) mod[size - 2] = 4
                    // 0<=i<size,故无需判断size>=1
                    mod[size - 1] = -4
                }
            }


            //第2次循环，mod[i]由负变正时，前1字符如果是句末，需要插入换行
            var loop2Mod1 = -1 //上一个引号跟随内容的状态
            var loop2Mod2: Int //当前引号跟随内容的状态
            var i = 0
            var j = arrayQuote[0] - 1 //当前引号前一字符的序号
            if (j < 0) {
                i = 1
                loop2Mod1 = 0
            }
            while (i < size) {
                j = arrayQuote[i] - 1
                loop2Mod2 = mod[i]
                if (loop2Mod1 < 0 && loop2Mod2 > 0) {
                    if (match(MARK_SENTENCES_END, string[j])) insN.add(j)
                }
                loop2Mod1 = loop2Mod2
                i++
            }
        }

        //第3次循环，匹配并插入换行。
        //"xxxx" xxxx。\n xxx“xxxx”
        //未实现

        // 使用字典验证ins_n , 避免插入不必要的换行。
        // 由于目前没有插入、的列表，无法解决 “xx”、“xx”“xx” 被插入换行的问题
        val insN1 = ArrayList<Int>()
        for (i in insN) {
            if (match("\"'”“", string[i])) {
                val start: Int = seekLast(
                    str,
                    "\"'”“",
                    i - 1,
                    i - WORD_MAX_LENGTH
                )
                if (start > 0) {
                    val word = str.substring(start + 1, i)
                    if (dict.contains(word)) {
                        //System.out.println("使用字典验证 跳过\tins_n=" + i + "  word=" + word);
                        //引号内如果是字典词条，后方不插入换行符（前方不需要优化）
                        continue
                    } else {
                        //System.out.println("使用字典验证 插入\tins_n=" + i + "  word=" + word);
                        if (match("的地得", str[start])) {
                            //xx的“xx”，后方不插入换行符（前方不需要优化）
                            continue
                        }
                    }
                }
            }
            insN1.add(i)
        }
        insN = insN1

//        随机在句末插入换行符
        insN = ArrayList(HashSet(insN))
        insN.sort()
        run {
            var subs: String
            var j = 0
            var progress = 0
            var nextLine = -1
            if (insN.isNotEmpty()) nextLine = insN[j]
            var gain = 3
            var min = 0
            var trigger = 2
            for (i in arrayQuote.indices) {
                val qutoe = arrayQuote[i]
                if (qutoe > 0) {
                    gain = 4
                    min = 2
                    trigger = 4
                } else {
                    gain = 3
                    min = 0
                    trigger = 2
                }

//            把引号前的换行符与内容相间插入
                while (j < insN.size) {

//                如果下一个换行符在当前引号前，那么需要此次处理.如果紧挨当前引号，需要考虑插入引号的情况
                    if (nextLine >= qutoe) break
                    nextLine = insN[j]
                    if (progress < nextLine) {
                        subs = string.substring(progress, nextLine)
                        insN.addAll(forceSplit(subs, progress, min, gain, trigger))
                        progress = nextLine + 1
                    }
                    j++
                }
                if (progress < qutoe) {
                    subs = string.substring(progress, qutoe + 1)
                    insN.addAll(forceSplit(subs, progress, min, gain, trigger))
                    progress = qutoe + 1
                }
            }
            while (j < insN.size) {
                nextLine = insN[j]
                if (progress < nextLine) {
                    subs = string.substring(progress, nextLine)
                    insN.addAll(forceSplit(subs, progress, min, gain, trigger))
                    progress = nextLine + 1
                }
                j++
            }
            if (progress < string.length) {
                subs = string.substring(progress, string.length)
                insN.addAll(forceSplit(subs, progress, min, gain, trigger))
            }
        }

//     根据段落状态计算需要在引号前插入换行的位置（不改写引号，方向由 QuoteFix 负责）
//     insQuote[i] 为 true 表示当前引号前需要插入换行以分隔对话
        val insQuote = BooleanArray(size)
        opend = false
        for (i in 0 until size) {
            if (mod[i] > 0) {
                if (opend) insQuote[i] = true
                opend = true
            } else if (mod[i] < 0) {
                opend = false
            } else {
                opend = !opend
            }
        }
        insN = ArrayList(HashSet(insN))
        insN.sort()

//     完成字符串拼接（从string复制、按需插入换行）
//     insQuote 在引号前插入换行；insN 插入换行。数组的值表示插入换行符的位置
        val buffer = StringBuilder((str.length * 1.15).toInt())
        var j = 0
        var progress = 0
        var nextLine = -1
        if (insN.isNotEmpty()) nextLine = insN[j]
        for (i in arrayQuote.indices) {
            val quote = arrayQuote[i]

//            把引号前的换行符与内容相间插入
            while (j < insN.size) {

//                如果下一个换行符在当前引号前，那么需要此次处理
                if (nextLine >= quote) break
                nextLine = insN[j]
                buffer.append(string, progress, nextLine + 1)
                buffer.append('\n')
                progress = nextLine + 1
                j++
            }
            if (progress < quote) {
                buffer.append(string, progress, quote + 1)
                progress = quote + 1
            }
            if (insQuote[i] && buffer.length > 2 && buffer[buffer.length - 1] != '\n') {
                buffer.insert(buffer.length - 1, "\n")
            }
        }
        while (j < insN.size) {
            nextLine = insN[j]
            if (progress <= nextLine) {
                buffer.append(string, progress, nextLine + 1)
                buffer.append('\n')
                progress = nextLine + 1
            }
            j++
        }
        if (progress < string.length) {
            buffer.append(string, progress, string.length)
        }
        return buffer.toString()
    }

    /**
     * 从字符串提取引号包围,且不止出现一次的内容为字典
     *
     * @param str
     * @return 词条列表
     */
    private fun makeDict(str: String): List<String> {

        // 引号中间不包含任何标点
        val patten = Pattern.compile(
            """
          (?<=["'”“])([^
          \p{P}]{1,$WORD_MAX_LENGTH})(?=["'”“])
          """.trimIndent()
        )
        //Pattern patten = Pattern.compile("(?<=[\"'”“])([^\n\"'”“]{1,16})(?=[\"'”“])");
        val matcher = patten.matcher(str)
        val cache: MutableList<String> = ArrayList()
        val dict: MutableList<String> = ArrayList()
        while (matcher.find()) {
            val word = matcher.group()
            if (cache.contains(word)) {
                if (!dict.contains(word)) dict.add(word)
            } else cache.add(word)
        }
        return dict
    }

    /**
     * 计算匹配到字典的每个字符的位置
     *
     * @param str     待匹配的字符串
     * @param key     字典
     * @param from    从字符串的第几个字符开始匹配
     * @param to      匹配到第几个字符结束
     * @param inOrder 是否按照从前向后的顺序匹配
     * @return 返回距离构成的ArrayList<Int>
     */
    private fun seekIndexes(
        str: String,
        key: String,
        from: Int,
        to: Int,
        inOrder: Boolean
    ): ArrayList<Int> {
        val list = ArrayList<Int>()
        if (str.length - from < 1) return list
        var i = 0
        if (from > 0) i = from
        var t = str.length
        if (to > 0) t = min(t, to)
        var c: Char
        while (i < t) {
            c = if (inOrder) str[i] else str[str.length - i - 1]
            if (key.indexOf(c) != -1) {
                if (list.isNotEmpty() && i - list.last() == 1) {
                    list[list.lastIndex] = i
                } else {
                    list.add(i)
                }
            }
            i++
        }
        return list
    }

    /**
     * 计算字符串最后出现与字典中字符匹配的位置
     *
     * @param str  数据字符串
     * @param key  字典字符串
     * @param from 从哪个字符开始匹配，默认最末位
     * @param to   匹配到哪个字符（不包含此字符）默认0
     * @return 位置（正向计算)
     */
    private fun seekLast(str: String, key: String, from: Int, to: Int): Int {
        if (str.length - from < 1) return -1
        var i = str.lastIndex
        if (from < i && i > 0) i = from
        var t = 0
        if (to > 0) t = to
        var c: Char
        while (i > t) {
            c = str[i]
            if (key.indexOf(c) != -1) {
                return i
            }
            i--
        }
        return -1
    }

    /**
     * 计算字符串与字典中字符的最短距离
     *
     * @param str     数据字符串
     * @param key     字典字符串
     * @param from    从哪个字符开始匹配，默认0
     * @param to      匹配到哪个字符（不包含此字符）默认匹配到最末位
     * @param inOrder 是否从正向开始匹配
     * @return 返回最短距离, 注意不是str的char的下标
     */
    private fun seekIndex(str: String, key: String, from: Int, to: Int, inOrder: Boolean): Int {
        if (str.length - from < 1) return -1
        var i = 0
        if (from > 0) i = from
        var t = str.length
        if (to > 0) t = min(t, to)
        var c: Char
        while (i < t) {
            c = if (inOrder) str[i] else str[str.length - i - 1]
            if (key.indexOf(c) != -1) {
                return i
            }
            i++
        }
        return -1
    }

    /* 搜寻引号并进行分段。处理了一、二、五三类常见情况
    参照百科词条[引号#应用示例](https://baike.baidu.com/item/%E5%BC%95%E5%8F%B7/998963?#5)对引号内容进行矫正并分句。
    一、完整引用说话内容，在反引号内侧有断句标点。例如：
            1) 丫姑折断几枝扔下来，边叫我的小名儿边说：“先喂饱你！”
            2）“哎呀，真是美极了！”皇帝说，“我十分满意！”
            3）“怕什么！海的美就在这里！”我说道。
    二、部分引用，在反引号外侧有断句标点：
            4）适当地改善自己的生活，岂但“你管得着吗”，而且是顺乎天理，合乎人情的。
            5）现代画家徐悲鸿笔下的马，正如有的评论家所说的那样，“形神兼备，充满生机”。
            6）唐朝的张嘉贞说它“制造奇特，人不知其所为”。
    三、一段接着一段地直接引用时，中间段落只在段首用起引号，该段段尾却不用引回号。但是正统文学不在考虑范围内。
    四、引号里面又要用引号时，外面一层用双引号，里面一层用单引号。暂时不需要考虑
    五、反语和强调，周围没有断句符号。
    */

    //  句子结尾的标点。因为引号可能存在误判，不包含引号。
    //
    // 11-14 用户令（长段拆分加强版，当时叫「长句分割」）：「加强版就是遇到分号也分段」。
    // 把 `；;` 并入句末集合：
    //   · 中文里分号常用来并列举证，本身就是一个语义停顿点，切开不影响语义完整；
    //   · 与 UTTS 的 splitSentences 口径（`[。？?！!;；]`）对齐，两端判定一致；
    //   · 出版书里「……第一；……第二；」这种超长并列句，只有按分号才切得动
    //     （否则整段只能靠逗号降级切，会切在半句中间）。
    //
    // 11-14（当时叫「长句分割」的缺口1）：省略号 `…` 从 MID 移到 END。
    // 中文里 `……` 绝大多数是**句子收尾**（"他想了想……"/"然后呢……"），
    // 放在 MID 里被当逗号级——降级切分时才会用到它，正常切分根本不认；
    // 结果是含省略号的句子只能靠后面的逗号断，容易断在半句。
    // ⚠️ 已知取舍：少数情况下 `……` 是句中停顿（"他想了很久……最后还是走了"），
    // 这时会被切成两段。误切一次的代价（多一次停顿）远小于"整段只能靠逗号凑"。
    private const val MARK_SENTENCES_END = "？。！?!~；;…"
    private const val MARK_SENTENCES_END_P = ".？。！?!~…"

    //  句中标点，由于某些网站常把“，”写为"."，故英文句点按照句中标点判断
    private const val MARK_SENTENCES_MID = ".，、,—…"

    //  XXX说：“”的冒号
    private const val MARK_QUOTATION_BEFORE = "，：,:"

    //  引号
    private const val MARK_QUOTATION = "\"“”"
    private const val MARK_QUOTATION_RIGHT = "\"”"
    private val PARAGRAPH_DIAGLOG = "^[\"”“][^\"”“]+[\"”“]$".toRegex()

    //  限制字典的长度
    private const val WORD_MAX_LENGTH = 16

    //  长段拆分：超长段落兜底切分参数（11-14 由「重新分段」改名）
    //  依据主流网文（起点/番茄）实测：段落中位数约 30 字、平均约 42 字，
    //  超过 50 字的仅约 1/4，故目标段长取 50，与原生段落长度对齐
    private const val MAX_PARAGRAPH_LENGTH = 50    // 目标段长（字）
    private const val MIN_MERGE_LENGTH = 15       // 末段短于此值并入前段

    //  12-20：与朗读规则 v1.7.101 的 CROSS_PARA_MAX=20 对齐。单段内闭合的引号被长段拆分后
    //  会变成新的跨段对话（首段 “、末段 ”）；若拆出的段数超过上限，朗读规则无法展开、
    //  续段会被当旁白。故超过此段数时该行整行不拆。
    private const val SPLIT_CROSS_PARA_MAX = 20

    //  严格上限：切完（只认句末标点）后单段仍超过此值，才降级兜底。
    //
    //  为什么需要它（11-29 用户令「它的严格版分段咱们也可以吸纳」）：
    //  11-14 定稿的「无差别切分」只认句末标点，遇到**整段没有句末标点**的文本
    //  （大段逗号连缀、整段无标点、或句末点全挤在段尾）就一刀都切不动，
    //  实测 300 字无标点段仍是一整段 300 字，单次合成过长。
    //
    //  为什么是 80 而不是 50：正常网文一段切完最长约 24~63 字，根本触不到 80。
    //  取 80 保证**正常文本的切分结果逐段完全不变**（11-29 用 6 类真实文本
    //  模拟验证：典型网文段 125 字 → 前后都是 7 段 [15,18,17,24,18,16,17] 一致），
    //  只有真正异常的段落才会走到降级，把伤害面压到最小。
    private const val HARD_MAX_LENGTH = 80        // 超过则降级到逗号/硬切

    //  其后的引号按反引号处理（用于判定只有一个引号时的引号方向）
    private const val MARK_QUOTE_AFTER_CLOSE = "。？！~…,，、;；:："

    //  收引号（收尾符）。长段拆分的切点遇到它要顺延到它之后——见 addCut。
    //
    //  11-19 实测（五本书逐段跑切分、统计切出来的每一段首字）：
    //    · 包住句末标点再切割的，只有 `”` `"` 两种，`’` `』` `」` `）》】〉]` 全漏；
    //    · 真正以收尾符开头的段只剩两类：`’`（呼啸山庄 26 例、我的前半生 1 例）
    //      和 `）`（2 例，与前者同源，段评 `）<img …` 被切在括号后面）。
    //  所以这里按「所有收尾符」一次收齐，不只补用户报的那一个。
    //  不进这个集合的两个不是收尾符，各自有正常来源、不能顺延：
    //    · `“`（起引号）——整段引语本来就以它开头，实测 122 例，顺延会把它吞进上一段；
    //    · `—`（破折号）——对话被打断的停顿，实测 7 例，收尾符集合里本来就没有它。
    private const val QUOTE_CLOSERS = "”’」』）》】〉]"

    //  12-20：段评标签的 style 判据（见 splitTrailingTags / isReviewTag）。
    //  书源注入的段评是固定格式的 `<img …>`，style 为 text 或 TEXT（JSON 内
    //  可能是转义引号，调用前已归一）。段评标签不受 512 字长度上限约束。
    //
    //  ⚠️ 两处边界不能省（12-20 复核 rev7 指出，已用 10 组样本验过）：
    //    · `(?<![A-Za-z0-9_-])` 排除 `data-style=`（属性名后缀不算）；
    //    · `(?![A-Za-z0-9_-])` 排除 `style="text-align:center"` /
    //      `style="text-shadow:0"` / `style="textual"` —— CSS 的 text-* 属性
    //      和「text 开头的更长词」都不是段评标记。没有这两条边界，普通长图
    //      会被误判成段评、骗过 512 上限整块剥走。
    //    引号覆盖全/半角与单引号：JSON 内两种都可能出现。
    //  12-20 定稿：`TEXT`/`FULL` 都收——`FULL` 是神评与七猫章评的 style 值
    //  （第 2 轮只认 TEXT，神评 `{"style":"full"}` 整类被漏，用户实报同款 bug 复发）。
    //  当前主判据已是「src 内嵌 JSON」，这条只兜旧式 `<img … style="TEXT">` 写法。
    private val REVIEW_TAG_STYLE = Regex(
        "(?<![A-Za-z0-9_-])style[\"']?\\s*[:=]\\s*[\"']?(?:TEXT|FULL)[\"']?(?![A-Za-z0-9_-])",
        RegexOption.IGNORE_CASE
    )

    //  评论标签必须真的带 src 属性（复核 rev7：原 contains("src=") 漏掉
    //  `src = "…"` 这种等号带空格的合法写法；也不认 `data-src=`）。
    //
    //  12-20 定稿：这里改成**连值一起取出**（`src\s*=\s*(['"])[^'"]*\1`），
    //  因为主判据要看「src 的值里有没有内嵌 JSON」——见 isReviewTag。
    //  值里若含转义引号，调用方已先做 `\"` → `"` 归一，故 `[^'"]*` 足够。
    private val REVIEW_TAG_SRC =
        Regex("(?<![A-Za-z0-9_-])src\\s*=\\s*(['\"])[^'\"]*\\1", RegexOption.IGNORE_CASE)

    //  主判据：`src=` 之后的短窗口内出现**属性级 JSON 键**（书源注入评论气泡的共同特征）。
    //  真实形态：`src="http://,{"style":"text",…}"`、`src="idata:x.jpg,{"click":…}"`，
    //  书源生成的 key 顺序不固定（style 在前 / click 在前），转义引号 `\"` 也出现过。
    //
    //  ⚠️ 12-20 复核 rev9 指出原写法 `,\s*\{` 太宽：普通 URL 带 `,{` 就会中
    //  （`http://x.com/a?id=1,{json}`）。改为要求 `,{` 后紧跟上面这几个键名之一，
    //  普通 URL 的 JSON 一般不以这些词开头，实测 18 项样本零误判。
    private val REVIEW_TAG_SRC_INLINE_JSON = Regex(
        "\\s*,\\s*\\{\\s*\\\\*[\"'](?:style|click|js|type|width)\\\\*[\"']\\s*:",
        RegexOption.IGNORE_CASE
    )

    //  窗口长度：`src=` 到内嵌 JSON 之间只可能是 idata 文件名或短 URL，
    //  160 字足够覆盖真实样本，又不会把行内很远的 `,{` 误当成 src 的 JSON 参数。
    private const val REVIEW_TAG_JSON_WINDOW = 160

    //  兜底判据要同时出现 click/js：评论标签必然可点击（或带脚本），
    //  光有 `style="TEXT/FULL"` 是合法 CSS 值，不足以判定（rev9 反例）。
    private val REVIEW_TAG_CLICK = Regex(
        "(?<![A-Za-z0-9_-])(?:click|js)\\s*[:=]",
        RegexOption.IGNORE_CASE
    )

    //  ===== 段首禁排符号（11-29 用户令「行首的符号也不能分段」）=====
    //
    //  规则：**切点之后若紧跟这些符号，切点必须顺延到它们全部过去为止**，
    //  让这些符号留在上一段末尾。任何标点都不该出现在段首。
    //
    //  为什么不能只用 QUOTE_CLOSERS：它只收「收尾符」，漏掉三类实测会出现在段首的：
    //    · 破折号 `—`——"你——" "我知道" 被拆开就读不通（11-29 推翻 11-19
    //      「打断裂例属正常」的旧判定：它本就该和前面的话连在一起）
    //    · 省略号 `…` `‥` `﹏`——"他想了很久……" 断开语气就断了
    //    · 逗号类 `，、：；·`——第 2/3 级兜底补切点时可能误切在它们前面
    //
    //  **故意不收**起引号/起括号（`“ ‘ 「 『 （ 《 【 〈 [ { 〔`）：
    //  整段引语、整段括号本来就可以以它们开头，实测四本书 122+ 例，
    //  收进来会把正常分段吞进上一段（11-19 已确认，本次维持）。
    private const val LINE_START_FORBIDDEN =
        "”’」』）》】〉]}〕" +      // 收引号 / 收括号
        "…‥﹏" +                  // 省略号类
        "—－–―" +                 // 破折号类（对话被打断的停顿，必须连前文）
        "？。！?!~～" +             // 句末标点
        "；;，、：:·.,"             // 分号 / 逗号类 / 间隔号

    private fun match(rule: String, chr: Char): Boolean {
        return rule.indexOf(chr) != -1
    }
}
