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
        val replacement: String
    )

    private val rules: List<FixRule> by lazy {
        buildList {
            // 0. HTML 实体归一：&quot; 视为左引号（原 reSegment 入口逻辑迁入）
            add(plain("&quot;", "“"))
            // 1. 」 归一为反引号
            add(plain("」", "”"))
            // 2. 「 归一为起引号
            add(plain("「", "“"))
            // 3a. 去无用双引号（左侧锚点）：左侧为汉字或空白，引号内为汉字/数字/字母（1-15 字）
            add(
                FixRule(
                    "去无用双引号(左)",
                    Pattern.compile("([\\u4e00-\\u9fa5\\s])“([\\u4e00-\\u9fa5a-zA-Z0-9]{1,15})”"),
                    "\$1‘\$2’"
                )
            )
            // 3b. 去无用双引号（右侧锚点）：右侧必须为汉字，引号内为汉字/数字/字母（1-15 字）
            add(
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
    fun fix(content: String): String {
        // 第 0 步（12-08 用户令「都转吧」）：半角双引号 → 中文全角。
        // 必须在 18 条规则之前：那些规则全部以全角 `“”` 为前提，先归一化才能吃到后续修复。
        var result = asciiQuotesToChinese(content)
        for (rule in rules) {
            if (result.isEmpty()) break
            try {
                val replaced = rule.pattern.matcher(result).replaceAll(rule.replacement)
                if (replaced != result) {
                    result = replaced
                }
            } catch (e: Exception) {
                AppLog.put("双引号修复: 规则 ${rule.name}执行出错\n$result", e)
            }
        }
        return result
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
     *  · **行首（`\n` 之后、跳过缩进空白）的第一个 `"` 一律当起引号**并重设深度 = 1：
     *    中英文里"同一段话跨多段引用"都是每段重新起引号，这条保证跨段对话不错位。
     *  · 前一个字符是**数字**的 `"` 保持原样（英寸号 `6"`）。
     *  · 跳过：`<…>` 标签内部、`<!-- -->` 注释、`<usehtml>…</usehtml>` 原样块。
     *
     * 只做「方向判定 + 字符替换」，不负责配对修复——没闭合的留给后面 18 条规则
     * （它们本来就是修"错乱/缺失引号"的），口径与替换净化规则组一致。
     *
     * ⚠️ 12-08 用户选择「英文原版书也照转」，故这里**不做"纯英文跳过"**。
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
        for (i in content.indices) {
            val c = content[i]
            if (c == '\n') {
                sb.append(c)
                atLineStart = true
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
            if (atLineStart) {
                sb.append('“')
                depth = 1
            } else if (depth <= 0) {
                sb.append('“')
                depth = 1
            } else {
                sb.append('”')
                depth = 0
            }
            atLineStart = false
        }
        return sb.toString()
    }

}
