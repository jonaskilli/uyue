package io.legado.app.model

/**
 * 12-18：朗读进度事件（[io.legado.app.constant.EventBus.TTS_PROGRESS]）的载荷。
 *
 * 为什么要带身份：旧载荷只有一个 Int（段在章内的字符位置），界面拿到后直接
 * `ReadBook.durChapterPos = progress`，再用**当前章**的页表反查页码。
 * 真机 12-18 04:33:25 实锤：手翻到第16章后，第15章旧播放又推来 3074，
 * 界面把它当第16章的位置 → 反查出第17页（章末）→ 闪到章末，随后新落点
 * 又把它拉回第0页（「先跳章末再跳章首」）。
 *
 * 字段说明：
 *  · [progress]   段在章内的字符位置（与旧 Int 载荷同口径）；
 *  · [bookUrl]    这份位置所属的书；
 *  · [chapterIndex] 这份位置所属的章（0 基）；
 *  · [landedSeq]  产生这份位置的落点请求序号。界面只认「服务当前落点序号」
 *                 一致的事件，避免旧播放/旧落点在切章或翻页窗口里改页。
 */
data class TtsProgress(
    val progress: Int,
    val bookUrl: String,
    val chapterIndex: Int,
    val landedSeq: Long
)
