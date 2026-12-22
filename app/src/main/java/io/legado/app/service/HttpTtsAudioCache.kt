package io.legado.app.service

import android.media.MediaMetadataRetriever
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.model.AiImagePersistentCache
import io.legado.app.ui.book.read.page.DialogRoleManager
import io.legado.app.ui.book.toc.AiCacheFileUtil
import io.legado.app.utils.AudioConcatUtil
import io.legado.app.utils.AudioConvertUtil
import io.legado.app.utils.AudioLogCollector
import io.legado.app.utils.BgmChapterMixer
import io.legado.app.utils.FileUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.SubTitleUtils
import io.legado.app.utils.VideoComposeUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File

/**
 * HTTP TTS 音频缓存工具类
 * 用于读取和合并已缓存的音频文件
 * 复用 HttpReadAloudService 中的缓存逻辑，确保文件名生成规则一致
 *
 * 已扩展：同时支持系统TTS缓存（TTSReadAloudService）
 */
object HttpTtsAudioCache {

    private val ttsFolderPath: String by lazy {
        val baseDir = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
        baseDir.absolutePath + File.separator + "httpTTS" + File.separator
    }

    /** 系统TTS缓存目录（11-28：解析收敛到 TtsAudioCacheDir，与播放侧同源） */
    private val sysTtsCacheDir: File by lazy {
        io.legado.app.help.TtsAudioCacheDir.dir().apply { if (!exists()) mkdirs() }
    }

    private fun speechRate(): Int {
        return AppConfig.speechRatePlay + 5
    }

    /**
     * 获取 TTS 缓存文件夹路径（HttpTTS）
     */
    fun getCacheFolderPath(): String = ttsFolderPath

    /**
     * 生成文件名（与 HttpReadAloudService.getFileNameHelper 保持一致）
     */
    fun getFileName(title: String, content: String, index: Int = -1): String {
        val t = title.trim()
        val c = content.trim()
        val indexPart = if (index >= 0) "|$index" else ""
        // 必须与 HttpReadAloudService.getFileNameHelper 保持完全一致（含精细语速刻度）
        return MD5Utils.md5Encode16(t) + "_" +
                MD5Utils.md5Encode16("${speechRate()}-${AppConfig.speechRatePlayFine}-$indexPart-|$c")
    }

    /**
     * 生成系统TTS缓存文件名——**转发到唯一权威实现** [TtsCacheFileName.sysTts]。
     *
     * 12-06：此前这里是第三份独立实现（自带 `engine|voice|rate|index|text` 拼串、
     * 且不对正文做归一化），与写入侧 [TTSReadAloudService.getCacheFileForText] 早已漂移：
     *  · 写入侧对正文 trim()，这里原样用 ⇒ 尾部空白/行尾段评标签让两边算出不同名字；
     *  · 写入侧 voice 优先取引擎实例 voice.name，这里只读设置项。
     * 漂移的后果就是「明明合成了却找不到」——与 12-06 末章 084 预加载重复合成同源。
     * 现在只留一个算法来源，读写两侧不会再分叉。
     */
    private fun getSysTtsFileName(
        chapterTitle: String,
        text: String,
        index: Int = -1
    ): String = "${TtsCacheFileName.sysTts(chapterTitle, text, index)}.wav"

    /**
     * 查找系统TTS缓存文件。
     * 尝试 index=segmentIndex，若找不到则尝试不带 index 的版本。
     */
    private fun findSysTtsCacheFile(
        chapterTitle: String,
        text: String,
        segmentIndex: Int
    ): File? {
        // 1. 尝试带 index 的版本
        val nameWithIndex = getSysTtsFileName(chapterTitle, text, segmentIndex)
        val fileWithIndex = File(sysTtsCacheDir, nameWithIndex)
        if (fileWithIndex.exists() && fileWithIndex.length() > 0) {
            return fileWithIndex
        }
        // 2. 尝试不带 index 的版本（fallback）
        val nameWithoutIndex = getSysTtsFileName(chapterTitle, text, -1)
        val fileWithoutIndex = File(sysTtsCacheDir, nameWithoutIndex)
        if (fileWithoutIndex.exists() && fileWithoutIndex.length() > 0) {
            return fileWithoutIndex
        }
        return null
    }

    /**
     * 检查缓存文件是否存在
     */
    fun hasCacheFile(fileName: String): Boolean {
        return FileUtils.exist("${ttsFolderPath}$fileName.mp3")
    }

    /**
     * 获取缓存文件
     */
    fun getCacheFile(fileName: String): File? {
        val file = File("${ttsFolderPath}$fileName.mp3")
        return if (file.exists()) file else null
    }

    /**
     * 检查是否是静音文件（2160字节）
     */
    fun isSilentFile(file: File): Boolean {
        return file.exists() && file.length() == 2160L
    }

    /**
     * 获取章节所有缓存音频文件（按朗读顺序）
     * 支持 HttpTTS 和系统TTS 两种缓存。
     * 对每个段落：优先查找 HttpTTS 缓存，找不到再找系统TTS 缓存。
     *
     * @param chapter 章节对象
     * @param book 书籍对象
     * @return 缓存文件列表（按顺序排列）
     */
    fun getChapterCachedAudioFiles(
        book: Book,
        chapter: BookChapter
    ): List<File> {
        val audioFiles = mutableListOf<File>()

        // 获取内容列表（与 HttpReadAloudService.preDownloadAudios 完全一致）
        val segments = getChapterSegments(book, chapter)

        segments.forEachIndexed { index, text ->
            val fileName = getFileName(chapter.title, text, index)
            // 12-22：判据换成 AppPattern.isNotReadAloud（先剥标签/内嵌 JSON/实体再判）。
            // 原来直接对原文 replace 纯符号正则，`<b>……</b>` 这类「只剩标签+符号」的段
            // 会被当成「有文字」⇒ 送去合成。三处（播放/预下载/配对）口径同时换。
            val speakText = if (AppPattern.isNotReadAloud(text)) "" else text

            if (speakText.isEmpty()) {
                // 全符号/空文本，先查 HttpTTS 静音缓存
                val httpFile = File("${ttsFolderPath}$fileName.mp3")
                if (httpFile.exists() && httpFile.length() > 0) {
                    audioFiles.add(httpFile)
                    return@forEachIndexed
                }
                // 再查系统TTS静音缓存（静默文件）
                val sysFile = findSysTtsCacheFile(chapter.title, text, index)
                if (sysFile != null) {
                    audioFiles.add(sysFile)
                }
            } else {
                // 正常文本，先查 HttpTTS 缓存
                val httpFile = File("${ttsFolderPath}$fileName.mp3")
                if (httpFile.exists() && httpFile.length() > 0) {
                    audioFiles.add(httpFile)
                    return@forEachIndexed
                }
                // 再查系统TTS 缓存
                val sysFile = findSysTtsCacheFile(chapter.title, text, index)
                if (sysFile != null) {
                    audioFiles.add(sysFile)
                }
            }
        }

        return audioFiles
    }

    /**
     * 获取章节缓存音频与对应朗读文本的配对列表（按段落顺序，仅包含有缓存音频的段落）。
     * 用于视频合成时保证「音频段」与「字幕文本段」严格一一对应：
     * 若某段落合成失败（无缓存）或纯符号/无中英文数字（无静音缓存），该段不会进入列表，
     * 音频与字幕同步跳过，避免二者按下标对齐时错位。
     *
     * @return List<Pair<音频文件, 朗读文本>>，与 audioFiles 等长的文本列表一一对应
     */
    fun getChapterAudioTextPairs(
        book: Book,
        chapter: BookChapter
    ): List<Pair<File, String>> {
        val pairs = mutableListOf<Pair<File, String>>()
        val segments = getChapterSegments(book, chapter)
        segments.forEachIndexed { index, text ->
            val fileName = getFileName(chapter.title, text, index)
            // 12-22：判据换成 AppPattern.isNotReadAloud（先剥标签/内嵌 JSON/实体再判）。
            // 原来直接对原文 replace 纯符号正则，`<b>……</b>` 这类「只剩标签+符号」的段
            // 会被当成「有文字」⇒ 送去合成。三处（播放/预下载/配对）口径同时换。
            val speakText = if (AppPattern.isNotReadAloud(text)) "" else text
            val found = if (speakText.isEmpty()) {
                // 全符号/空文本：查 HttpTTS 静音缓存
                val httpFile = File("${ttsFolderPath}$fileName.mp3")
                if (httpFile.exists() && httpFile.length() > 0) httpFile
                else findSysTtsCacheFile(chapter.title, text, index)
            } else {
                val httpFile = File("${ttsFolderPath}$fileName.mp3")
                if (httpFile.exists() && httpFile.length() > 0) httpFile
                else findSysTtsCacheFile(chapter.title, text, index)
            }
            if (found != null && found.exists() && found.length() > 0) {
                pairs.add(found to text)
            }
        }
        return pairs
    }

    /**
     * 获取章节的朗读片段列表（与 HttpReadAloudService.preDownloadAudios 逻辑一致）
     */
    private fun getChapterSegments(book: Book, chapter: BookChapter): List<String> {
        val segments = mutableListOf<String>()

        // 获取原始内容
        val rawContent = BookHelp.getContent(book, chapter) ?: return emptyList()

        // 内容处理（与 getPurifiedChapterContent 逻辑一致）
        val contentProcessor = ContentProcessor.get(book)
        val bookContent = contentProcessor.getContent(
            book = book,
            chapter = chapter,
            content = rawContent,
            includeTitle = false, // 不在这里包含标题，后面单独添加
            useReplace = AppConfig.replaceEnableDefault && book.getUseReplaceRule(),
            chineseConvert = AppConfig.chineseConverterType != 0,
            fixQuote = book.getFixQuote(),
            reSegment = book.getReSegment()
        )

        // 如果需要朗读标题，添加标题（与预下载逻辑一致）
        if (AppConfig.readAloudTitle) {
            segments.add(chapter.title)
        }

        // 添加正文内容（按换行分割，与预下载逻辑一致）
        segments.addAll(bookContent.textList)

        return segments
    }

    /**
     * 获取章节的朗读片段列表（直接传入内容列表，用于兼容性）
     */
    fun getChapterCachedAudioFilesByContent(
        chapterTitle: String,
        contentList: List<String>
    ): List<File> {
        val audioFiles = mutableListOf<File>()

        contentList.forEachIndexed { index, text ->
            val fileName = getFileName(chapterTitle, text, index)
            // 12-22：判据换成 AppPattern.isNotReadAloud（先剥标签/内嵌 JSON/实体再判）。
            // 原来直接对原文 replace 纯符号正则，`<b>……</b>` 这类「只剩标签+符号」的段
            // 会被当成「有文字」⇒ 送去合成。三处（播放/预下载/配对）口径同时换。
            val speakText = if (AppPattern.isNotReadAloud(text)) "" else text

            if (speakText.isEmpty()) {
                // 全符号/空文本，先查 HttpTTS 静音缓存
                val httpFile = File("${ttsFolderPath}$fileName.mp3")
                if (httpFile.exists() && httpFile.length() > 0) {
                    audioFiles.add(httpFile)
                    return@forEachIndexed
                }
                val sysFile = findSysTtsCacheFile(chapterTitle, text, index)
                if (sysFile != null) {
                    audioFiles.add(sysFile)
                }
            } else {
                // 正常文本，先查 HttpTTS 缓存
                val httpFile = File("${ttsFolderPath}$fileName.mp3")
                if (httpFile.exists() && httpFile.length() > 0) {
                    audioFiles.add(httpFile)
                    return@forEachIndexed
                }
                // 再查系统TTS 缓存
                val sysFile = findSysTtsCacheFile(chapterTitle, text, index)
                if (sysFile != null) {
                    audioFiles.add(sysFile)
                }
            }
        }

        return audioFiles
    }

    /**
     * 查找章节中某段文本对应的缓存音频文件（用于字幕生成）
     * 支持 HttpTTS 和系统TTS。
     *
     * @return 找到的缓存文件，或 null
     */
    fun findCacheFileForSegment(
        chapterTitle: String,
        segmentText: String,
        segmentIndex: Int = -1
    ): File? {
        // 1. 先查找 HttpTTS 缓存
        val fileName = getFileName(chapterTitle, segmentText, segmentIndex)
        val httpFile = File("${ttsFolderPath}$fileName.mp3")
        if (httpFile.exists() && httpFile.length() > 0) {
            return httpFile
        }
        // 2. 再查找系统TTS 缓存
        return findSysTtsCacheFile(chapterTitle, segmentText, segmentIndex)
    }

    /**
     * 检查章节是否有缓存音频
     */
    fun hasChapterCache(book: Book, chapter: BookChapter): Boolean {
        return getChapterCachedAudioFiles(book, chapter).isNotEmpty()
    }

    /**
     * 获取章节缓存文件的数量
     */
    fun getChapterCacheCount(book: Book, chapter: BookChapter): Int {
        return getChapterCachedAudioFiles(book, chapter).size
    }

    /**
     * 删除指定章节的缓存音频文件（HttpTTS + 系统TTS）。
     * 复用 getChapterSegments 的分段逻辑逐段重算文件名哈希，精确删除当前章节缓存。
     * @return 删除的文件数量
     */
    fun deleteBookChapterCache(book: Book, chapter: BookChapter): Int {
        val segments = getChapterSegments(book, chapter)
        if (segments.isEmpty()) return 0
        var deleted = 0
        segments.forEachIndexed { index, text ->
            val fileName = getFileName(chapter.title, text, index)
            // 1. 删除 HttpTTS 缓存（含 .mp3 与 .seginfo 元数据）
            val httpFile = File("${ttsFolderPath}$fileName.mp3")
            if (httpFile.exists() && httpFile.delete()) deleted++
            val httpSeg = File("${ttsFolderPath}$fileName.seginfo")
            if (httpSeg.exists() && httpSeg.delete()) deleted++
            // 2. 删除系统TTS缓存（带 index 与不带 index 两种命名）
            val sysWithIndex = File(sysTtsCacheDir, getSysTtsFileName(chapter.title, text, index))
            if (sysWithIndex.exists() && sysWithIndex.delete()) deleted++
            val sysWithoutIndex = File(sysTtsCacheDir, getSysTtsFileName(chapter.title, text, -1))
            if (sysWithoutIndex.exists() && sysWithoutIndex.delete()) deleted++
        }
        return deleted
    }

    /**
     * 删除指定章节中，所有名为 [roleName] 的角色所在段落的缓存音频（HttpTTS + 系统TTS）。
     *
     * 段落是最小删除单位：只要某段落内出现目标名字（可能同段落出现多次同名，或同段落还有别的名字），
     * 该段落整段音频即被删除。同名角色在同一段落出现多次时仅删除一次（按段落去重）。
     *
     * 复用 attachAnnotations 同源的 seq 计数规则（遇到中文左双引号 "“" 即 globalSeq++），
     * 跳过朗读标题段；缓存里的序号 0 是脚本给章节标题引号留的占位，正文对话从 1 开始，
     * 因此 0 不参与目标段落匹配，避免标题引号把正文序号带偏。
     * 结合 DialogRoleManager.loadChapterCache 的 seq→角色 映射，定位目标名字覆盖的段落集合。
     *
     * @param roleName 目标角色姓名（按此名全文匹配本章 JSON 中的角色）
     * @return 删除的文件数量
     */
    fun deleteChapterRoleAudioCache(book: Book, chapter: BookChapter, roleName: String): Int {
        if (roleName.isBlank()) return 0
        val segments = getChapterSegments(book, chapter)
        if (segments.isEmpty()) return 0

        // 取出本章所有名字 == roleName 的正文 seq 集合。
        // 脚本判定为章节标题的引号会以 realSeq=0 写进章节 JSON，0 只是标题占位，
        // 不对应任何正文段落，必须从目标里排除，否则不该删的段落会被牵连。
        val cache = DialogRoleManager.loadChapterCache(
            book.name,
            AiCacheFileUtil.chapterCacheTitle(book, chapter)
        )
        if (cache.isEmpty()) return 0
        val targetSeqs = cache.filter { (seq, info) -> seq > 0 && info.name == roleName }.keys

        // 用同源 seq 计数规则，把目标 seq 映射到段落 index 集合（Set 自动去重）
        val targetParagraphs = mutableSetOf<Int>()
        var globalSeq = 0
        val hasTitleSegment = AppConfig.readAloudTitle
        segments.forEachIndexed { paraIndex, text ->
            // 标题段不参与角色序号：getChapterSegments 在 readAloudTitle 时把标题放在 0，
            // 这里只跳过计数，保留 paraIndex 原值，文件名里的段落序号不能跟着前移。
            if (hasTitleSegment && paraIndex == 0) return@forEachIndexed
            for (ch in text) {
                if (ch == '“') {
                    globalSeq++
                    if (globalSeq in targetSeqs) {
                        targetParagraphs.add(paraIndex)
                    }
                }
            }
        }
        if (targetParagraphs.isEmpty()) return 0

        // 对命中的段落，复用逐段删除逻辑（HttpTTS + 系统TTS 两种模式）
        var deleted = 0
        targetParagraphs.forEach { index ->
            val text = segments[index]
            val fileName = getFileName(chapter.title, text, index)
            val httpFile = File("${ttsFolderPath}$fileName.mp3")
            if (httpFile.exists() && httpFile.delete()) deleted++
            val httpSeg = File("${ttsFolderPath}$fileName.seginfo")
            if (httpSeg.exists() && httpSeg.delete()) deleted++
            val sysWithIndex = File(sysTtsCacheDir, getSysTtsFileName(chapter.title, text, index))
            if (sysWithIndex.exists() && sysWithIndex.delete()) deleted++
            val sysWithoutIndex = File(sysTtsCacheDir, getSysTtsFileName(chapter.title, text, -1))
            if (sysWithoutIndex.exists() && sysWithoutIndex.delete()) deleted++
        }
        return deleted
    }

    /**
     * 自动合并章节缓存音频并保存。
     * 支持 HttpTTS 和系统TTS 双模式缓存查找。
     * 根据设置决定输出格式：WAV 或 M4A。
     */
    suspend fun mergeChapterAudioAuto(
        book: Book,
        chapter: BookChapter,
        chapterIndex: Int,
        service: BaseReadAloudService? = null
    ) {
        try {
            val audioFiles = getChapterCachedAudioFiles(book, chapter)
            if (audioFiles.isEmpty()) {
                AppLog.put("自动合并: 无缓存音频, chapter=${chapter.title}")
                return
            }

            val outputFolder = AudioConcatUtil.getDownloadFolder(book.name)
            val chapterTitle = AudioConcatUtil.sanitizeChapterTitle(chapter.title)
            val filePrefix = "${String.format("%04d", chapterIndex + 1)}_$chapterTitle"
            val wavFile = File(outputFolder, "${filePrefix}.wav")

            // 两类音效各管各的：正则音效看「音效模式」，AI 音效只看「启用AI音效」开关
            val effectMode = if (book.bookUrl.isNotBlank())
                AppConfig.getEffectiveSoundEffectMode(book.bookUrl) else AppConfig.soundEffectMode
            val wantRuleEffect = AppConfig.mixSoundEffectOnMerge && service != null && effectMode != "off"
            val wantAiEffect = AppConfig.mixSoundEffectOnMerge && AppConfig.aiEffectEnabled
            val wantBgm = AppConfig.mixBgmOnMerge
            if ((wantRuleEffect || wantAiEffect || wantBgm) && tryMixChapter(
                    book = book,
                    chapter = chapter,
                    chapterIndex = chapterIndex,
                    audioFiles = audioFiles,
                    outputFolder = outputFolder,
                    filePrefix = filePrefix,
                    withRuleEffects = wantRuleEffect,
                    withAiEffects = wantAiEffect
                )
            ) {
                AppLog.put(
                    "混音合并完成(正则音效=$wantRuleEffect, AI音效=$wantAiEffect, 背景音乐=$wantBgm): ${wavFile.name}"
                )
                // 开启「保存为 M4A」：把混音完成的 WAV 转成 M4A，否则保留 WAV
                if (AppConfig.convertToMp3AfterMerge) {
                    val m4aFile = File(outputFolder, "${filePrefix}.m4a")
                    // 带背景音乐时提高码率，64k 下音乐明显发糊
                    val bitRate = if (wantBgm) 128000 else 64000
                    if (AudioConvertUtil.wavToAac(wavFile, m4aFile, bitRate) && m4aFile.exists() && m4aFile.length() > 0) {
                        wavFile.delete()
                        AppLog.put("混音合并(M4A)完成: ${m4aFile.name}")
                    } else {
                        AppLog.put("混音合并转 M4A 失败，保留 WAV: ${wavFile.name}")
                    }
                }
                if (AppConfig.saveVideoWithMerge) {
                    // 把带背景音乐/音效的混音文件作为视频音轨传入。
                    // 转 M4A 后 WAV 已被删除，此时改用 M4A，否则视频会丢掉背景音乐与音效。
                    val mixedForVideo = if (wavFile.exists() && wavFile.length() > 0) {
                        wavFile
                    } else {
                        File(outputFolder, "${filePrefix}.m4a").takeIf { it.exists() && it.length() > 0 }
                    }
                    mergeChapterVideo(
                        book, chapter, chapterIndex, audioFiles, outputFolder,
                        filePrefix, mixedAudioFile = mixedForVideo
                    )
                } else if (AppConfig.saveTextWithMerge) {
                    saveChapterSrtAuto(book, chapter, outputFolder, filePrefix)
                }
                return
            }

            // 原合并逻辑（不含音效）
            val convertToM4a = AppConfig.convertToMp3AfterMerge
            val m4aFile = File(outputFolder, "${filePrefix}.m4a")
            val tempDir = File(outputFolder, "temp_m4a_auto_${System.currentTimeMillis()}")

            if (convertToM4a) {
                tempDir.mkdirs()
                val m4aFiles = AudioConvertUtil.convertWavFilesToM4aParallel(
                    inputFiles = audioFiles,
                    outputDir = tempDir,
                    bitRate = 64000,
                    maxThreads = 30
                )
                val validM4aFiles = m4aFiles.filterNotNull()
                if (validM4aFiles.isNotEmpty()) {
                    val sortedM4aFiles = validM4aFiles.sortedBy { it.name }
                    val success = AudioConcatUtil.concatM4aFiles(
                        inputFiles = sortedM4aFiles,
                        outputFile = m4aFile
                    )
                    if (success) {
                        AppLog.put("合并完成: ${m4aFile.name}")
                    }
                    sortedM4aFiles.forEach { it.delete() }
                    tempDir.delete()
                } else {
                    val success = AudioConcatUtil.concatAudioFiles(audioFiles, wavFile)
                    if (success) {
                        AppLog.put("合并完成: ${wavFile.name}")
                    }
                }
            } else {
                val success = AudioConcatUtil.concatAudioFiles(audioFiles, wavFile)
                if (success) {
                    AppLog.put("合并完成: ${wavFile.name}")
                }
            }

            if (AppConfig.saveVideoWithMerge) {
                mergeChapterVideo(book, chapter, chapterIndex, audioFiles, outputFolder, filePrefix)
            } else if (AppConfig.saveTextWithMerge) {
                saveChapterSrtAuto(book, chapter, outputFolder, filePrefix)
            }
        } catch (e: Exception) {
            AppLog.put("自动合并异常: ${e.localizedMessage}", e)
        }
    }

    /**
     * 尝试将章节缓存音频与「背景音乐 + 音效」混音合并为完整 WAV。
     *
     * 叠加顺序：正文(人声) → 背景音乐(铺底) → 音效(最上层)。
     * 背景音乐轨道由 [BgmExportPlanner] 离线规划，音量取 [AppConfig.bgmVolume]，
     * 与朗读播放时听到的音量一致。
     *
     * 两类音效各管各的：正则音效只受「音效模式」约束，AI 音效只看「启用AI音效」，
     * 与播放时的 checkRuleEffects / checkAiEffects 保持同一套语义。
     *
     * @param withRuleEffects 是否叠加正则替换规则音效
     * @param withAiEffects 是否叠加 AI 识别音效（读已落盘的 AiEffectStore 记录）
     * @return true 表示混音成功并写出文件
     */
    private suspend fun tryMixChapter(
        book: Book,
        chapter: BookChapter,
        chapterIndex: Int,
        audioFiles: List<File>,
        outputFolder: File,
        filePrefix: String,
        withRuleEffects: Boolean,
        withAiEffects: Boolean
    ): Boolean {
        return withContext(Dispatchers.IO) {
            val bgmWorkDir = File(outputFolder, ".bgm_tmp_${System.currentTimeMillis()}")
            try {
                val segments = getChapterSegments(book, chapter)
                if (segments.size != audioFiles.size) {
                    AppLog.put("混音: 段落数(${segments.size})与音频数(${audioFiles.size})不一致，跳过混音")
                    return@withContext false
                }
                // AI 音效识别记录：paraIndex -> 该段落选中的音效（只由「启用AI音效」决定）
                val aiEffectRecords = if (withAiEffects) {
                    AiEffectStore.load(book.bookUrl, chapterIndex)
                        .associateBy { it.paraIndex }
                } else {
                    emptyMap()
                }
                val enabledAiPaths = if (withAiEffects) {
                    AiEffectIndex.ensureLoaded()
                    AiEffectIndex.allEntries()
                        .filter { it.isEnabled }
                        .mapTo(HashSet()) { it.path }
                } else {
                    emptySet()
                }
                val aiEffectPaths = mutableSetOf<String>()
                val segInfos = mutableListOf<AudioConcatUtil.SegmentInfo>()
                segments.forEachIndexed { index, text ->
                    // 两类音效都不混时无需解析文本，字符数仅用于占位
                    if (!withRuleEffects && !withAiEffects) {
                        segInfos.add(AudioConcatUtil.SegmentInfo(text.length, emptyList()))
                        return@forEachIndexed
                    }
                    // 正则音效：短段落带上一段衔接后再匹配，与朗读时保持一致。
                    // 音效模式关闭时用原文当净文本，AI 音效的偏移换算仍然准确。
                    var clean = text
                    val segEffects = mutableListOf<AudioConcatUtil.SegmentEffect>()
                    if (withRuleEffects) {
                        val parsed = BaseReadAloudService.extractSoundEffectsForMerge(
                            text,
                            segments.getOrNull(index - 1).orEmpty()
                        )
                        clean = parsed.first
                        parsed.second.forEach {
                            segEffects.add(AudioConcatUtil.SegmentEffect(it.fileName, it.charOffset))
                        }
                    }
                    // AI 音效：按净字数比例换算偏移，与朗读时的位置序号/at 一致
                    if (withAiEffects) {
                        aiEffectRecords[index]?.effects?.forEach { pick ->
                            if (pick.path.isBlank() || pick.path !in enabledAiPaths) return@forEach
                            val ratio = AiEffectAnalyzer.ratioOfPos(text, pick.pos, pick.at)
                            segEffects.add(
                                AudioConcatUtil.SegmentEffect(
                                    pick.path,
                                    (clean.length * ratio).toInt().coerceIn(0, clean.length)
                                )
                            )
                            aiEffectPaths.add(pick.path)
                        }
                    }
                    segInfos.add(
                        AudioConcatUtil.SegmentInfo(
                            textLength = clean.length,
                            effects = segEffects
                        )
                    )
                }
                val bgmTracks = if (AppConfig.mixBgmOnMerge) {
                    BgmExportPlanner.planTracks(book.bookUrl, chapterIndex, segments, audioFiles)
                } else {
                    emptyList<BgmChapterMixer.Track>()
                }
                val wavFile = File(outputFolder, "${filePrefix}.wav")
                // 提前下载 AI 音效，混音时直接取本地文件
                val aiEffectFiles = HashMap<String, File>()
                aiEffectPaths.forEach { path ->
                    AiEffectDownloader.obtain(path)?.let { aiEffectFiles[path] = it }
                }
                AudioConcatUtil.mixChapterWithBgmAndEffects(
                    audioFiles = audioFiles,
                    segments = segInfos,
                    bgmTracks = bgmTracks,
                    bgmFileProvider = { name -> BgmManager.resolveBgmFile(name, bgmWorkDir) },
                    bgmWorkDir = bgmWorkDir,
                    volume = AppConfig.soundEffectVolume / 100f,
                    outputFile = wavFile,
                    // AI 音效是相对路径（含"/"），规则音效是 JSON 文件名。
                    // provider 不是 suspend，故 AI 音效在这里提前下载好，provider 只查表。
                    effectFileProvider = { fileName ->
                        if (fileName.contains('/')) {
                            aiEffectFiles[fileName]
                        } else {
                            BaseReadAloudService.getSoundEffectAudioFile(fileName)
                        }
                    }
                )
            } catch (e: Exception) {
                AppLog.put("混音异常: ${e.localizedMessage}", e)
                false
            } finally {
                // 清理 BGM 解码中间文件
                try { bgmWorkDir.deleteRecursively() } catch (_: Exception) {}
            }
        }
    }

    /**
     * 将章节缓存音频与音效混音合并为完整 WAV（无需 service 实例，供目录界面手动保存复用）。
     * 复用 BaseReadAloudService 的静态音效解析/下载解码逻辑。
     * @return true 表示混音成功并写出文件
     */
    suspend fun mergeChapterAudioWithEffects(
        book: Book,
        chapter: BookChapter,
        audioFiles: List<File>,
        outputFolder: File,
        filePrefix: String,
        withRuleEffects: Boolean = true,
        withAiEffects: Boolean = false
    ): Boolean {
        return tryMixChapter(
            book = book,
            chapter = chapter,
            chapterIndex = chapter.index,
            audioFiles = audioFiles,
            outputFolder = outputFolder,
            filePrefix = filePrefix,
            withRuleEffects = withRuleEffects,
            withAiEffects = withAiEffects
        )
    }

    /**
     * 将章节缓存音频与已保存的 AI 图片合成为 MP4 视频（字幕烧入画面）。
     * 复用 [AiImagePersistentCache.getChapterImageTracks] 查询已保存图片，绝不重新生图。
     * 某章没有任何已保存图片时返回 false（调用方据此报错/提示）。
     * 成功后将删除独立的 WAV/M4A 音频文件，只保留 MP4。
     */
    suspend fun mergeChapterVideo(
        book: Book,
        chapter: BookChapter,
        chapterIndex: Int,
        audioFiles: List<File>,
        outputFolder: File,
        filePrefix: String,
        mixedAudioFile: File? = null
    ): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val imageTracks = AiImagePersistentCache.getChapterImageTracks(book.name, chapterIndex, chapter.title)
                if (imageTracks.isEmpty()) {
                    AppLog.put("保存视频: 本章没有已保存的AI图片，无法生成视频: ${chapter.title}")
                    return@withContext false
                }
                // 按段落配对：仅保留有缓存音频的段落，音频与字幕严格一一对应，
                // 避免某段合成失败/纯符号无中英文数字被跳过时，音频与字幕按下标对齐导致错位
                val audioTextPairs = getChapterAudioTextPairs(book, chapter)
                val alignedAudioFiles = audioTextPairs.map { it.first }
                val alignedSegmentTexts = audioTextPairs.map { it.second }
                if (alignedAudioFiles.isEmpty()) {
                    AppLog.put("保存视频失败：章节《${chapter.title}》未找到任何音频缓存，无法生成视频")
                    return@withContext false
                }
                val mp4File = File(outputFolder, "${filePrefix}.mp4")
                val ok = VideoComposeUtil.composeSlideshowVideo(
                    audioFiles = alignedAudioFiles,
                    imageTracks = imageTracks.map {
                        VideoComposeUtil.ImageTrack(it.file, it.startPara, it.endPara)
                    },
                    segmentTexts = alignedSegmentTexts,
                    outputFile = mp4File,
                    mixedAudioFile = mixedAudioFile,
                    frameRate = 10,
                    burnSubtitle = AppConfig.saveVideoWithMerge,
                    subtitleFontSizeScale = AppConfig.videoSubtitleFontSizeScale,
                    subtitleVOffset = AppConfig.videoSubtitleVOffset,
                    splitSubtitle = AppConfig.videoSubtitleSplit,
                    subtitleMaxChars = AppConfig.srtSubtitleMaxChars
                )
                if (ok && mp4File.exists() && mp4File.length() > 0) {
                    // 只保留视频，删除独立的音频文件
                    File(outputFolder, "${filePrefix}.wav").delete()
                    File(outputFolder, "${filePrefix}.m4a").delete()
                    true
                } else {
                    AppLog.put("保存视频失败: ${chapter.title}")
                    false
                }
            } catch (e: Exception) {
                AppLog.put("保存视频异常: ${e.localizedMessage}", e)
                false
            }
        }
    }

    /**
     * 保存章节字幕为 SRT 文件（双模式缓存查找）
     */
    private suspend fun saveChapterSrtAuto(book: Book, chapter: BookChapter, outputFolder: File, filePrefix: String) {
        try {
            val chapterSegments = getChapterSegments(book, chapter)
            if (chapterSegments.isEmpty()) {
                AppLog.put("自动合并: 未获取到章节文本")
                return
            }

            val retriever = MediaMetadataRetriever()
            val segments = mutableListOf<SubTitleUtils.AudioSegment>()

            try {
                for ((index, segmentText) in chapterSegments.withIndex()) {
                    val cacheFile = findCacheFileForSegment(chapter.title, segmentText, index)
                    if (cacheFile == null) {
                        AppLog.putDebug("字幕生成: 段落无缓存，舍弃: ${segmentText.take(20)}...")
                        continue
                    }
                    val duration = try {
                        retriever.setDataSource(cacheFile.absolutePath)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } catch (e: Exception) {
                        AppLog.putDebug("字幕生成: 读取时长失败: ${e.message}")
                        0L
                    }
                    segments.add(SubTitleUtils.AudioSegment(segmentText, duration))
                }
            } finally {
                retriever.release()
            }

            if (segments.isEmpty()) {
                AppLog.put("自动合并: 没有有效的音频片段生成字幕")
                return
            }

            val srtContent = SubTitleUtils.generateSrtFromAudioSegments(
                segments,
                AppConfig.srtSubtitleMaxChars,
                AppConfig.srtSubtitleTimeOffset
            )
            val srtFile = File(outputFolder, "${filePrefix}.srt")
            withContext(Dispatchers.IO) {
                srtFile.writeText(srtContent, Charsets.UTF_8)
            }
            AppLog.put("自动合并: SRT字幕保存成功: ${srtFile.absolutePath}")
        } catch (e: Exception) {
            AppLog.put("自动合并: 生成SRT字幕失败: ${e.localizedMessage}", e)
        }
    }
}
