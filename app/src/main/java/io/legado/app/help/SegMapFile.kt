package io.legado.app.help

import org.json.JSONObject
import java.io.File

/**
 * 分笔旁挂表读取（12-09，U阅「点卡起读」）。
 *
 * ## 它是什么
 *
 * UTTS 合成一个正文段时，朗读规则会把一段拆成 2~3 笔（旁白/不同角色），
 * 全部写进**同一个 wav**。UTTS 在合成成功后把「每笔从第几毫秒开始、每笔文本」
 * 写成 `<缓存文件名>.json` 放到 [DIR]（与日志同根，两端都可见）。
 * 本对象负责在 U阅 侧读它。
 *
 * ## 用途
 *
 * 日志页点第 2 张卡「从这段开始读」→ U阅 定位到该段后，查本表拿到第 2 笔的
 * 起点毫秒 → ExoPlayer `seekTo(ms)` 起播——声音从那一笔开始，不再从段首念。
 *
 * ## 读不到怎么办（全部退回段首，行为与改动前一致）
 *
 * - 没传笔文本（点了段首卡/阅读页长按）→ 不查表，正常从段首读
 * - 表不存在（旧缓存/UTTS 未升级）→ 从段首读
 * - 笔文本在表里匹配不上（改写差异）→ 从段首读
 *
 * 表由 UTTS 写、U阅 只读。
 *
 * ## 失效与覆盖（12-09 复核必修 2 后修正）
 *
 * **旧注释「同缓存一起被水位清理」是假的**：U阅 清缓存只删 `ttsFolderPath`
 * （`Android/data/.../cache/systemTTS`）里的 wav，U阅 侧不碰本目录（U阅 只读）。
 * 12-26 起 UTTS 收到清空握手后，会把 mtime 早于信号时间戳的旧表一并删掉
 * （用户 12-26 定「清音频也清掉」）——所以「清空音频缓存」后点卡起读退回段首
 * 是预期行为，不是 bug。
 * 所以失效靠两条：**写入侧覆盖**（UTTS 每次成功合成该段都会整表重写，**1 笔也写**，
 * 规则变了不再拆多笔时旧的两三笔表就被单笔表覆盖 —— 单笔表在 [findStartMs]
 * 里有 size<2 守卫，不会 seek，等价于「退回段首」）+ 清空握手批量删旧。
 * 剩下的只是**数量**问题：每个多笔段一个 json，随朗读量增长；
 * UTTS 写满 4000 个会自动裁到 3000（最旧先删）。
 */
object SegMapFile {

    /** 与 UTTS SystemTtsService.SEGMAP_DIR 同源（两端唯一共享落点） */
    const val DIR = "/storage/emulated/0/Download/chajian/uyue-utts/segmap"

    /** 一笔的定位信息 */
    data class Seg(
        val index: Int,      // 笔序（0-based）
        val startMs: Int,    // 起点毫秒（第 0 笔恒 0）
        val text: String,    // 该笔文本（UTTS 日志卡正文，改写后形态）
    )

    /**
     * 12-09（复核建议 ⑩）：单槽缓存——同一份表在播放期**不会变**（UTTS 只在合成时写），
     * 而 [read] 被字幕循环每 200ms 调一次、跑在**主线程**。
     *
     * 开销实测量级：`/sdcard` 是 FUSE，单次文件操作 4~7ms；命中多笔段时
     * `readText() + JSON 解析` 约 1~3ms/次 ⇒ 主线程常驻 0.2%~1.5%。
     * 现在只留两次 stat（`lastModified`/`length`，各约百微秒级），
     * 解析结果按「文件名 + mtime + size」命中即复用；文件被重写（mtime/size 变）
     * 会自动失效，不会读到上一轮切分的旧表。
     */
    private data class CacheKey(val name: String, val mtime: Long, val size: Long)

    @Volatile
    private var cachedKey: CacheKey? = null

    @Volatile
    private var cachedSegs: List<Seg> = emptyList()

    /**
     * 读指定缓存段分笔表，返回该段全部笔；读不到/解析失败返回空表。
     */
    fun read(cacheFileName: String): List<Seg> {
        if (cacheFileName.isBlank()) return emptyList()
        return runCatching {
            val f = File(DIR, "$cacheFileName.json")
            if (!f.exists()) return@runCatching emptyList<Seg>()
            val key = CacheKey(cacheFileName, f.lastModified(), f.length())
            cachedKey?.let { if (it == key) return@runCatching cachedSegs }
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("segments") ?: return@runCatching emptyList<Seg>()
            val list = ArrayList<Seg>(arr.length())
            var prevEnd = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val endMs = item.optInt("endMs", -1)
                val text = item.optString("text", "")
                if (endMs < 0) continue
                list.add(Seg(index = i, startMs = prevEnd, text = text))
                prevEnd = endMs
            }
            cachedKey = key
            cachedSegs = list
            list
        }.getOrDefault(emptyList())
    }

    private fun norm(s: String): String = s.replace(Regex("\\s+"), "").trim()

    /**
     * 12-09（复核必修1）：**按笔序**取起点毫秒——权威路径。
     *
     * 为什么需要它：段内两笔文本完全可能相同（朗读规则按发音人/引号切，对话密集的
     * 书里两句「嗯。」很常见），纯文本匹配必然命中第一笔 ⇒ 点第 2 张卡又从段首念，
     * 正是本功能要治的病症。所以 UTTS 在命令文件里带 **penIndex（同段候选卡序 = 笔序）**，
     * 这里按序号直取。
     *
     * 序号仍用文本**校验**：表可能是上一轮切分留下的（缓存键不含切分方案），
     * 序号对得上但文本对不上就说明切分变了 → 退回文本匹配，宁可退回段首也不误跳。
     *
     * @param penIndex 0-based 笔序；-1 = 调用方没给（旧 UTTS）→ 直接走文本匹配
     * @return 起点毫秒；任何不确定都返回 -1（=从段首念）
     */
    fun startMsOfPen(cacheFileName: String, penIndex: Int, segText: String): Int {
        if (cacheFileName.isBlank()) return -1
        val segs = read(cacheFileName)
        if (segs.size < 2) return -1          // 单笔段无意义
        val t = norm(segText)
        if (penIndex in segs.indices) {
            val a = norm(segs[penIndex].text)
            // 文本校验：卡正文空/表内文本空都算"无法校验"→ 放行（序号是权威的）
            //
            // ⚠️ 12-09 复核 r8：原来还放行了 `a.contains(t) || t.contains(a)`。
            // 那是**双向包含**——表若来自上一轮切分（缓存键不含切分方案），
            // 序号 penIndex 上的那一笔可能只是「相邻笔的片段」，包含关系照样成立
            // ⇒ seek 到相邻笔，听感是「少念一句 / 重复一句」。
            // 卡正文就是该笔完整正文（UTTS 写表存的是全量 text，不截断），
            // 因此改成**归一化后完全相等**才认；不相等就落下面的兜底路径，
            // 兜底也认不出就返回 -1（从段首念）——宁可退回段首，也不误跳到别的笔。
            if (t.isEmpty() || a.isEmpty() || a == t) {
                return segs[penIndex].startMs
            }
        }
        return findStartMs(cacheFileName, segText)
    }

    /**
     * 按笔文本找起点毫秒——**兜底路径**（调用方没给笔序 / 序号与文本对不上）。
     *
     * 匹配口径（12-09 复核后收紧）：
     *  - 去空白后**全等**且唯一 → 用它；
     *  - 全等但不唯一（两笔同文本）→ **返回 -1**，不猜。猜错会从错误的那笔起播，
     *    比退回段首更糟（用户听起来是"少念一句/重复一句"）；
     *  - 否则按包含匹配，取**最长**候选（最具体），并列最长同样返回 -1。
     *
     * 卡正文与表内文本同源（都是 UTTS 改写后的形态），日志渲染会包 `请求音频：` 前缀
     * 与 HTML 标签，调用方传入前已剥掉，这里再做一层去空白容错。
     *
     * @return 起点毫秒；找不到/有歧义（含 cacheFileName 空/表缺失/只有一笔）返回 -1
     */
    fun findStartMs(cacheFileName: String, segText: String): Int {
        val t = norm(segText)
        if (cacheFileName.isBlank() || t.isEmpty()) return -1
        val segs = read(cacheFileName)
        if (segs.size < 2) return -1  // 单笔段无意义，段首起读
        val normalized = segs.map { norm(it.text) }
        // ① 全等且唯一
        val exact = segs.filterIndexed { i, _ -> normalized[i] == t }
        if (exact.size == 1) return exact[0].startMs
        if (exact.size > 1) return -1     // 有歧义，交给序号路径，别赌
        // ② 包含匹配：取最长（最具体），并列最长视为有歧义
        val cand = segs.filterIndexed { i, _ ->
            val a = normalized[i]
            a.isNotEmpty() && (a.contains(t) || t.contains(a))
        }
        if (cand.isEmpty()) return -1
        val longest = cand.maxOf { norm(it.text).length }
        val top = cand.filter { norm(it.text).length == longest }
        return if (top.size == 1) top[0].startMs else -1
    }
}
