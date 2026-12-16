package io.legado.app.help

import io.legado.app.constant.AppLog
import org.json.JSONObject
import java.io.File

/**
 * 朗读进度落盘（11-14 新增），供 UTTS 日志页做「正在朗读」定位与合成进度。
 *
 * ## 为什么要有这个文件
 * UTTS 的日志是**按请求顺序**写的，而请求由预取提前发出，所以日志顺序与播放进度
 * 天然错位——用户在日志页看到的「最新一条」经常不是正在念的那句。
 * 两边唯一的共享面是 `chajian/mingwuyan/`（data.json 已经这么走了），
 * 就在同一个目录里加一份小文件，UTTS 轮询读即可，不需要权限、不需要常驻、不改通知。
 *
 * ## 播放与合成是两个位置
 * 预取可能跑到**后一两章**：播放停在第五章第 39 段时，合成可能已经在合第七章第 3 段。
 * 所以这份文件里播放(playing)与合成(synthesizing)是两组独立字段，绝不混用——
 * 「正在朗读」定位用 playing 组；合成进度显示用 synthesizing 组。
 * 播放组由本文件负责写；合成组由 UTTS 自己记（它知道在合什么），这里不代写。
 *
 * ## 为什么只写数字不写文字
 * 章名会随播放推进而变，写死文本到文件里，UTTS 渲染时就已经过时了。
 * 这里只落 index，显示层的「第N章」由读的人现拼——与墨听 PanelLog 的章节锚同思路。
 *
 * ## 写入频率
 * · 段落切换写一次完整快照；
 * · 播放中每 4 秒一次心跳（只改 `at`，供读方判「还在播」，12-15 从 10s 压到 4s）；
 * · 合成前沿每提交一笔、缓冲数每次刷新各一次。
 * 全部是小文件原子写（tmp+rename），读写并发时读方不会拿到半截 JSON。
 * 失败一律静默：这是辅助信息，绝不能因为它出错而影响朗读。
 */
object ReadProgressFile {

    const val FILE_NAME = "readProgress.json"

    /**
     * 11-14 晚：读改写 readProgress.json 的互斥锁。
     *
     * 真机实锤（20:51:16）：`合成前沿写入失败: End of input at character 0 of` ——
     * [report]（播放段上报，字幕同步循环每 200ms 一次）与 [reportSynthFront]
     * （合成前沿上报，每提交一笔）**并发**做「readText → JSONObject → writeText」：
     * A 刚把文件截成 0 字节正在写，B 的 readText 读到空串 ⇒ JSONObject("") 抛
     * "End of input at character 0"。写失败那方的前沿就丢了，UTTS 进度行会卡在
     * 旧值（表现为「合成进度不动」）。
     * 两个函数都是纯内存计算+一次小文件写，加锁开销可忽略。
     */
    private val ioLock = Any()

    /**
     * 12-15：原子落盘（tmp + rename）。
     *
     * 旧写法 `f.writeText(json)` 是先截断再写：UTTS 侧日志页用 FileObserver 事件驱动，
     * 每次写都会立刻读盘；若恰好读在「已截断、还没写完」的窗口里，JSONObject 解析失败
     * 返回 null ⇒ `playingSnap=null` ⇒「正在朗读」高亮、跟随锚点、复位浮钮一起闪没，
     * 下一秒再读回来 —— 用户实报「正在朗读标记还是会突然消失」的写入侧根因。
     * tmp+rename 让读方要么看到旧完整文件、要么看到新完整文件，不存在半截。
     */
    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        try {
            tmp.writeText(text)
            // POSIX rename(2) 会原子替换目标；Android/FUSE 上 File.renameTo 走的就是它。
            if (tmp.renameTo(f)) return
            // ⚠️ 失败时**不要**先 delete(f) 再 rename：删目标会出现「文件不存在」的窗口，
            // 读方（UTTS 日志页）正好读到就会把「正在朗读」整块闪没——这正是要修的毛病。
            // 退回原地覆盖（非原子，但不会让文件消失）。
            f.writeText(text)
        } finally {
            // 12-15 复核：原地覆盖抛异常时 tmp 会留在共享目录里，这里统一清掉。
            // ⚠️ 不能写 `if (tmp.exists()) tmp.delete()`：rename 成功后旧 tmp 路径不存在，
            // exists() 为 false 看着无害，但某些 FUSE 的 stat 有延迟，留个兜底 delete 更稳；
            // delete 不存在文件只返回 false，无副作用。
            tmp.delete()
        }
    }

    /** 读的人可以用它判断数据新鲜度：超过这个时间视为没有在朗读 */
    const val STALE_MS = 15_000L

    @Volatile
    private var lastBook = ""
    @Volatile
    private var lastChapterIdx = -1
    @Volatile
    private var lastSeg = -1

    /**
     * 12-15：上一次写入时是否 playing=true。
     *
     * 用于两件事：
     *  ① [report] 的幂等去重必须带上它——`clear()` 只把 playing 置 false、
     *    不再清 lastBook/lastSeg（为了让 [touch] 能复活），若去重不带这个标志，
     *     暂停后同一段恢复播放时 report 会直接 return，playing 永远回不来；
     *  ② [touch] 的复活路径判断。
     */
    @Volatile
    private var lastPlaying = false

    /**
     * 段落开始朗读时调用。
     *
     * @param chapterIndex 本书内的章序（ReadBook.durChapterIndex）
     * @param segIndex     当前朗读段在**本章**contentList 里的下标
     * @param totalSegs    本章总段数
     * @param segText      当前段正文（内部截 60 字）：UTTS 日志行没有段号字段，
     *                     靠章名+正文前缀匹配定位「正在朗读」那张卡
     */
    fun report(
        chapterIndex: Int,
        segIndex: Int,
        totalSegs: Int,
        segText: String,
        // ===== 11-23 21:5x：书名/章名改由调用方传入（同源修复）=====
        //
        // ## 真机症状（用户 18:35 截图）
        // 日志页黄条写「正在朗读《阴湿痴女拥有奇异体香后》」，而同一份快照的
        // 章名/段号是《强占男配肥村姑》001 的 2/112——书名和数字对不上。
        //
        // ## 根因
        // 旧实现里 `book` 读 `ReadBook.book?.name`、`chapterTitle` 读
        // `ReadBook.curTextChapter?.title`：**两个全局量分别读、分别写**。
        // 切书瞬间二者不同步（curTextChapter 已切到新书首章、ReadBook.book 还停在旧书），
        // 于是文件里落成「旧书名 + 新章节段号」。而段号/总段数来自服务自己的段表
        //（contentList/speakTotalSegs），本来就属于新书 ⇒ 三者互相矛盾。
        //
        // ## 修法
        // 书名与章名一律由调用方（朗读服务）传入**它与段表同源的那一份**：
        //   · chapterTitle = 服务手里那个 textChapter.title（段表就是从它建的）；
        //   · bookName     = 在同一处快照下来的书名（见 BaseReadAloudService.readAloudBookName，
        //                    只有 ReadBook.book.bookUrl == textChapter.chapter.bookUrl 才取值，
        //                    对不上就给空串——宁可不显示黄条，也不显示假书）。
        // 空串 = 无法确定书身份：UTTS 侧黄条判据要求 book 非空，自然不会出现假提示。
        bookName: String,
        chapterTitle: String,
        // ===== 12-04 补回：播放推进时同步刷新缓冲段数 =====
        //
        // `bufferedAheadSegs` 原本只在**合成**时写入（reportSynthFront）。
        // 但缓冲数的基准是「正在播放的段」（用户要求的口径），播放推进后
        // 基准变了、数字却没跟着变——听几段之后数字会一直卡在旧值上，
        // 而 UTTS 侧是拿这个旧数字往**新的播放位置**上画的，越听越偏。
        // 长段播放时更明显：只靠 15s 心跳 touch() 续命，数字整段纹丝不动。
        //
        // 口径与 reportSynthFront 完全同一函数、同一基准（nowSpeak + 播放章标题），
        // 两条路写同一个字段不会打架：谁最后写谁生效，但两者算的是同一个值。
        // 传 -1 = 本笔没算（调用方没提供），保持旧值不动。
        bufferedAhead: Int = -1,
        // 12-09（点卡起读）：当前段内播到第几笔（0-based，段首笔=0）。
        // UTTS 日志页按 (segIndex, subIndex) 只点亮那一张卡，不再整段全亮。
        // 0 = 段首笔/表缺失/旧调用方——单笔段本来就一张卡，点亮效果与旧口径相同。
        subIndex: Int = 0,
        // 12-09（复核建议 ⑨）：本段**一共几笔**（= 旁挂表的笔数；-1 = 没算/表缺失）。
        //
        // 为什么需要它：同一张卡被再点一次"从这段开始读"，日志里同一段就会出现**两轮**卡
        //（旧轮在前、新轮在后），UTTS 按 `entryIdxList2[subIndex]` 取会点亮**旧轮**那张
        //（正文一模一样，但那张不是正在念的卡，跟随滚动也会跳到旧卡）。
        // UTTS 拿 `penCount` 取 `takeLast(penCount)` 就是"只认最后一轮"，无需猜轮次。
        penCount: Int = -1,
        // 12-15 复核：true=跳过同段去重，强制重写（心跳兜底时 touch 失败后的补写用）。
        force: Boolean = false,
    ) {
        // 同一段重复上报直接跳过：字幕同步循环 200ms 一跳，不挡会产生大量无谓写盘。
        // ⚠️ 12-15：去重必须带 lastPlaying——暂停时 clear() 只把 playing 置 false、
        // 保留 lastBook/lastSeg（见 clear 注释），若这里只看段号，恢复播放时同一段
        // 会被去重直接 return，playing 再也回不来（「正在朗读」整段消失的第二个成因）。
        val book = bookName
        if (!force && lastPlaying && book == lastBook && chapterIndex == lastChapterIdx &&
            segIndex == lastSeg
        ) return
        // 12-15：last* 改到**写成功之后**再更新。旧写法先记账后写盘，一旦这次写失败，
        // 后续同一段的 report 会被幂等挡掉，进度就永久卡住（要等下一段才自愈）。
        var written = false
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) dir.mkdirs()
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                // 11-15 修：**读改写**，不再新建空对象覆盖。
                //
                // 旧写法 `JSONObject().apply{...}` 只写播放组字段，等于把合成前沿
                // （synthChapterIndex/synthSegIndex/synthChapterTitle/synthTotalSegs）
                // 整片抹掉——段一切换，UTTS 日志页的「合成进度」行就变空，要等下一笔
                // 合成上报才回来。真机表现＝进度行时有时无（用户 11-15 截图实报）。
                // 现沿用文件里已有的合成字段，只覆盖播放组。
                val json = if (f.exists()) {
                    runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
                } else JSONObject()
                // 12-15 复核：换了书，文件里还留着上一本书的合成前沿——clear() 现在保留
                // 字段，UTTS 吸顶「合成进度」行（readRaw 宽限 30 分钟）会在停读 A 书→
                // 立刻开 B 书的空窗里挂 A 书的进度，直到 B 书首笔提交（不成则挂半小时）。
                // 换书时把合成前沿清掉，只留播放组（新书的合成前沿由 reportSynthFront 重写）。
                if (book != json.optString("book") && json.optInt("synthChapterIndex", -1) >= 0) {
                    json.remove("synthChapterIndex")
                    json.remove("synthSegIndex")
                    json.remove("synthChapterTitle")
                    json.remove("synthTotalSegs")
                }
                json.put("book", book)
                json.put("chapterTitle", chapterTitle)
                // 播放组：UTTS 用它定位「正在朗读」那条卡
                json.put("playing", true)
                // 12-17：恢复/开始播放必须把暂停标记撤掉，否则读方会一直当「暂停中」显示。
                // report 是「新一段开始念」的唯一权威入口（play()/resume 都会走到），
                // 在这里统一复位，比在两个恢复路径各写一次更不容易漏。
                json.put("paused", false)
                json.put("chapterIndex", chapterIndex)
                json.put("segIndex", segIndex)
                json.put("totalSegs", totalSegs)
                // 正文前缀（截 60 字）：日志行没有段号字段，「哪张卡是正在朗读」
                // 靠章名+正文前缀匹配——正文是两边唯一的公共键（请求音频行 <b>正文</b>=原文）
                json.put("segText", segText.take(60))
                // 12-09（点卡起读）：段内笔号。同段多笔时 UTTS 据此只点亮正在念的那张卡。
                json.put("subIndex", subIndex)
                // 12-09（复核建议 ⑨）：笔数——UTTS 据此只点亮最后一轮的那几张卡
                if (penCount > 0) json.put("penCount", penCount)
                // 12-04 补回：段切换时同步刷新缓冲数（-1=没算，保持旧值）
                if (bufferedAhead >= 0) {
                    json.put("bufferedAheadSegs", bufferedAhead)
                    // 12-06：与段号同笔写，读方可校验新鲜度（见 reportBufferedAhead）
                    json.put("bufferedAheadAtSeg", segIndex)
                    // 12-07 复核补：**章也必须写**。段号是章内下标，换章后从 0 重数；
                    // 只比段号会把「上一章第 99 段算的 n」当成「本章第 0 段的 n」。
                    // 读方要求两章相等才采信（见 UTTS 的 bufferedAheadAtChapter）。
                    json.put("bufferedAheadAtChapter", chapterIndex)
                }
                json.put("at", System.currentTimeMillis())
                writeAtomic(f, json.toString())
                written = true
            }
        }.onFailure {
            // 辅助信息，失败不打扰用户，只在 AppLog 留痕
            AppLog.putDebug("朗读进度写入失败: ${it.localizedMessage}")
        }
        if (written) {
            lastBook = book
            lastChapterIdx = chapterIndex
            lastSeg = segIndex
            lastPlaying = true
        }
    }

    /**
     * 12-09（点卡起读）：段内笔号单独更新。
     *
     * ## 为什么不并进 [report]
     *
     * [report] 只在**段切换**时写一次；一个段被拆成 2~3 笔后，声音在段内
     * 逐笔推进，「正在朗读」的卡也应该跟着挪——但段号没变，[report] 的
     * 幂等去重（同段直接 return）会拦掉所有段内更新。
     *
     * 本函数只改 `subIndex` 一个字段（读改写，与 [reportSynthFront] 同一套
     * 持锁与容错），由字幕循环在**笔变化时**调用——200ms 一跳、只在变化时写盘。
     * 读方（UTTS）拿 mtime/size 缓存，文件没变不重读，无额外开销。
     */
    fun reportSubIndex(chapterIndex: Int, segIndex: Int, subIdx: Int, penCount: Int = -1) {
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) dir.mkdirs()
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                if (!f.exists()) return
                val json = runCatching { JSONObject(f.readText()) }.getOrElse { return }
                // 只认当前段：段号对不上（切章瞬间旧循环尾笔）就不写，别污染新段
                if (json.optInt("chapterIndex", -1) != chapterIndex ||
                    json.optInt("segIndex", -1) != segIndex
                ) return
                json.put("subIndex", subIdx)
                if (penCount > 0) json.put("penCount", penCount)
                writeAtomic(f, json.toString())
            }
        }.onFailure {
            AppLog.putDebug("朗读进度笔号写入失败: ${it.localizedMessage}")
        }
    }

    /**
     * 心跳：只刷新时间戳 `at`，不动段号/正文/合成字段。
     * 为什么需要它（11-15 用户实报「有时候正在朗读日志不显示」）：
     * [report] 只在**段切换**时写一次；读的人（UTTS 日志页）判新鲜度用的是
     * `now - at <= STALE_MS`（15 秒）。于是两种情况必然断档：
     *   ① **长段**：某段播放超过 15 秒（很正常），`at` 不再更新 → 读的人判定过期
     *      → 「正在朗读」行与「合成进度」行**整块消失**，要等下一段开始才回来；
     *   ② **暂停后继续**：同一段恢复播放时 `nowSpeak == lastNowSpeak`，[report]
     *      因幂等直接 return，`at` 一直停在暂停前那一刻 → 恢复后依然被判过期。
     * 由字幕同步循环（200ms 一跳）节流调用本函数即可同时解决两者。
     *
     * @return true=真的写了盘（调用方节流用）
     */
    fun touch(revive: Boolean = false): Boolean {
        // 有在播的段才刷：从没 report 过（lastSeg<0）就不该写出 playing=true
        if (lastSeg < 0) return false
        val dir = File(EngineDataDir.baseDir())
        if (!dir.exists()) return false
        return runCatching {
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                if (!f.exists()) return false
                val json = runCatching { JSONObject(f.readText()) }.getOrElse { return false }
                val playing = json.optBoolean("playing", false)
                if (!playing) {
                    // ===== 12-15：复活（兜底路径）=====
                    // 心跳只在「服务在播且未暂停」时调用。正常情况下恢复播放会先经首轮
                    // report 把 playing 写回 true（play()/resume 都复位 lastNowSpeak），
                    // 走不到这里；只有 report 写失败/文件被外部删时 revive 才有意义。
                    // 复活前要求文件里仍有可用的段信息，避免写出「空书章但正在朗读」。
                    if (!revive) return false
                    if (json.optString("book").isEmpty() || json.optInt("segIndex", -1) < 0) {
                        return false
                    }
                    json.put("playing", true)
                    // 12-17：复活路径同样撤掉暂停标记——它表达的是「又开始念了」。
                    json.put("paused", false)
                }
                json.put("at", System.currentTimeMillis())
                writeAtomic(f, json.toString())
            }
            lastPlaying = true
            true
        }.getOrElse { false }
    }

    /**
     * 11-14 追加：合成前沿上报（UTTS 进度行「多合几段/正在合第几段」的数据源）。
     *
     * 为什么由 U阅 报：UTTS 的日志只有请求顺序，不知道每笔请求对应第几段；
     * 而 U阅 的合成循环（for i in nowSpeak until endIndex）天然知道正在合的是
     * 第几段、哪一章。合成循环每提交一笔就调一次本函数（幂等：同段跳过）。
     *
     * @param chapterIndex 前沿所在章（合成循环的章节上下文）
     * @param segIndex     前沿段在该章 contentList 的下标
     * @param chapterTitle 前沿章名（预取跨章时与播放章不同，渲染层据此分显）
     */
    fun reportSynthFront(chapterIndex: Int, segIndex: Int, chapterTitle: String, totalSegs: Int) {
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, FILE_NAME)
            // 读改写必须整体持锁：否则与 [report] 的整文件覆写交错，
            // 可能读到 0 字节（真机 20:51:16「End of input at character 0」）
            // 或把对方刚写的字段覆盖回去。
            synchronized(ioLock) {
                val json = if (f.exists()) JSONObject(f.readText()) else JSONObject()
                json.put("synthChapterIndex", chapterIndex)
                json.put("synthSegIndex", segIndex)
                json.put("synthChapterTitle", chapterTitle)
                // 前沿章总段数：UTTS 进度行「第x章 3/25」的分母（该章已完成段数的上限）
                json.put("synthTotalSegs", totalSegs)
                writeAtomic(f, json.toString())
            }
        }.onFailure {
            AppLog.putDebug("合成前沿写入失败: ${it.localizedMessage}")
        }
    }

    /**
     * 12-04 补回：**只刷新缓冲段数**（外加 `at`），不动播放组/合成组任何字段。
     *
     * ## 为什么需要它
     * `bufferedAheadSegs` 有三处写入：合成提交（[reportSynthFront]）、段切换（[report]）。
     * **合成"完成"这一刻没人写**——于是第 12 段落盘了，数字还停在上一笔提交时的值，
     * 要等下一笔提交（约 2~4 秒后）才跳。用户看到的就是「明明已经合成好了，缓冲数不涨」。
     *
     * ## 与 [touch] 的区别
     * touch 只续 `at`，不重算缓冲（字幕同步循环 200ms 一跳，重算太贵）；
     * 本函数由**合成完成回调**调用（2~4 秒一次），自带重算，只写这一个字段。
     *
     * @param bufferedAhead -1 = 本次没算（调用方未提供），直接跳过
     */
    fun reportBufferedAhead(bufferedAhead: Int, atSeg: Int = -1, seq: Int = -1) {
        if (bufferedAhead < 0) return
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) return@runCatching
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                if (!f.exists()) return@runCatching
                val json = runCatching { JSONObject(f.readText()) }
                    .getOrElse { return@runCatching }
                // ===== 12-07 复核修（must-fix ①）：先校验自洽，不自洽一个字节都不写 =====
                //
                // 复审实锤：本函数只写 `bufferedAheadSegs` + `bufferedAheadAtSeg`，
                // **从不写 `segIndex`**。而 `atSeg` 是刷新协程**独立**读的 `nowSpeak`。
                // 只要「nowSpeak 已推进、主线程 `report()` 还没跑到」（循环 200ms 一跳），
                // 文件里就会变成 `segIndex` 旧、`atSeg = segIndex + 1`
                // ⇒ UTTS 侧算出 `aheadDelta = -1`、又不满足 `> 0` ⇒ 回退用 raw n
                // （而那个 n 是按**更靠后**的位置算的）⇒ **显示正好少 1**。
                // 每次段切换后 ≤200ms 的窗口，命中概率不低 —— 必须写侧先自洽。
                //
                // 与 UTTS 读侧同一套「自洽才采信」判据，写侧此前漏了这半。
                // 不等 ⇒ 直接放弃这次写，旧值留着（不会更差）。
                //
                // 注：`atSeg < 0`（旧调用方没传）跳过校验，退回旧行为。
                if (atSeg >= 0 && json.optInt("segIndex", -1) != atSeg) return@runCatching
                // ===== 12-07 复核修（must-fix ②）：序号单调，旧值不许覆盖新值 =====
                //
                // 刷新协程体内**没有挂起点**，`cancel()` 只能拦住未调度的那些；
                // 已开跑的一律跑完并写盘。并发落盘（3 路几毫秒内连进）时可能出现
                // A 先读到账本 L、B 读到 L+1，而 A 的写盘排在 B 之后 ⇒ 文件被写回 n(L)
                // ⇒ 少 1~2 段，直到下一次段切换才自愈。
                // 用单调序号挡：文件里已有更大序号就放弃本次写。
                if (seq >= 0 && seq < json.optInt("bufferedAheadSeq", -1)) return@runCatching
                json.put("bufferedAheadSegs", bufferedAhead)
                json.put("bufferedAheadAtSeg", atSeg)
                // 12-07：章也要写（段号是章内下标，换章后从 0 重数）
                json.put("bufferedAheadAtChapter", json.optInt("chapterIndex", -1))
                if (seq >= 0) json.put("bufferedAheadSeq", seq)
                json.put("at", System.currentTimeMillis())
                writeAtomic(f, json.toString())
            }
        }.onFailure {
            AppLog.putDebug("缓冲数刷新写入失败: ${it.localizedMessage}")
        }
    }

    /**
     * **停止**朗读时调用：这一轮读完了，读数作废，只留书章给日志页做归属。
     *
     * ===== 12-17 改（用户口径「暂停保持，不朗读就不要」）=====
     *
     * ## 12-15 那版为什么不够
     * 12-15 把「暂停」与「停止」都收敛成同一个 [clear]（只写 playing=false、
     * 其余字段全保留）。当时的理由是「停止后 UTTS 的合成进度行本来要照显示」。
     * 但真机上读方**因此无法区分**两者，只能靠 `RAW_STALE_MS`（30 分钟）硬兜：
     * 「点了停止、也没在念，吸顶那行还挂十几二十分钟」就是这么来的。
     *
     * ## 现在两个函数各写一件明确的事
     *   · [clear]  = 停止 → `playing=false` + **删掉全部读数**（只留书名/章名/章序）；
     *   · [pause]  = 暂停 → `playing=false` + `paused=true` + **读数全留**。
     *
     * 读方据此三态渲染：朗读中显示 / 暂停显示（读数照画，不加文字标注） / 停止立刻收。
     *
     * ## 为什么停止时仍保留 book/chapterTitle
     * 用户明确「上下滑日志还是得显示书名章节名」。这两列是**日志归属**，
     * 不是「正在朗读」的证据；会过期的东西（段号/进度/缓冲/合成前沿）一律删干净。
     * 删掉它们还有一个附带好处：UTTS 的 `hasProgressRow` 单看字段就判 false，
     * 即使有晚到的写入把某个字段补回来，那边还有 `paused=false` 这道硬门。
     *
     * ## 为什么不重置 lastBook/lastChapterIdx/lastSeg
     * 它们要与文件里保留的书章一致，供 [touch] 复活；用 lastPlaying=false 表达「没在播」。
     */
    fun clear() {
        lastPlaying = false
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) dir.mkdirs()
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                val json = if (f.exists()) {
                    runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
                } else JSONObject()
                json.put("playing", false)
                // 12-17：显式写 false（不是 omit）——读方要能区分「明确停止」与「老版本没这列」
                json.put("paused", false)
                // 播放组里会过期的读数
                json.remove("segIndex")
                json.remove("totalSegs")
                json.remove("segText")
                json.remove("subIndex")
                json.remove("penCount")
                // 缓冲段数（吸顶「缓冲 N 段」的数据源）
                json.remove("bufferedAheadSegs")
                json.remove("bufferedAheadAtSeg")
                json.remove("bufferedAheadAtChapter")
                json.remove("bufferedAheadSeq")
                // 合成前沿
                json.remove("synthChapterIndex")
                json.remove("synthSegIndex")
                json.remove("synthChapterTitle")
                json.remove("synthTotalSegs")
                json.put("at", System.currentTimeMillis())
                writeAtomic(f, json.toString())
            }
        }
    }

    /**
     * **暂停**朗读时调用（12-17 新增）：只把 `playing` 置 false、`paused` 置 true，
     * **全部读数保留**。
     *
     * 用户 12-17：「暂停保持」——暂停通常是马上还要接着听，而暂停期间备货照常进行，
     * 缓冲段数是真的在涨。吸顶那条「章名 + 进度条 + 缓冲 N 段」正是唯一能看到
     * 「恢复后还能连听多久」的地方，收掉反而要等恢复才看得到。
     *
     * ## 与 [clear] 只差三件事
     * ① `paused=true`（读方据此继续显示读数，不加文字标注）；
     * ② 一个字段都不删；
     * ③ 不动 `at` 之外的任何值。
     *
     * ## 为什么单开一个函数而不是给 [clear] 加 boolean
     * 服务侧这两个动作本来就是两件事（`pauseReadAloud` vs `onDestroy`），
     * 拆开后调用处读起来就是它实际要做的事，不会有人误传一个布尔把暂停写成停止。
     */
    fun pause() {
        lastPlaying = false
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) dir.mkdirs()
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                // 从没 report 过（没读过书）就没有可保留的读数，不写空壳
                if (!f.exists()) return@runCatching
                val json = runCatching { JSONObject(f.readText()) }.getOrElse { return@runCatching }
                json.put("playing", false)
                json.put("paused", true)
                json.put("at", System.currentTimeMillis())
                writeAtomic(f, json.toString())
            }
        }
    }
}
