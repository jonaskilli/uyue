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
 * 只在**段落切换**时写一次（不是定时写），一段通常 3~5 秒，开销可以忽略。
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

    /** 读的人可以用它判断数据新鲜度：超过这个时间视为没有在朗读 */
    const val STALE_MS = 15_000L

    @Volatile
    private var lastBook = ""
    @Volatile
    private var lastChapterIdx = -1
    @Volatile
    private var lastSeg = -1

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
    ) {
        // 同一段重复上报直接跳过：字幕同步循环 200ms 一跳，不挡会产生大量无谓写盘
        val book = bookName
        if (book == lastBook && chapterIndex == lastChapterIdx && segIndex == lastSeg) return
        lastBook = book
        lastChapterIdx = chapterIndex
        lastSeg = segIndex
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
                json.put("book", book)
                json.put("chapterTitle", chapterTitle)
                // 播放组：UTTS 用它定位「正在朗读」那条卡
                json.put("playing", true)
                json.put("chapterIndex", chapterIndex)
                json.put("segIndex", segIndex)
                json.put("totalSegs", totalSegs)
                // 正文前缀（截 60 字）：日志行没有段号字段，「哪张卡是正在朗读」
                // 靠章名+正文前缀匹配——正文是两边唯一的公共键（请求音频行 <b>正文</b>=原文）
                json.put("segText", segText.take(60))
                // 12-04 补回：段切换时同步刷新缓冲数（-1=没算，保持旧值）
                if (bufferedAhead >= 0) {
                    json.put("bufferedAheadSegs", bufferedAhead)
                    // 12-06：与段号同笔写，读方可校验新鲜度（见 reportBufferedAhead）
                    json.put("bufferedAheadAtSeg", segIndex)
                }
                json.put("at", System.currentTimeMillis())
                f.writeText(json.toString())
            }
        }.onFailure {
            // 辅助信息，失败不打扰用户，只在 AppLog 留痕
            AppLog.putDebug("朗读进度写入失败: ${it.localizedMessage}")
        }
    }

    /**
     * 心跳：只刷新时间戳 `at`，不动段号/正文/合成字段。
     *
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
    fun touch(): Boolean {
        // 有在播的段才刷：从没 report 过（lastSeg<0）就不该写出 playing=true
        if (lastSeg < 0) return false
        val dir = File(EngineDataDir.baseDir())
        if (!dir.exists()) return false
        return runCatching {
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                if (!f.exists()) return false
                val json = runCatching { JSONObject(f.readText()) }.getOrElse { return false }
                // 已停（clear 写过 playing=false）就别把它救活
                if (!json.optBoolean("playing", false)) return false
                json.put("at", System.currentTimeMillis())
                f.writeText(json.toString())
            }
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
                f.writeText(json.toString())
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
    fun reportBufferedAhead(bufferedAhead: Int, atSeg: Int = -1) {
        if (bufferedAhead < 0) return
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) return@runCatching
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                if (!f.exists()) return@runCatching
                val json = runCatching { JSONObject(f.readText()) }
                    .getOrElse { return@runCatching }
                json.put("bufferedAheadSegs", bufferedAhead)
                // ===== 12-06 修：差值必须与「算数时的段号」同笔落盘 =====
                //
                // `bufferedAheadSegs` 是「账本段 − **算数那一刻**的播放段」的差值。
                // 本函数跑在 IO 线程上，写盘时播放往往又往后走了 1~3 段（段长 1.8~8.6s
                // 不等，短段连播时排队窗口内能过去好几段），而 `segIndex` 早已是新的
                // ⇒ 读方拿「新段号 + 按旧段号算的差值」画，把差值套到更靠后的位置上
                // ⇒ **偏大**（多算了推进的段）。
                //
                // ⚠️ 方向别搞反：用户报的是**偏小**，那是另一个来源——「有段已成功但账本
                // 还没记上」（见 `TTSReadAloudService.refreshBufferedAheadAsync` 注释的 A/B）。
                // 旧代码两种效应同时存在、互相抵消；这里修的是 B（偏大那半边）。
                //
                // 注：**不是并发造成的**（用户纠正后核实）——播放并发只发生在同一段内
                // （一段被拆成旁白/对话两笔，段号相同、相隔几毫秒），段号本身逐段单调推进。
                //
                // 故把「算这个数时的段号」一并落盘。读方按段差精确换算
                // `余量 = n − (当前段 − 算数段)`：推进几段就扣几段，是精确解不是估计
                //（账本段不动、当前段前移 k，差值正好少 k）。
                json.put("bufferedAheadAtSeg", atSeg)
                json.put("at", System.currentTimeMillis())
                f.writeText(json.toString())
            }
        }.onFailure {
            AppLog.putDebug("缓冲数刷新写入失败: ${it.localizedMessage}")
        }
    }

    /**
     * 12-04 补回：**换书瞬间把缓冲段数清零**。
     *
     * ## 为什么清账本不够
     * `bufferedAheadSegs` 是**落盘字段**，只有段切换 [report]、
     * 合成提交 [reportSynthFront]、合成完成 [reportBufferedAhead] 三条路会改它。
     * 换书时清的是内存记账表 `preloadPreparedStore`，落盘那个数字没人动
     * ⇒ 它停在换书前最后一笔的值上，直到下一次合成完成才被重算覆盖。
     * 心跳 [touch] 只刷 `at`（字幕同步 200ms 一跳，重算太贵），救不了。
     *
     * ## 口径
     * 换书后「新书还没备任何段」⇒ 缓冲就是 0，这是**真值**不是占位；
     * 清零比留着旧书的数字诚实。
     */
    fun clearBufferedAhead() {
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) return@runCatching
            synchronized(ioLock) {
                val f = File(dir, FILE_NAME)
                if (!f.exists()) return@runCatching
                val json = runCatching { JSONObject(f.readText()) }
                    .getOrElse { return@runCatching }
                json.put("bufferedAheadSegs", 0)
                json.put("at", System.currentTimeMillis())
                f.writeText(json.toString())
            }
        }.onFailure {
            AppLog.putDebug("缓冲数清零写入失败: ${it.localizedMessage}")
        }
    }

    /** 停止/暂停朗读时调用：让读的人立刻知道「不在播了」，不必等 STALE_MS 超时 */
    fun clear() {
        lastBook = ""
        lastChapterIdx = -1
        lastSeg = -1
        runCatching {
            val dir = File(EngineDataDir.baseDir())
            if (!dir.exists()) dir.mkdirs()
            val json = JSONObject().apply {
                put("playing", false)
                put("at", System.currentTimeMillis())
            }
            synchronized(ioLock) {
                File(dir, FILE_NAME).writeText(json.toString())
            }
        }
    }
}
