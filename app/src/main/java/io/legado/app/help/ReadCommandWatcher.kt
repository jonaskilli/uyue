package io.legado.app.help

import android.os.FileObserver
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.page.AudioCacheIndicatorManager
import io.legado.app.utils.StringUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import splitties.init.appCtx
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UTTS「日志栏喇叭」的 **U阅 侧接收端**（11-20 新增）。
 *
 * ## 它解决什么
 * 用户在 UTTS 日志页点某张请求卡的喇叭 → 选「从这段开始读」/「重新合成」。
 * UTTS 只能写一个命令文件（见其 `ReadCommandFile`），真正能把某段读出来、
 * 跳页、高亮、跨章续播的只有本 App 的朗读服务。本对象负责监听命令并执行。
 *
 * ## 为什么必须校验书名
 * 命令文件按「当前启用朗读规则」的目录存放，用户换书后旧命令可能还在。
 * 只按段号执行会跳错书。所以只接受 `book == ReadBook.book?.name` 的命令；
 * 不一致直接丢弃（并记一行日志），绝不跳书。
 *
 * ## 两个动作
 *  - `singleParagraph=false`（从这段开始读）：定位到该段所在页并调 `ReadAloud.play`，
 *    与阅读界面长按段落小喇叭的「连续朗读」完全同一条路径（同一参数、同一落点算法）。
 *  - `singleParagraph=true`（重新合成）：先**删掉该段的音频缓存**（否则 U阅 自己
 *    也会直接命中旧 wav，重新合成白做），再调 `ReadAloud.play(singleParagraph=true)`
 *    重新请求合成并播放这一段。
 *
 * ## 时序
 * UTTS 写命令 → FileObserver（盯目录，因写入用 tmp+rename）→ 读文件 → 校验 →
 * 切主线程执行。失败全程静默（只留 AppLog），绝不影响正常阅读。
 */
object ReadCommandWatcher {

    private const val TAG = "ReadCommandWatcher"
    private const val FILE_NAME = "readCommand.json"

    /** 12-11：存活心跳文件名（UTTS 日志页读它决定是否画「从本段起读」键） */
    private const val ALIVE_FILE = "uyueAlive.json"

    /**
     * 12-11：命令**回执**文件名（U阅 → UTTS）。点 ▶ 之后 UTTS 靠它给用户一句人话。
     *
     * 用户 12-11 定：回执不要做成错误码表，只要两态——
     *   · 起读成功 → 安静（UTTS 什么都不弹）；
     *   · 没执行   → 一句话 + 「U阅 现在打开的是哪本书」，让人知道下一步该干什么。
     * 所以字段只有 `seq / ok / book`，章节找不到、排版超时、定位失败这些内部差异
     * 仍只进 AppLog，不透给界面。
     */
    private const val RESULT_FILE = "readCommandResult.json"

    /** 心跳间隔（用户 12-11 选「准一点」）：10s 一写，UTTS 侧判活 25s */
    private const val ALIVE_INTERVAL_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val dir: File get() = File(EngineDataDir.baseDir())

    /** 已执行的命令序号，防 FileObserver 对同一次写派发多次事件导致重复执行 */
    @Volatile
    private var lastSeq: Long = 0L

    @Volatile
    private var watching = false
    private val lock = Any()

    private val observer: FileObserver by lazy {
        // 盯**目录**而不是文件：写入方用 tmp+rename（inode 会换），
        // 盯文件在 rename 后静默失效——与 UTTS ReadProgressReader 同因同解。
        object : FileObserver(dir.path, CLOSE_WRITE or MOVED_TO or CREATE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == FILE_NAME) handleCommandFile()
            }
        }
    }

    /** App 启动时调用（幂等）。目录不存在时先建好，否则 FileObserver 立刻抛异常。 */
    fun start() {
        if (watching) return
        synchronized(lock) {
            if (watching) return
            runCatching {
                val d = dir
                if (!d.exists()) d.mkdirs()
                observer.startWatching()
                watching = true
            }.onFailure {
                AppLog.putDebug("朗读命令监听启动失败: ${it.localizedMessage}")
            }
        }
        // 12-11 复核修（rev-alive Q3a）：心跳**只在观察者真的起来之后**才跑。
        // 原写法把 startAliveHeartbeat() 放在 runCatching 之外 ⇒ FileObserver 启动失败时
        // 心跳照写、UTTS 判「U阅 活着」并画 ▶，但命令永远没人接：一个永久的假阳性，
        // 而且 watching 不会重试（start() 只在 App.onCreate 调一次）。
        if (watching) startAliveHeartbeat()
    }

    // ===== 12-11：存活心跳（UTTS 日志页据此决定卡上画不画「从本段起读」键）=====
    //
    // ## 为什么需要它
    // UTTS 侧没有「U阅 进程活着」这个事实，只有 `readProgress.json` 的朗读心跳
    //（只在播放/段切换时写）。于是「能从这里读才显示播放键、不能就显示小喇叭」
    // 这条口径一直没法实现：U阅 空闲但活着时同样没有朗读心跳，拿它当判据会把
    // 「没在读、正想从日志页起读」这个主用途打成试听。用户 12-11 定：加联动，
    // 并且**做不到就干脆不显示那个播放键**。
    //
    // ## 为什么写「当前书」而不只写时间戳
    // U阅 的红线是「命令书 ≠ 当前书就整条丢弃」（见 handleCommandFile 开头），
    // 所以只有「活着 + 书对得上（或还没打开过任何书）」才真的能从本段起读。
    // 带上书名，UTTS 就能在画键之前把这条判掉，不用等用户点了没反应才发现。
    //
    // ## 参数（用户 12-11 选「准一点」）
    // 间隔 10 秒、判活 25 秒。代价对照：朗读时 readProgress 是 200ms 一写，
    // 本心跳只有它的 1/50（约 8.6k 次写/天，100 字节级）。
    // ⚠️ 不做「仅前台才写」：用户的用法就是「U阅 在后台 → 切到 UTTS 点键」，
    // 只在前台写会让键在真正要用的时候消失。进程被系统冻结时心跳自然停，
    // 而那种状态下 FileObserver 也收不到命令——两者失效同源，判死是对的。
    private var aliveJob: kotlinx.coroutines.Job? = null

    private fun startAliveHeartbeat() {
        if (aliveJob?.isActive == true) return
        aliveJob = scope.launch {
            while (true) {
                runCatching { writeAliveFile() }
                delay(ALIVE_INTERVAL_MS)
            }
        }
    }

    private suspend fun writeAliveFile() {
        // ReadBook.book 全仓只在主线程读写，这里也回主线程取一次（10 秒一次，代价可忽略）
        val book = withContext(Dispatchers.Main) { ReadBook.book?.name }.orEmpty()
        val body = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            // 空串 = 本进程还没打开过任何书 ⇒ UTTS 侧允许「按书名装载后起播」
            put("book", book)
            // 12-11 复核修（rev-scope Q3，**这条是判据的核心**）：
            // 命令文件 `readCommand.json` 只有**当前引擎目录**那一份会被本观察者消费，
            // 而心跳会往两个引擎目录都写。若不带这一列，UTTS 可能读到"另一引擎目录"里的
            // 心跳、判成能读，实际它写的命令却落在没人盯的目录 ⇒ 又回到"点了没反应"。
            put("engine", File(EngineDataDir.baseDir()).name)   // "mingwuyan" / "mingwuyanZ"
        }.toString()
        // ===== 12-11 复核修（rev-scope Q2/Q3）：**两个引擎目录都写** =====
        // `baseDir()` 只返回当前引擎那一个（内置 TTS 插件时是 `mingwuyanZ/`），
        // 而 UTTS 侧按它自己「当前启用规则」的目录去读。若只写当前目录，
        // 换引擎后两边异源、UTTS 永远读不到 ⇒ 卡上永远没有 ▶。
        // 这里对**所有已存在的**引擎目录各写一份（不新建目录，免得造出空目录给备份流程添乱）。
        EngineDataDir.allDirs().forEach { dirPath ->
            writeAliveInto(File(dirPath), body)
        }
        // 当前目录若还不存在（极早期启动）也补写一次，保证首轮就有心跳
        writeAliveInto(dir, body)
    }

    private fun writeAliveInto(d: File, body: String) {
        runCatching {
            if (!d.exists()) return
            val target = File(d, ALIVE_FILE)
            // tmp + rename：UTTS 可能正在读，避免读到半截 JSON（与命令文件同一套）
            val tmp = File(d, "$ALIVE_FILE.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(target)) {
                target.writeText(body)
                tmp.delete()
            }
        }
    }

    /**
     * 12-11：写命令回执（见 [RESULT_FILE]）。
     *
     * 调用点只有两类：命令**开始播放**之后（ok=true），以及任何早退/异常（ok=false）。
     * `book` 取**本进程当前打开的书**（空串=没开书）——UTTS 用它说
     * 「U阅 现在打开的是《X》，没能从这本起读」，这正是 06:17:40 那次
     * 「书不匹配，丢弃」在用户侧完全静默的那条路。
     *
     * 与心跳同一套写盘方式（tmp+rename，避免 UTTS 读到半截 JSON）；失败静默，
     * 回执只是辅助反馈，绝不能影响朗读本身。
     */
    private fun writeResult(seq: Long, ok: Boolean) {
        runCatching {
            val d = dir
            if (!d.exists()) return
            val body = JSONObject().apply {
                put("seq", seq)
                put("ok", ok)
                put("book", ReadBook.book?.name.orEmpty())
                put("at", System.currentTimeMillis())
            }.toString()
            val target = File(d, RESULT_FILE)
            val tmp = File(d, "$RESULT_FILE.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(target)) {
                target.writeText(body)
                tmp.delete()
            }
        }
    }

    private fun handleCommandFile() {
        val f = File(dir, FILE_NAME)
        if (!f.exists()) return
        val text = runCatching { f.readText() }.getOrNull() ?: return
        if (text.isBlank()) return
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return

        val seq = obj.optLong("seq", 0L)
        if (seq <= lastSeq) return // 同一条命令的重复事件
        lastSeq = seq

        val cmd = obj.optString("cmd")
        if (cmd != "playFrom") return

        val book = obj.optString("book")
        val chapterTitle = obj.optString("chapterTitle")
        val segIndex = obj.optInt("segIndex", -1)
        val singleParagraph = obj.optBoolean("singleParagraph", false)
        // 12-09（点卡起读）：点的那张卡的**笔文本**（UTTS 日志卡正文）。
        // 空串 = 点的是段首卡/旧版 UTTS → 整段从段首读，行为与改动前一致。
        val segText = obj.optString("segText", "")
        // 12-09（复核必修1）：本卡的**笔序**（0-based，同段候选卡序）。
        // 段内两笔文本可能完全相同，只按文本查表必命中第一笔 → 点第 2 张又从段首念。
        // -1 = 旧版 UTTS 没给 → 退回纯文本匹配。
        val penIndex = obj.optInt("penIndex", -1)

        if (book.isBlank() || chapterTitle.isBlank() || segIndex < 0) {
            AppLog.putDebug("朗读命令参数不全，丢弃: book=$book ch=$chapterTitle seg=$segIndex")
            writeResult(seq, false)
            return
        }

        // 只接受当前正在读的这本书——换书后的残留命令绝不跳书。
        // 12-09（阅读未开也能起播）：`ReadBook.book == null`（本进程从未打开过阅读）
        // 不再丢弃，改为按书名从书架装载（见下方 scope.launch 开头）。这是用户实报
        // 「阅读没开、以前朗读过有缓存，点喇叭不读」的直接原因：旧判据把 null
        // 当成「书不匹配」一刀切掉了。空当前书不是「换书」，装载不会跳到别的书上，
        // 与原红线不冲突；只有已开着**另一本**书时才照旧丢弃。
        val currentBook = ReadBook.book?.name
        if (currentBook != null && currentBook != book) {
            AppLog.putDebug("朗读命令书不匹配，丢弃: 命令=$book 当前=$currentBook")
            writeResult(seq, false)
            return
        }

        scope.launch {
            // 12-11：命令回执。挂在**协程完成**上而不是每个出口各写一次——
            // 下面有 4 条 `return@launch` 早退路径（书架找不到、章节找不到、
            // 当前章还没排版、段落定位失败），
            // 逐条加写盘既容易漏、又会随以后新增分支继续漏；完成回调一处兜住。
            // 成功由 started 标出（只有真的调了 ReadAloud.play 才置 true）。
            val started = AtomicBoolean(false)
            kotlin.coroutines.coroutineContext[Job]?.invokeOnCompletion {
                writeResult(seq, started.get())
            }
            runCatching {
                // ===== 12-09（阅读未开也能起播）：按书名把书装进 ReadBook =====
                // 只在本进程从未打开过任何书时走到。取同名书里最近阅读的那本
                //（findByName 可能返回同名不同源的多本）；书架里没有就丢弃并留痕。
                if (ReadBook.book == null) {
                    val candidate = withContext(Dispatchers.IO) {
                        appDb.bookDao.findByName(book).maxByOrNull { it.durChapterTime }
                    }
                    if (candidate == null) {
                        AppLog.putDebug("朗读命令: 书架上找不到这本书，丢弃: $book")
                        return@launch
                    }
                    // resetData 回**主线程**（12-09 复核必修3）：它会读 DB、还会触发
                    // callBack?.upContent/upMenuView/upPageAnim（阅读 Activity 设的 UI 回调），
                    // 全仓别的调用点（ReadBookViewModel/MediaButtonReceiver）也都在主线程。
                    // 装载前再核一次 `book == null`：判空与装载之间用户可能刚点开阅读，
                    // 这里若硬装，会把刚打开的书换成同名另一本并清掉它的排版结果。
                    withContext(Dispatchers.Main) {
                        if (ReadBook.book == null) ReadBook.resetData(candidate)
                    }
                    AppLog.putDebug("朗读命令: 阅读未打开，已装载《${candidate.name}》(${candidate.bookUrl})")
                }

                val chapter = resolveChapter(book, chapterTitle)
                if (chapter == null) {
                    AppLog.putDebug("朗读命令找不到章节: $book / $chapterTitle")
                    return@launch
                }
                // 定位到该段所在页；跨章时先切章。
                // 12-09：`curTextChapter == null` 也要走这里是**必须**的——刚装载的书
                // 没有排版结果，旧判据只看章序是否相同，装载后章序恰好相等就跳过
                // openChapter，接着 `curTextChapter ?: return` 直接把命令吞掉。
                val chapterIndex = chapter.index
                // 排版就绪 = 章号对上 **且** curTextChapter 已完成。
                // 12-09（复核必修2）：「等排版」的循环原先写在 if **里面**，于是
                // 「章序已对上、但排版还没跑完」（用户刚点开该章）这条常见路径既不
                // openChapter 也不等待，直接拿半成品章去找页 → 返回 -1 → 静默丢弃，
                // 用户侧就是「点了没反应」。现在先等，超时再主动 openChapter 一次，
                // 然后再等一轮；仍不就绪才放弃。
                var layoutWaited = 0
                while (layoutWaited < 60 &&
                    (ReadBook.curTextChapter == null ||
                        ReadBook.curTextChapter?.isCompleted != true ||
                        ReadBook.durChapterIndex != chapterIndex)
                ) {
                    // 0 拍：章号不对才切章（章号已对就别重复 open，免得打断正在跑的排版）
                    // 30 拍（1.5 秒）：还没就绪 → 再推一次，救「排版压根没触发」的情况
                    if ((layoutWaited == 0 && ReadBook.durChapterIndex != chapterIndex) ||
                        layoutWaited == 30
                    ) {
                        withContext(Dispatchers.Main) {
                            ReadBook.openChapter(chapterIndex, 0)
                        }
                    }
                    delay(50)
                    layoutWaited++
                }
                if (ReadBook.curTextChapter == null || ReadBook.curTextChapter?.isCompleted != true) {
                    // 3 秒还没排完：不再死等，用「已排版部分」继续尝试（旧行为），
                    // 但留一行痕迹——用户报「点了没反应」时能立刻分清是排版还是定位。
                    AppLog.putDebug(
                        "朗读命令: 等排版 3 秒仍未完成（章=$chapterTitle 章序=$chapterIndex），" +
                            "按现有排版继续尝试"
                    )
                }
                val textChapter = ReadBook.curTextChapter ?: return@launch

                // 段号 → 页内偏移。段表口径与朗读服务一致（整章段落，pageSplit=false）
                val pageIndex = findPageOfSegment(textChapter, segIndex)
                if (pageIndex < 0) {
                    AppLog.putDebug("朗读命令定位段落失败: seg=$segIndex pages=${textChapter.pageSize}")
                    return@launch
                }
                // ===== 12-14（用户实报「点从当前段朗读，有时不从当前段开始」）：改走段号定位 =====
                //
                // ## 旧写法为什么必然偶发落错（真机 12-14 08:38:38 实锤）
                // 旧链路 = 「段号 → 所在页 → 页内偏移（paraStart − pageStart）→ 服务按
                // 「页起点 + 偏移」反查段号」。只要目标段**从上一页跨过来**（半截段），
                // 它的段首就在上一页：`paraStart − pageStart` 是**负数**，被 coerceAtLeast(0)
                // 截成 0 ⇒ 落点变成「本页第一段」。日志实证：命令 seg=31，实际从 29、30 念起
                // （`nowSpeak=29/30`，而命令行写着 seg=31 startPos=55）。
                // 同一段点击两次还会一次落 29、一次落 30 —— 用户看到的就是「有时候不从当前段读」。
                //
                // ## 新写法：直接给「段号」，让服务用段表反算起点
                // 服务里早就有这条权威通道（`startParagraph`，段落小喇叭一直用它）：
                // `nowSpeak = startParagraph - 1; readAloudNumber = 段表累加`。
                // 段表是整章段落的连续表，段号与日志里的 paraIndex 同口径（0-based），
                // 不存在「页边界」这个中间层 ⇒ 跨页段也恒落在段首。
                // pageIndex 仍按段首字符位置取（用于服务里的页联动/方案B），
                // 取法用 getPageIndexByCharIndex(段首)，保证「页起点 ≤ 段起点」，
                // 服务侧就不会把它判成半截段再往后跳一段。
                val paraStart = paragraphStartPos(textChapter, segIndex)
                val pageStart = textChapter.getReadLength(pageIndex)
                val startPos = 0
                // 段首所在页（不是「含该段任意一行」的页）：跨页段取段首那一页，
                // 这样服务里的「半截段」判据（页起点 > 段起点）恒不成立。
                val startPage = textChapter.getPageIndexByCharIndex(paraStart)
                    .takeIf { it >= 0 } ?: pageIndex

                // ===== 12-09（点卡起读）：查旁挂表，把「该笔起点毫秒」算出来 =====
                // 表键 = 该段缓存文件名。**必须与写入侧完全同源**：
                // 段文本按 newReadAloud 同一公式取（getNeedReadAloud(0,false,0) 拆行），
                // 文件名走 TtsCacheFileName.sysTts 同一函数——两处各写一遍必漂移。
                // 命中 → startAtMs > 0，播放时 seek 到该笔；未命中 → 0，整段从段首读
                //（旧缓存没有表 / UTTS 未升级 / 文本改写匹配不上，都走这里）。
                val segRawText = textChapter.getNeedReadAloud(0, false, 0)
                    .split("\n")
                    .filter { it.isNotEmpty() }
                    .getOrNull(segIndex) ?: ""
                val cacheFile = io.legado.app.service.TtsCacheFileName.sysTts(
                    // 缓存键章名恒用**原始章名**（synthesizeSingle：`textChapter.chapter.title`）；
                    // textChapter.title 是替换/修复后的显示章名，键会漂移成永远查不到。
                    title = textChapter.chapter.title,
                    content = segRawText,
                    index = segIndex,
                ) + ".wav"
                // ⚠️ 必须带 `.wav`：旁挂表的键是 **缓存文件全名**（含扩展名）。
                // 写入侧递的是 `cacheFile.name`（getCacheFileForText = 目录 + "<名>.wav"），
                // UTTS 就照这个名字写成 `segmap/<名>.wav.json`；sysTts() 返回的是**不带扩展名**
                // 的裸名，直接拿去查会永远落空（静默退回段首，症状=「点第2笔还是从段首念」）。
                // coerceAtLeast(0)：findStartMs 未命中返回 -1，这里归一成 0（=从段首），
                // 别把哨兵值透传给服务（虽然服务判 >0，但留着会让日志/排查看不出区别）。
                val startAtMs = if (segText.isNotBlank()) {
                    io.legado.app.help.SegMapFile.startMsOfPen(cacheFile, penIndex, segText)
                        .also {
                            AppLog.putDebug(
                                "朗读命令分笔定位: seg=$segIndex pen=$penIndex " +
                                    "表=${if (it >= 0) "命中" else "未命中"} startMs=$it"
                            )
                        }
                        .coerceAtLeast(0)   // -1（未命中）归一成 0，哨兵值不透传给服务
                } else 0

                if (singleParagraph) {
                    // 「重新合成」：先删本 App 自己的该段 wav，否则会直接播旧音频
                    runCatching {
                        AudioCacheIndicatorManager.clearChapterState()
                        AudioCacheIndicatorManager.scanChapter(textChapter)
                        AudioCacheIndicatorManager.deleteCache(textChapter, segIndex + 1)
                    }
                }

                withContext(Dispatchers.Main) {
                    ReadAloud.play(
                        context = appCtx,
                        play = true,
                        pageIndex = startPage,
                        startPos = startPos,
                        singleParagraph = singleParagraph,
                        continueFromParagraph = !singleParagraph,
                        startAtMs = startAtMs,
                        // 12-17：偏移归属段 + 笔序显式随命令传下去（见 ReadAloud.play 注释）。
                        // 服务侧不再自行绑定、也不再用播放位置反推笔号起播高亮。
                        penIndex = penIndex,
                        startAtMsSeg = segIndex,
                        // 12-14：段号定位（1-based，与 TextLine.paragraphNum 同口径）。
                        // 这是「从当前段朗读」落点唯一权威的入口，见上方注释。
                        startParagraph = segIndex + 1,
                    )
                }
                started.set(true)
                AppLog.putDebug(
                    "朗读命令已执行: $book / $chapterTitle seg=$segIndex pen=$penIndex " +
                        "page=$startPage paraStart=$paraStart pageStart=$pageStart " +
                        "single=$singleParagraph startAtMs=$startAtMs startAtMsSeg=$segIndex"
                )
            }.onFailure {
                AppLog.putDebug("朗读命令执行失败: ${it.localizedMessage}")
            }
        }
    }

    /** 按书名 + 章标题反查章节（日志行不带章序，章标题是唯一可用的键）。 */
    private suspend fun resolveChapter(
        bookName: String,
        chapterTitle: String,
    ): io.legado.app.data.entities.BookChapter? = withContext(Dispatchers.IO) {
        val book = ReadBook.book ?: return@withContext null
        val list = appDb.bookChapterDao.getChapterList(book.bookUrl)
        // 先精确匹配，再退一步按「去掉空白后相等」（日志里的章名可能被清洗过）
        list.firstOrNull { it.title == chapterTitle }
            ?: list.firstOrNull {
                it.title.replace(Regex("\\s+"), "") == chapterTitle.replace(Regex("\\s+"), "")
            }
    }

    /** 段号 → 所在页下标；找不到返回 -1。 */
    private fun findPageOfSegment(
        textChapter: io.legado.app.ui.book.read.page.entities.TextChapter,
        segIndex: Int,
    ): Int {
        // 段号口径：日志里的 paraIndex 是 0-based（contentList 下标），
        // 而 TextLine.paragraphNum / TextParagraph.num 是 1-based，故 +1 比对。
        val targetNum = segIndex + 1
        for (i in 0 until textChapter.pageSize) {
            val page = textChapter.getPage(i) ?: continue
            if (page.lines.any { it.paragraphNum == targetNum }) return i
        }
        return -1
    }

    /** 该段在整章段表里的字符起点（跨页段取段首）。 */
    private fun paragraphStartPos(
        textChapter: io.legado.app.ui.book.read.page.entities.TextChapter,
        segIndex: Int,
    ): Int {
        val paragraph = textChapter.getParagraphs(false)
            .firstOrNull { it.num == segIndex + 1 }
            ?: return 0
        return paragraph.firstLine.chapterPosition
    }
}
