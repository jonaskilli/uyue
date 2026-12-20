package io.legado.app.help.book

import io.legado.app.constant.AppLog
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * 双引号修复
 *
 * 与「重新分段」同级的按书开关（菜单中位于其上方），开启后在重新分段之前执行，
 * 用于修复正文中错乱/缺失的双引号：」/「 归一、半角转全角、
 * 奇数个引号配对、补左/右引号等（**不做**双引号改单引号的语义判断）。
 *
 * 规则共 [RULES_SIZE] 条，来自用户提供的替换净化规则组「双引号修复」：原始 18 条中删掉
 * 2 条语义改单引号、1 条去嵌套、1 条「双引号修复11」、2 条跨行补左（改为下方
 * [applyOrphanCloseLeft] 安全步骤）。**必须严格按顺序逐条执行**。
 *
 * ⚠️ 2026-12-20 口径（用户定，默认可放心开启）：
 *  · **只做引号形态修复**——方向、配平、缺失补全、半角转全角、收引号位置（段评标签之前）。
 *    **不做语义判断**：不再把双引号改成单引号（原 3a/3b「去无用双引号」已删），
 *    改单引号由替换净化规则（A2/B 两版）决定。
 *  · **嵌套双引号不猜**：`双引号修正` 跳过「行内前两个引号都是 `“`」的行；
 *    `双引号修正2` 只处理偶数个引号的行，且跳过「后两个引号都是 `”`」的行。
 *    连续重复引号（`““`/`””`）也不折叠——它同样可能是合法的相邻嵌套（如 `““你好””` /
 *    `他说“不行。”` 的外层收口紧贴内层收口），无法可靠区分。删掉「双引号修复11」与
 *    「去双引号内双引号」后，单行/跨行的合法嵌套双引号一律原样保留。
 *  · 补缺失的**左引号**改由带真实嵌套深度判断的 [applyOrphanCloseLeft] 处理：
 *    行首仍处在外层引号内（跨段/跨行对话的续段）不补；只在行首深度 0、本行第一个引号
 *    是 `”` 的孤立收引号行补，且 `“` 放在行首缩进之后，不把缩进吞进引号里。
 *  · 补缺失的**右引号**仍由「补右双引号」处理，它是「漏右引号 + 长段拆分」能正常收口的前提。
 *
 * 12-08 用户令「都转吧」：在各条规则之前加了**第 0 步** [asciiQuotesToChinese]——
 * 把正文里的半角 `"` 按上下文推成全角 `“”`（半角不分左右，正则做不到，必须在代码里
 * 维护引号深度；并且要跳过 `<…>` 标签内部，否则段评/插图标签会被改坏）。
 * 因此这一步**不在**替换净化规则组里，也就没有"两处同口径"问题。
 *
 * 语义与「阅读→替换净化」引擎完全一致：java.util.regex.Pattern 编译，
 * Matcher.replaceAll 应用（替换串中 $1 为分组引用，$ 需转义为 \$）。
 */
object QuoteFix {

    private const val RULES_SIZE = 12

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
         * 仅当「这一行」满足条件时才应用该规则；null = 全文照常替换。
         * 用来保护多对引号/嵌套双引号：看不到整行有几对引号时，不替作者猜方向。
         */
        val lineFilter: ((String) -> Boolean)? = null
    )

    private val rules: List<FixRule> by lazy {
        buildList {
            // 0. HTML 实体归一：&quot; 视为左引号（原 reSegment 入口逻辑迁入）
            add(plain("&quot;", "“"))
            // 1. 」 归一为反引号
            add(plain("」", "”"))
            // 2. 「 归一为起引号
            add(plain("「", "“"))
            // 3. 去无用双引号（原本的 3a/3b 两条）已于 2026-12-20 移除。
            //
            // 为什么移除：它实际是「把不像人物当场说的话的短引号改成单引号」，
            // 属于**语义判断**，不是排版修复，而且判据比用户自己那套替换规则
            // （A2 严格版 / B 宽松版：看句末有没有标点、冒号保护、段中插话）粗得多——
            // 只要「汉字 + 1~15 字引号 + 汉字」就改，会把 `他说：“你好”就走了。`
            // 这类真台词也改成单引号，而单引号在朗读侧不算对话 ⇒ 用旁白音念台词。
            //
            // 两套同时开时，这条会在「替换净化」之前先动手，把用户细判据的结果覆盖掉。
            // 现口径：**引号形态（方向/配平/补全/半角转全角）由本开关负责；
            // 要不要把双引号改成单引号，完全交给替换净化规则**，单一来源。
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
                    "\$1\$2“\$3”\$4",
                    // 行内前两个引号都是 “ ⇒ 疑似嵌套（或缺失收口），不猜方向、不动
                    lineFilter = { line -> !line.filter { it == '“' || it == '”' }.startsWith("““") }
                )
            )
            // 10. 双引号修正2（行尾止）
            add(
                FixRule(
                    "双引号修正2",
                    Pattern.compile("([^\\n“”]*)[“”]([^\\n“”]*)[“”]([^\\n“”]*)(\\n|\$)"),
                    "\$1“\$2”\$3\$4",
                    // 只处理偶数个引号的行（行尾是未闭合的起引号，如 `…他说：“D`，最后两个引号
                    // 不是一对，修正会把「收+起」对调）；且后两个引号都是 ” 时不猜方向、不动
                    lineFilter = { line ->
                        val qs = line.filter { it == '“' || it == '”' }
                        qs.length % 2 == 0 && !qs.endsWith("””")
                    }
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
            // （原「双引号修复11」「去连续重复引号」「去双引号内双引号」已移除：
            //   连续重复的 `““`/`””` 同样可能是合法相邻嵌套（外内两层紧贴），
            //   无法用正则区分「多余引号」与「嵌套」，宁可不修也不改坏。
            //   原「补左双引号」「修复12」在跨行嵌套时会给续行误补 `“`，
            //   现由带嵌套深度判断的 [applyOrphanCloseLeft] 替代。）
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
     * 把 HTML 实体 `&quot;` 归一成全角左引号。
     *
     * 必须先于 [asciiQuotesToChinese]：实体是 6 个字符、归一后是 1 个字符，
     * 先做实体再逐字符扫半角引号，位置才不会错。
     */
    private fun normalizeQuotEntities(content: String): String {
        if (!content.contains("&quot;")) return content
        val sb = StringBuilder(content.length)
        var i = 0
        while (i < content.length) {
            if (content.startsWith("&quot;", i)) {
                sb.append('\u201C')   // “
                i += 6
            } else {
                sb.append(content[i])
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 执行双引号修复。按 [rules] 顺序逐条替换，与替换净化引擎语义一致。
     * 单条规则出错只记录日志并跳过，不影响其他规则和后续重新分段。
     */
    fun fix(content: String): String {
        // 第 0 步（12-08 用户令「都转吧」）：半角双引号 → 中文全角。
        // 必须在各条规则之前：那些规则全部以全角 `“”` 为前提，先归一化才能吃到后续修复。
        //
        // 2026-12-20：原 3a/3b「去无用双引号」已移除 ⇒ 不必再维护「哪些字符是半角转来的」
        // 标记数组，本方法只剩「实体归一 + 半角转全角 + 逐条形态规则」。
        val entityNormalized = normalizeQuotEntities(content)
        var result = asciiQuotesToChinese(entityNormalized)
        for (rule in rules) {
            if (result.isEmpty()) break
            try {
                val filter = rule.lineFilter
                result = if (filter == null) {
                    rule.pattern.matcher(result).replaceAll(rule.replacement)
                } else {
                    applyLineFiltered(rule, result, filter)
                }
            } catch (e: Exception) {
                AppLog.put("双引号修复: 规则 ${rule.name}执行出错\n$result", e)
            }
        }
        if (result.isNotEmpty()) result = applyOrphanCloseLeft(result)
        return result
    }

    /**
     * 给「行首深度 0、本行没有 `“` 却有 `”`」的孤立收引号行，在缩进后补一个 `“`。
     *
     * 这是原「补左双引号」「修复12」的安全替代：原规则只看「前一行出现过 `”`、下一行有 `”`」
     * 就补，跨行嵌套双引号（`“他说：“你好”\n我走了。”`）会把外层台词的续行误补成新台词。
     * 现在按真实嵌套深度判断：
     *  · 行首已经在外层引号内（depth > 0，含 Style A 跨段对话的收口段）⇒ 绝不补；
     *  · 只有行首 depth == 0、且本行没有 `“`、出现 `”` 的行 ⇒ 才在行首缩进后补 `“`。
     * 用逐行扫描而非 split，保留原换行/空行。
     */
    private fun applyOrphanCloseLeft(text: String): String {
        val sb = StringBuilder(text.length + 8)
        var start = 0
        var depth = 0
        while (true) {
            val nl = text.indexOf('\n', start)
            val end = if (nl < 0) text.length else nl
            val line = text.substring(start, end)
            val lineStartDepth = depth
            for (c in line) {
                if (c == '“') depth++
                else if (c == '”' && depth > 0) depth--
            }
            var outLine = line
            if (lineStartDepth == 0) {
                var firstQuote = '\u0000'
                for (c in line) {
                    if (c == '“' || c == '”') {
                        firstQuote = c
                        break
                    }
                }
                if (firstQuote == '”') {
                    var q = 0
                    while (q < line.length) {
                        val c = line[q]
                        if (c == ' ' || c == '\t' || c == '\u3000') q++ else break
                    }
                    if (q < line.length) {
                        outLine = line.substring(0, q) + "“" + line.substring(q)
                    }
                }
            }
            sb.append(outLine)
            if (nl < 0) break
            sb.append('\n')
            start = nl + 1
        }
        return sb.toString()
    }

    /**
     * 按行应用带过滤条件的规则：只有 [filter] 返回 true 的行才跑 [rule] 的正则替换，
     * 其余行原样保留（包括换行符）。用逐行扫描而不是 split，避免尾换行/空行被吃掉。
     */
    private fun applyLineFiltered(rule: FixRule, text: String, filter: (String) -> Boolean): String {
        val sb = StringBuilder(text.length)
        var start = 0
        while (true) {
            val nl = text.indexOf('\n', start)
            val end = if (nl < 0) text.length else nl
            val line = text.substring(start, end)
            if (line.isNotEmpty() && filter(line)) {
                sb.append(rule.pattern.matcher(line).replaceAll(rule.replacement))
            } else {
                sb.append(line)
            }
            if (nl < 0) break
            sb.append('\n')
            start = nl + 1
        }
        return sb.toString()
    }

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
     *      "行尾孤立收引号"，紧接着被「补左」（现为 applyOrphanCloseLeft）在下一段行首又补一个 `“`，
     *      越修越乱（12-08 自检实报：`　　“他说：` + 换行 → `“　　”他说：`）。
     *    - 上一段**已闭合** ⇒ 按深度判定，否则英文 `"Hi," he said.` 换行后
     *      的下一句会被误判（12-08 自检实报）。
     *  · 前一个字符是**数字**的 `"` 保持原样（英寸号 `6"`）。
     *  · 跳过：`<…>` 标签内部、`<!-- -->` 注释、`<usehtml>…</usehtml>` 原样块。
     *
     * 只做「方向判定 + 字符替换」，不负责配对修复——没闭合的留给后面各条规则
     * （它们本来就是修"错乱/缺失引号"的），口径与替换净化规则组一致。
     *
     * ⚠️ 12-08 用户选择「英文原版书也照转」，故这里**不做"纯英文跳过"**。
     * ⚠️ 已知局限：第 13 条「补右双引号」会给"上段故意不收的跨段对话"
     *    补一个收引号（`　　“他说：` → `　　“他说：”`）。这是那套规则组的既有行为，
     *    **不是**本步引入的，12-08 对旧版本实测同样如此。
     */
    private fun asciiQuotesToChinese(content: String): String {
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
                atLineStart = true
                prevLineClosed = depth <= 0
                continue
            }
            if (c != '"' || skip[i]) {
                // 全角引号参与深度记账，半角与全角混排时才不会错位
                if (c == '“') depth = 1 else if (c == '”') depth = 0
                sb.append(c)
                if (!c.isWhitespace()) atLineStart = false
                continue
            }
            // 英寸号：数字后面的 `"` 原样保留
            if (i > 0 && content[i - 1].isDigit()) {
                sb.append(c)
                atLineStart = false
                continue
            }
            // 段首 + 上一段未闭合 ⇒ 跨段对话（中文排版里长对话每段重新起引号、上段故意不收），
            // 本段直接判起引号。**不要**去动上一段的引号：那会把上段改成"行尾孤立收引号"，
            // 紧接着被「补左」（现为 applyOrphanCloseLeft）在下一段行首再补一个 `“`，越修越乱
            // （12-08 自检实报：`　　“他说：` + 换行 → `“　　”他说：`）。
            val isStart = if (atLineStart && !prevLineClosed) {
                true
            } else {
                atLineStart || depth <= 0
            }
            sb.append(if (isStart) '“' else '”')
            depth = if (isStart) 1 else 0
            atLineStart = false
        }
        return sb.toString()
    }

}
