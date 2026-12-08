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
 * （`Android/data/.../cache/systemTTS`）里的 wav，本目录谁都不碰。
 * 所以失效靠**写入侧覆盖**：UTTS 每次成功合成该段都会整表重写（**1 笔也写**），
 * 规则变了不再拆多笔时旧的两三笔表就被单笔表覆盖 —— 单笔表在 [findStartMs]
 * 里有 size<2 守卫，不会 seek，等价于「退回段首」。
 * 剩下的只是**数量**问题：每个多笔段一个 json，随朗读量增长、不会随音频删除而消失
 *（清理策略待定，见待办）。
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
     * 读指定缓存段分笔表，返回该段全部笔；读不到/解析失败返回空表。
     */
    fun read(cacheFileName: String): List<Seg> {
        if (cacheFileName.isBlank()) return emptyList()
        return runCatching {
            val f = File(DIR, "$cacheFileName.json")
            if (!f.exists()) return@runCatching emptyList<Seg>()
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
            list
        }.getOrDefault(emptyList())
    }

    /**
     * 按笔文本找起点毫秒。
     *
     * 匹配用「去空白后包含」：日志卡正文与表内文本同源（都是 UTTS 侧改写后的
     * 形态），但日志渲染会包 `请求音频：` 前缀与 HTML 标签，调用方传入前应先
     * 剥掉；这里再做一层去空白容错。
     *
     * @return 起点毫秒；找不到（含 cacheFileName 空/表缺失/只有一笔）返回 -1
     */
    fun findStartMs(cacheFileName: String, segText: String): Int {
        val t = segText.replace(Regex("\\s+"), "").trim()
        if (cacheFileName.isBlank() || t.isEmpty()) return -1
        val segs = read(cacheFileName)
        if (segs.size < 2) return -1  // 单笔段无意义，段首起读
        // 精确（去空白全等）优先，再退包含（卡正文可能截断）
        val hit = segs.firstOrNull { it.text.replace(Regex("\\s+"), "") == t }
            ?: segs.firstOrNull {
                val a = it.text.replace(Regex("\\s+"), "")
                a.isNotEmpty() && (a.contains(t) || t.contains(a))
            }
        return hit?.startMs ?: -1
    }
}
