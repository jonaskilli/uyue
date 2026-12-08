package io.legado.app.help.book

import io.legado.app.constant.AppLog
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * 双引号修复
 *
 * 与「重新分段」同级的按书开关（菜单中位于其上方），开启后在重新分段之前执行，
 * 用于修复正文中错乱/缺失的双引号：」/「 归一、去无用引号、
 * 奇数个引号配对、补左/右引号等。
 *
 * 规则共 [RULES_SIZE] 条，来自用户提供的替换净化规则组「双引号修复」，
 * **必须严格按顺序逐条执行**（前面的规则会改变后面规则的匹配前提）。
 *
 * 12-08 用户令「都转吧」：在 18 条规则之前加了**第 0 步** [asciiQuotesToChinese]——
 * 把正文里的半角 `"` 按上下文推成全角 `“”`（半角不分左右，正则做不到，必须在代码里
 * 维护引号深度；并且要跳过 `<…>` 标签内部，否则段评/插图标签会被改坏）。
 * 因此这一步**不在**替换净化规则组里，也就没有"两处同口径"问题：规则组只管那 18 条。
 *
 * 语义与「阅读→替换净化」引擎完全一致：java.util.regex.Pattern 编译，
 * Matcher.replaceAll 应用（替换串中 $1 为分组引用，$ 需转义为 \$）。
 */
object QuoteFix {

    private const val RULES_SIZE = 18

    /** 标题专用：中文全角双引号一律去掉，不参与正文引号配对规则。 */
    private val titleQuotePattern = Pattern.compile("[“”]")

    /**
     * 去掉标题里的中文全角双引号。
     *
     * 章节标题里的引号不参与对话编号：朗读剧本按 data.json 首行标题定位章节并给
     * 角色缓存命名，若标题带引号，阅读端 attachAnnotations 逐行数 `“` 时会把标题
     * 那个也算进去，导致正文姓名整体错位一位。故标题在「显示 / 进缓存名 / 进
     * data.json 首行」三处统一走这个口径。
     */
    fun fixTitle(title: String): String =
        titleQuotePattern.matcher(title).replaceAll("")

    private class FixRule(
        val name: String,
        val pattern: Pattern,
        val replacement: String,
        /**
         * 命中区间里只要有一个字符是**第 0 步由半角 `"` 转来的全角引号**，就整处保留不动。
         *
         * 仅用于「去无用双引号」这类**会改写引号字符本身**的规则：英文原版书的 `"love"`、
         * 中文里误用半角的 `"一句"` 是作者的强调/术语，不是排版错误，不该被改成单引号
         * （12-08 自检实报 `正文"一句"话。` → `正文‘一句’话。`，用户选 A：保留双引号）。
         *
         * 为什么按整个命中区间判、而不是按分组号：这两条规则的正则里引号是**字面量**，
         * 不是捕获组；改成分组就和替换净化规则组的口径不一致了（用户要求两处同源）。
         */
        val skipIfConverted: Boolean = false
    ) {
        fun withSkipConverted() = FixRule(name, pattern, replacement, true)
    }

    /** 把一条规则登记为"命中区间含第 0 步转来的引号就整处跳过"。 */
    private fun MutableList<FixRule>.addSkippingConverted(rule: FixRule) {
        add(rule.withSkipConverted())
    }

    private val rules: List<FixRule> by lazy {
        buildList {
            // 0. HTML 实体归一：&quot; 视为左引号（原 reSegment 入口逻辑迁入）
            add(plain("&quot;", "“"))
            // 1. 」 归一为反引号
            add(plain("」", "”"))
            // 2. 「 归一为起引号
            add(plain("「", "“"))
            // 3a. 去无用双引号（左侧锚点）：左侧为汉字或空白，引号内为汉字/数字/字母（1-15 字）
            addSkippingConverted(
                FixRule(
                    "去无用双引号(左)",
                    Pattern.compile("([\\u4e00-\\u9fa5\\s])“([\\u4e00-\\u9fa5a-zA-Z0-9]{1,15})”"),
                    "\$1‘\$2’"
                )
            )
            // 3b. 去无用双引号（右侧锚点）：右侧必须为汉字，引号内为汉字/数字/字母（1-15 字）
            addSkippingConverted(
                FixRule(
                    "去无用双引号(右)",
                    Pattern.compile("“([\\u4e00-\\u9fa5a-zA-Z0-9]{1,15})”([\\u4e00-\\u9fa5])"),
                    "‘\$1’\$2"
                )
            )
            // 5. 3个双引号修改1（4引号行多一个起引号）
            add(
                FixRule(
                    "3个双引号修改1",
                    Pattern.compile("(\\n|^)([^“”\\n]*“[^“”\\n]*”[^“”\\n]*“[^“”\\n]*”[^“”\\n]*)“([^“”\\n]*)(\\n|\$)"),
                    "\$1\$2‘‘\$3\$4"
                )
            )
            // 6. 3个双引号修改2（2引号行多一个起引号）
            add(
                FixRule(
                    "3个双引号修改2",
                    Pattern.compile("(\\n|^)([^“”\\n]*“[^“”\\n]*”[^“”\\n]*)“([^“”\\n]*)(\\n|\$)"),
                    "\$1\$2‘‘\$3\$4"
                )
            )
            // 7. 3个双引号修改3（4引号行多一个反引号）
            add(
                FixRule(
                    "3个双引号修改3",
                    Pattern.compile("(\\n|^)([^“”\\n]*)”([^“”\\n]*“[^“”\\n]*”[^“”\\n]*”[^“”\\n]*”[^“”\\n]*)(\\n|\$)"),
                    "\$1\$2’’\$3\$4"
                )
            )
            // 8. 3个双引号修改4（2引号行多一个反引号）
            add(
                FixRule(
                    "3个双引号修改4",
                    Pattern.compile("(\\n|^)([^“”\\n]*)”([^“”\\n]*“[^“”\\n]*”[^“”\\n]*)(\\n|\$)"),
                    "\$1\$2’’\$3\$4"
                )
            )
            // 9. 双引号修正（行首起）
            add(
                FixRule(
                    "双引号修正",
                    Pattern.compile("(\\n|^)([^\\n“”]*)[“”]([^\\n“”]*)[“”]([^\\n“”]*)"),
                    "\$1\$2“\$3”\$4"
                )
            )
            // 10. 双引号修正2（行尾止）
            add(
                FixRule(
                    "双引号修正2",
                    Pattern.compile("([^\\n“”]*)[“”]([^\\n“”]*)[“”]([^\\n“”]*)(\\n|\$)"),
                    "\$1“\$2”\$3\$4"
                )
            )
            // 11. 双引号恢复1：临时标记 ‘‘ 还原为起引号
            add(plain("‘‘", "“"))
            // 12. 双引号恢复2：临时标记 ’’ 还原为反引号
            add(plain("’’", "”"))
            // 13. 补右双引号（12-08：补在**行尾标签之前**）
            //
            // 番茄这类书源的正文行常写成「台词 + 段评 `<img …>` 标签」，而收引号
            // 缺失：旧写法把 `”` 补在**行尾**，于是补到了标签之后
            // （`…私事。<img …>”`），标签就不再位于行尾 —— 长段拆分的
            // splitTrailingTags() 只认「行尾是 `>`」摘标签，于是摘不下来，
            // 标签被当正文、超 80 字硬切劈成两半，阅读页显示乱码、朗读还会念出来
            // （12-08 用户实报，详见 ContentHelp.splitTrailingTags 注释）。
            //
            // 收引号语义上属于**台词**，应当落在标签之前（`…私事。”<img …>`）：
            // 标签仍在行尾、照样能摘下来挂回句末，阅读页显示成 `。”🖼`
            // 而不是 `。🖼”`。
            //
            // 与旧写法只差两点：行尾的标签块（可多个、可夹水平空白）单独成组
            // 原样保留；`”` 插在该组**之前**。行尾没有标签时 `$2` 匹配空串，
            // 行为与旧写法完全一致。
            //
            // ⚠️ 替换净化规则组里的同名规则若仍在使用，要同步成这版正则
            //    （两处必须同口径，用户 11-12 的要求）。
            add(
                FixRule(
                    "补右双引号",
                    Pattern.compile("(“[^“”\\n]*?)((?:[ \\t\\u3000]*<[^>]*>[ \\t\\u3000]*)+)?(\\n[^“”]*“|\\n[^“”]*\$|\$)"),
                    "\$1”\$2\$3"
                )
            )
            // 14. 补左双引号
            add(
                FixRule(
                    "补左双引号",
                    Pattern.compile("(^|”[^“”]*\\n|^[^“”]*\\n)([^“”\\n]*”)"),
                    "\$1“\$2"
                )
            )
            // 15. 双引号修复11：去掉引号内多余的引号
            add(
                FixRule(
                    "双引号修复11",
                    Pattern.compile("(“[^\\n“”]*)[“”]([^\\n“”]*”)"),
                    "\$1\$2"
                )
            )
            // 16. 修复12：跨行补左引号
            add(
                FixRule(
                    "修复12",
                    Pattern.compile("(^|”)([^\\n“”]*\\n)([^\\n“”]*”)"),
                    "\$1\$2“\$3"
                )
            )
            // 17. 去双引号内双引号：匹配「“A“B”C”」嵌套，删掉内层引号
            add(
                FixRule(
                    "去双引号内双引号",
                    Pattern.compile("(“[^“”\\n]*)“([^“”\\n]*)”([^“”\\n]*”)"),
                    "\$1\$2\$3"
                )
            )
        }.also {
            check(it.size == RULES_SIZE) { "双引号修复规则数量应为 $RULES_SIZE，实际 ${it.size}" }
        }
    }

    /** 非正则规则：字面匹配、字面替换 */
    private fun plain(pattern: String, replacement: String) = FixRule(
        pattern,
        Pattern.compile(Pattern.quote(pattern)),
        Matcher.quoteReplacement(replacement)
    )

    /**
     * 执行双引号修复。按 [rules] 顺序逐条替换，与替换净化引擎语义一致。
     * 单条规则出错只记录日志并跳过，不影响其他规则和后续重新分段。
     */
    /**
     * 把 HTML 实体 `&quot;` 归一成全角左引号，并**同步产出标记数组**
     * （true = 该字符来自实体的半角双引号，3a/3b 必须跳过）。
     *
     * 与 [asciiQuotesToChinese] 分开写是为了让调用点顺序清晰：
     * 先做实体（会改长度），再做半角 `"`（等长），标记数组才不会错位。
     *
     * @return 归一串与标记数组；正文里没有 `&quot;` 时返回 null（调用点直接跳过合并）。
     */
    private fun normalizeQuotEntities(content: String): Pair<String, BooleanArray?> {
        if (!content.contains("&quot;")) return content to null
        val sb = StringBuilder(content.length)
        val flags = ArrayList<Boolean>(content.length)
        var i = 0
        while (i < content.length) {
            if (content.startsWith("&quot;", i)) {
                sb.append('\u201C')   // “
                flags.add(true)
                i += 6
            } else {
                sb.append(content[i])
                flags.add(false)
                i++
            }
        }
        return sb.toString() to flags.toBooleanArray()
    }

    fun fix(content: String): String {
        // 第 0 步（12-08 用户令「都转吧」）：半角双引号 → 中文全角。
        // 必须在 18 条规则之前：那些规则全部以全角 `“”` 为前提，先归一化才能吃到后续修复。
        //
        // converted[i] 标记"正文第 i 个字符原本是半角 `"`、被第 0 步转成了全角"。
        // 第 3a/3b 条（去无用双引号：把短引号词改成单引号 `‘’`）**跳过**这些位置：
        // 英文原版书里的 `"love"`、中文里误用半角的 `"一句"` 是作者的强调/术语，
        // 不是排版错误，不该被"修正排版"的规则改成单引号（12-08 自检实报：
        // `正文"一句"话。` 被改成 `正文‘一句’话。`）。用户 12-08 选 A 方案：保留双引号。
        // ===== 12-09 复核修（A 方案在含 &quot; / 「 的书里失效）=====
        // 标记数组是按**字符下标**对齐的，一旦某条规则改变了长度就必须整片作废
        // （见下面 result.length != prevLen 的检查）。而第 0 条规则 `&quot;`(6 字) → `“`(1 字)
        // 正好改长度 ⇒ 只要书里出现一个 `&quot;`，标记当场清空，
        // 3a/3b（把短引号词改成单引号 `‘’`）就再也不会跳过作者原本用半角/实体写的引号，
        // 用户 12-08 选的 A 方案（保留双引号）在这类书上等于没生效。
        //
        // 修法：把 `&quot;` 归一提前到第 0 步**与标记一起**做，后面的规则就不再改长度，
        // 标记能活着走到 3a/3b。（第 0 条规则保留原样：此时它已匹配不到东西，纯兜底。）
        val (entityNormalized, entityFlags) = normalizeQuotEntities(content)
        val converted = BooleanArray(entityNormalized.length)
        var result = asciiQuotesToChinese(entityNormalized, converted)
        if (entityFlags != null) {
            for (i in converted.indices) if (entityFlags[i]) converted[i] = true
        }
        var prevLen = result.length
        for (rule in rules) {
            if (result.isEmpty()) break
            try {
                // 前面的规则一旦改变了长度（如 `&quot;` → `“`），converted 的下标就对不上了；
                // 宁可直接失效（退回旧行为：3a/3b 照常生效），也不要按错位下标乱豁免。
                if (result.length != prevLen) {
                    java.util.Arrays.fill(converted, false)
                }
                prevLen = result.length
                val replaced = if (!rule.skipIfConverted) {
                    rule.pattern.matcher(result).replaceAll(rule.replacement)
                } else {
                    applyGuarded(rule, result, converted)
                }
                if (replaced != result) {
                    result = replaced
                    prevLen = result.length
                }
            } catch (e: Exception) {
                AppLog.put("双引号修复: 规则 ${rule.name}执行出错\n$result", e)
            }
        }
        return result
    }

    /**
     * 「去无用双引号」专用替换：逐处匹配，命中区间里只要有一个字符是第 0 步由半角转来的
     * 全角引号（[converted] 为 true），这一处就原样保留；否则按规则改成单引号。
     *
     * 为什么按整个命中区间判：这两条规则的正则里引号是**字面量**（不是捕获组），
     * 改成分组就会和替换净化规则组的口径不一致（用户要求两处同源）。
     * 为什么逐处而不是整条停用：同一章里既有作者原意的强调引号（要保留），
     * 也可能确实有排错的地方（该改）；只在"这个引号来自原书半角"时豁免。
     */
    private fun applyGuarded(rule: FixRule, result: String, converted: BooleanArray): String {
        val matcher = rule.pattern.matcher(result)
        val sb = StringBuffer(result.length)
        while (matcher.find()) {
            var guarded = false
            for (pos in matcher.start() until matcher.end()) {
                if (isConverted(pos, converted)) {
                    guarded = true
                    break
                }
            }
            if (guarded) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group()))
            } else {
                matcher.appendReplacement(sb, rule.replacement)
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun isConverted(pos: Int, converted: BooleanArray): Boolean =
        pos >= 0 && pos < converted.size && converted[pos]

    /**
     * 第 0 步：把半角双引号 `"` 转成中文全角 `“”`。
     *
     * ## 为什么不能做成「替换净化」规则
     * 半角引号**不分左右**，左右只能靠上下文推：正则没有状态（判不了"当前深度 0 还是 1"），
     * 遇到跨段落对话（一段只开不闭）必然错位；更糟的是它会把 `<img src="…">` 里的
     * 半角引号一起改掉，标签立刻失效（12-08 段评乱码就是"标签坏掉"的直接后果）。
     * 所以放在这里逐字符扫，并且**跳过标签内部**。
     *
     * ## 判定规则
     *  · 维护引号深度：深度 0 的 `"` 判起引号，深度 1 判收引号；
     *    全角 `“`/`”` 也参与深度记账，混排时不会错位。
     *  · **段首（`\n` 之后、跳过缩进空白）的 `"`**：
     *    - 上一段引号**没闭合** ⇒ 判起引号（中文排版里长对话每段重新起引号、上段故意不收）。
     *      注意这里只是"本段判起引号"，**不去补收上一段**：补了会把上段变成
     *      "行尾孤立收引号"，紧接着被第 14 条「补左双引号」在下一段行首又补一个 `“`，
     *      越修越乱（12-08 自检实报：`　　“他说：` + 换行 → `“　　”他说：`）。
     *    - 上一段**已闭合** ⇒ 按深度判定，否则英文 `"Hi," he said.` 换行后
     *      的下一句会被误判（12-08 自检实报）。
     *  · 前一个字符是**数字**的 `"` 保持原样（英寸号 `6"`）。
     *  · 跳过：`<…>` 标签内部、`<!-- -->` 注释、`<usehtml>…</usehtml>` 原样块。
     *
     * 只做「方向判定 + 字符替换」，不负责配对修复——没闭合的留给后面 18 条规则
     * （它们本来就是修"错乱/缺失引号"的），口径与替换净化规则组一致。
     *
     * ⚠️ 12-08 用户选择「英文原版书也照转」，故这里**不做"纯英文跳过"**。
     * ⚠️ 已知局限：18 条规则里的第 13 条「补右双引号」会给"上段故意不收的跨段对话"
     *    补一个收引号（`　　“他说：` → `　　“他说：”`）。这是那套规则组的既有行为，
     *    **不是**本步引入的，12-08 对旧版本实测同样如此。
     */
    private fun asciiQuotesToChinese(
        content: String,
        converted: BooleanArray = BooleanArray(0)
    ): String {
        if (!content.contains('"')) return content
        // 先标出不能动的区间
        val skip = BooleanArray(content.length)
        run {
            var i = 0
            while (i < content.length) {
                val lt = content.indexOf('<', i)
                if (lt < 0) break
                // HTML 注释
                if (content.startsWith("<!--", lt)) {
                    val end = content.indexOf("-->", lt + 4)
                    if (end < 0) break
                    for (k in lt..(end + 2)) skip[k] = true
                    i = end + 3
                    continue
                }
                // <usehtml> 原样块（adaptSpecialStyle 下整块交给 HTML 渲染）
                if (content.regionMatches(lt, "<usehtml>", 0, 9, ignoreCase = true)) {
                    val end = content.indexOf("</usehtml>", lt, ignoreCase = true)
                    if (end < 0) break
                    val stop = minOf(end + 9, content.length - 1)
                    for (k in lt..stop) skip[k] = true
                    i = end + 10
                    continue
                }
                val gt = content.indexOf('>', lt + 1)
                if (gt < 0) break
                for (k in lt..gt) skip[k] = true
                i = gt + 1
            }
        }
        val sb = StringBuilder(content.length)
        // 与 sb 逐字符对齐的"原字符下标"表：sb[k] 来自 content[srcPos[k]]；-1 表示补出来的字符。
        // 为什么要这张表：跨段对话会把上一段那个 `“` 就地改成 `”`（长度不变），但补收时
        // 也可能出现长度变化，下标就会漂移，标记数组必须按这张表回填，不能按同下标硬填。
        val srcPos = ArrayList<Int>(content.length)
        var depth = 0
        var atLineStart = true
        // 上一段结束时引号是否已闭合。中文排版里"同一段对话跨多段"是**下一段重新起引号**，
        // 上一段故意不收；而上一段已以收引号结尾时（分段引用），行首 `"` 仍按深度判定，
        // 否则英文 `"Hi," he said.` + 换行后的收引号会被误判成起引号（12-08 自检实报）。
        var prevLineClosed = true
        for (i in content.indices) {
            val c = content[i]
            if (c == '\n') {
                sb.append(c)
                srcPos.add(i)
                atLineStart = true
                prevLineClosed = depth <= 0
                continue
            }
            if (c != '"' || skip[i]) {
                // 全角引号参与深度记账，半角与全角混排时才不会错位
                if (c == '“') depth = 1 else if (c == '”') depth = 0
                sb.append(c)
                srcPos.add(i)
                if (!c.isWhitespace()) atLineStart = false
                continue
            }
            // 英寸号：数字后面的 `"` 原样保留
            if (i > 0 && content[i - 1].isDigit()) {
                sb.append(c)
                srcPos.add(i)
                atLineStart = false
                continue
            }
            // 段首 + 上一段未闭合 ⇒ 跨段对话（中文排版里长对话每段重新起引号、上段故意不收），
            // 本段直接判起引号。**不要**去动上一段的引号：那会把上段改成"行尾孤立收引号"，
            // 紧接着被 18 条里的「补左双引号」在下一段行首再补一个 `“`，越修越乱
            // （12-08 自检实报：`　　“他说：` + 换行 → `“　　”他说：`）。
            val isStart = if (atLineStart && !prevLineClosed) {
                true
            } else {
                atLineStart || depth <= 0
            }
            sb.append(if (isStart) '“' else '”')
            srcPos.add(i)
            depth = if (isStart) 1 else 0
            atLineStart = false
        }
        // 回填"这一步改过哪些原字符"：只认原字符是半角引号、现在变成全角的位置。
        if (converted.isNotEmpty()) {
            for (k in sb.indices) {
                val from = srcPos[k]
                if (from < 0 || from >= content.length || from >= converted.size) continue
                if (content[from] == '"' && (sb[k] == '“' || sb[k] == '”')) {
                    converted[from] = true
                }
            }
        }
        return sb.toString()
    }

}
