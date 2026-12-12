package io.legado.app.help.book

import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.documentfile.provider.DocumentFile
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.AppConfig
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.localBook.LocalBook
import io.legado.app.utils.ArchiveUtils
import io.legado.app.utils.FileUtils
import io.legado.app.utils.ImageUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.StringUtils
import io.legado.app.utils.SvgUtils
import io.legado.app.utils.UrlUtil
import io.legado.app.utils.createFileIfNotExist
import io.legado.app.utils.exists
import io.legado.app.utils.externalFiles
import io.legado.app.utils.getFile
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.onEachParallel
import io.legado.app.utils.postEvent
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.apache.commons.text.similarity.JaccardSimilarity
import splitties.init.appCtx
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Suppress("unused", "ConstPropertyName")
object BookHelp {
    private val downloadDir: File = appCtx.externalFiles
    private const val cacheFolderName = "book_cache"
    private const val cacheImageFolderName = "images"
    private const val cacheEpubFolderName = "epub"
    private val downloadImages = ConcurrentHashMap<String, Mutex>()

    val cachePath = FileUtils.getPath(downloadDir, cacheFolderName)

    /**
     * AI 章节处理标记：只由换行和空格组成，追加在章节缓存文件末尾。
     * ContentProcessor 逐行 trim 后只保留非空段落、cleanContentForTts 也会压掉
     * 连续空行并 trim，所以重新排版后的阅读界面与朗读文本里都不会出现它。
     * 判定只看文件末尾；文件被重新下载 / 刷新 / 编辑覆盖后标记自然消失，
     * 这一章就自动回到「未处理」，不需要再维护任何独立记录。
     */
    const val AI_FIX_MARK = "\n\n\n          \n"

    private fun chapterCacheFile(book: Book, bookChapter: BookChapter): File =
        downloadDir.getFile(cacheFolderName, book.getFolderName(), bookChapter.getFileName())

    /**
     * 判定该章是否已 AI 处理过：只读文件末尾十几字节，不整篇读缓存。
     * 状态只有这一个来源：正文被重新下载 / 刷新覆盖后标记必然消失，
     * 一律按未处理重新走 AI 流程，不需要任何「清除标记」的代码。
     */
    suspend fun hasAiFixMark(book: Book, chapter: BookChapter): Boolean =
        withContext(IO) {
            val file = chapterCacheFile(book, chapter)
            val bytes = AI_FIX_MARK.toByteArray(Charsets.UTF_8)
            runCatching {
                if (!file.exists() || file.length() < bytes.size) {
                    false
                } else {
                    RandomAccessFile(file, "r").use { raf ->
                        val tail = ByteArray(bytes.size)
                        raf.seek(file.length() - bytes.size)
                        raf.readFully(tail)
                        tail.contentEquals(bytes)
                    }
                }
            }.getOrDefault(false)
        }

    /** 给已有缓存文件末尾追加标记（AI 判定无需修改时用，正文不变） */
    fun appendAiFixMark(book: Book, chapter: BookChapter) {
        runCatching {
            val file = chapterCacheFile(book, chapter)
            if (!file.exists()) return@runCatching
            val bytes = AI_FIX_MARK.toByteArray(Charsets.UTF_8)
            // 只读末尾判重，不整篇读写大章节；已有标记就不重复追加
            if (file.length() >= bytes.size) {
                RandomAccessFile(file, "r").use { raf ->
                    val tail = ByteArray(bytes.size)
                    raf.seek(file.length() - bytes.size)
                    raf.readFully(tail)
                    if (tail.contentEquals(bytes)) return@runCatching
                }
            }
            FileOutputStream(file, true).use { it.write(bytes) }
        }.onFailure {
            AppLog.put("BookHelp: 追加 AI 处理标记失败 ${it.localizedMessage}")
        }
    }

    fun clearCache() {
        FileUtils.delete(
            FileUtils.getPath(downloadDir, cacheFolderName)
        )
    }

    /**
     * 只清理应用内部缓存目录（cacheDir）：
     * 含 Glide 图片磁盘缓存（image_manager_disk_cache）、AI 生图临时缓存（ai_images）等。
     * **不动书源章节正文缓存**（book_cache，含下载的书），删除后各模块按需自动重建。
     * 必须在后台线程调用。
     */
    fun clearInternalCache() {
        // 只清空目录内容，保留 cacheDir 根目录：部分模块的缓存路径是 lazy File，
        // 删掉根目录后不会自动重建，下次写缓存可能失败。
        FileUtils.delete(appCtx.cacheDir.absolutePath, false)
    }

    /**
     * 清理全部缓存：内部 cache 目录 + 外置书籍缓存（book_cache）。
     * 注意 book_cache 里含阅读缓存的章节正文与“下载”的书，删后需联网重新获取。
     * 必须在后台线程调用。
     */
    fun clearAllCache() {
        clearInternalCache()
        clearCache()
    }

    fun clearCache(book: Book) {
        val filePath = FileUtils.getPath(downloadDir, cacheFolderName, book.getFolderName())
        FileUtils.delete(filePath)
    }

    fun updateCacheFolder(oldBook: Book, newBook: Book) {
        val oldFolderName = oldBook.getFolderNameNoCache()
        val newFolderName = newBook.getFolderNameNoCache()
        if (oldFolderName == newFolderName) return
        val oldFolderPath = FileUtils.getPath(
            downloadDir,
            cacheFolderName,
            oldFolderName
        )
        val newFolderPath = FileUtils.getPath(
            downloadDir,
            cacheFolderName,
            newFolderName
        )
        FileUtils.move(oldFolderPath, newFolderPath)
    }

    /**
     * 清除已删除书的缓存 解压缓存
     */
    suspend fun clearInvalidCache() {
        withContext(IO) {
            val bookFolderNames = hashSetOf<String>()
            // 同一本书在其它书源下的缓存目录前缀(书名前9字),
            // 换源后旧书源的缓存目录要保留, 不能当成垃圾清掉
            val bookFolderPrefixes = hashSetOf<String>()
            val originNames = hashSetOf<String>()
            appDb.bookDao.all.forEach {
                clearComicCache(it)
                bookFolderNames.add(it.getFolderName())
                it.name.replace(AppPattern.fileNameRegex, "")
                    .take(9)
                    .takeIf { prefix -> prefix.isNotEmpty() }
                    ?.let { prefix -> bookFolderPrefixes.add(prefix) }
                if (it.isEpub) originNames.add(it.originName)
            }
            downloadDir.getFile(cacheFolderName)
                .listFiles()?.forEach { bookFile ->
                    // 目录名 = 书名前9字 + 16位md5(bookUrl)
                    val isSameBookFolder = bookFolderPrefixes.any { prefix ->
                        bookFile.name.length == prefix.length + 16 &&
                                bookFile.name.startsWith(prefix)
                    }
                    if (!bookFolderNames.contains(bookFile.name) && !isSameBookFolder) {
                        FileUtils.delete(bookFile.absolutePath)
                    }
                }
            downloadDir.getFile(cacheEpubFolderName)
                .listFiles()?.forEach { epubFile ->
                    if (!originNames.contains(epubFile.name)) {
                        FileUtils.delete(epubFile.absolutePath)
                    }
                }
            FileUtils.delete(ArchiveUtils.TEMP_PATH)
            val filesDir = appCtx.filesDir
            FileUtils.delete("$filesDir/shareBookSource.json")
            FileUtils.delete("$filesDir/shareRssSource.json")
            FileUtils.delete("$filesDir/books.json")
        }
    }

    //清除已经看过的漫画数据
    private fun clearComicCache(book: Book) {
        //只处理漫画
        //为0的时候，不清除已缓存数据
        if (!book.isImage || AppConfig.imageRetainNum == 0) {
            return
        }
        //向前保留设定数量，向后保留预下载数量
        val startIndex = book.durChapterIndex - AppConfig.imageRetainNum
        val endIndex = book.durChapterIndex + AppConfig.preDownloadNum
        val chapterList = appDb.bookChapterDao.getChapterList(book.bookUrl, startIndex, endIndex)
        val imgNames = hashSetOf<String>()
        //获取需要保留章节的图片信息
        chapterList.forEach {
            val content = getContent(book, it)
            if (content != null) {
                val matcher = AppPattern.imgPattern.matcher(content)
                while (matcher.find()) {
                    val src = matcher.group(1) ?: continue
                    val mSrc = NetworkUtils.getAbsoluteURL(it.url, src)
                    imgNames.add("${MD5Utils.md5Encode16(mSrc)}.${getImageSuffix(mSrc)}")
                }
            }
        }
        downloadDir.getFile(
            cacheFolderName,
            book.getFolderName(),
            cacheImageFolderName
        ).listFiles()?.forEach { imgFile ->
            if (!imgNames.contains(imgFile.name)) {
                imgFile.delete()
            }
        }
    }

    suspend fun saveContent(
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        content: String
    ) {
        try {
            // ===== 12-12（用户实报「魔丸书源开段评后正文 40 秒出不来」）=====
            // 把正文里内嵌的 data URI 图片**抽出来单独存盘**，正文只留短引用。
            // 实测《强占男配》第84章：385KB 里 362KB 是 27 张 base64 SVG（纯正文仅 24KB）。
            // 这些 base64 会让后续 cleanContentForTts 的 20+ 条正则每条都多扫 360KB，
            // 而 saveTtsTextJson 要一次处理 5 章 ⇒ IO 线程被占满数十秒。
            // 抽离后正文回到正常体积，正则成本按体积线性下降（约快 15 倍）。
            // 图片本身不受影响：显示时仍按 src 找缓存文件（见 inlineDataUriToCache）。
            val compactContent = inlineDataUriToCache(book, content)
            // 网络正文覆盖缓存：文件被整体覆盖，末尾的「已处理」标记随之消失，
            // 这一章自动回到未处理状态，无需再维护独立的记录文件
            saveText(book, bookChapter, compactContent)
            //saveImages(bookSource, book, bookChapter, content)
            postEvent(EventBus.SAVE_CONTENT, Pair(book, bookChapter))
        } catch (e: Exception) {
            e.printStackTrace()
            AppLog.put("保存正文失败 ${book.name} ${bookChapter.title}", e)
        }
    }

    /**
     * 12-12：把正文里内嵌的 `data:` 图片抽成独立缓存文件，正文只保留**极短的引用**。
     *
     * 为什么需要：书源（实测魔丸）会把段评气泡的 SVG 以 base64 内嵌进正文 HTML，
     * 单章 27 张、共 362KB。而 `ReadBook.cleanContentForTts` 有 20+ 条正则要逐条扫全文，
     * `saveTtsTextJson` 又要一次处理 5 章 ⇒ IO 线程 CPU 打满数十秒，正文迟迟不显示。
     *
     * 做法（不动显示链路）：
     * 1. 扫 `src="data:...”`（含被中文标点污染的形态 与 末尾 JSON 展示参数）
     * 2. 解码后按**原始 src 的 MD5** 存进图片缓存目录——与 `getImage(book, src)`
     *    算出的文件名**完全一致**，所以显示时照样能命中，不需要改任何读取代码
     * 3. 正文里的 src 替换成 `idata:<md5>.<后缀>` 这种短引用（约 30 字节，vs 原来 13KB）
     *
     * 读取侧兼容：`ImageProvider.cacheImage` 见 `idata:` 前缀会直接返回对应缓存文件，
     * 不会再把它当网络地址或 base64 处理。若文件意外缺失，回退为空图占位（不抛异常、不重试）。
     *
     * 幂等：已转换过的正文不含 `data:`，再跑一次原样返回。
     */
    private fun inlineDataUriToCache(book: Book, content: String): String {
        if (content.indexOf("data:", ignoreCase = true) < 0) return content
        return try {
            var changed = false
            val sb = StringBuilder(content.length)
            var last = 0
            // ===== 12-12 修正（真机坏图实锤）：必须处理 src 值内部的**转义引号** =====
            // 书源真实格式（从缓存文件里直接读出来的原文）：
            //   <img src="data:image/svg+xml;base64,PHN2Zy...,{\"click\":\"showPara(…)\",\"style\":\"text\"}">
            // 注意 click/style 是**塞在 src 属性值内部**的 JSON 参数，里面的引号是 `\"`。
            //
            // 我上一版用 `src\s*=\s*"(data[^"]*)"` —— `[^"]*` 遇到 `\"` 就当结束，
            // 于是只吃掉前半段、把 `click\":\"showPara(…)\"` 留在原地，结果变成：
            //   <img src="idata:xxx.jpg"click\":\"showPara(…)\"…}">   ← 引号被吃，结构坏掉
            // 屏幕表现就是每张段评图都渲染成坏图占位（用户 07:45 截图证实）。
            //
            // 正确做法：用 `(?:[^"\\]|\\.)*` 吃掉转义序列，匹配**完整的属性值**，
            // 然后只替换其中的 data URI 部分，`,{...}` 参数原样保留。
            val m = Regex("(?i)src\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(content)
            for (match in m) {
                val rawSrc = match.groups[1]?.value ?: continue
                if (!rawSrc.trimStart().startsWith("data:", ignoreCase = true)) continue
                // 拆出 data URI 与末尾 JSON 参数（分隔符同 AnalyzeUrl.paramPattern）
                val paramMatch = Regex("\\s*,\\s*(?=\\{)").find(rawSrc)
                val dataPart = if (paramMatch != null) rawSrc.substring(0, paramMatch.range.first) else rawSrc
                val paramPart = if (paramMatch != null) rawSrc.substring(paramMatch.range.first) else ""
                val file = getImage(book, dataPart)
                val bytes = decodeInlineDataUri(dataPart) ?: continue
                FileUtils.createFileIfNotExist(file.absolutePath).writeBytes(bytes)
                val shortSrc = "idata:${MD5Utils.md5Encode16(dataPart)}.${getImageSuffix(dataPart)}"
                sb.append(content, last, match.range.first)
                sb.append("src=\"").append(shortSrc).append(paramPart).append('"')
                last = match.range.last + 1
                changed = true
            }
            if (!changed) content else {
                sb.append(content, last, content.length)
                sb.toString()
            }
        } catch (e: Exception) {
            // 转换失败就用原文：宁可慢，不能丢正文
            AppLog.putDebug("inlineDataUriToCache 失败(${book.name}) ${e.localizedMessage}")
            content
        }
    }

    /**
     * 12-12：把 data URI 解成字节。不是 data URI 或解不出来返回 null。
     *
     * ⚠️ 两种污染都要处理（真机 od 验字节 + 日志实锤）：
     * 1. **全角标点**：书源给的是 `data：“image/svg+xml;base64,...`
     *    冒号 U+FF1A、引号 U+201C。
     * 2. **末尾 JSON 展示参数**：`...,{"style":"text"}`，分隔符同
     *    `AnalyzeUrl.paramPattern = \s*,\s*(?=\{)`。不剥掉会被当 base64 一起解
     *    ⇒ 字节非法 ⇒ SvgUtils 报 Unsupported image type。
     */
    private fun decodeInlineDataUri(raw: String): ByteArray? {
        return try {
            var s = raw
                .replace('\uFF1A', ':')
                .filter { it != '\u201C' && it != '\u201D' && it != '"' && it != '\'' }
                .trim()
            val paramMatch = Regex("\\s*,\\s*(?=\\{)").find(s)
            if (paramMatch != null) s = s.substring(0, paramMatch.range.first).trim()
            if (!s.startsWith("data:", ignoreCase = true)) return null
            val commaIdx = s.indexOf(',')
            if (commaIdx < 0) return null
            if (!s.substring(0, commaIdx).contains("base64", ignoreCase = true)) return null
            val payload = s.substring(commaIdx + 1)
            if (payload.isBlank()) return null
            Base64.decode(payload, Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
    }

    fun saveText(
        book: Book,
        bookChapter: BookChapter,
        content: String
    ) {
        if (content.isEmpty()) return
        //保存文本
        FileUtils.createFileIfNotExist(
            downloadDir,
            cacheFolderName,
            book.getFolderName(),
            bookChapter.getFileName(),
        ).writeText(content)
        if (book.isOnLineTxt && AppConfig.tocCountWords) {
            val wordCount = StringUtils.wordCountFormat(content.length)
            bookChapter.wordCount = wordCount
            appDb.bookChapterDao.upWordCount(bookChapter.bookUrl, bookChapter.url, wordCount)
        }
    }

    fun flowImages(bookChapter: BookChapter, content: String): Flow<String> {
        return flow {
            val matcher = AppPattern.imgPattern.matcher(content)
            while (matcher.find()) {
                val src = matcher.group(1) ?: continue
                val mSrc = NetworkUtils.getAbsoluteURL(bookChapter.url, src)
                emit(mSrc)
            }
        }
    }

    suspend fun saveImages(
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        content: String,
        concurrency: Int = AppConfig.threadCount
    ) = coroutineScope {
        flowImages(bookChapter, content).onEachParallel(concurrency) { mSrc ->
            saveImage(bookSource, book, mSrc, bookChapter)
        }.collect()
    }

    suspend fun saveImage(
        bookSource: BookSource?,
        book: Book,
        src: String,
        chapter: BookChapter? = null
    ) {
        // ===== 12-12（用户实报「魔丸书源加载不出来、其他书源正常」）=====
        // 根因：章节正文里的**段评/内嵌 SVG 图片**（data URI）被当成 HTTP 地址去下载，
        // AnalyzeUrl 构造 okhttp Request 时抛
        //   IllegalArgumentException: Expected URL scheme 'http' or 'https'
        // 异常虽被下面 catch 住（不中断正文），但**下载失败⇒文件不存在⇒下次进这章又重试**，
        // 于是每次进这章都要白等 3 次注定失败的请求。
        //
        // 实测（12-12 06:25:19，appLog-26-12-12_06-24-41.759.txt）：
        //   三次异常集中在 170ms 内，全部来自《拉群掉马后》第3章的三个内嵌 SVG。
        //   用户关掉「显示图片」后**立即恢复正常** ⇒ 确认就是这条路径。
        //
        // 注意 src 的真实形态被**中文标点污染**了（od 验字节）：
        //   data：“image/svg+xml;base64,PHN2Zy...
        //   冒号是 U+FF1A（中文冒号）、引号是 U+201C（中文左引号）。
        //   引号夹在 `data:` 与 `image` **中间**，trim 首尾无效，必须整串删除
        //   ——否则 startsWith("data:") 依然匹配不上（沙盒 4/4 验证）。
        //
        // 处理策略：**直接跳过预下载缓存**。
        // 理由：data URI 是正文自带的内嵌资源，不依赖网络；显示层
        // GlideImageGetter.getDrawable 已有专门的 `data:image/svg` 分支直接解码渲染
        // （本次同时修好了它的中文标点匹配，见该文件），根本不需要落盘缓存。
        // 写成文件反而多一次无用的解码。
        val normalized = src
            .replace('\uFF1A', ':')   // 中文冒号 → 英文冒号
            .filter { it != '\u201C' && it != '\u201D' && it != '"' && it != '\'' }
            .trim()
        if (normalized.startsWith("data:", ignoreCase = true)) {
            return
        }
        if (isImageExist(book, src)) {
            return
        }
        val mutex = synchronized(this) {
            downloadImages.getOrPut(src) { Mutex() }
        }
        mutex.lock()
        try {
            if (isImageExist(book, src)) {
                return
            }
            val analyzeUrl = AnalyzeUrl(
                src, source = bookSource, coroutineContext = currentCoroutineContext()
            )
            val bytes = analyzeUrl.getByteArrayAwait()
            //某些图片被加密，需要进一步解密
            runScriptWithContext {
                ImageUtils.decode(
                    src, bytes, isCover = false, bookSource, book
                )
            }?.let {
                if (!checkImage(it)) {
                    // 如果部分图片失效，每次进入正文都会花很长时间再次获取图片数据
                    // 所以无论如何都要将数据写入到文件里
                    // throw NoStackTraceException("数据异常")
                    AppLog.put("${book.name} ${chapter?.title} 图片 $src 下载错误 数据异常")
                }
                writeImage(book, src, it)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val msg = "${book.name} ${chapter?.title} 图片 $src 下载失败\n${e.localizedMessage}"
            AppLog.put(msg, e)
        } finally {
            downloadImages.remove(src)
            mutex.unlock()
        }
    }

    fun getImage(book: Book, src: String): File {
        // ===== 12-12：统一在入口处理 `idata:` 短引用 =====
        // saveContent 把内嵌 base64 图抽离成文件后，正文里留下的是
        //   `idata:<md5>.<后缀>` + **书源附加的 JSON 参数**
        // 真机实证（08:19 日志，装 3.26.12120805 后仍是坏图）：
        //   idata:20fb58811c23c90b.jpg,{"click":"showPara(...)","style":"text"}
        //   ↑ 我用 src.substring(6) 把整串当文件名 ⇒ 带着 ,{"click":…} 去拼路径
        //     ⇒ 文件当然不存在 ⇒ 全部段评图仍是坏图。
        //
        // 两次教训叠在一起：
        //   ① 只在 cacheImage 加 idata 分支、漏了画图路径（进程内靠 LruCache 侥幸正常）
        //   ② 收在入口后，忘了 JSON 参数是**拼在 src 值内部**的（和 data: 那处同一个坑）
        // ⇒ 现在两件事一起做：认出 idata 前缀 + 剥掉末尾 JSON 参数（paramPattern 分隔）。
        if (src.startsWith("idata:", ignoreCase = true)) {
            var name = src.substring(6)
            val pm = Regex("\\s*,\\s*(?=\\{)").find(name)
            if (pm != null) name = name.substring(0, pm.range.first).trim()
            return getImageFileByCacheName(book, name)
        }
        return downloadDir.getFile(
            cacheFolderName,
            book.getFolderName(),
            cacheImageFolderName,
            "${MD5Utils.md5Encode16(src)}.${getImageSuffix(src)}"
        )
    }

    /**
     * 12-12：按已算好的缓存文件名直接取图片文件（配合正文里的 `idata:<md5>.<后缀>` 短引用）。
     *
     * 为什么不复用 [getImage]：短引用里已经是最终文件名，再 md5 一次会算错。
     * 文件名由 [inlineDataUriToCache] 用**原始 data URI** 的 md5 生成，
     * 与 [getImage] 对同一 src 算出的结果完全一致 ⇒ 新旧路径指向同一个文件。
     */
    fun getImageFileByCacheName(book: Book, cacheName: String): File {
        return downloadDir.getFile(
            cacheFolderName,
            book.getFolderName(),
            cacheImageFolderName,
            cacheName
        )
    }

    @Synchronized
    fun writeImage(book: Book, src: String, bytes: ByteArray) {
        getImage(book, src).createFileIfNotExist().writeBytes(bytes)
    }

    @Synchronized
    fun isImageExist(book: Book, src: String): Boolean {
        return getImage(book, src).exists()
    }

    fun getImageSuffix(src: String): String {
        return UrlUtil.getSuffix(src, "jpg")
    }

    @Throws(IOException::class, FileNotFoundException::class)
    fun getEpubFile(book: Book): ZipFile {
        val uri = book.getLocalUri()
        if (uri.isContentScheme()) {
            FileUtils.createFolderIfNotExist(downloadDir, cacheEpubFolderName)
            val path = FileUtils.getPath(downloadDir, cacheEpubFolderName, book.originName)
            val file = File(path)
            val doc = DocumentFile.fromSingleUri(appCtx, uri)
                ?: throw IOException("文件不存在")
            if (!file.exists() || doc.lastModified() > book.latestChapterTime) {
                LocalBook.getBookInputStream(book).use { inputStream ->
                    FileOutputStream(file).use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
            }
            return ZipFile(file)
        }
        return ZipFile(uri.path)
    }

    /**
     * 获取本地书籍文件的ParcelFileDescriptor
     *
     * @param book
     * @return
     */
    @Throws(IOException::class, FileNotFoundException::class)
    fun getBookPFD(book: Book): ParcelFileDescriptor? {
        val uri = book.getLocalUri()
        return if (uri.isContentScheme()) {
            appCtx.contentResolver.openFileDescriptor(uri, "r")
        } else {
            ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }

    /**
     * 章节改名后同步重命名已缓存的正文文件。
     *
     * 缓存文件名是 `index-标题MD5.nb`（见 [BookChapter.getFileName]），标题一变就对不上，
     * 已下载的章节会显示成"未缓存"。改名时把文件一起改过去即可继续命中。
     * 改名失败不影响重命名本身，最坏结果是该章重新下载一次。
     */
    fun renameChapterCacheFile(book: Book, oldFileName: String, newFileName: String) {
        if (oldFileName == newFileName) return
        val oldFile = downloadDir.getFile(
            cacheFolderName,
            book.getFolderName(),
            oldFileName
        )
        if (!oldFile.exists()) return
        val newFile = downloadDir.getFile(
            cacheFolderName,
            book.getFolderName(),
            newFileName
        )
        if (newFile.exists()) return
        if (!oldFile.renameTo(newFile)) {
            runCatching {
                oldFile.copyTo(newFile, true)
                oldFile.delete()
            }
        }
    }

    fun getChapterFiles(book: Book): HashSet<String> {
        val fileNames = hashSetOf<String>()
        if (book.isLocalTxt) {
            return fileNames
        }
        FileUtils.createFolderIfNotExist(
            downloadDir,
            subDirs = arrayOf(cacheFolderName, book.getFolderName())
        ).list()?.let {
            fileNames.addAll(it)
        }
        return fileNames
    }

    private val chapterFileNameRegex by lazy { Regex("^\\d{5}-.+\\.nb$") }

    /**
     * 统计书籍缓存目录中已缓存的章节数量。
     *
     * 正文缓存文件形如 `00001-<标题MD5>.nb`（见 [BookChapter.getFileName]），
     * 这里只统计该形式的文件，不含去除重复标题等辅助标记文件。
     * 本地 txt 按整本处理，不存在独立的章节缓存，返回 0。
     */
    fun getCachedChapterCount(book: Book): Int {
        if (book.isLocalTxt) return 0
        val files = downloadDir.getFile(cacheFolderName, book.getFolderName())
            .listFiles() ?: return 0
        return files.count { it.isFile && chapterFileNameRegex.matches(it.name) }
    }

    /**
     * 检测该章节是否下载
     */
    fun hasContent(book: Book, bookChapter: BookChapter): Boolean {
        return if (book.isLocalTxt ||
            (bookChapter.isVolume && bookChapter.url.startsWith(bookChapter.title))
        ) {
            true
        } else {
            downloadDir.exists(
                cacheFolderName,
                book.getFolderName(),
                bookChapter.getFileName()
            )
        }
    }

    /**
     * 检测图片是否下载
     */
    fun hasImageContent(book: Book, bookChapter: BookChapter): Boolean {
        if (!hasContent(book, bookChapter)) {
            return false
        }
        var ret = true
        val op = BitmapFactory.Options()
        op.inJustDecodeBounds = true
        getContent(book, bookChapter)?.let {
            val matcher = AppPattern.imgPattern.matcher(it)
            while (matcher.find()) {
                val src = matcher.group(1)!!
                val image = getImage(book, src)
                if (!image.exists()) {
                    ret = false
                    continue
                }
                BitmapFactory.decodeFile(image.absolutePath, op)
                if (op.outWidth < 1 && op.outHeight < 1) {
                    if (SvgUtils.getSize(image.absolutePath) != null) {
                        continue
                    }
                    ret = false
                    image.delete()
                }
            }
        }
        return ret
    }

    private fun checkImage(bytes: ByteArray): Boolean {
        val op = BitmapFactory.Options()
        op.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, op)
        if (op.outWidth < 1 && op.outHeight < 1) {
            return SvgUtils.getSize(ByteArrayInputStream(bytes)) != null
        }
        return true
    }

    /**
     * 读取章节内容
     */
    fun getContent(book: Book, bookChapter: BookChapter): String? {
        val file = downloadDir.getFile(
            cacheFolderName,
            book.getFolderName(),
            bookChapter.getFileName()
        )
        if (file.exists()) {
            val string = file.readText()
            if (string.isEmpty()) {
                return null
            }
            // ===== 12-12：兼容已落盘的旧格式章节 =====
            // 旧版本正文把 data URI 图片整段内嵌着（实测单章 385KB，其中 362KB 是 27 张
            // base64 SVG）。这类文件是**转换上线前**写进去的，若不处理，
            // 一次 readText 之后仍会把 385KB 交给 cleanContentForTts 的 20+ 条正则逐条扫，
            // 5 章一起跑照样卡数十秒。
            // 这里就地转换并**回写覆盖一次**（幂等：转完正文不再含 data:，下次直接跳过），
            // 代价只有每章一次，之后永远走快路径。
            if (string.contains("data:", ignoreCase = true) && string.contains("<img", ignoreCase = true)) {
                val compact = inlineDataUriToCache(book, string)
                if (compact.length != string.length) {
                    kotlin.runCatching { file.writeText(compact) }
                    return compact
                }
            }
            return string
        }
        if (book.isLocal) {
            val string = LocalBook.getContent(book, bookChapter)
            // 本地书籍读取后也保存到缓存目录，便于替换净化等操作
            if (string != null && string != "null") {
                saveText(book, bookChapter, string)
            }
            return string
        }
        return null
    }

    /**
     * 删除章节内容
     */
    fun delContent(book: Book, bookChapter: BookChapter) {
        FileUtils.createFileIfNotExist(
            downloadDir,
            cacheFolderName,
            book.getFolderName(),
            bookChapter.getFileName()
        ).delete()
    }

    /**
     * 设置是否禁用正文的去除重复标题,针对单个章节
     */
    fun setRemoveSameTitle(book: Book, bookChapter: BookChapter, removeSameTitle: Boolean) {
        val fileName = bookChapter.getFileName("nr")
        val contentProcessor = ContentProcessor.get(book)
        if (removeSameTitle) {
            val path = FileUtils.getPath(
                downloadDir,
                cacheFolderName,
                book.getFolderName(),
                fileName
            )
            contentProcessor.removeSameTitleCache.remove(fileName)
            File(path).delete()
        } else {
            FileUtils.createFileIfNotExist(
                downloadDir,
                cacheFolderName,
                book.getFolderName(),
                fileName
            )
            contentProcessor.removeSameTitleCache.add(fileName)
        }
    }

    /**
     * 获取是否去除重复标题
     */
    fun removeSameTitle(book: Book, bookChapter: BookChapter): Boolean {
        val path = FileUtils.getPath(
            downloadDir,
            cacheFolderName,
            book.getFolderName(),
            bookChapter.getFileName("nr")
        )
        return !File(path).exists()
    }

    /**
     * 格式化书名
     */
    fun formatBookName(name: String): String {
        return name
            .replace(AppPattern.nameRegex, "")
            .trim { it <= ' ' }
    }

    /**
     * 格式化作者
     */
    fun formatBookAuthor(author: String): String {
        return author
            .replace(AppPattern.authorRegex, "")
            .trim { it <= ' ' }
    }

    private val jaccardSimilarity by lazy {
        JaccardSimilarity()
    }

    /**
     * 根据目录名获取当前章节
     */
    fun getDurChapter(
        oldDurChapterIndex: Int,
        oldDurChapterName: String?,
        newChapterList: List<BookChapter>,
        oldChapterListSize: Int = 0
    ): Int {
        if (oldDurChapterIndex <= 0) return 0
        if (newChapterList.isEmpty()) return oldDurChapterIndex
        val oldChapterNum = getChapterNum(oldDurChapterName)
        val oldName = getPureChapterName(oldDurChapterName)
        val newChapterSize = newChapterList.size
        val durIndex =
            if (oldChapterListSize == 0) oldDurChapterIndex
            else oldDurChapterIndex * oldChapterListSize / newChapterSize
        val min = max(0, min(oldDurChapterIndex, durIndex) - 10)
        val max = min(newChapterSize - 1, max(oldDurChapterIndex, durIndex) + 10)
        var nameSim = 0.0
        var newIndex = 0
        var newNum = 0
        if (oldName.isNotEmpty()) {
            for (i in min..max) {
                val newName = getPureChapterName(newChapterList[i].title)
                val temp = jaccardSimilarity.apply(oldName, newName)
                if (temp > nameSim) {
                    nameSim = temp
                    newIndex = i
                }
            }
        }
        if (nameSim < 0.96 && oldChapterNum > 0) {
            for (i in min..max) {
                val temp = getChapterNum(newChapterList[i].title)
                if (temp == oldChapterNum) {
                    newNum = temp
                    newIndex = i
                    break
                } else if (abs(temp - oldChapterNum) < abs(newNum - oldChapterNum)) {
                    newNum = temp
                    newIndex = i
                }
            }
        }
        return if (nameSim > 0.96 || abs(newNum - oldChapterNum) < 1) {
            newIndex
        } else {
            min(max(0, newChapterList.size - 1), oldDurChapterIndex)
        }
    }

    fun getDurChapter(
        oldBook: Book,
        newChapterList: List<BookChapter>
    ): Int {
        return oldBook.run {
            getDurChapter(durChapterIndex, durChapterTitle, newChapterList, totalChapterNum)
        }
    }

    private val chapterNamePattern1 by lazy {
        Pattern.compile(
            ".*?第([\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)[章节篇回集话]"
        )
    }

    @Suppress("RegExpSimplifiable")
    private val chapterNamePattern2 by lazy {
        Pattern.compile(
            "^(?:[\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[,:、])*([\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)(?:[,:、]|\\.[^\\d])"
        )
    }

    private val regexA by lazy {
        return@lazy "\\s".toRegex()
    }

    private fun getChapterNum(chapterName: String?): Int {
        chapterName ?: return -1
        val chapterName1 = StringUtils.fullToHalf(chapterName).replace(regexA, "")
        return StringUtils.stringToInt(
            (
                    chapterNamePattern1.matcher(chapterName1).takeIf { it.find() }
                        ?: chapterNamePattern2.matcher(chapterName1).takeIf { it.find() }
                    )?.group(1)
                ?: "-1"
        )
    }

    private val regexOther by lazy {
        // 所有非字母数字中日韩文字 CJK区+扩展A-F区
        @Suppress("RegExpDuplicateCharacterInClass")
        return@lazy "[^\\w\\u4E00-\\u9FEF〇\\u3400-\\u4DBF\\u20000-\\u2A6DF\\u2A700-\\u2EBEF]".toRegex()
    }

    @Suppress("RegExpUnnecessaryNonCapturingGroup", "RegExpSimplifiable")
    private val regexB by lazy {
        //章节序号，排除处于结尾的状况，避免将章节名替换为空字串
        return@lazy "^.*?第(?:[\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)[章节篇回集话](?!$)|^(?:[\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[,:、])*(?:[\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)(?:[,:、](?!$)|\\.(?=[^\\d]))".toRegex()
    }

    private val regexC by lazy {
        //前后附加内容，整个章节名都在括号中时只剔除首尾括号，避免将章节名替换为空字串
        return@lazy "(?!^)(?:[〖【《〔\\[{(][^〖【《〔\\[{()〕》】〗\\]}]+)?[)〕》】〗\\]}]$|^[〖【《〔\\[{(](?:[^〖【《〔\\[{()〕》】〗\\]}]+[〕》】〗\\]})])?(?!$)".toRegex()
    }

    private fun getPureChapterName(chapterName: String?): String {
        return if (chapterName == null) "" else StringUtils.fullToHalf(chapterName)
            .replace(regexA, "")
            .replace(regexB, "")
            .replace(regexC, "")
            .replace(regexOther, "")
    }

    /**
     * 对列表中重复的章节标题追加序号。
     * 同名标题第一次出现保持不变，第二次起在末尾追加 (2)(3)…
     * 原标题已带 (n) 结尾且与其它冲突时自动顺延，避免二次冲突。
     * 卷名与空标题同样参与处理。
     */
    fun makeTitlesUnique(chapters: List<BookChapter>) {
        // rawTitle -> 已出现次数（包含按原始标题统计的累计值）
        val titleCount = LinkedHashMap<String, Int>()
        chapters.forEach { chapter ->
            val raw = chapter.title
            val count = (titleCount[raw] ?: 0) + 1
            titleCount[raw] = count
            if (count > 1) {
                // 冲突检测：若 "raw(count)" 本身已存在，继续递增直到不冲突
                var n = count
                var newTitle = "$raw($n)"
                while (titleCount.containsKey(newTitle)) {
                    n++
                    newTitle = "$raw($n)"
                }
                titleCount[newTitle] = 1   // 占位，防止后续原标题恰好等于这个
                chapter.title = newTitle
            }
        }
    }

}
