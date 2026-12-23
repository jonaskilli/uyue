package io.legado.app.model

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.PageAnim.scrollPageAnim
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.ReadRecord
import io.legado.app.help.AppWebDav
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.QuoteFix
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isPdf
import io.legado.app.help.book.isSameNameAuthor
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.book.update
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.globalExecutor
import io.legado.app.model.localBook.TextFile
import io.legado.app.model.webBook.WebBook
import io.legado.app.service.AiChapterFixService
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.CacheBookService
import io.legado.app.ui.book.read.page.AudioCacheIndicatorManager
import io.legado.app.ui.book.read.page.DialogRoleManager
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.book.read.page.provider.LayoutProgressListener
import io.legado.app.ui.book.toc.AiCacheFileUtil
import io.legado.app.utils.FileUtils
import io.legado.app.utils.postEvent
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min


@Suppress("MemberVisibilityCanBePrivate")
object ReadBook : CoroutineScope by MainScope() {
    var book: Book? = null
    var callBack: CallBack? = null
    var inBookshelf = false
    var chapterSize = 0
    var simulatedChapterSize = 0
    var durChapterIndex = 0
    var durChapterPos = 0
    var isLocalBook = true
    var chapterChanged = false
    var prevTextChapter: TextChapter? = null
    var curTextChapter: TextChapter? = null
    var nextTextChapter: TextChapter? = null
    var bookSource: BookSource? = null
    var msg: String? = null
    private val loadingChapters = arrayListOf<Int>()
    private val readRecord = ReadRecord()
    private val chapterLoadingJobs = ConcurrentHashMap<Int, Coroutine<*>>()
    private val prevChapterLoadingLock = Mutex()
    private val curChapterLoadingLock = Mutex()
    private val nextChapterLoadingLock = Mutex()
    var readStartTime: Long = System.currentTimeMillis()

    /* TTS 文本 JSON 上次保存状态（含净化开关，勾选变化要重新净化写入 data.json） */
    private var lastSavedBookName: String? = null

    /** 12-11：上一次「因正在朗读别的书而跳过写 data.json」时打开的书 url（只用于日志去噪）。 */
    private var lastDataJsonSkipBook: String? = null
    private var lastSavedChapterIndex: Int = -1
    private var lastSavedFixQuote: Boolean? = null
    private var lastSavedReSegment: Boolean? = null

    /**
     * 12-23（合并落盘）：上一次成功写进 data.json 的那版「原文窗口」签名。
     *
     * 病：切章/起读的那一瞬间有三条路径都要写这份文件——`contentLoadFinish` 加载完成、
     * `newReadAloud` 的 force 落盘、`saveRead` 之后的异步刷新；三者算出来的窗口常常
     * **逐字相同**（同一本书、同一当前章、同一个 5 章窗口）。真机日志实测 12-23
     * 16:30:50.550 / 51.233 / 51.808 连写三笔同一内容，各 250/683/575ms
     *（读 5 章正文 → 20+ 条正则净化 → 写 /sdcard 走 FUSE）。
     * 这笔开销压在换章关键路径上：当日 9 次切章 1.40~2.18s，其中约 1.0s 是重复落盘。
     *
     * 为什么用原文签名、而不是「名字+章号+时间窗」：章节补齐（实收 4/5 → 5/5）、
     * 换源改写都只改正文、不改名字章号，签名能把它们分辨出来，不会吞掉该写的内容；
     * 反之签名相同就说明窗口里每章正文逐字相同，净化与写盘不可能产出别的结果。
     * 前一遍取正文只多花一次读盘（5 章 ≈ 20ms），却省掉 20+ 条正则与一次 FUSE 写。
     * null = 没有可信记录（含被 [invalidateTtsTextJson] 作废、被别的写盘路径顶掉）。
     */
    private var lastDataJsonSig: String? = null

    /**
     * 12-12：data.json 写入专用锁（复核建议）。
     * 为什么不用 @Synchronized（锁 ReadBook 单例）：
     * saveTtsTextJson 现在跑在 IO 上，持锁可达数秒（读 5 章正文 + 正则 + 写盘）；
     * 而 ReadBook 上另有 addLoading / removeLoading / contentLoadFinish / upToc
     * 四个 @Synchronized，其中 contentLoadFinish 是**每章加载必经**——若共用一把锁，
     * 新章排版/显示会被推迟到落盘结束（正是「反复换书」时最容易撞见的时序回归）。
     * 这里只串「data.json 的读-改-写」，不占单例监视器，两件事互不牵连。
     */
    private val dataJsonLock = Any()

    /* 跳转进度前进度记录 */
    var lastBookProgress: BookProgress? = null

    /* web端阅读进度记录 */
    var webBookProgress: BookProgress? = null

    var preDownloadTask: Job? = null
    val downloadedChapters = hashSetOf<Int>()
    val downloadFailChapters = hashMapOf<Int, Int>()
    var contentProcessor: ContentProcessor? = null
    val downloadScope = CoroutineScope(SupervisorJob() + IO)
    val preDownloadSemaphore = Semaphore(2)
    val executor = globalExecutor

    fun resetData(book: Book) {
        // 换书：旧书没跑完的自动分析立即作废，避免切章后还往旧书正文里写回
        ReadBook.book?.bookUrl
            ?.takeIf { it.isNotBlank() && it != book.bookUrl }
            ?.let { AiChapterFixService.cancelForBook(it) }
        ReadBook.book = book
        readRecord.bookName = book.name
        readRecord.readTime = appDb.readRecordDao.getReadTime(book.name) ?: 0
        chapterSize = appDb.bookChapterDao.getChapterCount(book.bookUrl)
        simulatedChapterSize = if (book.readSimulating()) {
            book.simulatedTotalChapterNum()
        } else {
            chapterSize
        }
        contentProcessor = ContentProcessor.get(book)
        durChapterIndex = book.durChapterIndex
        durChapterPos = book.durChapterPos
        isLocalBook = book.isLocal
        clearTextChapter()
        callBack?.upContent()
        callBack?.upMenuView()
        callBack?.upPageAnim()
        upWebBook(book)
        lastBookProgress = null
        webBookProgress = null
        TextFile.clear()
        synchronized(this) {
            loadingChapters.clear()
            downloadedChapters.clear()
            downloadFailChapters.clear()
        }
    }

    fun upData(book: Book) {
        ReadBook.book = book
        chapterSize = appDb.bookChapterDao.getChapterCount(book.bookUrl)
        simulatedChapterSize = if (book.readSimulating()) {
            book.simulatedTotalChapterNum()
        } else {
            chapterSize
        }
        if (durChapterIndex != book.durChapterIndex) {
            durChapterIndex = book.durChapterIndex
            durChapterPos = book.durChapterPos
            clearTextChapter()
        }
        if (curTextChapter?.isCompleted == false) {
            curTextChapter = null
        }
        if (nextTextChapter?.isCompleted == false) {
            nextTextChapter = null
        }
        if (prevTextChapter?.isCompleted == false) {
            prevTextChapter = null
        }
        callBack?.upMenuView()
        upWebBook(book)
        synchronized(this) {
            loadingChapters.clear()
            downloadedChapters.clear()
            downloadFailChapters.clear()
        }
    }

    fun upWebBook(book: Book) {
        if (book.isLocal) {
            bookSource = null
            if (book.getImageStyle().isNullOrBlank() && (book.isImage || book.isPdf)) {
                book.setImageStyle(Book.imgStyleFull)
            }
        } else {
            appDb.bookSourceDao.getBookSource(book.origin)?.let {
                bookSource = it
                SourceCallBack.callBackBook(SourceCallBack.START_READ, it, book, curTextChapter?.chapter)
                if (book.getImageStyle().isNullOrBlank()) {
                    var imageStyle = it.getContentRule().imageStyle
                    if (imageStyle.isNullOrBlank() && (book.isImage || book.isPdf)) {
                        imageStyle = Book.imgStyleFull
                    }
                    book.setImageStyle(imageStyle)
                    if (imageStyle.equals(Book.imgStyleSingle, true)) {
                        book.setPageAnim(0)
                    }
                }
            } ?: let {
                bookSource = null
            }
        }
    }

    fun upReadBookConfig(book: Book) {
        val oldIndex = ReadBookConfig.styleSelect
        ReadBookConfig.isComic = book.isImage
        if (oldIndex != ReadBookConfig.styleSelect) {
            postEvent(EventBus.UP_CONFIG, arrayListOf(1, 2, 5))
            if (AppConfig.readBarStyleFollowPage) {
                postEvent(EventBus.UPDATE_READ_ACTION_BAR, true)
            }
        }
    }

    fun setProgress(progress: BookProgress) {
        if (progress.durChapterIndex < chapterSize &&
            (durChapterIndex != progress.durChapterIndex
                    || durChapterPos != progress.durChapterPos)
        ) {
            durChapterIndex = progress.durChapterIndex
            durChapterPos = progress.durChapterPos
            rescheduleAiChapterFix()
            saveRead()
            clearTextChapter()
            callBack?.upContent()
            loadContent(resetPageOffset = true)
        }
    }

    //暂时保存跳转前进度
    fun saveCurrentBookProgress() {
        if (lastBookProgress != null) return //避免进度条连续跳转不能覆盖最初的进度记录
        lastBookProgress = book?.let { BookProgress(it) }
    }

    //恢复跳转前进度
    fun restoreLastBookProgress() {
        lastBookProgress?.let {
            setProgress(it)
            lastBookProgress = null
        }
    }

    fun clearTextChapter() {
        clearExpiredChapterLoadingJob(true)
        prevTextChapter = null
        curTextChapter = null
        nextTextChapter = null
    }

    /**
     * 章节正文被外部改写后（例如 AI 处理章节），
     * 丢弃该章已经排好版的旧内容，重新从缓存里读一遍，
     * 否则界面会一直显示修改前的正文，要重启 APP 才能看到改动。
     *
     * 只处理当前章和前后一章（阅读器只缓存这三章）。
     */
    fun reloadChapter(index: Int) {
        if (book == null) return
        if (index !in durChapterIndex - 1..durChapterIndex + 1) return
        // 取消该章可能仍在跑的旧加载：否则 addLoading 会把新的加载直接挡掉
        chapterLoadingJobs.remove(index)?.cancel()
        removeLoading(index)
        when (index) {
            durChapterIndex -> {
                // 正在显示的章节：重新排版，保持阅读进度
                loadContent(index, upContent = true, resetPageOffset = false)
            }

            durChapterIndex + 1 -> {
                nextTextChapter = null
                loadContent(index, upContent = false)
            }

            else -> {
                prevTextChapter = null
                loadContent(index, upContent = false)
            }
        }
    }

    /**
     * 外部清空 AI 缓存后重挂当前章标注（11-28）。
     *
     * 目录页「删除全部AI缓存」/单章删除、朗读设置的「删除本章角色缓存」删的是
     * 磁盘 json，而标注是挂在已排版 TextChapter 的行对象上的。清空后若不重挂，
     * 旧标注会一直留在屏上，要等切章/重启（重排版）才消失——即用户报的
     * 「清空后正文标注不会立马消失」。
     *
     * [loadRoleAnnotations] 内部会 clearChapterCache 再 attachAnnotations；
     * attachAnnotations 在缓存为空时清空各行标注，故这里直接复用。
     */
    fun reloadRoleAnnotations() {
        loadRoleAnnotations(curTextChapter)
    }

    /**
     * 异步加载指定章节的角色标注，并在完成后刷新视图。
     * 切换章节时调用，可确保读取到 AI 最新保存的数据。
     */
    private fun loadRoleAnnotations(textChapter: TextChapter?) {
        if (!AppConfig.showRoleAnnotation) return
        textChapter ?: return
        val bookName = book?.name ?: return
        // 11-21 20:3x：缓存目录观察器随书挂载（切书自动挪目标目录）。
        // 内部判 watchedBook 同目录直接返回，幂等零开销；观察器常驻期间
        // 朗读脚本/分析服务写盘即触发防抖重挂（即时显示标注）。
        DialogRoleManager.watchBook(bookName)
        Coroutine.async(this) {
            DialogRoleManager.clearChapterCache(bookName, textChapter.title)
            DialogRoleManager.attachAnnotations(textChapter, bookName)
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                callBack?.upContent()
            }
        }
    }

    /**
     * 异步扫描当前章节的音频缓存状态，并刷新视图。
     */
    fun loadAudioCacheIndicators(textChapter: TextChapter?) {
        // 11-21：开关关闭时清掉已画的标记再刷新视图——此前直接 return，
        // 关开关后旧标记残留到下次翻页（用户关了开关图标还在）。
        // 开关路径（READ_ALOUD_AUDIO_CACHE_REFRESH 事件）开着时会走完整重扫。
        if (!AppConfig.showAudioCacheIndicator) {
            textChapter?.pages?.forEach { page ->
                page.lines.forEach { line ->
                    line.hasAudioCache = false
                }
            }
            callBack?.upContent()
            return
        }
        textChapter ?: return
        Coroutine.async(this) {
            AudioCacheIndicatorManager.scanChapter(textChapter)
            textChapter.pages.forEach { page ->
                page.lines.forEach { line ->
                    if (line.paragraphNum > 0) {
                        // 不再依赖 audioParagraphIndex 判断首行；
                        // 只要有 paragraphNum 就查缓存，绘制时再用 indentSize 限制只画首行。
                        line.audioParagraphIndex = line.paragraphNum
                        line.hasAudioCache = AudioCacheIndicatorManager.hasCache(line.paragraphNum)
                    }
                }
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                callBack?.upContent()
            }
        }
    }

    fun clearSearchResult() {
        curTextChapter?.clearSearchResult()
        prevTextChapter?.clearSearchResult()
        nextTextChapter?.clearSearchResult()
    }

    fun uploadProgress(toast: Boolean = false, successAction: (() -> Unit)? = null) {
        book?.let {
            launch(IO) {
                AppWebDav.uploadBookProgress(it, toast) {
                    successAction?.invoke()
                }
                ensureActive()
                it.update()
            }
        }
    }

    /**
     * 同步阅读进度
     * 如果当前进度快于服务器进度或者没有进度进行上传，如果慢与服务器进度则执行传入动作
     */
    fun syncProgress(
        newProgressAction: ((progress: BookProgress) -> Unit)? = null,
        uploadSuccessAction: (() -> Unit)? = null,
        syncSuccessAction: (() -> Unit)? = null
    ) {
        if (!AppConfig.syncBookProgress) return
        val book = book ?: return
        Coroutine.async {
            AppWebDav.getBookProgress(book)
        }.onError {
            AppLog.put("拉取阅读进度失败", it)
        }.onSuccess { progress ->
            // 云端进度是本机自己之前传的 → 用户主动退回重看章节，属正常行为。
            // 既不弹窗打断，也不拿云端旧位置覆盖用户当前选择；以本地为准。
            if (progress != null && progress.isFromSameDevice()) {
                return@onSuccess
            }
            if (progress == null || progress.durChapterIndex < book.durChapterIndex ||
                (progress.durChapterIndex == book.durChapterIndex
                        && progress.durChapterPos < book.durChapterPos)
            ) {
                // 服务器没有进度或者进度比服务器快，上传现有进度
                Coroutine.async {
                    AppWebDav.uploadBookProgress(BookProgress(book), uploadSuccessAction)
                    book.update()
                }
            } else if (progress.durChapterIndex > book.durChapterIndex ||
                progress.durChapterPos > book.durChapterPos
            ) {
                // 进度比服务器慢，执行传入动作
                newProgressAction?.invoke(progress)
            } else {
                syncSuccessAction?.invoke()
            }
        }
    }

    fun upReadTime() {
        if (!AppConfig.enableReadRecord) {
            return
        }
        executor.execute {
            readRecord.readTime = readRecord.readTime + System.currentTimeMillis() - readStartTime
            readStartTime = System.currentTimeMillis()
            readRecord.lastRead = System.currentTimeMillis()
            appDb.readRecordDao.insert(readRecord)
        }
    }

    fun upMsg(msg: String?) {
        if (ReadBook.msg != msg) {
            ReadBook.msg = msg
            callBack?.upContent()
        }
    }

    fun moveToNextPage(): Boolean {
        var hasNextPage = false
        curTextChapter?.let {
            val nextPagePos = it.getNextPageLength(durChapterPos)
            if (nextPagePos >= 0) {
                hasNextPage = true
                it.getPage(durPageIndex)?.removePageAloudSpan()
                durChapterPos = nextPagePos
                callBack?.cancelSelect()
                callBack?.upContent()
                saveRead(true)
                // 仅滚动模式跳过（同 setPageIndex）
                if (!isScroll) {
                    loadRoleAnnotations(curTextChapter)
                    loadAudioCacheIndicators(curTextChapter)
                }
            }
        }
        return hasNextPage
    }

    fun moveToPrevPage(): Boolean {
        var hasPrevPage = false
        curTextChapter?.let {
            val prevPagePos = it.getPrevPageLength(durChapterPos)
            if (prevPagePos >= 0) {
                hasPrevPage = true
                durChapterPos = prevPagePos
                callBack?.upContent()
                saveRead(true)
                // 仅滚动模式跳过（同 setPageIndex）
                if (!isScroll) {
                    loadRoleAnnotations(curTextChapter)
                    loadAudioCacheIndicators(curTextChapter)
                }
            }
        }
        return hasPrevPage
    }

    /**
     * 章节切换的统一钩子：先停掉上一章预热出来、还没跑完的自动分析（不写回、不落盘），
     * 再按新章号重新排一轮。手动翻页、进度条/目录跳章、朗读自动切章都会经过这里。
     * 调度在单例服务里完成，锁屏、关屏、阅读界面销毁都不受影响。
     */
    private fun rescheduleAiChapterFix() {
        AiChapterFixService.onChapterChanged()
    }

    fun moveToNextChapter(upContent: Boolean, upContentInPlace: Boolean = true): Boolean {
        if (durChapterIndex < simulatedChapterSize - 1) {
            durChapterPos = 0
            durChapterIndex++
            rescheduleAiChapterFix()
            clearExpiredChapterLoadingJob()
            prevTextChapter = curTextChapter
            curTextChapter = nextTextChapter
            nextTextChapter = null
            if (curTextChapter == null) {
                AppLog.putDebug("moveToNextChapter-章节未加载,开始加载")
                if (upContentInPlace) callBack?.upContent()
                loadContent(durChapterIndex, upContent, resetPageOffset = false)
            } else if (upContent && upContentInPlace) {
                AppLog.putDebug("moveToNextChapter-章节已加载,刷新视图")
                callBack?.upContent()
            }
            loadContent(durChapterIndex.plus(1), upContent, false)
            saveRead()
            callBack?.upMenuView()
            AppLog.putDebug("moveToNextChapter-curPageChanged()")
            curPageChanged()
            // 切章补全：用「离开的那一章」（durChapterIndex-1）的正文与姓名补档案
            AiProfileService.onChapterSwitched(book?.name.orEmpty(), durChapterIndex - 1)
            loadRoleAnnotations(curTextChapter)
            loadAudioCacheIndicators(curTextChapter)
            return true
        } else {
            AppLog.putDebug("跳转下一章失败,没有下一章")
            return false
        }
    }

    suspend fun moveToNextChapterAwait(
        upContent: Boolean,
        upContentInPlace: Boolean = true
    ): Boolean {
        if (durChapterIndex < simulatedChapterSize - 1) {
            durChapterPos = 0
            durChapterIndex++
            rescheduleAiChapterFix()
            clearExpiredChapterLoadingJob()
            prevTextChapter = curTextChapter
            curTextChapter = nextTextChapter
            nextTextChapter = null
            if (curTextChapter == null) {
                AppLog.putDebug("moveToNextChapter-章节未加载,开始加载")
                if (upContentInPlace) callBack?.upContentAwait()
                loadContentAwait(durChapterIndex, upContent, resetPageOffset = false)
            } else if (upContent && upContentInPlace) {
                AppLog.putDebug("moveToNextChapter-章节已加载,刷新视图")
                callBack?.upContentAwait()
            }
            loadContent(durChapterIndex.plus(1), upContent, false)
            saveRead()
            callBack?.upMenuView()
            AppLog.putDebug("moveToNextChapter-curPageChanged()")
            curPageChanged()
            // 切章补全：用「离开的那一章」（durChapterIndex-1）的正文与姓名补档案
            AiProfileService.onChapterSwitched(book?.name.orEmpty(), durChapterIndex - 1)
            loadRoleAnnotations(curTextChapter)
            loadAudioCacheIndicators(curTextChapter)
            return true
        } else {
            AppLog.putDebug("跳转下一章失败,没有下一章")
            return false
        }
    }

    fun moveToPrevChapter(
        upContent: Boolean,
        toLast: Boolean = true,
        upContentInPlace: Boolean = true
    ): Boolean {
        if (durChapterIndex > 0) {
            // 11-20 尾巴页规则2：向前跨章 = 从后往前到达。落点由 toLast 决定：
            // toLast=true 落上一章末尾（章末半截段，须整读段首，不许被规则1跳章），
            // 置一次性标志让服务端 newReadAloud 放行；toLast=false 落章头，不涉及。
            // 服务未运行（instance=null）时标志无人消费，无害。
            if (toLast) {
                BaseReadAloudService.instance?.markReverseTailArrival()
            }
            durChapterPos = if (toLast) prevTextChapter?.lastReadLength ?: Int.MAX_VALUE else 0
            durChapterIndex--
            rescheduleAiChapterFix()
            clearExpiredChapterLoadingJob()
            nextTextChapter = curTextChapter
            curTextChapter = prevTextChapter
            prevTextChapter = null
            if (curTextChapter == null) {
                if (upContentInPlace) callBack?.upContent()
                loadContent(durChapterIndex, upContent, resetPageOffset = false)
            } else if (upContent && upContentInPlace) {
                callBack?.upContent()
            }
            loadContent(durChapterIndex.minus(1), upContent, false)
            saveRead()
            callBack?.upMenuView()
            curPageChanged()
            // 切章补全：用「离开的那一章」（本次是往后翻，即 index+1）的正文与姓名补档案
            AiProfileService.onChapterSwitched(book?.name.orEmpty(), durChapterIndex + 1)
            loadRoleAnnotations(curTextChapter)
            loadAudioCacheIndicators(curTextChapter)
            return true
        } else {
            return false
        }
    }

    fun skipToPage(index: Int, success: (() -> Unit)? = null) {
        durChapterPos = curTextChapter?.getReadLength(index) ?: index
        callBack?.upContent {
            success?.invoke()
        }
        curPageChanged()
        saveRead(true)
        loadRoleAnnotations(curTextChapter)
        loadAudioCacheIndicators(curTextChapter)
    }

    fun setPageIndex(index: Int) {
        recycleRecorders(durPageIndex, index)
        durChapterPos = curTextChapter?.getReadLength(index) ?: index
        saveRead(true)
        curPageChanged(true)
        // 仅滚动模式跳过：fling 连续翻页时重复扫描(listFiles)+重绑(遍历行列)
        // 会触发 upContent 重绘导致掉帧，进而 fling 跳过多页。
        // 其他模式为离散翻页，需正常刷新姓名/小喇叭。
        if (!isScroll) {
            loadRoleAnnotations(curTextChapter)
            loadAudioCacheIndicators(curTextChapter)
        }
    }

    fun recycleRecorders(beforeIndex: Int, afterIndex: Int) {
        if (!AppConfig.optimizeRender) {
            return
        }
        executor.execute {
            val textChapter = curTextChapter ?: return@execute
            if (afterIndex > beforeIndex) {
                textChapter.getPage(afterIndex - 2)?.recycleRecorders()
            }
            if (afterIndex < beforeIndex) {
                textChapter.getPage(afterIndex + 3)?.recycleRecorders()
            }
        }
    }

    fun openChapter(
        index: Int,
        durChapterPos: Int = 0,
        upContent: Boolean = true,
        success: (() -> Unit)? = null
    ) {
        if (index < chapterSize) {
            clearTextChapter()
            if (upContent) callBack?.upContent()
            durChapterIndex = index
            rescheduleAiChapterFix()
            ReadBook.durChapterPos = durChapterPos
            saveRead()
            loadContent(resetPageOffset = true) {
                success?.invoke()
            }
        }
    }

    /**
     * 一次性标记：**抑制下一次「翻页跟随」重定位**。
     *
     * 场景（11-14 晚，方案B 的自我触发）：点朗读时服务端已经把落点定在「该页第一段的
     * 段首」；若这个段首在**上一页**（半截段），syncPageToReadAloudNumber 会把页面翻过去，
     * 而翻页本身会触发 curPageChanged → readAloud(fromPageTurn=true)，反过来按
     * 「新页的页首」重新定位——落点从「段25 段首」被改回「段24 的后半截」，
     * 方案B 白翻一趟还念错了段。
     *
     * 故方案B 翻页前把它置 true，curPageChanged 消费一次即清（**无论走哪条分支都清**，
     * 避免残留成「某次手动翻页不重新定位」）。
     *
     * 手动翻页、自动朗读翻页从不设置它，行为完全不变——连续翻页照样一页页往下走。
     */
    var suppressNextPageTurnReadAloud = false

    /**
     * 当前页面变化
     *
     * @param fromLayoutFinish 这次「页面变化」是**排版完成**顺带触发的，不是用户翻页。
     *
     * 12-17 修（用户实报「朗读中点进阅读，就从当前章开头重新读了」）：排版完成
     * （[contentLoadFinish] / [contentLoadFinishAwait] 末尾）也会调本函数，而它原来
     * 与手动翻页**共用**「翻页跟随」分支 ⇒ 一进页面就按「界面当时的页号」重算朗读落点。
     * 那一刻页号往往是 0/旧值（界面还没收到 TTS_PROGRESS，真机日志里迟了 28ms），
     * `getReadLength(0)=0` ⇒ 从本章第一段重读（03:10:20 实锤：`readAloudNumber=0`
     * 与 `nowSpeak=0` 同一秒出现）。
     *
     * 进页面时方向本来就与翻页相反：该让**页面跟声音**（TTS_PROGRESS /
     * syncPageToReadAloudNumber），不是让声音跟页面。故：
     *   · 排版完成 + 服务正读当前章 ⇒ 只刷新界面，不重发 play；
     *   · 排版完成但服务读的是**别的章**（自动切章后新章排好）⇒ 仍走翻页跟随，
     *     保留「切章后从新章起播」这条既有链路。
     */
    private fun curPageChanged(
        pageChanged: Boolean = false,
        fromLayoutFinish: Boolean = false
    ) {
        // 先消费一次性标记：下面无论走哪个分支都必须清掉，否则残留会让
        // 之后某次真正的翻页跟随被误跳过（例如滚动模式走的是 pause 分支）。
        val suppressReadAloud = suppressNextPageTurnReadAloud
        suppressNextPageTurnReadAloud = false
        callBack?.pageChanged()
        curTextChapter?.let {
            if (BaseReadAloudService.isRun && it.isCompleted) {
                val scrollPageAnim = pageAnim() == 3
                if (scrollPageAnim && pageChanged) {
                    ReadAloud.pause(appCtx)
                } else if (suppressReadAloud) {
                    // 这次翻页是「点朗读后为对齐段首」自己翻的：落点已由服务端定在
                    // 段首，不能再按新页页首重新定位（那样会从上一段的尾巴念起）。
                    AppLog.putDebug("翻页跟随抑制: 方案B对齐段首页的这次翻页，跳过重定位")
                } else if (fromLayoutFinish && BaseReadAloudService.isReadingCurrentChapter()) {
                    // 12-17：排版完成、服务正读本章 ⇒ 不是翻页，别拿当前页号重算落点。
                    // 界面位置由随后的 TTS_PROGRESS / republishTtsProgress 拉过来。
                    AppLog.putDebug(
                        "翻页跟随抑制: 排版完成且朗读正在本章" +
                            "（第${durChapterIndex + 1}章），改由进度推送给页面定位"
                    )
                } else {
                    // 翻页跟随：落点段还没读过，必须从段首照读（不再跳过当前段）
                    readAloud(!BaseReadAloudService.pause, fromPageTurn = true)
                }
            }
        }
        upReadTime()
        preDownload()
    }

    /**
     * 朗读
     *
     * @param fromPageTurn 是否由「翻页跟随」触发（curPageChanged）。
     *   翻页时落点段尚未朗读，服务端不应按「接着上次听」的语义跳过它。
     */
    fun readAloud(
        play: Boolean = true,
        startPos: Int = 0,
        fromPageTurn: Boolean = false,
        pageIndex: Int? = null,
        startParagraph: Int = 0
    ) {
        book ?: return
        val textChapter = curTextChapter ?: return
        if (textChapter.isCompleted) {
            ReadAloud.play(
                appCtx,
                play,
                pageIndex = pageIndex ?: durPageIndex,
                startPos = startPos,
                fromPageTurn = fromPageTurn,
                startParagraph = startParagraph
            )
        }
    }

    /**
     * 当前页数
     */
    val durPageIndex: Int
        get() {
            return curTextChapter?.getPageIndexByCharIndex(durChapterPos) ?: durChapterPos
        }

    /**
     * 是否排版到了当前阅读位置
     */
    val isLayoutAvailable inline get() = durPageIndex >= 0

    val isScroll inline get() = pageAnim() == scrollPageAnim

    val contentLoadFinish get() = curTextChapter != null || msg != null

    /**
     * chapterOnDur: 0为当前页,1为下一页,-1为上一页
     */
    fun textChapter(chapterOnDur: Int = 0): TextChapter? {
        return when (chapterOnDur) {
            0 -> curTextChapter
            1 -> nextTextChapter
            -1 -> prevTextChapter
            else -> null
        }
    }

    /**
     * 加载当前章节和前后一章内容
     * @param resetPageOffset 滚动阅读是否重置滚动位置
     * @param success 当前章节加载完成回调
     */
    fun loadContent(
        resetPageOffset: Boolean,
        success: (() -> Unit)? = null
    ) {
        loadContent(durChapterIndex, resetPageOffset = resetPageOffset) {
            success?.invoke()
        }
        loadContent(durChapterIndex + 1, resetPageOffset = resetPageOffset)
        loadContent(durChapterIndex - 1, resetPageOffset = resetPageOffset)
    }

    fun loadOrUpContent() {
        if (curTextChapter == null) {
            loadContent(durChapterIndex)
        } else {
            callBack?.upContent()
            // 11-20（角色标注补挂）：同一本书重新打开且章节已排好版时，不会走
            // loadContent ⇒ contentLoadFinish 里的 loadRoleAnnotations 不触发。
            // 而角色缓存是朗读过程中由脚本逐段写盘的——读的那一章在「上次排版」
            // 之后又有了新缓存，重进却什么都不挂，用户看到的就是「退出重进没有
            // 标注，要重启才有」（重启会清 TextChapter 强制重排版，挂载才跑）。
            // 这里排版复用，但标注挂载是独立于排版的轻量操作（读一个小 json +
            // 遍历行列），补挂一次即可，与 538a625 整页绘制的兼容性无关。
            loadRoleAnnotations(curTextChapter)
            // 同一本书重新打开（upData 路径）且内容已就绪时，不会走 loadContent，
            // 因此这里主动通知内容加载完成，确保 ReadBookActivity.contentLoadFinish()
            // 能消费 readAloud 等 extra
            callBack?.contentLoadFinish()
        }
        if (nextTextChapter == null) {
            loadContent(durChapterIndex + 1)
        }
        if (prevTextChapter == null) {
            loadContent(durChapterIndex - 1)
        }
    }

    /**
     * 加载章节内容
     * @param index 章节序号
     * @param upContent 是否更新视图
     * @param resetPageOffset 滚动阅读是否重置滚动位置
     * @param success 加载完成回调
     */
    fun loadContent(
        index: Int,
        upContent: Boolean = true,
        resetPageOffset: Boolean = false,
        success: (() -> Unit)? = null
    ) {
        Coroutine.async {
            val book = book!!
            val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index) ?: return@async
            if (addLoading(index)) {
                BookHelp.getContent(book, chapter)?.let {
                    contentLoadFinish(
                        book,
                        chapter,
                        it,
                        upContent,
                        resetPageOffset,
                        success = success
                    )
                } ?: download(
                    downloadScope,
                    chapter,
                    resetPageOffset
                )
            }
        }.onError {
            AppLog.put("加载正文出错\n${it.localizedMessage}")
        }
    }

    suspend fun loadContentAwait(
        index: Int,
        upContent: Boolean = true,
        resetPageOffset: Boolean = false,
        success: (() -> Unit)? = null
    ) = withContext(IO) {
        if (addLoading(index)) {
            try {
                val book = book!!
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index)!!
                val content = BookHelp.getContent(book, chapter) ?: downloadAwait(chapter)
                contentLoadFinishAwait(book, chapter, content, upContent, resetPageOffset)
                success?.invoke()
            } catch (e: Exception) {
                AppLog.put("加载正文出错\n${e.localizedMessage}")
            } finally {
                removeLoading(index)
            }
        }
    }

    /**
     * 下载正文
     */
    private suspend fun downloadIndex(index: Int) {
        if (index < 0) return
        if (index > chapterSize - 1) {
            upToc()
            return
        }
        val book = book ?: return
        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index) ?: return
        if (BookHelp.hasContent(book, chapter)) {
            downloadedChapters.add(chapter.index)
        } else {
            delay(1000)
            if (addLoading(index)) {
                download(downloadScope, chapter, false, preDownloadSemaphore)
            }
        }
    }

    /**
     * 下载正文
     */
    private fun download(
        scope: CoroutineScope,
        chapter: BookChapter,
        resetPageOffset: Boolean,
        semaphore: Semaphore? = null,
        success: (() -> Unit)? = null
    ) {
        val book = book ?: return removeLoading(chapter.index)
        val bookSource = bookSource
        if (bookSource != null) {
            CacheBook.getOrCreate(bookSource, book).download(scope, chapter, semaphore)
        } else {
            val msg = if (book.isLocal) "无内容" else "没有书源"
            contentLoadFinish(
                book,
                chapter,
                "加载正文失败\n$msg",
                resetPageOffset = resetPageOffset,
                success = success
            )
        }
    }

    private suspend fun downloadAwait(chapter: BookChapter): String {
        val book = book!!
        val bookSource = bookSource
        if (bookSource != null) {
            return CacheBook.getOrCreate(bookSource, book).downloadAwait(chapter)
        } else {
            val msg = if (book.isLocal) "无内容" else "没有书源"
            return "加载正文失败\n$msg"
        }
    }

    @Synchronized
    private fun addLoading(index: Int): Boolean {
        if (loadingChapters.contains(index)) return false
        loadingChapters.add(index)
        return true
    }

    @Synchronized
    fun removeLoading(index: Int) {
        loadingChapters.remove(index)
    }

    /**
     * 内容加载完成
     */
    @Synchronized
    fun contentLoadFinish(
        book: Book,
        chapter: BookChapter,
        content: String,
        upContent: Boolean = true,
        resetPageOffset: Boolean,
        canceled: Boolean = false,
        success: (() -> Unit)? = null
    ) {
        removeLoading(chapter.index)
        if (canceled || chapter.index !in durChapterIndex - 1..durChapterIndex + 1) {
            return
        }
        chapterLoadingJobs[chapter.index]?.cancel()
        val job = Coroutine.async(this, start = CoroutineStart.LAZY) {
            val contentProcessor = ContentProcessor.get(book.name, book.origin)
            var displayTitle = chapter.getDisplayTitle(
                contentProcessor.getTitleReplaceRules(),
                book.getUseReplaceRule()
            )
            // 这里只处理**阅读界面显示**用的标题（去引号）。
            // 注意：TextChapter.title 同时是「角色缓存的键」，故显示口径也必须与
            // 脚本写盘 / data.json 首行同源——统一由 AiCacheFileUtil.chapterCacheTitle
            // 提供（内部同样走 getDisplayTitle + QuoteFix.fixTitle）。
            if (book.getFixQuote()) displayTitle = QuoteFix.fixTitle(displayTitle)
            val contents = contentProcessor
                .getContent(book, chapter, content, includeTitle = false)
            ensureActive()
            val textChapter = ChapterProvider.getTextChapterAsync(
                this, book, chapter, displayTitle, contents, simulatedChapterSize
            )
            when (val offset = chapter.index - durChapterIndex) {
                0 -> curChapterLoadingLock.withLock {
                    withContext(Main) {
                        ensureActive()
                        curTextChapter = textChapter
                    }
                    callBack?.upMenuView()
                    var available = false
                    for (page in textChapter.layoutChannel) {
                        val index = page.index
                        if (!available && page.containPos(durChapterPos)) {
                            if (upContent) {
                                callBack?.upContent(offset, resetPageOffset)
                            }
                            available = true
                        }
                        if (upContent && isScroll) {
                            if (max(index - 3, 0) < durPageIndex) {
                                callBack?.upContent(offset, false)
                            }
                        }
                        callBack?.onLayoutPageCompleted(index, page)
                    }
                    if (upContent) callBack?.upContent(offset, !available && resetPageOffset)
                    // 12-17：排版完成不是翻页，别按当前页号反推朗读落点（见 curPageChanged 注释）
                    curPageChanged(fromLayoutFinish = true)
                    callBack?.contentLoadFinish()
                    loadRoleAnnotations(textChapter)
                    loadAudioCacheIndicators(textChapter)
                }

                -1 -> prevChapterLoadingLock.withLock {
                    withContext(Main) {
                        ensureActive()
                        prevTextChapter = textChapter
                    }
                    textChapter.layoutChannel.receiveAsFlow().collect()
                    if (upContent) callBack?.upContent(offset, resetPageOffset)
                }

                1 -> nextChapterLoadingLock.withLock {
                    withContext(Main) {
                        ensureActive()
                        nextTextChapter = textChapter
                    }
                    for (page in textChapter.layoutChannel) {
                        if (page.index > 1) {
                            continue
                        }
                        if (upContent) callBack?.upContent(offset, resetPageOffset)
                    }
                }
            }

            return@async
        }.onError {
            if (it is CancellationException) {
                return@onError
            }
            AppLog.put("ChapterProvider ERROR", it)
            appCtx.toastOnUi("ChapterProvider ERROR:\n${it.stackTraceStr}")
        }.onSuccess {
            success?.invoke()
            // 内容真正加载完成后要重落盘 TTS JSON：正文可能已被 AI 处理章节改写，
            // 不能靠节流变量判断是否需要重写。
            // 换书时当前+前+后三章都会回调这里，「逐章读缓存 + 正则 + 写文件」这段
            // 同步 IO 原本会在主线程跑三遍，是最容易卡住返回手势的一段。
            if (chapter.index == durChapterIndex) {
                // 当前章：立即写一次，保证朗读脚本读到最新窗口。
                // ===== 12-12（ANR 实证）：必须切到 IO =====
                // 真机 ANR 栈（01:53:28 / 01:53:39 两次同栈，vivo V2301A）：
                //   "main" state=R
                //     icu_76::RegexMatcher::MatchChunkAt
                //     java.util.regex.Matcher.replaceAll
                //     gr.b0.a / gr.b0.b      ← cleanContentForTts 的正则链
                //     ks.v3.e / ks.v3.H      ← saveTtsTextJson
                //     ks.y3.invokeSuspend    ← 本 onSuccess 回调
                //     Handler.dispatchMessage → Looper.loop   ← 主线程
                // Subject: Input dispatching timed out … ReadBookActivity … Waited 5000ms
                //
                // 为什么以前没炸、这次炸：这行是 11-12 `e56d191d` 就有的，一直在主线程；
                // 本函数 onSuccess 的默认 executeContext 是 Dispatchers.Main（见
                // help/coroutine/Coroutine.kt），所以「读 5 章正文 → 跑一遍
                // ContentProcessor 替换净化 → 9 条正则 → 写文件」整段压在主线程上。
                // 日常翻页看不出来，这次测试（反复换书 + 后台朗读 + 日志页点卡起读）
                // 把「打开一章就同步重算一次」踩成连续多次 ⇒ 累计 5s 无响应 ⇒ ANR。
                //
                // 为什么挪到 IO 不会读到旧内容：开始朗读时 newReadAloud 自己会在 IO 里
                // 再 force 写一次（BaseReadAloudService.kt:2222），本次只是「后台补一次
                // 最新窗口」，没有任何调用方在本行返回后立刻依赖 data.json 内容。
                // success?.invoke() 已经先跑完，界面刷新不受影响。
                withContext(IO) {
                    saveTtsTextJson(force = true)
                }
            } else {
                // 预加载章：主线程只让节流失效（极轻量），后续 saveRead() 在后台线程、
                // 或切章/开始朗读时的 force 落盘会把完整窗口补齐，不丢后续章节内容
                invalidateTtsTextJson()
            }
        }
        chapterLoadingJobs[chapter.index] = job
        job.start()
    }

    suspend fun contentLoadFinishAwait(
        book: Book,
        chapter: BookChapter,
        content: String,
        upContent: Boolean = true,
        resetPageOffset: Boolean
    ) {
        removeLoading(chapter.index)
        if (chapter.index !in durChapterIndex - 1..durChapterIndex + 1) {
            return
        }
        kotlin.runCatching {
            val contentProcessor = ContentProcessor.get(book.name, book.origin)
            var displayTitle = chapter.getDisplayTitle(
                contentProcessor.getTitleReplaceRules(),
                book.getUseReplaceRule()
            )
            // 这里只处理**阅读界面显示**用的标题（去引号）。
            // 注意：TextChapter.title 同时是「角色缓存的键」，故显示口径也必须与
            // 脚本写盘 / data.json 首行同源——统一由 AiCacheFileUtil.chapterCacheTitle
            // 提供（内部同样走 getDisplayTitle + QuoteFix.fixTitle）。
            if (book.getFixQuote()) displayTitle = QuoteFix.fixTitle(displayTitle)
            val contents = contentProcessor
                .getContent(book, chapter, content, includeTitle = false)
            val textChapter = ChapterProvider.getTextChapterAsync(
                this@ReadBook, book, chapter, displayTitle, contents, simulatedChapterSize
            )
            when (val offset = chapter.index - durChapterIndex) {
                0 -> {
                    curTextChapter?.cancelLayout()
                    withContext(Main) {
                        curTextChapter = textChapter
                    }
                    callBack?.upMenuView()
                    var available = false
                    for (page in textChapter.layoutChannel) {
                        val index = page.index
                        if (!available && page.containPos(durChapterPos)) {
                            if (upContent) {
                                callBack?.upContent(offset, resetPageOffset)
                            }
                            available = true
                        }
                        if (upContent && isScroll) {
                            if (max(index - 3, 0) < durPageIndex) {
                                callBack?.upContent(offset, false)
                            }
                        }
                        callBack?.onLayoutPageCompleted(index, page)
                    }
                    if (upContent) callBack?.upContent(offset, !available && resetPageOffset)
                    // 12-17：同上，await 路径（含从目录/书签打开）也不能当翻页
                    curPageChanged(fromLayoutFinish = true)
                    callBack?.contentLoadFinish()
                }

                -1 -> {
                    prevTextChapter?.cancelLayout()
                    withContext(Main) {
                        prevTextChapter = textChapter
                    }
                    textChapter.layoutChannel.receiveAsFlow().collect()
                    if (upContent) callBack?.upContent(offset, resetPageOffset)
                }

                1 -> {
                    nextTextChapter?.cancelLayout()
                    withContext(Main) {
                        nextTextChapter = textChapter
                    }
                    for (page in textChapter.layoutChannel) {
                        if (page.index > 1) {
                            continue
                        }
                        if (upContent) callBack?.upContent(offset, resetPageOffset)
                    }
                }
            }
        }.onFailure {
            if (it is CancellationException) {
                return@onFailure
            }
            AppLog.put("ChapterProvider ERROR", it)
            appCtx.toastOnUi("ChapterProvider ERROR:\n${it.stackTraceStr}")
        }
    }

    @Synchronized
    fun upToc() {
        val bookSource = bookSource ?: return
        val book = book ?: return
        if (!book.canUpdate) return
        if (System.currentTimeMillis() - book.lastCheckTime < 600000) return
        book.lastCheckTime = System.currentTimeMillis()
        WebBook.getChapterList(this, bookSource, book).onSuccess(IO) { cList ->
            if (book.bookUrl == ReadBook.book?.bookUrl
                && cList.size > chapterSize
            ) {
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookChapterDao.insert(*cList.toTypedArray())
                saveRead()
                chapterSize = cList.size
                simulatedChapterSize = book.simulatedTotalChapterNum()
                nextTextChapter ?: loadContent(durChapterIndex + 1)
            }
        }
    }

    fun pageAnim(): Int {
        return book?.getPageAnim() ?: ReadBookConfig.pageAnim
    }

    fun setCharset(charset: String) {
        book?.let {
            it.charset = charset
            callBack?.loadChapterList(it)
        }
        saveRead()
    }

    fun saveRead(pageChanged: Boolean = false) {
        val book = book ?: return
        executor.execute {
            kotlin.runCatching {
                book.lastCheckCount = 0
                book.durChapterTime = System.currentTimeMillis()
                val chapterChanged = book.durChapterIndex != durChapterIndex
                book.durChapterIndex = durChapterIndex
                book.durChapterPos = durChapterPos
                if (!pageChanged || chapterChanged) {
                    appDb.bookChapterDao.getChapter(book.bookUrl, durChapterIndex)?.let {
                        book.durChapterTitle = it.getDisplayTitle(
                            ContentProcessor.get(book.name, book.origin).getTitleReplaceRules(),
                            book.getUseReplaceRule()
                        )
                        SourceCallBack.callBackBook(SourceCallBack.SAVE_READ, bookSource, book, it)
                    }
                }
                book.update()
                // ===== 12-12（用户实报「连正常打开书源小说都成问题」的根因）=====
                // 这里**绝不能**同步调 saveTtsTextJson()。
                // 本块跑在 executor 上，而 executor = globalExecutor =
                //   Executors.newSingleThreadExecutor()   ← **全局只有一条线程**
                // 同一条线程还被 LogUtils（写日志）和 AsyncFileHandler（异步文件 IO）共用。
                // saveTtsTextJson 要「读 5 章正文 → ContentProcessor 净化 → 9 条正则 → 写盘」，
                // 耗时可达数秒；一占就是整条单线程被堵死：
                //   · 日志写不出去（12-12 05:23:30 后 2 分钟无任何新日志，实证）
                //   · 章节加载/书源请求排不上队 ⇒ **小说打不开**
                //   · 主线程仍报 Dispatchers.Main timed out 5000ms（05:22:10/11 实证）
                // 12-11 那版只把 contentLoadFinish 挪到了 IO，漏了这条更热的路径
                // （每次翻页/加载章节都会走 saveRead）。当时的「剩余主线程调用点 = 0」
                // 只查了「是否在主线程」，没查「是否占用全局单线程池」——这就是漏判点。
                // 改用 downloadScope（独立 IO 调度器）派发，不占 globalExecutor。
                downloadScope.launch {
                    kotlin.runCatching { saveTtsTextJson() }
                        .onFailure { AppLog.put("saveRead 后刷新朗读JSON失败 ${it.localizedMessage}", it) }
                }
            }.onFailure {
                AppLog.put("保存书籍阅读进度信息出错\n$it", it)
            }
        }
    }

    /**
     * 外部改写正文后调用：让下一次 data.json 保存不再被节流跳过。
     * AI 处理章节改写的是缓存正文，不会改变书名/章号/净化开关这几个节流变量，
     * 不失效的话切章、保存进度等处的无 force 调用会直接 return，data.json 一直停在旧文本。
     */
    fun invalidateTtsTextJson() {
        // ===== 12-12（ANR 死锁实锤）：这里**绝对不能拿 dataJsonLock** =====
        // 我上一版按复核建议给它加了 synchronized(dataJsonLock)，造成主线程死锁：
        //   本函数在 contentLoadFinish 的 else 分支被**主线程**调用（预加载章，
        //   chapter.index != durChapterIndex，见下方调用点）；而
        //   pool-16-thread-1（globalExecutor 单线程）此刻正持着 dataJsonLock
        //   跑「读 5 章正文 + 9 条正则」，一持就是数秒。
        // 系统 ANR 栈实证（12-12 05:27:50，vivo V2301A，App 3.26.12120358）：
        //   "main" prio=5 tid=1 Blocked
        //     at ks.w3.invokeSuspend
        //     - waiting to lock <0x0f366b2c> (a java.lang.Object) held by thread 62
        //   "pool-16-thread-1" tid=62 Native
        //     - locked <@addr=0x18ac2b78> (a java.util.regex.Matcher)   ← 正在跑正则
        //     - locked <0x0f366b2c> (a java.lang.Object)                ← 持着 dataJsonLock
        // ⇒ 主线程纯等待、一秒都推进不了 ⇒ ANR ⇒ 书打不开。
        // 而这两个字段只是「节流失效标记」，赋值本身是原子的，**根本不需要锁**：
        // 最坏情况是 saveTtsTextJson 那一侧多跑一次重算（它自己会在锁内重新读这两个值），
        // 与「主线程被锁死」完全不是一个量级的代价。
        // ⚠️ 别再为了「happens-before」给热路径加阻塞锁——这里是纯标记，不是数据。
        lastSavedBookName = ""
        lastSavedChapterIndex = -1
        // 12-23：合并落盘的签名也一起作废（正文被改写时签名本来就变，这里再保一道）
        lastDataJsonSig = null
    }

    /**
     * 保存当前及后续章节文本到 JSON，供 TTS 使用
     * 只有书名或章节发生变化时才真正写入
     *
     * @param force true 时跳过"书名+章节未变"的节流，强制重新收集并写入。
     *   章节刚加载完成时后续章节常未下载，此时写入的内容不完整，
     *   但节流已被记录，导致后续章节补齐后也不会重写。
     *   开始朗读等需要确保数据完整的场景应传 true。
     *   ⚠️ 12-23 起 force 不再等于"必写"：force 只是越过上面那道 key 节流，
     *   往下还要过一道「原文窗口签名」——算出来的窗口与上次成功写入的逐字相同
     *   就直接跳过（合并落盘，见 [lastDataJsonSig]），省掉重复的净化与写盘。
     *   窗口内容真有变化（换章、章节补齐 4/5→5/5、换源、正文被 AI 改写）时
     *   签名必然不同或已被 [invalidateTtsTextJson] 清空，仍会照旧重算重写。
     *
     * ⚠️ 12-12：本函数是「读章节 → 写文件 → 更新 lastSaved* 节流变量」的复合操作，
     * 而它的调用者本来就不止一个线程——改前就已有 ReadBook.executor 单线程
     * （saveRead:1196）、Dispatchers.Default（AiChapterFixService:683）、
     * 以及 newReadAloud 所在的 Dispatchers.IO（BaseReadAloudService:2141）三路并发；
     * 本次又把 contentLoadFinish 那一路从主线程挪到 IO，并发面进一步扩大。
     * 并发会互相覆盖节流变量、甚至交错写坏 data.json。
     * 故用专用锁 [dataJsonLock] 把整段串起来（**不用** @Synchronized：那会锁住
     * ReadBook 单例，把每章必经的 contentLoadFinish 也拖住，见该字段的注释）。
     * 代价：IO 线程可能排队等待，但主线程再也不参与，界面不受影响。
     */
    fun saveTtsTextJson(force: Boolean = false) {
        synchronized(dataJsonLock) {
            saveTtsTextJsonLocked(force)
        }
    }

    /** [saveTtsTextJson] 的实际实现，只允许在持有 [dataJsonLock] 时调用。 */
    private fun saveTtsTextJsonLocked(force: Boolean) {
        val book = book ?: return
        // ===== 12-11（串书根治：U阅 侧那一半）=====
        // data.json 是全 App 共享单文件，朗读规则每段都读它判「当前书」。
        // 正在朗读 A 时**打开 B**，B 的初始化也会走到这里 → 把 data.json 写成 B 的正文，
        // 规则读到瞬态书名就误判「换书」。12-11 10:20:37 实锤：三行
        //「保存 TTS JSON 成功: 拉群掉马后」，同期还在朗读阴湿痴女，8 秒后规则报
        //「当前正文属于阴湿痴女，但主表归属仍是拉群掉马后」并拒写角色表。
        // 规则 v1.7.83 起书名已随请求带来，不再依赖 data.json；但 data.json 还要给
        // 正在朗读的那本书提供「上文/语料」，所以**朗读别的书时绝不覆盖**。
        // ⚠️ 两个已知边界（12-11 复核 #1/#7，行为不改，写在这里免得后人当 bug 改）：
        //   · **暂停态**也占位：服务没销毁就一直留着 url（恢复朗读要读它那份正文），
        //     所以「A 暂停在后台、你在 B 里读半小时」期间 B 的 data.json 不会被写，
        //     直到下次 newReadAloud 换人——这是有意的，不是"没在播就该放行"。
        //   · `Book.bookUrl` 若被就地改写（换源/详情页规则脚本），同一本书会被判成另一本，
        //     写入暂停到下次 newReadAloud；`readAloudBookName` 对同类不一致是给空串，
        //     本闸更硬（直接挡写），属已知继承。
        val aloudUrl = BaseReadAloudService.readAloudBookUrl
        if (aloudUrl.isNotEmpty() && aloudUrl != book.bookUrl) {
            // 复核 #8：闸在节流之前，每次 saveRead/翻页都会走到这里 → 只在
            // 「强制落盘」或「换了另一本书」时打一行，避免十分钟几十行噪音。
            if (force || lastDataJsonSkipBook != book.bookUrl) {
                lastDataJsonSkipBook = book.bookUrl
                AppLog.putDebug(
                    "跳过写 data.json：正在朗读另一本书（${aloudUrl.take(60)}），本次=${book.name}"
                )
            }
            return
        }
        lastDataJsonSkipBook = null
        val bookName = book.name
        val chapterIndex = durChapterIndex
        val fixQuote = book.getFixQuote()
        val reSegment = book.getReSegment()
        // 12-23（合并落盘）：key 没变时，非 force 照旧直接跳过——老语义一个字不改。
        // force 不再在这里一刀切放行，而是往下先比「原文窗口签名」（见 [lastDataJsonSig]）：
        // 签名相同就不重算净化、不重写，省掉的正是压在换章关键路径上的那 0.3~0.7 秒。
        if (!force &&
            lastSavedBookName == bookName &&
            lastSavedChapterIndex == chapterIndex &&
            lastSavedFixQuote == fixQuote &&
            lastSavedReSegment == reSegment
        ) {
            return
        }
        kotlin.runCatching {
            val limit = AppConfig.audioPreDownloadNum + 2
            // 往前多带一章：朗读脚本的「上文历史」只在 data.json 里往前截 1000 字，
            // 窗口若从当前章开始，章首就读不到上一章末尾的角色信息。
            val prevCount = if (durChapterIndex > 0) 1 else 0
            val fromIndex = durChapterIndex - prevCount
            val contentProcessor = ContentProcessor.get(book)
            val dir = File(io.legado.app.help.EngineDataDir.baseDir())
            val dataFile = File(dir, "data.json")
            // ===== 第一遍：只取正文原文，先判定「这一版窗口是不是刚写过」=====
            // 只比书名章号是不够的：章节补齐（实收 4/5 → 5/5）、换源重下都会只改正文
            // 不改章号，那样会把该写的窗口吞掉；比原文签名就没有这个口子。
            val raws = ArrayList<Pair<BookChapter, String>>(limit + prevCount)
            val rawWindow = StringBuilder()
            for (i in 0 until limit + prevCount) {
                val idx = fromIndex + i
                if (idx < 0 || idx >= chapterSize) break
                val ch = appDb.bookChapterDao.getChapter(book.bookUrl, idx) ?: break
                val raw = BookHelp.getContent(book, ch)
                if (raw.isNullOrBlank()) continue
                raws.add(ch to raw)
                rawWindow.append(idx).append('\u0001').append(raw).append('\u0002')
            }
            // 正文尚未加载完成，跳过本次保存，下次还会重试
            if (raws.isEmpty()) {
                return@runCatching
            }
            val sig = "$bookName|$chapterIndex|$fixQuote|$reSegment|$rawWindow"
            if (sig == lastDataJsonSig && dataFile.exists() && dataFile.length() > 0) {
                AppLog.putDebug(
                    "合并落盘跳过: data.json 窗口与上次逐字相同" +
                        "（$bookName 第${chapterIndex}章，${raws.size}章），不重算净化、不重写"
                )
                return@runCatching
            }
            // ===== 第二遍：净化 + 落盘 =====
            val sb = StringBuilder()
            var chapterCount = 0
            for ((ch, raw) in raws) {
                val clean = cleanContentForTts(book, ch, raw)
                if (clean.isBlank()) continue
                if (sb.isNotEmpty()) sb.append("\n")
                // data.json 每章第一行统一放「替换后的标题」：脚本按这个标题定位
                // 章节，角色识别 json 也按它命名，阅读端还按它找缓存，
                // 三处必须是同一个名字（故统一走 AiCacheFileUtil.chapterCacheTitle）。
                val lines = clean.split("\n").toMutableList()
                lines[0] = AiCacheFileUtil.chapterCacheTitle(book, ch)
                    .replace(Regex("[\r\n]"), "")
                sb.append(lines.joinToString("\n"))
                chapterCount++
            }
            // 正文尚未加载完成，跳过本次保存，下次还会重试
            if (sb.isEmpty()) {
                return@runCatching
            }
            val json = JSONObject()
            json.put("bookName", bookName)
            json.put("texts", sb.toString())
            dir.mkdirs()
            val success = FileUtils.writeText(
                dataFile.absolutePath,
                json.toString()
            )
            if (success) {
                lastSavedBookName = bookName
                lastSavedChapterIndex = chapterIndex
                lastSavedFixQuote = fixQuote
                lastSavedReSegment = reSegment
                // 12-23：记下这版窗口的原文签名，供「合并落盘」判定
                lastDataJsonSig = sig
                AppLog.putDebug(
                    "保存 TTS JSON 成功: $bookName 第${fromIndex}章起(当前${chapterIndex}), 实收${chapterCount}/${limit + prevCount}章"
                )
            } else {
                AppLog.put("保存 TTS JSON 失败: $bookName 第${chapterIndex}章起")
            }
        }.onFailure {
            AppLog.put("保存 TTS JSON 出错\n$it", it)
        }
    }

    /**
     * 全书分析：把「从 [startIndex] 起的上下文窗口」写入 data.json 并返回窗口文本。
     *
     * 与 [saveTtsTextJson] 的差异：不节流、不动朗读进度记录（lastSaved*），
     * 窗口起点由分析位置决定——脚本（locateParagraphInFullText 等）在分析每个
     * 章节时都能拿到"该位置"的上下文，与朗读时的行为完全一致。
     * 与朗读窗口一致，往前多带一章，保证章首也能取到上一章末尾的上下文。
     *
     * @return 窗口拼接文本（清洗后），空表示无可分析内容
     */
    fun saveTtsTextJsonFrom(startIndex: Int): String? {
        val book = book ?: return null
        // 12-11 复核 #2：这是全仓**第二条**直写 data.json 的路径（第一条是 saveTtsTextJson）。
        // 当前没有调用方（全书分析已改专用脚本），但必须先补闸，否则将来谁启用它就能
        // 在朗读 A 时把 B 的正文落进 data.json，绕过 saveTtsTextJson 的判据。
        val aloudUrl = BaseReadAloudService.readAloudBookUrl
        if (aloudUrl.isNotEmpty() && aloudUrl != book.bookUrl) {
            AppLog.putDebug("跳过 saveTtsTextJsonFrom：正在朗读另一本书，本次=${book.name}")
            return null
        }
        return kotlin.runCatching {
            val limit = AppConfig.audioPreDownloadNum + 2
            val prevCount = if (startIndex > 0) 1 else 0
            val fromIndex = startIndex - prevCount
            val sb = StringBuilder()
            for (i in 0 until limit + prevCount) {
                val idx = fromIndex + i
                if (idx < 0 || idx >= chapterSize) break
                val ch = appDb.bookChapterDao.getChapter(book.bookUrl, idx) ?: break
                val raw = BookHelp.getContent(book, ch)
                if (!raw.isNullOrBlank()) {
                    val clean = cleanContentForTts(book, ch, raw)
                    if (clean.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append("\n")
                        sb.append(clean)
                    }
                }
            }
            if (sb.isEmpty()) {
                // 12-11 复核 #9：正文取不到时返回 null，调用方会保留盘上旧内容
                //（朗读恰好是另一本时，盘上就是那本的完整正文）——留一行便于取证。
                AppLog.putDebug("saveTtsTextJsonFrom 无内容：${book.name} 第${startIndex}章起")
                return@runCatching null
            }
            val json = JSONObject()
            json.put("bookName", book.name)
            json.put("texts", sb.toString())
            val dir = File(io.legado.app.help.EngineDataDir.baseDir())
            dir.mkdirs()
            FileUtils.writeText(File(dir, "data.json").absolutePath, json.toString())
            // 12-23：本路径写的窗口与 [lastDataJsonSig] 记的那份不同源，把签名作废，
            // 保证下一次 saveTtsTextJson(force=true) 真的重算重写。
            lastDataJsonSig = null
            sb.toString()
        }.onFailure {
            AppLog.put("全书分析保存 data.json 出错\n$it", it)
        }.getOrNull()
    }

    /**
     * 章节正文朗读口径清洗（ContentProcessor 替换净化 + 清理残留 HTML/实体/占位符）。
     * data.json 写入与全书分析逐章取文共用同一份清洗结果，保证脚本上下文一致。
     * 「双引号修复」「重新分段」按阅读界面右上角菜单的按书勾选状态显式传入，
     * 勾选时由 ContentProcessor 保证先 QuoteFix.fix 再 ContentHelp.reSegment。
     */
    fun cleanContentForTts(book: Book, ch: BookChapter, raw: String): String {
        // 先经过 ContentProcessor 替换净化、去重标题、双引号修复、重新分段、简繁转换
        val processed = ContentProcessor.get(book).getContent(
            book, ch, raw,
            fixQuote = book.getFixQuote(),
            reSegment = book.getReSegment()
        ).toString()
        // 再清理残留的 HTML 标签、图片链接、段评占位符
        return processed
            .replace(Regex("<br\\s*/?>"), "\n")
            .replace(Regex("</p>"), "\n")
            // 11-14：段评注释必须**先于**通用的 `<[^>]+>` 清理。
            // 通用清理只吃掉第一个 `>` 之前的部分，若注释体里含 `>`（如
            // `<!-- 段评：他说了一句话 > 然后走了 -->`）就会残留半截，被 TTS 念出来。
            .replace(Regex("(?is)<!--.*?-->"), "")
            .replace(Regex("<[^>]+>"), "")
            // 11-14：裸图片数据——不在标签里，上面的通用清理碰不到，会整段念成乱码。
            //   · `data:image/svg+xml;base64,PHN2Zy...` 段评里最常见的形态；
            //   · 裸图片 URL（`https://.../a.png`），部分源站直接写在正文里。
            .replace(Regex("(?i)data:image/[^\\s<>\"']+"), "")
            .replace(
                Regex("(?i)\\bhttps?://[^\\s<>\"']+\\.(?:avif|bmp|gif|jpe?g|png|svg|webp)"),
                ""
            )
            .replace(Regex("&nbsp;"), " ")
            .replace(Regex("&[a-zA-Z#0-9]+;"), "")
            .replace(Regex("[袮꧁]"), " ")
            // 去掉多余连续空行，但保留缩进和单换行格式
            .replace(Regex("\n[ \\t\u3000]*\n+"), "\n")
            .trim()
    }

    /**
     * 预下载
     */
    private fun preDownload() {
        if (book?.isLocal == true) return
        executor.execute {
            if (AppConfig.preDownloadNum < 2) {
                return@execute
            }
            preDownloadTask?.cancel()
            preDownloadTask = launch(IO) {
                //预下载
                launch {
                    val maxChapterIndex =
                        min(durChapterIndex + AppConfig.preDownloadNum, chapterSize)
                    for (i in durChapterIndex.plus(2)..maxChapterIndex) {
                        if (downloadedChapters.contains(i)) continue
                        if ((downloadFailChapters[i] ?: 0) >= 3) continue
                        downloadIndex(i)
                    }
                }
                launch {
                    val minChapterIndex = durChapterIndex - min(5, AppConfig.preDownloadNum)
                    for (i in durChapterIndex.minus(2) downTo minChapterIndex) {
                        if (downloadedChapters.contains(i)) continue
                        if ((downloadFailChapters[i] ?: 0) >= 3) continue
                        downloadIndex(i)
                    }
                }
            }
        }
    }

    fun cancelPreDownloadTask() {
        if (contentLoadFinish) {
            preDownloadTask?.cancel()
            downloadScope.coroutineContext.cancelChildren()
        }
    }

    fun onChapterListUpdated(newBook: Book) {
        if (newBook.isSameNameAuthor(book)) {
            book = newBook
            chapterSize = newBook.totalChapterNum
            simulatedChapterSize = newBook.simulatedTotalChapterNum()
            if (simulatedChapterSize > 0 && durChapterIndex > simulatedChapterSize - 1) {
                durChapterIndex = simulatedChapterSize - 1
            }
            if (callBack == null) {
                clearTextChapter()
            } else {
                loadContent(true)
            }
        }
    }

    private fun clearExpiredChapterLoadingJob(clearAll: Boolean = false) {
        val iterator = chapterLoadingJobs.iterator()
        while (iterator.hasNext()) {
            val (index, job) = iterator.next()
            if (clearAll || index !in durChapterIndex - 1..durChapterIndex + 1) {
                job.cancel()
                iterator.remove()
            }
        }
    }

    /**
     * 注册回调
     */
    fun register(cb: CallBack) {
        callBack?.notifyBookChanged()
        callBack = cb
    }

    /**
     * 取消注册回调
     */
    fun unregister(cb: CallBack) {
        if (callBack === cb) {
            callBack = null
        }
        msg = null
        preDownloadTask?.cancel()
        downloadScope.coroutineContext.cancelChildren()
        coroutineContext.cancelChildren()
        ImageProvider.clear()
        clearExpiredChapterLoadingJob(true)
        if (!CacheBookService.isRun) {
            CacheBook.close()
        }
    }

    interface CallBack : LayoutProgressListener {
        fun upMenuView()

        fun loadChapterList(book: Book)

        fun upContent(
            relativePosition: Int = 0,
            resetPageOffset: Boolean = true,
            success: (() -> Unit)? = null
        )

        suspend fun upContentAwait(
            relativePosition: Int = 0,
            resetPageOffset: Boolean = true,
            success: (() -> Unit)? = null
        )

        fun pageChanged()

        fun contentLoadFinish()

        fun upPageAnim(upRecorder: Boolean = false)

        fun notifyBookChanged()

        fun sureNewProgress(progress: BookProgress)

        fun cancelSelect()
    }

}
