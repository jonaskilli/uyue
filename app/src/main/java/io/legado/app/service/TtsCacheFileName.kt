package io.legado.app.service

import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadAloud
import io.legado.app.utils.MD5Utils

/**
 * 系统 TTS 缓存文件名——**唯一权威算法**（11-21 抽取）。
 *
 * ## 为什么必须有这个 object
 *
 * 此前缓存文件名算法有两份独立实现：
 *   · 写入侧 = [TTSReadAloudService.getCacheFileForText] / getFileNameHelper（含 play 路径）
 *   · 扫描侧 = AudioCacheIndicatorManager.scanChapter / getCacheFile（阅读页缓存标记自算）
 * 两份代码早已漂移，真机 11-21 实锤「预缓存过了、阅读页标记全灰」：
 *   ① voice：写入侧 `textToSpeech?.voice?.name` 优先（引擎实际 voice.name），
 *      扫描侧只读 AppConfig.sysTtsVoiceName——引擎 voice.name ≠ 设置项时**全部 miss**；
 *   ② 章名 titlePart：写入侧按请求时的 chapterTitle（预加载笔可能属于别的章），
 *      扫描侧永远用当前章 title——串章段落写到别的 titlePart 下，标记永远扫不到。
 * 修法 = 写入与扫描调同一个函数，算法只此一份，漂移不再可能。
 *
 * ## voice 的取值口径
 *
 * 写入发生在朗读服务里，能拿到引擎实例的 voice.name；扫描发生在阅读界面，
 * 拿不到。统一口径：**能拿到引擎实例就用 voice.name，否则用设置项**——
 * 与写入侧 `textToSpeech?.voice?.name ?: AppConfig.sysTtsVoiceName ?: "default"`
 * 逐字一致。扫描侧传 voice=null 即自动落设置项；只要引擎初始化时写入的
 * voice.name 与设置项一致（正常情况），两侧就命中同一文件名。
 */
object TtsCacheFileName {

    /**
     * 系统 TTS 缓存文件名（不含扩展名，.wav 由调用方加）。
     * 与 TTSReadAloudService.getFileNameHelper 完全同源。
     *
     * @param voice 引擎 voice.name；null = 扫描侧拿不到引擎实例，回落设置项
     */
    fun sysTts(
        title: String,
        content: String,
        index: Int = -1,
        engine: String? = null,
        voice: String? = null,
        ttsSpeechRate: Int = AppConfig.ttsSpeechRate,
    ): String {
        val t = title.trim()
        // 12-06：内容先做归一化再算键，见 [normalizeForKey] 的注释（两条取段路径的
        // 段评标签/空白形态不一致，会让同一段算出两个键 ⇒ 预载白合成）。
        val c = normalizeForKey(content)
        val eng = engine ?: ReadAloud.ttsEngine ?: "default"
        val v = voice ?: AppConfig.sysTtsVoiceName ?: "default"
        val rate = (ttsSpeechRate + 5) / 10f
        val indexPart = if (index >= 0) "|$index" else ""
        val key = MD5Utils.md5Encode16("$eng|$v|$rate$indexPart|$c")
        val titlePart = if (t.isNotEmpty()) MD5Utils.md5Encode16(t) + "_" else ""
        return "$titlePart$key"
    }

    /**
     * HttpTTS 缓存文件名（不含扩展名）。与 HttpReadAloudService.getFileNameHelper 同源。
     *
     * @param speechRate粗 AppConfig.speechRatePlay + 5 由调用方算好传入
     *（写入侧该字段是服务级成员，扫描侧取实时设置，同口径）
     */
    fun httpTts(
        title: String,
        content: String,
        index: Int = -1,
        speechRate: Int,
        fineRate: Int = AppConfig.speechRatePlayFine,
    ): String {
        val t = title.trim()
        val c = content.trim()
        val indexPart = if (index >= 0) "|$index" else ""
        return MD5Utils.md5Encode16(t) + "_" +
            MD5Utils.md5Encode16("$speechRate-$fineRate-$indexPart-|$c")
    }

    /**
     * 缓存键的内容归一化（12-06，只用于 [sysTts]）。
     *
     * ## 为什么需要
     *
     * 同一段正文会被**两条取段路径**产出不同形态：
     *  · 优先走内存里的 TextChapter（页面已渲染，行尾段评/配图的 `<img …>` 标签保留）；
     *  · 拿不到再回退 ContentProcessor 重新解析（标签已被 splitTrailingTags 清理，
     *    段落切分也可能不同）。
     *
     * 真机实锤（12-06 14:33 与 14:42，书《强占男配肥村姑》末章 084）：
     *  · 读 082 时按 offset=2 预载 084（第一轮），
     *  · 读 083 时按 offset=1 又预载 084（第二轮）——末章是唯一「下一章」，两轮必然撞车；
     *  · 第二轮 26 段里 21 段正是第一轮带 `<img …getDPSvg(…)>` 段评标签的那批，
     *    剥掉标签后逐字相同、只差尾部空白 ⇒ 旧算法算出**两个不同键** ⇒ 判「没缓存」
     *    ⇒ 重新合成 ⇒ 日志成批重复「请求音频」、音频缓存里同段两份文件。
     *
     * ## 为什么剥标签是安全的
     *
     * 标签与空白都不进入合成音频（实测同段带/不带标签均 91.9 KB），
     * 音效是播放侧按标记另行触发、不在 TTS 音频里。
     * 所以按「剥 HTML 标签 + 折叠空白」算键，两条路径必然落到同一个文件名。
     *
     * ## 口径说明（为什么不改 httpTts）
     *
     * 本次只复现并修复系统 TTS 这条链（UTTS）。`httpTts` 的内容在调用方已先经
     * HttpReadAloudService.purifySpeakText 处理，标签本就不参与算键，也不存在
     * 「两条取段路径」的分叉，故保持原样不动——改它只会白白作废 HTTP TTS 的全量缓存。
     */
    private fun normalizeForKey(content: String): String {
        return content
            .replace(Regex("<img[^>]*>"), "")
            .replace(Regex("<[a-zA-Z][^>]*>|</[a-zA-Z][^>]*>"), "")
            .replace(Regex("&[a-zA-Z#0-9]+;"), "")
            // 半角空白与全角空格（U+3000，段落首行缩进）一起折叠成单个空格，再去掉首尾
            .replace(Regex("[\\s\\u3000]+"), " ")
            .trim()
    }
}
