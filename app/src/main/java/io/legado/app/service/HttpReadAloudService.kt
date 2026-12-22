package io.legado.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.wav.WavExtractor
import com.script.ScriptException
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.model.VnParagraph
import io.legado.app.model.VnSubtitlePos
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.utils.observeEvent
import io.legado.app.utils.postEvent
import kotlinx.coroutines.isActive
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.HttpTTS
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.audio.GainAudioProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.exoplayer.InputStreamDataSource
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.tts.TtsEngineActivator
import io.legado.app.help.tts.TtsWebSocketHelper
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.toc.AiCacheFileUtil
import io.legado.app.utils.AudioCacheValidator
import io.legado.app.utils.AudioConcatUtil
import io.legado.app.utils.AudioConvertUtil
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.utils.FileUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.SubTitleUtils
import io.legado.app.utils.externalFiles
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.servicePendingIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.mozilla.javascript.WrappedException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import splitties.init.appCtx
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.InputStream
import kotlin.coroutines.coroutineContext

/**
 * 在线朗读服务 (最终修复版)
 * 1. [修复] 退出听书键失效 (onDestroy 同步调用)
 * 2. [修复] 全符号/空文本段落卡死 (生成静音文件)
 * 3. [修复] 章节名重复下载 (trim)
 * 4. [优化] BGM 不乱切歌
 */
@SuppressLint("UnsafeOptInUsageError")
class HttpReadAloudService : BaseReadAloudService(), Player.Listener {

    companion object {
        private var instance: HttpReadAloudService? = null

        /** 为 JS 朗读引擎注入通用的 Websocket 构造函数（兼容 Rhino） */
        private val WEBSOCKET_JS_BRIDGE = """
            if (typeof Websocket === 'undefined' && typeof ws !== 'undefined' && ws._connectNative) {
                function Websocket(url, headers) {
                    var nativeConn = ws._connectNative(url, headers || {});
                    this.readyState = nativeConn.readyState;
                    var callbacks = {};
                    var self = this;
                    this.on = function(event, fn) {
                        callbacks[event] = fn;
                        nativeConn.on(event, function() {
                            self.readyState = nativeConn.readyState;
                            var cb = callbacks[event];
                            if (cb) {
                                var args = Array.prototype.slice.call(arguments);
                                cb.apply(self, args);
                            }
                        });
                        // 修复 Race Condition：如果事件在注册前已触发，立即补偿回调
                        if (event === 'open' && nativeConn.readyState === 1) {
                            self.readyState = 1;
                            fn.call(self);
                        }
                        if (event === 'error' && nativeConn.readyState === 3) {
                            self.readyState = 3;
                            fn.call(self, "WebSocket error");
                        }
                        if (event === 'close' && nativeConn.readyState === 3) {
                            self.readyState = 3;
                            fn.call(self, 1000, "");
                        }
                    };
                    this.send = function(data) { nativeConn.send(data); };
                    this.close = function(code, reason) { nativeConn.close(code || 1000, reason || ""); };
                }
                Websocket.CONNECTING = 0;
                Websocket.OPEN = 1;
                Websocket.CLOSING = 2;
                Websocket.CLOSED = 3;
            }
        """.trimIndent() + "\n"

        /** 对话框打开时调用，请求发送当前字幕（解决暂停/初始进入时字幕空白问题） */
        fun requestCurrentSubtitle() {
            instance?.let { svc ->
                if (svc.currentSubtitles.isNotEmpty() && svc.exoPlayer.duration > 0) {
                    svc.updateSubtitle()
                }
            }
        }
    }

    // 朗读播放音量增益处理器：注入 ExoPlayer 音频管线，解码后 PCM 上做乘性增益 + tanh 软限幅
    private val gainAudioProcessor: GainAudioProcessor by lazy {
        GainAudioProcessor(AppConfig.readAloudVolumeGain)
    }

    private val exoPlayer: ExoPlayer by lazy {
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink? {
                return DefaultAudioSink.Builder(this@HttpReadAloudService)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(gainAudioProcessor))
                    .build()
            }
        }
        ExoPlayer.Builder(this, renderersFactory).build()
    }

    private val ttsFolderPath: String by lazy {
        val baseDir = externalFiles
        baseDir.absolutePath + File.separator + "httpTTS" + File.separator
    }

    private val cache by lazy {
        val baseDir = externalFiles
        SimpleCache(
            File(baseDir, "httpTTS_cache"),
            LeastRecentlyUsedCacheEvictor(128 * 1024 * 1024),
            StandaloneDatabaseProvider(appCtx)
        )
    }

    private val cacheDataSinkFactory by lazy {
        CacheDataSink.Factory().setCache(cache)
    }

    private val loadErrorHandlingPolicy by lazy { CustomLoadErrorHandlingPolicy() }

    private var speechRate: Int = AppConfig.speechRatePlay + 5
    private var downloadTask: Coroutine<*>? = null
    private var preDownloadJob: Job? = null
    private var playIndexJob: Job? = null
    private var playErrorNo = 0
    // 当前段出错是否已重试过，保证同一段只重试一次，避免死循环
    private var itemRetryPending = false
    private var downloadErrorNo: Int = 0
    /**
     * 播放代次：每次开新的下载任务（开始朗读 / 翻页 / 切章）自增。
     *
     * 为什么需要它：旧任务可能正卡在阻塞式合成里——协程的 `cancel()` 传不进
     * Java 阻塞调用，要等整个 HTTP 往返结束才生效。以前用一把 Mutex
     * 把下载任务串行化来防播放列表错乱，代价就是新任务必须等旧任务放锁，
     * 翻页时白等一两秒。改成代次后：新任务立刻往下跑，旧任务凭这个号在下一轮
     * 循环发现自己已被取代，当即停止合成、不再往播放列表加东西。
     */
    @Volatile
    private var playGeneration = 0
    private var silentPlayCheckJob: Job? = null
    private var lastActivateTime: Long = 0L

    private var subtitleSyncJob: Job? = null
    /** 音效规则计算任务。与字幕同步循环解耦，避免长段落计算阻塞字幕显示 */
    private var effectCalcJob: Job? = null
    private var currentSubtitles: List<String> = emptyList()
    private var currentSubtitleCharRanges: List<Pair<Int, Int>> = emptyList()

    /**
     * TTS 音频获取结果
     */
    private sealed class TtsSpeakResult {
        data class Single(
            val stream: InputStream,
            val forceConvertToWav: Boolean = false,
            val postAudioParams: io.legado.app.help.audiobook.PostAudioParams? = null
        ) : TtsSpeakResult()
        data class MultiSegment(
            val segments: List<ByteArray>,
            val ranges: List<Pair<Int, Int>> = emptyList(),
            val forceConvertToWav: Boolean = false,
            val postAudioParams: io.legado.app.help.audiobook.PostAudioParams? = null,
            /**
             * 逐段后处理参数（与 [segments] 等长）。
             * 元素为 null 表示该段已在合成阶段处理过，无需补做。
             * 为 null 时表示无法逐段对齐，退回 [postAudioParams] 整体处理。
             */
            val perSegmentParams: List<io.legado.app.help.audiobook.PostAudioParams?>? = null,
            /**
             * 逐段附加音量增益（与 [segments] 等长）。
             * 音效段取「音效音量」滑块值，其余为 1.0f；与整体音量增益相乘。
             */
            val perSegmentGain: List<Float?>? = null,
            /**
             * 逐段重合成信息（与 [segments] 等长，索引一一对应）。
             * 「检测尾音」打回时据此**只重新合成不合格的那一段**（旁白或对话），
             * 不必整段重新合成；null 表示信息缺失（对齐校验未过/单段路径），
             * 打回时回退整段重新合成。
             */
            val segmentInfos: List<io.legado.app.help.audiobook.TtsPluginJsBridge.SegmentInfo>? = null
        ) : TtsSpeakResult()
        data class Url(val url: String) : TtsSpeakResult()
    }

    // ========== 分段音频信息文件 (.seginfo) ==========

    /**
     * 回退：按原始方式保存 MultiSegment（拼接为一个完整文件，整文件播放）
     * 不再写 .seginfo 分段信息：其记录的是网络分片边界而非真实音频段边界，
     * 按其切段播放会在分片边界处解析失败报错
     */
    private suspend fun fallbackSaveMultiSegment(fileName: String, speakResult: TtsSpeakResult.MultiSegment, index: Int) {
        val out = java.io.ByteArrayOutputStream()
        speakResult.segments.forEach { out.write(it) }
        createSpeakFile(fileName, ByteArrayInputStream(out.toByteArray()))
        enqueueSpeakFile(fileName, index)
    }

    /** 把已落盘的朗读缓存加入播放队列（文件不存在时静默跳过） */
    private suspend fun enqueueSpeakFile(fileName: String, index: Int) {
        val file = getSpeakFileAsMd5(fileName)
        if (file.exists()) {
            val mediaItem = MediaItem.Builder()
                .setMediaId("$index")
                .setUri(Uri.fromFile(file))
                .build()
            withContext(Dispatchers.Main) {
                exoPlayer.addMediaSource(createLocalMediaSource(mediaItem))
            }
        }
    }

    /** [synthesizeAndConvert] 的结果汇总 */
    private class SynthConvertResult(
        /** 是否走了转码链路（含尾音检测强制转码） */
        val converted: Boolean,
        /** 最终 WAV 字节；非 null 表示可直接落盘（尾音检测已通过或打回次数用尽） */
        val wavBytes: ByteArray?,
        /** 转码失败时的原始字节兜底（MultiSegment 拼接 / Single 原始字节） */
        val rawBytes: ByteArray?,
        /** 尾音检测是否判定戛然而止（wavBytes 非 null 时有意义；打回用尽后仍可能为 true） */
        val abruptTail: Boolean,
        /** 最后一次合成结果（未走转码时供调用方按原逻辑处理） */
        val lastResult: TtsSpeakResult?,
    )

    /**
     * 合成并转码为标准 WAV；开启「检测尾音」时，转码后立刻检测末尾戛然而止，
     * 不合格打回重新合成，最多 [AppConfig.ttsTailCheckMaxRetry] 次，用尽后选用历次里尾音最好的一次；
     * 每次打回重合成前若句尾含中文感叹号「！」会先改写为「。」以提高合格率。
     *
     * 打回分两级，共用同一个打回次数预算（[AppConfig.ttsTailCheckMaxRetry]）：
     * 1. **段级打回（优先）**：MultiSegment 且携带逐段重合成信息（[TtsSpeakResult.MultiSegment.segmentInfos]）
     *    时，只重新合成被判不合格的那一段（旁白或对话）——不合格包括尾音戛然而止
     *    **和解码失败/空音频**（如插件返回的 MP3 转 WAV 反复失败），走该段首次合成时
     *    实际使用的配置（configId），其余段直接复用（解码结果有缓存，不会重复解码）；
     * 2. **整段打回（回退）**：段级信息缺失（对齐校验未过）、音效段不合格、
     *    段级重合成失败等场景，退回整段重新走一遍插件 / HTTP 合成（重新 [getSpeakStreamResult]）。
     *
     * 打满次数后：有任一次有效转码结果则择优使用；从未得到有效转码结果
     * （如全段解码失败）则按原始字节兜底，保证朗读不中断。
     *
     * 坏结果不会写入缓存——落盘只发生在打回结束之后。
     *
     * @param shouldConvert 各调用点原有的「是否走转码」条件；开启尾音检测时强制走转码
     *        （检测必须在 PCM 域做）。Url 结果不支持转码，始终按原逻辑处理。
     */
    private suspend fun synthesizeAndConvert(
        httpTts: HttpTTS,
        speakText: String,
        shouldConvert: (TtsSpeakResult) -> Boolean,
    ): SynthConvertResult {
        val tailCheck = if (AppConfig.ttsTailCheckEnabled) {
            io.legado.app.utils.AudioDecodeUtil.TailCheckConfig(
                audibleAboveFloorDb = AppConfig.ttsTailCheckAudibleDb.toDouble(),
                hardCutAboveFloorDb = AppConfig.ttsTailCheckHardCutDb.toDouble(),
                minDurationMs = AppConfig.ttsTailCheckMinDurationMs,
            )
        } else {
            null
        }
        val maxRetry = if (tailCheck != null) AppConfig.ttsTailCheckMaxRetry else 0

        var attempt = 0
        // 记录历次「不合格」合成里尾音质量最好（最淡出）的那次 WAV，
        // 打满打回次数仍全不合格时择优选它，而非用最后一个（可能尾音最差）。
        var bestTailWav: ByteArray? = null
        var bestTailQuality = Double.POSITIVE_INFINITY
        // 打回重合成时可被改写（句尾「！」→「。」），首次合成仍用原始文本
        var currentText = speakText
        while (true) {
            currentCoroutineContext().ensureActive()
            val speakResult = getSpeakStreamResult(httpTts, currentText)
            if (speakResult == null) {
                return SynthConvertResult(false, null, null, false, null)
            }
            val silenceSkip = io.legado.app.utils.AudioDecodeUtil.SilenceSkipConfig(
                enabled = AppConfig.ttsSilenceSkipEnabled,
                minDurationMs = AppConfig.ttsSilenceSkipMinMs,
            )
            // 尾音检测必须在 PCM 域做，开启时强制走转码
            val convert = (tailCheck != null || shouldConvert(speakResult)) &&
                    speakResult !is TtsSpeakResult.Url
            if (!convert) {
                return SynthConvertResult(false, null, null, false, speakResult)
            }

            // ===== 段级打回（优先）：只重新合成尾音不合格的那一段 =====
            // 条件：MultiSegment 且携带逐段重合成信息（脚本按「合成一次→write 一次」
            // 产出分段，records 对齐校验通过才有快照）。其余场景回退整段打回。
            if (speakResult is TtsSpeakResult.MultiSegment &&
                speakResult.segmentInfos != null
            ) {
                var segments = speakResult.segments
                var segParams = speakResult.perSegmentParams
                val segGain = speakResult.perSegmentGain
                // 逐段解码缓存：未变化的段复用首次解码产物，重试趟只解码被替换的段
                val decodeCache = segments.map {
                    null as io.legado.app.utils.AudioDecodeUtil.SegmentDecoded?
                }.toMutableList()
                var segFallback = false
                segmentLoop@ while (true) {
                    currentCoroutineContext().ensureActive()
                    val checked = io.legado.app.utils.AudioDecodeUtil.mergeSegmentsToWavChecked(
                        segments,
                        postParams = speakResult.postAudioParams,
                        perSegmentParams = segParams,
                        perSegmentGain = segGain,
                        silenceSkip = silenceSkip,
                        tailCheck = tailCheck,
                        decodeCache = decodeCache,
                    )
                    if (checked.wav == null && !checked.abruptTail) {
                        // 转码整体失败且与段解码无关（合并异常等，未置不合格）：
                        // 交给下方整段路径按原兜底逻辑返回
                        segFallback = true
                        break@segmentLoop
                    }
                    if (!checked.abruptTail) {
                        // 合格：直接使用（含「被替换的段重合成后整段过关」的情况）
                        return SynthConvertResult(true, checked.wav, null, false, speakResult)
                    }
                    // 择优只记录有效合并结果（wav 非 null）；全段解码失败时
                    // tailQualityDb 为 -240，不能当作「尾音最好」占坑
                    if (checked.wav != null && checked.tailQualityDb < bestTailQuality) {
                        bestTailQuality = checked.tailQualityDb
                        bestTailWav = checked.wav
                    }
                    if (attempt >= maxRetry) {
                        if (bestTailWav == null) {
                            // 打满次数仍未得到过有效合并结果（如全段解码失败）：
                            // 退回整段路径按原兜底返回原始字节，不再空转
                            AppLog.put(
                                "尾音检测: 已打回 $attempt 次仍未得到有效转码结果，按原始字节兜底 text=${currentText.take(36)}"
                            )
                            segFallback = true
                            break@segmentLoop
                        }
                        AppLog.put(
                            "尾音检测: 已打回 $attempt 次仍戛然而止，选用尾音最好的一次 text=${currentText.take(36)}"
                        )
                        return SynthConvertResult(true, bestTailWav, null, true, speakResult)
                    }
                    // 定位不合格段；音效段（不经 TTS）/信息缺失无法段级打回
                    val failIdx = checked.failedSegmentIndex
                    val info = if (failIdx >= 0) speakResult.segmentInfos?.getOrNull(failIdx) else null
                    if (info == null || info.isSoundEffect ||
                        info.configId.isBlank() || info.text.isNullOrBlank()
                    ) {
                        AppLog.put(
                            "尾音检测: 第${failIdx + 1}段不合格但无法段级重合成，回退整段打回 text=${currentText.take(36)}"
                        )
                        segFallback = true
                        break@segmentLoop
                    }
                    // 只重合成这一段：用该段首次合成实际使用的配置（configId）与原文，
                    // 引擎内部自带 10 次失败重试；不重跑朗读脚本，其余段完全不动
                    val segText = softenTailExclamation(info.text)
                    if (segText != info.text) {
                        AppLog.put("尾音检测: 段级打回把该段句尾「！」改写为「。」 tag=${info.voiceTag}")
                    }
                    val retried = withContext(Dispatchers.IO) {
                        io.legado.app.help.audiobook.TtsPluginJsBridge()
                            .synthesizeByConfigId(info.configId, segText)
                    }
                    if (retried == null || retried.isEmpty()) {
                        AppLog.put(
                            "尾音检测: 第${failIdx + 1}段(${info.voiceTag})重合成失败，回退整段打回 text=${currentText.take(36)}"
                        )
                        segFallback = true
                        break@segmentLoop
                    }
                    attempt++
                    // 打回原因：该段解码缓存里 pcm 为 null = 解码失败，否则是尾音不合格
                    val failReason =
                        if (decodeCache.getOrNull(failIdx)?.pcm == null) "解码失败" else "尾音戛然而止"
                    AppLog.put(
                        "尾音检测: 第${failIdx + 1}段(${info.voiceTag})$failReason，" +
                            "仅重合成该段 (${attempt}/$maxRetry) text=${segText.take(36)}"
                    )
                    segments = segments.toMutableList().also { it[failIdx] = retried }
                    // 桥接层转码成功时返回标准 WAV（后处理已应用），该段不再补做参数
                    if (isStandardWavBytes(retried)) {
                        segParams = segParams?.toMutableList()?.also { list ->
                            if (failIdx < list.size) list[failIdx] = null
                        }
                    }
                    decodeCache[failIdx] = null
                    kotlinx.coroutines.delay(200)
                }
                // segFallback == false 时所有分支已 return，走到这里必然是回退整段
            }

            val checked: io.legado.app.utils.AudioDecodeUtil.TailCheckedWav
            var singleRaw: ByteArray? = null
            // 原始字节兜底（与原 fallbackSaveMultiSegment / 原始保存一致）
            fun rawFallback(): SynthConvertResult {
                val raw = when (speakResult) {
                    is TtsSpeakResult.MultiSegment -> {
                        val out = java.io.ByteArrayOutputStream()
                        speakResult.segments.forEach { out.write(it) }
                        out.toByteArray()
                    }
                    is TtsSpeakResult.Single -> singleRaw
                    else -> null
                }
                return SynthConvertResult(true, null, raw, false, speakResult)
            }
            when (speakResult) {
                is TtsSpeakResult.MultiSegment ->
                    checked = io.legado.app.utils.AudioDecodeUtil.mergeSegmentsToWavChecked(
                        speakResult.segments,
                        postParams = speakResult.postAudioParams,
                        perSegmentParams = speakResult.perSegmentParams,
                        perSegmentGain = speakResult.perSegmentGain,
                        silenceSkip = silenceSkip,
                        tailCheck = tailCheck,
                    )
                is TtsSpeakResult.Single -> {
                    val bytes = speakResult.stream.readBytes()
                    singleRaw = bytes
                    checked = io.legado.app.utils.AudioDecodeUtil.decodeToStandardWavChecked(
                        bytes,
                        postParams = speakResult.postAudioParams,
                        silenceSkip = silenceSkip,
                        tailCheck = tailCheck,
                    )
                }
                else ->
                    return SynthConvertResult(false, null, null, false, speakResult)
            }

            if (checked.wav == null && !(tailCheck != null && checked.abruptTail)) {
                // 转码失败：原始字节兜底。检测开启时若确因「解码失败/空音频」
                // 置了不合格（abruptTail），不在此兜底，落到下方按不合格打回重合成
                return rawFallback()
            }

            if (checked.wav != null && !checked.abruptTail) {
                // 合格：直接使用本次结果（尾音正常）
                return SynthConvertResult(true, checked.wav, null, false, speakResult)
            }

            // 不合格：记录尾音质量最好（最淡出）的一次，供打满次数后择优使用
            // （仅有效合并结果参与；全段解码失败 tailQualityDb=-240 不占坑）
            if (checked.wav != null && checked.tailQualityDb < bestTailQuality) {
                bestTailQuality = checked.tailQualityDb
                bestTailWav = checked.wav
            }

            if (attempt >= maxRetry) {
                if (bestTailWav == null) {
                    // 打满次数仍未得到有效转码结果（全段解码失败）：原始字节兜底
                    AppLog.put(
                        "尾音检测: 已打回 $attempt 次仍未得到有效转码结果，按原始字节兜底 text=${currentText.take(36)}"
                    )
                    return SynthConvertResult(true, null, rawFallback().rawBytes, true, speakResult)
                }
                AppLog.put(
                    "尾音检测: 已打回 $attempt 次仍戛然而止，选用尾音最好的一次 text=${currentText.take(36)}"
                )
                return SynthConvertResult(true, bestTailWav, null, true, speakResult)
            }

            AppLog.put(
                "尾音检测: 第${attempt + 1}次合成尾音戛然而止，打回重合成 (${attempt + 1}/$maxRetry) text=${currentText.take(36)}"
            )
            // 句尾中文感叹号「！」易使 TTS 尾音硬切：打回重合成时把末尾 4 字符内的
            // 最后一个「！」改写为句号「。」，提升再次合成的合格率
            val softened = softenTailExclamation(currentText)
            if (softened != currentText) {
                AppLog.put("尾音检测: 打回重合成时把句尾「！」改写为「。」 text=${currentText.take(36)}")
            }
            currentText = softened
            attempt++
            kotlinx.coroutines.delay(200)
        }
    }

    /**
     * 把末尾 4 字符内的最后一个中文感叹号「！」替换为句号「。」。
     *
     * 句尾中文感叹号容易让部分 TTS 引擎在尾音处产生硬切（戛然而止），
     * 打回重合成时改写可降低再次出错的概率；句中正常的感叹号不受影响
     * （仅当「！」落在末尾 4 字符内才改写）。
     */
    private fun softenTailExclamation(text: String): String {
        val lastExcl = text.lastIndexOf('！')
        if (lastExcl < 0) return text
        // 「！」须落在末尾 4 字符内才改写：其后字符数（含自身）≤ 4
        if (text.length - lastExcl > 4) return text
        return text.substring(0, lastExcl) + "。" + text.substring(lastExcl + 1)
    }

    /**
     * 是否为带 RIFF/WAVE 头的标准 WAV。
     * 段级重合成后判断桥接层是否已转码（转码成功返回标准 WAV、后处理已应用，
     * 该段无需再补做后处理参数；转码失败回退插件原始字节，合并阶段照旧补做）。
     */
    private fun isStandardWavBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()
    }

    private fun getSegInfoFile(fileName: String): File {
        return File("${ttsFolderPath}$fileName.mp3.seginfo")
    }

    /** 删除历史遗留的 .seginfo 伴随文件（分段播放机制已废弃） */
    private fun removeLegacySegInfo(fileName: String) {
        getSegInfoFile(fileName).delete()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 监听器注册保持在主线程较为安全，但 onCreate 本身就在主线程，直接调用也可。
        // 为了稳妥，这里直接调用，避免协程延迟导致初始化未完成。
        exoPlayer.addListener(this)
        BgmManager.init(this)
        // loadBgmFiles 移到 play() / playByIndex() 的协程中后台执行，
        // 避免 onCreate 主线程同步遍历文件阻塞朗读启动
        observeEvent<Int>(EventBus.READ_ALOUD_SEEK_PARAGRAPH) { progress ->
            seekToParagraphByProgress(progress)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        downloadTask?.cancel()
        playIndexJob?.cancel()
        preDownloadJob?.cancel()
        silentPlayCheckJob?.cancel()
        stopSubtitleSync()
        
        // 【关键修复】这里必须同步调用 release()
        // 之前使用了 lifecycleScope.launch，导致 Service 销毁时协程被取消，release 未执行，从而导致退出失效
        runCatching {
            exoPlayer.release()
        }
        
        cache.release()
        BgmManager.release()
        // 停止朗读后在后台清理过期音频缓存：进程级协程，界面/服务销毁都不受影响；
        // 单次删除有数量与时间上限，不会和朗读 / AI 章节分析抢磁盘
        Coroutine.async { removeCacheFile() }
    }

    /** 本次服务生命周期内，开始朗读时只补清一次，避免切章 / 恢复播放反复触发 */
    private var startCleanDone = false

    override fun play(affectBgm: Boolean) {
        // 兜底上次直接杀后台（没走 onDestroy）没清成的缓存；延后几秒，让朗读先启动
        if (!startCleanDone) {
            startCleanDone = true
            Coroutine.async {
                delay(3000)
                removeCacheFile()
            }
        }
        pageChanged = false
        // play 操作在 UI 线程触发，直接 stop 即可，无需协程包裹
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        // 12-18：停完把输出音量复位——淡出只是为这次停播准备的，新段必须满音量起播
        resetPlayerOutputVolumeAfterStop()
        
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            ReadBook.readAloud()
        } else {
            resetSoundEffects()
            lastEffectPlayTime = 0L
            super.play(affectBgm)
            // 朗读开始前，先激活转发器对应的 TTS 引擎
            activateHttpTtsEngine()
            // BGM移到onPlaybackStateChanged(STATE_READY)中触发，避免和朗读启动争抢资源
            if (AppConfig.streamReadAloudAudio) {
                downloadAndPlayAudiosStream()
            } else {
                downloadAndPlayAudios()
            }
        }
    }

    /**
     * 激活当前转发器对应的 TTS 引擎
     * 增加冷却期，避免短时间内重复初始化干扰转发器连接
     * 
     * 【修复】改为后台线程异步执行，避免 TextToSpeech 创建/销毁阻塞主线程，
     * 导致切换章节时标题朗读延迟几秒。
     */
    private fun activateHttpTtsEngine(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastActivateTime < 1000) return
        lastActivateTime = now
        val httpTts = ReadAloud.httpTTS
        if (httpTts != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                TtsEngineActivator.activateFromHttpTts(httpTts)
            }
        }
    }

    // 朗读播放音量增益实时生效：由 BaseReadAloudService 事件监听触发
    override fun updateVolumeGain(gain: Float) {
        gainAudioProcessor.setGain(gain)
    }

    // 12-18：停播前淡出用（见 BaseReadAloudService.fadeOutPlayerForComingStop）
    override fun setPlayerOutputVolume(volume: Float) {
        exoPlayer.volume = volume
    }

    override val isPlayerOutputAudible: Boolean
        get() = exoPlayer.isPlaying

    /** 12-18：新落点开始，停掉旧段/旧页的进度跟随与预下载任务 */
    override fun onNewPlayLandingStarted() {
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        preDownloadJob?.cancel()
        downloadTask?.cancel()
    }

    /** 12-18：跨章落点立刻停旧章播放，别让上一章念到新落点就位为止 */
    override fun onChapterSwitchedLanding(prevChapterIndex: Int, newChapterIndex: Int) {
        AppLog.putDebug(
            "跨章落点：立刻停旧章播放 第${prevChapterIndex + 1}章→第${newChapterIndex + 1}章"
        )
        // 代次自增：在途的下载/合成循环下一轮即自行退出，不再往新队列加旧章的段
        playGeneration++
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        resetPlayerOutputVolumeAfterStop()
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        preDownloadJob?.cancel()
        downloadTask?.cancel()
        stopSubtitleSync()
    }

    override fun playStop(affectBgm: Boolean) {
        // 【关键修复】playStop 必须立即生效，改回直接调用
        exoPlayer.stop()
        resetPlayerOutputVolumeAfterStop()
        playIndexJob?.cancel()
        preDownloadJob?.cancel()
        stopSubtitleSync()
        pauseSoundEffects()
        if (affectBgm) {
            BgmManager.pause()
        }
    }

    private fun updateNextPos() {
        if (isPlaybackLandingPending()) return
        val advancedLen = contentList[nowSpeak].length + 1 - paragraphStartPos
        readAloudNumber += advancedLen
        paragraphStartPos = 0
        if (nowSpeak < contentList.lastIndex) {
            nowSpeak++
            // 段落推进后作废被跨过的BGM记录（保留为导出时的候选切换点）
            onBgmParagraphAdvanced()
            // 段落推进后检查是否触发AI生图切换
            checkAiImageTrigger(advancedLen)
        } else {
            // 12-12：接回切章保护闸（与 TTSReadAloudService 同源，理由见那边的注释）。
            // 段表仍属旧章时不判章末、不跳章，先让 newReadAloud 把段表换掉。
            if (tryRebuildAfterChapterSwitch()) {
                return
            }
            nextChapter()
            return
        }
    }

    /**
     * 根据进度条千分比跳转到对应段落开头，整段播放
     */
    private fun seekToParagraphByProgress(progress: Int) {
        val tc = textChapter ?: return
        if (contentList.isEmpty()) return
        val totalChars = tc.getContent().length.coerceAtLeast(1)
        val targetPos = (totalChars * progress / 1000f).toInt()

        // 在 contentList 中找到目标段落索引
        var acc = 0
        var targetParagraph = 0
        for (i in contentList.indices) {
            val len = contentList[i].length + 1
            if (acc + len > targetPos) {
                targetParagraph = i
                break
            }
            acc += len
        }

        // 取消当前进度跟踪，并重置错误计数
        playIndexJob?.cancel()
        stopSubtitleSync()
        playErrorNo = 0

        // 重置到目标段落开头（整段播放）
        nowSpeak = targetParagraph
        paragraphStartPos = 0

        // 重新计算已读字符累计数
        readAloudNumber = 0
        for (i in 0 until targetParagraph) {
            readAloudNumber += contentList[i].length + 1
        }

        // 同步阅读界面页码
        pageIndex = tc.getPageIndexByCharIndex(readAloudNumber)

        // 立即停止当前音频并重新从目标段落整段播放
        exoPlayer.stop()
        play()
    }

    /**
     * 音频请求失败重试耗尽后，静默重置错误计数器，不中断朗读。
     * 如果播放器有缓存音频则继续播放；如果没有缓存则稍后重试获取。
     */
    private fun restartTtsService() {
        AppLog.put("请求音频连续失败，静默重置错误计数器，不中断朗读")
        downloadErrorNo = 0
        playErrorNo = 0
        itemRetryPending = false
        // 连续失败兜底：重新激活转发器 TTS 引擎，避免引擎被系统回收后一直失败
        activateHttpTtsEngine(force = true)
    }

    private fun downloadAndPlayAudios() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        // 代次自增：旧任务（可能还卡在阻塞合成里）下一轮循环即自行退出
        val generation = ++playGeneration
        downloadTask = execute {
            ensureActive()
            val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")
            run {
                ensureActive()
                val endIndex = if (singleParagraphMode) (nowSpeak + 1).coerceAtMost(contentList.size) else contentList.size
                contentList.forEachIndexed { index, contentText ->
                    ensureActive()
                    // 翻页/切章开了新任务 → 停止合成，也别再往播放列表加东西
                    if (generation != playGeneration) return@execute
                    if (index < nowSpeak) return@forEachIndexed
                    if (singleParagraphMode && index >= endIndex) return@forEachIndexed
                    var text = contentText
                    if (paragraphStartPos > 0 && paragraphStartPos < text.length && index == nowSpeak) {
                        text = text.substring(paragraphStartPos)
                    }
                    val currentTitle = textChapter?.chapter?.title ?: ""
                    val fileName = getFileNameHelper(currentTitle, text, index)

                    // 检查单文件缓存（统一整文件播放。
                    // 废弃按 .seginfo 切段播放：转发器输出本是完整音频，
                    // seginfo 记录的是 WebSocket 网络分片边界而非真实音频段边界，
                    // 按其切段会在段边界处因子段无 RIFF 头导致 WavExtractor 解析失败报错）
                    if (hasSpeakFile(fileName)) {
                        // 用 putDebug：缓存命中是常态，每段都打会淹没其它日志。
                        // 仅在「记录日志」开关打开时才输出。
                        AppLog.putDebug("HttpTTS缓存命中: $fileName")
                        // 自动清理历史遗留的 .seginfo（旧版分段机制产物，会导致切段播放报错）
                        removeLegacySegInfo(fileName)
                        val file = getSpeakFileAsMd5(fileName)
                        if (file.exists()) {
                            // 校验缓存有效性：TTS 合成失败时可能留下空文件/残缺文件/静音文件，
                            // 此前只判断 exists()，导致再次朗读到该段时直接播放静音，
                            // 表现为「半章内容被快速跳过」。坏缓存删除后落到下面重新合成一次。
                            // 只在这里（命中缓存的瞬间）检测：开始朗读/切章/翻页都会重新走到此处，
                            // 队列内正常朗读时不做检测，合成失败就播过去，不打断朗读节奏。
                            if (AudioCacheValidator.isBadCache(file)) {
                                AppLog.put("HttpTTS缓存无效，删除重新合成: $fileName")
                                file.delete()
                            } else {
                                val mediaItem = MediaItem.Builder()
                                    .setMediaId("$index")
                                    .setUri(Uri.fromFile(file))
                                    .build()
                                launch(Dispatchers.Main) {
                                    exoPlayer.addMediaSource(createLocalMediaSource(mediaItem))
                                }
                                return@forEachIndexed
                            }
                        }
                        // 文件不存在或已删除 → 落到下面的合成流程
                    }

                    // 12-22 复核修：规则入参先剥段评标签/内嵌 JSON（与系统 TTS 同口径），
                    // 否则标签里的引号/花括号会把一段正文拆成十几段碎片。
                    text = applyTtsScripts(purifySpeakText(text), paragraphIndex = index)
                    val speakText = purifySpeakText(text).let {
                        // 12-22：判据统一到 AppPattern.isNotReadAloud（旧的正则只认整串符号，
                        // 跟不上「剥完标签后只剩符号」的形态）。
                        if (AppPattern.isNotReadAloud(it)) "" else it
                    }
                    
                    val isEndMarker = index == contentList.lastIndex

                    if (speakText.isEmpty() || isEndMarker) {
                        if (isEndMarker) {
                            AppLog.putDebug("章节末尾静音占位符，生成静音文件: $fileName")
                        } else {
                            AppLog.putDebug("全符号/空文本，生成静音文件: $fileName")
                        }
                        createSilentSound(fileName)
                        val file = getSpeakFileAsMd5(fileName)
                        if (file.exists()) {
                            val mediaItem = MediaItem.Builder()
                                .setMediaId("$index")
                                .setUri(Uri.fromFile(file))
                                .build()
                            launch(Dispatchers.Main) {
                                exoPlayer.addMediaSource(createLocalMediaSource(mediaItem))
                            }
                        }
                    } else {
                        AppLog.putDebug("TTS下载音频: $fileName")
                        runCatching {
                            val converted = synthesizeAndConvert(httpTts, speakText) { r ->
                                when (r) {
                                    is TtsSpeakResult.Single -> AppConfig.convertCacheToWav || r.forceConvertToWav ||
                                            io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                    is TtsSpeakResult.MultiSegment -> AppConfig.convertCacheToWav || r.forceConvertToWav ||
                                            io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                    else -> false
                                }
                            }
                            when {
                                converted.wavBytes != null -> {
                                    createSpeakFile(fileName, ByteArrayInputStream(converted.wavBytes))
                                    enqueueSpeakFile(fileName, index)
                                }
                                converted.rawBytes != null -> {
                                    createSpeakFile(fileName, ByteArrayInputStream(converted.rawBytes))
                                    enqueueSpeakFile(fileName, index)
                                }
                                else -> when (val speakResult = converted.lastResult) {
                                    is TtsSpeakResult.Single -> {
                                        createSpeakFile(fileName, speakResult.stream)
                                        enqueueSpeakFile(fileName, index)
                                    }
                                    // Url 与 null 原逻辑都是生成静音文件
                                    else -> {
                                        createSilentSound(fileName)
                                        enqueueSpeakFile(fileName, index)
                                    }
                                }
                            }
                        }.onFailure { e ->
                            when (e) {
                                is CancellationException -> Unit
                                else -> {
                                    if (AppConfig.ttsRetrySkipOnFail) {
                                        createSilentSound(fileName)
                                        val file = getSpeakFileAsMd5(fileName)
                                        if (file.exists()) {
                                            val mediaItem = MediaItem.Builder()
                                                .setMediaId("$index")
                                                .setUri(Uri.fromFile(file))
                                                .build()
                                            launch(Dispatchers.Main) {
                                                exoPlayer.addMediaSource(createLocalMediaSource(mediaItem))
                                            }
                                        }
                                    } else {
                                        lifecycleScope.launch(Dispatchers.Main) {
                                            pauseReadAloud()
                                        }
                                    }
                                }
                            }
                            return@execute
                        }
                    }
                }
            }
            // 预下载放到独立子协程，与主播放协程解耦：
            // 翻页/切章时 downloadTask?.cancel() 只取消主协程，不会卡在 preDownloadAudios 的 evalJS 上。
            // 旧 preDownloadJob 先取消再启动新的，避免多个预下载任务并发争抢 TTS 连接。
            preDownloadJob?.cancel()
            preDownloadJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    preDownloadAudios(httpTts)
                } catch (e: CancellationException) {
                    // 正常取消，忽略
                } catch (e: Exception) {
                    AppLog.put("预下载出错\n${e.localizedMessage}", e)
                }
            }
        }.onError { e ->
            AppLog.put("朗读下载出错\n${e.localizedMessage}", e, true)
        }
    }

    private suspend fun preDownloadAudios(httpTts: HttpTTS) {
        val book = ReadBook.book ?: return
        val currentIdx = ReadBook.durChapterIndex
        val limit = AppConfig.audioPreDownloadNum
        for (i in 1..limit) {
            try {
                currentCoroutineContext().ensureActive()
                val targetIndex = currentIdx + i
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, targetIndex) ?: break
                val cacheTitle = AiCacheFileUtil.chapterCacheTitle(book, chapter)
                val contentString = getPurifiedChapterContent(book, chapter)
                val segments = mutableListOf<String>()
                if (!contentString.isNullOrEmpty()) {
                    segments.addAll(contentString.split("\n").filter { it.isNotEmpty() })
                }
                segments.forEachIndexed { segIdx, rawText ->
                    currentCoroutineContext().ensureActive()
                    val fileName = getFileNameHelper(chapter.title, rawText, segIdx)
                    val segmentText = applyTtsScripts(
                        rawText,
                        paragraphIndex = segIdx,
                        chapterTitle = cacheTitle,
                        chapterParagraphs = segments
                    )
                    val speakText = purifySpeakText(segmentText).let {
                        // 12-22：判据统一到 AppPattern.isNotReadAloud（旧的正则只认整串符号，
                        // 跟不上「剥完标签后只剩符号」的形态）。
                        if (AppPattern.isNotReadAloud(it)) "" else it
                    }

                    if (speakText.isEmpty()) {
                        if (!hasSpeakFile(fileName)) createSilentSound(fileName)
                    } else if (!hasSpeakFile(fileName)) {
                        AppLog.putDebug("TTS预下载音频: $fileName")
                        runCatching {
                            val converted = synthesizeAndConvert(httpTts, speakText) { r ->
                                when (r) {
                                    is TtsSpeakResult.Single -> AppConfig.convertCacheToWav || r.forceConvertToWav ||
                                            io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                    is TtsSpeakResult.MultiSegment -> AppConfig.convertCacheToWav || r.forceConvertToWav ||
                                            io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                    else -> false
                                }
                            }
                            when {
                                converted.wavBytes != null ->
                                    createSpeakFile(fileName, ByteArrayInputStream(converted.wavBytes))
                                converted.rawBytes != null ->
                                    createSpeakFile(fileName, ByteArrayInputStream(converted.rawBytes))
                                converted.lastResult is TtsSpeakResult.Single ->
                                    createSpeakFile(
                                        fileName,
                                        (converted.lastResult as TtsSpeakResult.Single).stream
                                    )
                                else -> Unit
                            }
                        }.onFailure { e ->
                            when (e) {
                                is CancellationException -> Unit
                                else -> AppLog.put("音频预载失败: ${e.localizedMessage}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                AppLog.put("音频预载异常(第${i}章): ${e.localizedMessage}")
            }
        }
    }

    private fun downloadAndPlayAudiosStream() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        // 代次自增：旧任务（可能还卡在阻塞合成里）下一轮循环即自行退出
        val generation = ++playGeneration
        downloadTask = execute {
            ensureActive()
            val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")
            val downloaderChannel = Channel<Downloader>(Channel.UNLIMITED)
            launch {
                for (downloader in downloaderChannel) {
                    kotlin.runCatching { downloader.download(null) }
                }
            }
            run {
                ensureActive()
                val endIndex = if (singleParagraphMode) (nowSpeak + 1).coerceAtMost(contentList.size) else contentList.size
                contentList.forEachIndexed { index, contentText ->
                    ensureActive()
                    // 翻页/切章开了新任务 → 停止合成，也别再往播放列表加东西
                    if (generation != playGeneration) return@execute
                    if (index < nowSpeak) return@forEachIndexed
                    if (singleParagraphMode && index >= endIndex) return@forEachIndexed
                    var text = contentText
                    if (paragraphStartPos > 0 && paragraphStartPos < text.length && index == nowSpeak) {
                        text = text.substring(paragraphStartPos)
                    }
                    val currentTitle = textChapter?.chapter?.title ?: ""
                    val fileName = getFileNameHelper(currentTitle, text, index)
                    // 12-22 复核修：规则入参先剥段评标签/内嵌 JSON（与系统 TTS 同口径），
                    // 否则标签里的引号/花括号会把一段正文拆成十几段碎片。
                    text = applyTtsScripts(purifySpeakText(text), paragraphIndex = index)
                    val speakText = purifySpeakText(text).let {
                        // 12-22：判据统一到 AppPattern.isNotReadAloud（旧的正则只认整串符号，
                        // 跟不上「剥完标签后只剩符号」的形态）。
                        if (AppPattern.isNotReadAloud(it)) "" else it
                    }
                    
                    val isEndMarker = index == contentList.lastIndex
                    if (speakText.isEmpty() || isEndMarker) {
                        if (isEndMarker) {
                            AppLog.putDebug("章节末尾静音占位符(streaming)，生成静音文件: $fileName")
                        } else {
                            AppLog.putDebug("全符号/空文本(streaming)，生成静音文件: $fileName")
                        }
                        createSilentSound(fileName)
                        val file = getSpeakFileAsMd5(fileName)
                        if (file.exists()) {
                            val mediaItem = MediaItem.Builder()
                                .setMediaId("$index")
                                .setUri(Uri.fromFile(file))
                                .build()
                            launch(Dispatchers.Main) {
                                exoPlayer.addMediaSource(createLocalMediaSource(mediaItem))
                            }
                        }
                    } else {
                        runCatching {
                            val converted = synthesizeAndConvert(httpTts, speakText) { r ->
                                when (r) {
                                    is TtsSpeakResult.MultiSegment -> AppConfig.convertCacheToWav || r.forceConvertToWav ||
                                            io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                    is TtsSpeakResult.Single -> r.forceConvertToWav ||
                                            io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                    else -> false
                                }
                            }
                            when {
                                converted.wavBytes != null -> {
                                    createSpeakFile(fileName, ByteArrayInputStream(converted.wavBytes))
                                    enqueueSpeakFile(fileName, index)
                                }
                                converted.rawBytes != null -> {
                                    createSpeakFile(fileName, ByteArrayInputStream(converted.rawBytes))
                                    enqueueSpeakFile(fileName, index)
                                }
                                else -> when (val speakResult = converted.lastResult) {
                                    is TtsSpeakResult.MultiSegment ->
                                        fallbackSaveMultiSegment(fileName, speakResult, index)
                                    is TtsSpeakResult.Single -> {
                                        createSpeakFile(fileName, speakResult.stream)
                                        enqueueSpeakFile(fileName, index)
                                    }
                                    is TtsSpeakResult.Url -> {
                                        val dataSourceFactory = createDataSourceFactory(httpTts, speakText)
                                        val downloader = createDownloader(dataSourceFactory, fileName)
                                        downloaderChannel.send(downloader)
                                        val mediaSource = createMediaSource(dataSourceFactory, fileName)
                                        launch(Dispatchers.Main) {
                                            exoPlayer.addMediaSource(mediaSource)
                                        }
                                    }
                                    else -> {
                                        createSilentSound(fileName)
                                        enqueueSpeakFile(fileName, index)
                                    }
                                }
                            }
                        }.onFailure { e ->
                            when (e) {
                                is CancellationException -> throw e
                                else -> {
                                    if (AppConfig.ttsRetrySkipOnFail) {
                                        createSilentSound(fileName)
                                        val file = getSpeakFileAsMd5(fileName)
                                        if (file.exists()) {
                                            val mediaItem = MediaItem.Builder()
                                                .setMediaId("$index")
                                                .setUri(Uri.fromFile(file))
                                                .build()
                                            launch(Dispatchers.Main) {
                                                exoPlayer.addMediaSource(createLocalMediaSource(mediaItem))
                                            }
                                        }
                                    } else {
                                        lifecycleScope.launch(Dispatchers.Main) {
                                            pauseReadAloud()
                                        }
                                        return@execute
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // 预下载放到独立子协程，与主播放协程解耦（同 downloadAndPlayAudios）
            preDownloadJob?.cancel()
            preDownloadJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    preDownloadAudiosStream(httpTts, downloaderChannel)
                } catch (e: CancellationException) {
                    // 正常取消，忽略
                } catch (e: Exception) {
                    AppLog.put("预下载出错\n${e.localizedMessage}", e)
                }
            }
            downloaderChannel.close()
        }.onError { e ->
            AppLog.put("朗读下载出错\n${e.localizedMessage}", e, true)
        }
    }

    private suspend fun preDownloadAudiosStream(
        httpTts: HttpTTS,
        downloaderChannel: Channel<Downloader>
    ) {
        val book = ReadBook.book ?: return
        val currentIdx = ReadBook.durChapterIndex
        val limit = AppConfig.audioPreDownloadNum
        for (i in 1..limit) {
            try {
                currentCoroutineContext().ensureActive()
                val targetIndex = currentIdx + i
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, targetIndex) ?: break
                val contentString = getPurifiedChapterContent(book, chapter)
                val segments = mutableListOf<String>()
                // getPurifiedChapterContent 内部已根据 readAloudTitle 处理标题，不再手动添加
                if (!contentString.isNullOrEmpty()) {
                    segments.addAll(contentString.split("\n").filter { it.isNotEmpty() })
                }
                segments.forEachIndexed { segIdx, segmentText ->
                    currentCoroutineContext().ensureActive()
                    val fileName = getFileNameHelper(chapter.title, segmentText, segIdx)
                    val speakText = purifySpeakText(segmentText).let {
                        // 12-22：判据统一到 AppPattern.isNotReadAloud（旧的正则只认整串符号，
                        // 跟不上「剥完标签后只剩符号」的形态）。
                        if (AppPattern.isNotReadAloud(it)) "" else it
                    }
                    if (hasSpeakFile(fileName)) return@forEachIndexed
                    // 12-22 复核修：判空后此前仍把 "" 送给 HTTP/WebSocket 合成；
                    // 别发空请求，直接落本地静音文件（与主播放分支同口径）。
                    if (speakText.isEmpty()) {
                        createSilentSound(fileName)
                        return@forEachIndexed
                    }
                    val converted = synthesizeAndConvert(httpTts, speakText) { r ->
                        r is TtsSpeakResult.MultiSegment && (
                                AppConfig.convertCacheToWav || r.forceConvertToWav ||
                                        io.legado.app.help.config.AppConfig.ttsSilenceSkipEnabled
                                )
                    }
                    when {
                        converted.wavBytes != null ->
                            createSpeakFile(fileName, ByteArrayInputStream(converted.wavBytes))
                        converted.rawBytes != null ->
                            createSpeakFile(fileName, ByteArrayInputStream(converted.rawBytes))
                        else -> when (val speakResult = converted.lastResult) {
                            is TtsSpeakResult.MultiSegment -> {
                                val out = java.io.ByteArrayOutputStream()
                                speakResult.segments.forEach { out.write(it) }
                                createSpeakFile(fileName, ByteArrayInputStream(out.toByteArray()))
                            }
                            is TtsSpeakResult.Single, is TtsSpeakResult.Url -> {
                                val dataSourceFactory = createDataSourceFactory(httpTts, speakText)
                                val downloader = createDownloader(dataSourceFactory, fileName)
                                downloaderChannel.send(downloader)
                            }
                            else -> Unit
                        }
                    }
                }
            } catch (e: Exception) {
                AppLog.put("流式预载异常(第${i}章): ${e.localizedMessage}")
            }
        }
    }

    /**
     * 净化朗读文本：删除所有和段评、网页图片相关的标记，只保留纯正文内容。
     *   - <img> 标签 → 直接删除，不保留任何字符
     *   - 段评占位符 ꧁、图片占位符 袮 → 直接删除
     *   - 其他 HTML 标签、HTML 实体 → 一并清理
     * 注意：若书源抓取时已将段评纯文本混入正文（无标签/占位符标识），
     *       代码层面无法自动区分，需靠书源替换规则清理。
     */
    private fun purifySpeakText(text: String): String {
        // 12-22：剥法统一到 AppPattern.stripToSpeakable（与提交口、判据同一份）。
        // 原来这里是第三份复刻（只删 img/标签/实体/占位符，不剥书源内嵌 JSON），
        // 三份剥法迟早走岔：本仓已实锤「标签里带字母数字 ⇒ 纯符号段判不出」那条，
        // 复刻越少越好。语义等价于旧实现 + 多剥一类内嵌 JSON。
        return AppPattern.stripToSpeakable(text)
    }

    private fun getPurifiedChapterContent(book: Book, chapter: BookChapter): String? {
        val rawContent = BookHelp.getContent(book, chapter) ?: return null
        val contentProcessor = io.legado.app.help.book.ContentProcessor.get(book)
        val bookContent = contentProcessor.getContent(
            book = book,
            chapter = chapter,
            content = rawContent,
            includeTitle = AppConfig.readAloudTitle,
            useReplace = AppConfig.replaceEnableDefault && book.getUseReplaceRule(),
            chineseConvert = AppConfig.chineseConverterType != 0,
            fixQuote = book.getFixQuote(),
            reSegment = book.getReSegment()
        )
        return purifySpeakText(bookContent.toString())
    }

    private fun createDataSourceFactory(
        httpTts: HttpTTS,
        speakText: String
    ): CacheDataSource.Factory {
        val upstreamFactory = DataSource.Factory {
            InputStreamDataSource {
                if (speakText.isEmpty()) {
                    null
                } else {
                    kotlin.runCatching {
                        runBlocking(lifecycleScope.coroutineContext[Job]!!) {
                            getSpeakStream(httpTts, speakText)
                        }
                    }.getOrNull()
                } ?: resources.openRawResource(R.raw.silent_sound)
            }
        }
        val factory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(cacheDataSinkFactory)
        return factory
    }

    private fun createDownloader(factory: CacheDataSource.Factory, fileName: String): Downloader {
        val uri = fileName.toUri()
        val request = DownloadRequest.Builder(fileName, uri).build()
        return DefaultDownloaderFactory(factory, okHttpClient.dispatcher.executorService)
            .createDownloader(request)
    }

    /**
     * 探测本地文件头部是否为 WAV（RIFF/WAVE）。
     * 缓存文件扩展名统一为 .mp3，但内容可能是 WAV，需按真实头部识别。
     */
    private fun isWavFile(path: String?): Boolean {
        if (path.isNullOrEmpty()) return false
        return try {
            val header = ByteArray(12)
            val read = java.io.File(path).inputStream().use { it.read(header, 0, 12) }
            read >= 12 &&
                    String(header.copyOfRange(0, 4)) == "RIFF" &&
                    String(header.copyOfRange(8, 12)) == "WAVE"
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 用本地文件构建 MediaSource：按文件真实头部选择解码器，而非依赖扩展名。
     * - WAV 内容（即使扩展名为 .mp3）强制使用 WavExtractor。
     * - 其余走 ExoPlayer 默认探测，按内容识别真实格式。
     */
    private fun createLocalMediaSource(mediaItem: MediaItem): MediaSource {
        val dataSourceFactory = DefaultDataSource.Factory(this)
        val extractorsFactory = if (isWavFile(mediaItem.localConfiguration?.uri?.path)) {
            ExtractorsFactory { arrayOf(WavExtractor()) }
        } else {
            androidx.media3.extractor.DefaultExtractorsFactory()
        }
        return ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            .createMediaSource(mediaItem)
    }

    private fun createMediaSource(factory: DataSource.Factory, fileName: String): MediaSource {
        val mediaItem = MediaItem.Builder()
            .setUri(fileName)
            .setMediaId(fileName)
            .build()
        return DefaultMediaSourceFactory(this)
            .setDataSourceFactory(factory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            .createMediaSource(mediaItem)
    }

    /**
     * 新版 TTS 音频获取，支持识别多段音频结果。
     */
    private suspend fun getSpeakStreamResult(
        httpTts: HttpTTS,
        speakText: String
    ): TtsSpeakResult? {
        fun isAudioHeader(data: ByteArray, offset: Int): Boolean {
            if (offset + 12 > data.size) return false
            // WAV: RIFF....WAVE
            if (data[offset] == 'R'.code.toByte() && data[offset + 1] == 'I'.code.toByte() &&
                data[offset + 2] == 'F'.code.toByte() && data[offset + 3] == 'F'.code.toByte() &&
                data[offset + 8] == 'W'.code.toByte() && data[offset + 9] == 'A'.code.toByte() &&
                data[offset + 10] == 'V'.code.toByte() && data[offset + 11] == 'E'.code.toByte()
            ) return true
            // MP3 with ID3
            if (data[offset] == 'I'.code.toByte() && data[offset + 1] == 'D'.code.toByte() &&
                data[offset + 2] == '3'.code.toByte()
            ) return true
            // OGG
            if (data[offset] == 'O'.code.toByte() && data[offset + 1] == 'g'.code.toByte() &&
                data[offset + 2] == 'g'.code.toByte() && data[offset + 3] == 'S'.code.toByte()
            ) return true
            // FLAC
            if (data[offset] == 'f'.code.toByte() && data[offset + 1] == 'L'.code.toByte() &&
                data[offset + 2] == 'a'.code.toByte() && data[offset + 3] == 'C'.code.toByte()
            ) return true
            // M4A: ftyp at offset 4
            if (offset + 8 <= data.size &&
                data[offset + 4] == 'f'.code.toByte() && data[offset + 5] == 't'.code.toByte() &&
                data[offset + 6] == 'y'.code.toByte() && data[offset + 7] == 'p'.code.toByte()
            ) return true
            return false
        }

        fun splitMixedAudioBytes(data: ByteArray): List<ByteArray> {
            if (data.isEmpty()) return emptyList()
            val headers = mutableListOf<Int>()
            var i = 0
            while (i <= data.size - 12) {
                if (isAudioHeader(data, i)) {
                    headers.add(i)
                }
                i++
            }
            if (headers.isEmpty()) return listOf(data)
            // 【严格校验】PCM 语音数据中可能巧合出现假音频头字节模式（如静音段重复字节），
            // 导致单个完整音频被误判为多段、被错误切段播放（在假边界处解析失败报错）。
            // 真正的多段拼接中，每个子音频自带头部且其声明的长度必须与下一头位置/文件尾吻合；
            // 假头几乎不可能满足该约束，据此过滤。
            val verified = headers.filterIndexed { idx, pos ->
                val nextHead = headers.getOrNull(idx + 1) ?: data.size
                when {
                    // WAV: RIFF size 字段声明 8+size 为整段长度
                    data[pos] == 'R'.code.toByte() && pos + 8 <= data.size -> {
                        val riffSize = ((data[pos + 4].toInt() and 0xFF) or
                                ((data[pos + 5].toInt() and 0xFF) shl 8) or
                                ((data[pos + 6].toInt() and 0xFF) shl 16) or
                                ((data[pos + 7].toInt() and 0xFF) shl 24)).toLong() and 0xFFFFFFFFL
                        val declaredEnd = pos + 8 + riffSize
                        // 声明长度需与下一头/文件尾吻合（WAV 允许 1 字节奇数填充）
                        declaredEnd == nextHead.toLong() || declaredEnd == data.size.toLong() ||
                                (declaredEnd + 1 == nextHead.toLong()) || (declaredEnd + 1 == data.size.toLong())
                    }
                    // ID3: syncsafe size 字段声明 10+size 为标签长度，
                    // 其后才是音频帧数据，边界必然落在下一头/文件尾之前，此处不精确校验，
                    // 但要求下一个头不能紧贴在 ID3 头部内（>pos+10）
                    data[pos] == 'I'.code.toByte() && data[pos + 1] == 'D'.code.toByte() -> nextHead > pos + 10
                    // OGG/FLAC 等流格式无法用长度校验：要求下一头位置不能太近（真音频段远大于几十字节）
                    else -> nextHead - pos > 64
                }
            }
            // 校验后只剩 0 或 1 个可信头：不拆分，按单个完整音频处理
            if (verified.size <= 1) return listOf(data)
            val result = mutableListOf<ByteArray>()
            for (idx in verified.indices) {
                val start = verified[idx]
                val end = if (idx + 1 < verified.size) verified[idx + 1] else data.size
                if (end > start) {
                    result.add(data.copyOfRange(start, end))
                }
            }
            return result
        }

        var ttsUrl = httpTts.url
        val wsHelper = TtsWebSocketHelper()

        // 【新增】支持 @js: 前缀：先执行 JS 获取实际 URL 或音频流
        if (ttsUrl.startsWith("@js:")) {
            val jsCode = ttsUrl.substring(4)
            var retryCount = 0
            while (true) {
                try {
                    io.legado.app.help.audiobook.TtsPluginJsBridge.resetSynthesizeFlag()
                    val jsResult = httpTts.evalJS(
                        WEBSOCKET_JS_BRIDGE + jsCode,
                        currentCoroutineContext()
                    ) {
                        put("speakText", speakText)
                        put("speechRate", speechRate)
                        put("ws", wsHelper)
                    }
                    val ttsUsed = io.legado.app.help.audiobook.TtsPluginJsBridge.synthesizeCalled
                    val postParams = if (ttsUsed && !io.legado.app.help.audiobook.TtsPluginJsBridge.synthesisPostProcessed) {
                        // 优先按实际合成所用的配置 id 解析，配置表里同名标签众多，
                        // 只按 voiceTag 反查会命中别的配置，使条目/分组/插件级后处理参数失效
                        val bridge = io.legado.app.help.audiobook.TtsPluginJsBridge
                        io.legado.app.help.audiobook.JReadVoiceEngine
                            .resolvePostAudioParamsById(appCtx, bridge.lastConfigId)
                            ?: bridge.lastVoiceTag.takeIf { it.isNotBlank() }
                                ?.let {
                                    io.legado.app.help.audiobook.JReadVoiceEngine.resolvePostAudioParams(appCtx, it)
                                }
                    } else null
                    when (jsResult) {
                        is InputStream -> return TtsSpeakResult.Single(jsResult, forceConvertToWav = ttsUsed, postAudioParams = postParams)
                        is ByteArray -> {
                            val segments = wsHelper.lastSegmentedBuffer?.getSegments()
                            if (segments != null && segments.size > 1) {
                                val ranges = wsHelper.lastSegmentedBuffer?.getSegmentRanges() ?: emptyList()
                                // 逐段对齐音频参数：脚本是「合成一次 → write 一次」，
                                // 按索引 + 字节长度双重校验后，每段用自己角色的参数补做后处理，
                                // 避免旁白成功把开关置位后，转码失败的对话段拿不到参数。
                                // 音效段（markSoundEffect 标记过）则按「音效音量」滑块调增益。
                                // 校验不通过则返回 null，退回整体 postParams。
                                val segConfigs = io.legado.app.help.audiobook.TtsPluginJsBridge
                                    .buildPerSegmentAudioConfig(segments, ranges)
                                // 段级重合成信息快照：脚本一旦退出，records 即被下次合成清空，
                                // 「检测尾音」打回时只能用这份快照定位/重合成不合格的段
                                val segInfos = io.legado.app.help.audiobook.TtsPluginJsBridge
                                    .buildSegmentInfos(segments, ranges)
                                return TtsSpeakResult.MultiSegment(
                                    segments, ranges,
                                    forceConvertToWav = ttsUsed,
                                    postAudioParams = postParams,
                                    perSegmentParams = segConfigs?.map { it.params },
                                    perSegmentGain = segConfigs?.map { it.gain },
                                    segmentInfos = segInfos,
                                )
                            }
                            // 兜底：脚本直接拼接的 ByteArray 也做自动拆分
                            val splitSegments = splitMixedAudioBytes(jsResult)
                            if (splitSegments.size > 1) {
                                AppLog.putDebug("@js: ByteArray 检测到${splitSegments.size}段混合格式音频")
                                val ranges = splitSegments.mapIndexed { idx, seg ->
                                    val offset = splitSegments.take(idx).sumOf { it.size }
                                    offset to seg.size
                                }
                                return TtsSpeakResult.MultiSegment(splitSegments, ranges, forceConvertToWav = ttsUsed, postAudioParams = postParams)
                            }
                            return TtsSpeakResult.Single(ByteArrayInputStream(jsResult), forceConvertToWav = ttsUsed, postAudioParams = postParams)
                        }
                        is String -> {
                            ttsUrl = jsResult
                            break
                        }
                    }
                } catch (e: Exception) {
                    retryCount++
                    if (retryCount > AppConfig.ttsRetryCount) {
                        AppLog.put("TTS URL(@js:) JS错误，已重试${AppConfig.ttsRetryCount}次: ${e.localizedMessage}", e)
                        restartTtsService()
                        if (AppConfig.ttsRetrySkipOnFail) {
                            return TtsSpeakResult.Single(
                                ByteArrayInputStream(BaseReadAloudService.generateSilentWavBytes(50))
                            )
                        } else {
                            throw NoStackTraceException("TTS合成失败: ${e.localizedMessage}")
                        }
                    }
                    delay(500)
                }
            }
        }

        if (ttsUrl.startsWith("ws://") || ttsUrl.startsWith("wss://")) {
            val jsStr = httpTts.loginCheckJs
            if (!jsStr.isNullOrBlank()) {
                try {
                    io.legado.app.help.audiobook.TtsPluginJsBridge.resetSynthesizeFlag()
                    val jsResult = httpTts.evalJS(
                        WEBSOCKET_JS_BRIDGE + jsStr,
                        currentCoroutineContext()
                    ) {
                        put("speakText", speakText)
                        put("speechRate", speechRate)
                        put("ws", wsHelper)
                    }
                    val ttsUsed = io.legado.app.help.audiobook.TtsPluginJsBridge.synthesizeCalled
                    val postParams = if (ttsUsed && !io.legado.app.help.audiobook.TtsPluginJsBridge.synthesisPostProcessed) {
                        // 优先按实际合成所用的配置 id 解析，配置表里同名标签众多，
                        // 只按 voiceTag 反查会命中别的配置，使条目/分组/插件级后处理参数失效
                        val bridge = io.legado.app.help.audiobook.TtsPluginJsBridge
                        io.legado.app.help.audiobook.JReadVoiceEngine
                            .resolvePostAudioParamsById(appCtx, bridge.lastConfigId)
                            ?: bridge.lastVoiceTag.takeIf { it.isNotBlank() }
                                ?.let {
                                    io.legado.app.help.audiobook.JReadVoiceEngine.resolvePostAudioParams(appCtx, it)
                                }
                    } else null
                    when (jsResult) {
                        is InputStream -> return TtsSpeakResult.Single(jsResult, forceConvertToWav = ttsUsed, postAudioParams = postParams)
                        is ByteArray -> {
                            val segments = wsHelper.lastSegmentedBuffer?.getSegments()
                            if (segments != null && segments.size > 1) {
                                val ranges = wsHelper.lastSegmentedBuffer?.getSegmentRanges() ?: emptyList()
                                // 逐段对齐音频参数（同 @js 路径，详见上方说明）
                                val segConfigs = io.legado.app.help.audiobook.TtsPluginJsBridge
                                    .buildPerSegmentAudioConfig(segments, ranges)
                                // 段级重合成信息快照（同 @js 路径）
                                val segInfos = io.legado.app.help.audiobook.TtsPluginJsBridge
                                    .buildSegmentInfos(segments, ranges)
                                return TtsSpeakResult.MultiSegment(
                                    segments, ranges,
                                    forceConvertToWav = ttsUsed,
                                    postAudioParams = postParams,
                                    perSegmentParams = segConfigs?.map { it.params },
                                    perSegmentGain = segConfigs?.map { it.gain },
                                    segmentInfos = segInfos,
                                )
                            }
                            val splitSegments = splitMixedAudioBytes(jsResult)
                            if (splitSegments.size > 1) {
                                AppLog.putDebug("WS-JS ByteArray 检测到${splitSegments.size}段混合格式音频")
                                val ranges = splitSegments.mapIndexed { idx, seg ->
                                    val offset = splitSegments.take(idx).sumOf { it.size }
                                    offset to seg.size
                                }
                                return TtsSpeakResult.MultiSegment(splitSegments, ranges, forceConvertToWav = ttsUsed, postAudioParams = postParams)
                            }
                            return TtsSpeakResult.Single(ByteArrayInputStream(jsResult), forceConvertToWav = ttsUsed, postAudioParams = postParams)
                        }
                    }
                } catch (e: Exception) {
                    AppLog.put("TTS WebSocket JS错误: ${e.localizedMessage}", e)
                }
            }
            var wsRetryCount = 0
            while (true) {
                try {
                    val stream = getSpeakStreamViaWebSocket(httpTts, speakText, ttsUrl)
                    if (stream != null) {
                        val bytes = stream.readBytes()
                        val splitSegments = splitMixedAudioBytes(bytes)
                        if (splitSegments.size > 1) {
                            AppLog.putDebug("WebSocket流检测到${splitSegments.size}段混合格式音频")
                            val ranges = splitSegments.mapIndexed { idx, seg ->
                                val offset = splitSegments.take(idx).sumOf { it.size }
                                offset to seg.size
                            }
                            return TtsSpeakResult.MultiSegment(splitSegments, ranges)
                        }
                        return TtsSpeakResult.Single(ByteArrayInputStream(bytes))
                    }
                    return null
                } catch (e: Exception) {
                    wsRetryCount++
                    if (wsRetryCount > AppConfig.ttsRetryCount) {
                        AppLog.put("TTS WebSocket 合成失败，已重试${AppConfig.ttsRetryCount}次: ${e.localizedMessage}", e)
                        throw e
                    }
                    // 【修复】重试前等待 1 秒，避免瞬间疯狂重试
                    delay(500)
                }
            }
        }
        downloadErrorNo = 0
        while (true) {
            try {
                val analyzeUrl = AnalyzeUrl(
                    httpTts.url,
                    speakText = speakText,
                    speakSpeed = speechRate,
                    source = httpTts,
                    readTimeout = AppConfig.sysTtsSynthesizeTimeout * 1000L,
                    coroutineContext = currentCoroutineContext()
                )
                var response = analyzeUrl.getResponseAwait()
                currentCoroutineContext().ensureActive()

                // 自动从最终请求URL中提取包名并更新数据库
                autoUpdateTtsPackageNameFromUrl(httpTts, analyzeUrl.url)

                val checkJs = httpTts.loginCheckJs
                if (checkJs?.isNotBlank() == true) {
                    response = analyzeUrl.evalJS(checkJs, response) as Response
                }
                response.headers["Content-Type"]?.let { contentTypeHeader ->
                    val contentType = contentTypeHeader.substringBefore(";")
                    val ct = httpTts.contentType
                    if (contentType == "application/json" || contentType.startsWith("text/")) {
                        throw NoStackTraceException(response.body.string())
                    } else if (ct?.isNotBlank() == true) {
                        if (!contentType.matches(ct.toRegex())) {
                            throw NoStackTraceException(
                                "TTS服务器返回错误：" + response.body.string()
                            )
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                val bytes = response.body.bytes()
                downloadErrorNo = 0
                val segments = splitMixedAudioBytes(bytes)
                if (segments.size > 1) {
                    AppLog.putDebug("HTTP响应检测到${segments.size}段混合格式音频，拆分为MultiSegment处理")
                    val ranges = segments.mapIndexed { idx, seg ->
                        val offset = segments.take(idx).sumOf { it.size }
                        offset to seg.size
                    }
                    return TtsSpeakResult.MultiSegment(segments, ranges)
                }
                return TtsSpeakResult.Single(ByteArrayInputStream(bytes))
            } catch (e: Exception) {
                when (e) {
                    is CancellationException -> throw e
                    is ScriptException, is WrappedException -> {
                        AppLog.put("js错误\n${e.localizedMessage}", e, true)
                        e.printOnDebug()
                        throw e
                    }
                    else -> {
                        // 任何合成失败都尝试重新激活转发器对应的 TTS 引擎
                        activateHttpTtsEngine(force = true)
                        downloadErrorNo++
                        if (downloadErrorNo > AppConfig.ttsRetryCount) {
                            val msg = "TTS合成失败超过${AppConfig.ttsRetryCount}次\n${e.localizedMessage}"
                            AppLog.put(msg, e, true)
                            restartTtsService()
                            if (AppConfig.ttsRetrySkipOnFail) {
                                break
                            } else {
                                throw e
                            }
                        }
                        // 重试前等待 0.5 秒，避免瞬间疯狂重试
                        delay(500)
                    }
                }
            }
        }
        return null
    }

    /**
     * 兼容旧接口：stream 模式下的 DataSource 仍需要 InputStream。
     * 若检测到多段音频，则回退为拼接后的单一流（stream 模式下的折中方案）。
     */
    private suspend fun getSpeakStream(
        httpTts: HttpTTS,
        speakText: String
    ): InputStream? {
        return when (val result = getSpeakStreamResult(httpTts, speakText)) {
            is TtsSpeakResult.Single -> result.stream
            is TtsSpeakResult.MultiSegment -> {
                val out = java.io.ByteArrayOutputStream()
                result.segments.forEach { out.write(it) }
                java.io.ByteArrayInputStream(out.toByteArray())
            }
            is TtsSpeakResult.Url -> null
            null -> null
        }
    }
    
    /**
     * 从最终请求的URL中自动提取TTS包名并更新数据库
     * 识别最后合成音频发送的网址，只要网址里面有包名参数就更新默认包名
     */
    private suspend fun autoUpdateTtsPackageNameFromUrl(httpTts: HttpTTS, finalUrl: String) {
        val extractedPackage = TtsEngineActivator.extractPackageNameFromUrl(finalUrl)
        if (extractedPackage != null && extractedPackage != httpTts.ttsPackageName) {
            // URL中包含包名，且与当前储存的不一致，自动更新
            AppLog.putDebug("从URL自动提取TTS包名: $extractedPackage (原: ${httpTts.ttsPackageName})")
            
            // 更新内存中的对象
            httpTts.ttsPackageName = extractedPackage
            
            // 异步更新数据库
            Coroutine.async {
                appDb.httpTTSDao.get(httpTts.id)?.let { dbTts ->
                    if (dbTts.ttsPackageName != extractedPackage) {
                        dbTts.ttsPackageName = extractedPackage
                        appDb.httpTTSDao.update(dbTts)
                        AppLog.putDebug("已更新数据库中的TTS包名: $extractedPackage")
                    }
                }
            }
        }
    }

    private suspend fun getSpeakStreamViaWebSocket(
        httpTts: HttpTTS,
        speakText: String,
        url: String = httpTts.url
    ): InputStream? = withContext(Dispatchers.IO) {
        // url 已由 getSpeakStream 预处理（包括 @js:），直接使用
        val ttsUrl = url

        val protocol = when {
            httpTts.contentType == "websocket/maoxiang" -> "maoxiang"
            ttsUrl.contains("myparallelstory.com") -> "maoxiang"
            else -> "simple"
        }

        val audioData = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        var wsError: Throwable? = null
        // 服务端是否明确宣告合成完毕（TaskFinished）。onClosed 只代表连接断开，
        // 中途断流时已到的帧只是前半截，不能当成成功返回。
        val finished = AtomicBoolean(false)

        fun generateId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

        val uri = Uri.parse(ttsUrl)
        val appkey = uri.getQueryParameter("appkey") ?: "WQuVLKMGRo"
        val voice = uri.getQueryParameter("voice") ?: "ICL_5561786db01b"
        val format = uri.getQueryParameter("format") ?: "mp3"
        val sampleRate = uri.getQueryParameter("sampleRate")?.toIntOrNull() ?: 24000
        val speechRateFactor = (speechRate / 50.0).coerceIn(0.5, 1.5)
        val pitchValue = 0

        val deviceId = generateId()
        val aid = generateId()
        // 保留 HttpTTS URL 中的所有 query 参数（voice/format/sampleRate/appkey 等），
        // 同时覆盖 ssmix/aid/device_id，确保认证信息完整传递到 wsUrl
        val wsUrlBuilder = StringBuilder()
        wsUrlBuilder.append(ttsUrl.substringBefore("?"))
        wsUrlBuilder.append("?")
        val queryNames = uri.queryParameterNames
        var first = true
        for (name in queryNames) {
            if (name == "ssmix" || name == "aid" || name == "device_id") continue
            if (!first) wsUrlBuilder.append("&")
            first = false
            wsUrlBuilder.append(name).append("=").append(uri.getQueryParameter(name))
        }
        if (!first) wsUrlBuilder.append("&")
        wsUrlBuilder.append("ssmix=").append("&aid=").append(aid).append("&device_id=").append(deviceId)
        val wsUrl = wsUrlBuilder.toString()
        AppLog.putDebug("猫箱WebSocket连接: $wsUrl")

        val request = Request.Builder()
            .url(wsUrl)
            .apply {
                httpTts.getHeaderMap(true).forEach { (k, v) -> header(k, v) }
            }
            .build()

        val timeout = AppConfig.sysTtsSynthesizeTimeout * 1000L

        // 【修复】使用完全独立的 OkHttpClient，不共享全局 dispatcher，
        // 确保重试时旧连接与新连接彻底隔离，避免线程池污染。
        val wsClient = OkHttpClient.Builder()
            .connectTimeout(timeout, TimeUnit.MILLISECONDS)
            .readTimeout(timeout, TimeUnit.MILLISECONDS)
            .writeTimeout(timeout, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()

        val webSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                AppLog.putDebug("猫箱WebSocket已连接")
                if (protocol == "maoxiang") {
                    val payload = JSONObject().apply {
                        put("audio_config", JSONObject().apply {
                            put("format", format)
                            put("sample_rate", sampleRate)
                        })
                        put("extra", JSONObject().apply {
                            put("post_process", JSONObject().apply {
                                put("pitch", pitchValue)
                                put("speech_rate", speechRateFactor)
                            })
                        })
                        put("speaker", voice)
                    }
                    val msg = JSONObject().apply {
                        put("appkey", appkey)
                        put("event", "StartTask")
                        put("namespace", "BidirectionalTTS")
                        put("payload", payload.toString())
                    }
                    AppLog.putDebug("猫箱发送StartTask: $msg")
                    webSocket.send(msg.toString())
                } else {
                    webSocket.send(speakText)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                AppLog.putDebug("猫箱收到text: $text")
                if (protocol == "maoxiang") {
                    try {
                        val data = JSONObject(text)
                        val event = data.optString("event", "")
                        if (event == "TaskStarted") {
                            AppLog.putDebug("猫箱TaskStarted，发送文本和FinishTask")
                            val textPayload = JSONObject().apply {
                                put("payload", JSONObject().apply {
                                    put("text", speakText)
                                }.toString())
                            }
                            webSocket.send(textPayload.toString())
                            val finishMsg = JSONObject().apply {
                                put("appkey", appkey)
                                put("event", "FinishTask")
                                put("namespace", "BidirectionalTTS")
                            }
                            webSocket.send(finishMsg.toString())
                        } else if (event == "TaskFinished") {
                            AppLog.putDebug("猫箱TaskFinished，音频长度=${audioData.size()}")
                            finished.set(true)
                            latch.countDown()
                        } else if (data.has("status_code")) {
                            // 【修复】增加服务端错误码处理（与原插件保持一致）
                            val statusCode = data.optInt("status_code", 20000000)
                            if (statusCode != 20000000) {
                                val errMsg = "猫箱API错误: status_code=$statusCode, " + (data.optString("status_text", "") ?: text)
                                AppLog.put(errMsg)
                                wsError = NoStackTraceException(errMsg)
                                latch.countDown()
                            }
                        } else if (data.optInt("type", -1) == 3 && data.has("buffer")) {
                            val buffer = data.getString("buffer")
                            val decoded = android.util.Base64.decode(buffer, android.util.Base64.DEFAULT)
                            if (decoded != null && decoded.isNotEmpty()) {
                                audioData.write(decoded)
                            }
                        } else if (data.has("buffer")) {
                            val buffer = data.getString("buffer")
                            val decoded = android.util.Base64.decode(buffer, android.util.Base64.DEFAULT)
                            if (decoded != null && decoded.isNotEmpty()) {
                                audioData.write(decoded)
                            }
                        }
                    } catch (e: Exception) {
                        AppLog.putDebug("猫箱解析text消息异常: ${e.message}")
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                AppLog.putDebug("猫箱收到binary: ${bytes.size} bytes")
                audioData.write(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                AppLog.putDebug("猫箱WebSocket closing: $code, $reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                AppLog.putDebug("猫箱WebSocket closed: $code, $reason")
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                AppLog.put("猫箱WebSocket错误: ${t.localizedMessage}", t)
                wsError = t
                latch.countDown()
            }
        })

        latch.await(timeout, TimeUnit.MILLISECONDS)

        // 【修复】确保无论成功或失败，都彻底关闭 WebSocket 并销毁独立 Client 的线程池
        webSocket.close(1000, "TTS synthesize end")
        wsClient.dispatcher.cancelAll()
        wsClient.dispatcher.executorService.shutdown()

        if (wsError != null) throw wsError!!

        AppLog.putDebug("猫箱合成结束，音频总长度=${audioData.size()}")

        // 没收到 TaskFinished 就是没合成完：连接提前断掉 / 等待超时都会走到这里，
        // audioData 里只是已到的前半截。判失败让上层重试，别把半截当成功返回。
        if (!finished.get()) {
            AppLog.put(
                "猫箱合成未收到 TaskFinished，判定不完整（已收 ${audioData.size()} 字节），丢弃重试"
            )
            throw NoStackTraceException(
                "TTS 合成未完成（未收到 TaskFinished），已收到 ${audioData.size()} 字节"
            )
        }
        return@withContext if (audioData.size() > 0) {
            ByteArrayInputStream(audioData.toByteArray())
        } else null
    }

    private fun getFileNameHelper(title: String, content: String, index: Int = -1): String {
        // 11-21：算法收敛到 TtsCacheFileName（唯一权威实现），此处只剩转发。
        // 此前与扫描侧（AudioCacheIndicatorManager）各写一份已漂移过一次。
        // ⚠️ speechRate 用本服务成员（初始化时定格 + 换语速时刷新），
        // 不是实时读 AppConfig——服务生命周期内语速不变，保持与旧实现一致。
        return TtsCacheFileName.httpTts(
            title, content, index,
            speechRate = speechRate,
        )
    }

    /**
     * gengxin 触发处理：删除所有 HttpTTS 缓存（.mp3 和 .seginfo）。
     */
    /**
     * 删除指定段之后的 HttpTTS 缓存（.mp3 和 .seginfo）。
     * @param fromIndex 从此 index 之后（含 fromIndex+1）开始删除；-1 删除全部。
     */
    override fun deleteGengxinCachesAfter(fromIndex: Int) {
        if (fromIndex < 0) {
            // 未朗读：删除全部
            var deleted = 0
            FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach { fileItem ->
                if (fileItem.isFile) {
                    FileUtils.delete(fileItem.absolutePath)
                    deleted++
                }
            }
            AppLog.put("gengxin: 已删除所有 HttpTTS 缓存，共 $deleted 个文件")
            return
        }
        // 正在朗读：以当前朗读音频的生成时间为基准，删除所有生成时间晚于它的缓存（跨章节）
        val title = textChapter?.chapter?.title ?: return
        if (fromIndex > contentList.lastIndex) {
            AppLog.put("gengxin: fromIndex 越界 (fromIndex=$fromIndex)")
            return
        }
        val currentFn = getFileNameHelper(title, contentList[fromIndex], fromIndex)
        val currentMp3 = File("${ttsFolderPath}$currentFn.mp3")
        val baseTime = if (currentMp3.exists()) currentMp3.lastModified() else 0L
        if (baseTime == 0L) {
            // 兜底：取不到基准时间时，退回按 index 删本章后续
            val deleteFrom = fromIndex + 1
            if (deleteFrom > contentList.lastIndex) {
                AppLog.put("gengxin: 无后续段落需删除 (fromIndex=$fromIndex)")
                return
            }
            var deleted = 0
            for (i in deleteFrom..contentList.lastIndex) {
                val fn = getFileNameHelper(title, contentList[i], i)
                val mp3 = File("${ttsFolderPath}$fn.mp3")
                val seg = File("${ttsFolderPath}$fn.mp3.seginfo")
                if (mp3.exists()) { mp3.delete(); deleted++ }
                if (seg.exists()) { seg.delete(); deleted++ }
            }
            AppLog.put("gengxin: 基准时间缺失，已删除本章段落 $deleteFrom..${contentList.lastIndex} 的 HttpTTS 缓存，共 $deleted 个文件")
            return
        }
        // 按生成时间删除：遍历整个缓存目录，删除所有 lastModified() 晚于基准时间的文件
        // 当前正在朗读的音频及其 seginfo 通过文件名排除，确保不被误删
        var deleted = 0
        FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach { fileItem ->
            if (!fileItem.isFile) return@forEach
            val name = fileItem.name
            if (name == "$currentFn.mp3" || name == "$currentFn.mp3.seginfo") return@forEach
            if (fileItem.lastModified() > baseTime) {
                FileUtils.delete(fileItem.absolutePath)
                deleted++
            }
        }
        AppLog.put("gengxin: 已按时间删除 baseTime=$baseTime 之后的 HttpTTS 缓存，共 $deleted 个文件")
    }

    private fun md5SpeakFileName(content: String, textChapter: TextChapter? = this.textChapter, index: Int = -1): String {
        return getFileNameHelper(textChapter?.chapter?.title ?: "", content, index)
    }

    private fun createSilentSound(fileName: String) {
        val file = createSpeakFile(fileName)
        file.writeBytes(BaseReadAloudService.generateSilentWavBytes(50))
    }

    private fun hasSpeakFile(name: String): Boolean {
        return File("${ttsFolderPath}$name.mp3").exists()
    }

    private fun isSilentFile(fileName: String): Boolean {
        val file = File("${ttsFolderPath}$fileName.mp3")
        if (!file.exists()) return false
        return file.length() == BaseReadAloudService.SILENT_SOUND_SIZE
    }

    private fun getSpeakFileAsMd5(name: String): File {
        return File("${ttsFolderPath}$name.mp3")
    }

    private fun createSpeakFile(name: String): File {
        return FileUtils.createFileIfNotExist("${ttsFolderPath}$name.mp3")
    }

    private fun createSpeakFile(name: String, inputStream: InputStream) {
        // 合成未完成的音频一律不落盘：先写唯一的临时文件，只有整段合成完成才 rename 成
        // 正式缓存文件（xxx.mp3）。被切章/手动翻页等操作打断（协程取消）或读流出错时，
        // 直接删掉临时文件丢弃半截音频，绝不让半截文件留在正式缓存里被后续命中，
        // 导致「某段每次只播一部分就跳下一段」。
        // 注意：旧实现走 FileUtils.createFileIfNotExist，会顺带创建父目录；
        // 这里必须自己 mkdirs，否则缓存目录不存在时（清过应用数据/新装后首次朗读）
        // FileOutputStream 会直接抛 FileNotFoundException，整个朗读协程当场死亡，
        // 表现为「合成跑完了却什么都不播」。
        val target = File("${ttsFolderPath}$name.mp3")
        target.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        // 临时名带时间戳与线程 id：即使主播放与预下载同时合成同一段也不会互相覆盖
        val tmp = File("${ttsFolderPath}$name.mp3.${System.currentTimeMillis()}_${Thread.currentThread().id}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                inputStream.use { input ->
                    input.copyTo(out)
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                // 极端情况 rename 失败：退回直接拷贝，宁可多一次 IO 也不丢这次缓存
                runCatching {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }.onFailure {
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            // 含协程取消（CancellationException）：合成一半的音频直接放弃
            runCatching { tmp.delete() }
            throw e
        }
    }

    /**
     * 开始 / 停止朗读时在后台清理过期音频缓存。
     *
     * 两条约束叠加：
     *  1) 保留水位：音频文件不超过 AUDIO_CACHE_KEEP_FLOOR 个就完全不清，
     *     超出也只删多出来的那部分，始终留够水位；
     *  2) 单次限额：一次最多删 AUDIO_CACHE_MAX_PER_RUN 个、最多跑 60 秒，
     *     每 50 个歇 1 秒，避免历史缓存堆积时磁盘 IO 峰值拖慢朗读和 AI 分析。
     * 候选按文件修改时间升序（最旧先删），仍只删超过保留时间、
     * 且不在当前章 / 上一章 / 后续预下载章保护前缀里的文件。
     */
    private suspend fun removeCacheFile() {
        val startedAt = System.currentTimeMillis()
        val keepTime = AppConfig.audioCacheCleanTime
        val entries = FileUtils.listDirsAndFiles(ttsFolderPath) ?: return
        // 水位只按真正的音频文件算：.seginfo / .tmp / 子目录都不计入
        val audioFiles = entries.filter {
            it.isFile && (it.name.endsWith(".mp3") || it.name.endsWith(".wav"))
        }
        val total = audioFiles.size
        if (total <= BaseReadAloudService.AUDIO_CACHE_KEEP_FLOOR) {
            AppLog.put(
                "音频缓存清理: 当前 $total 个，未超过保留水位 " +
                        "${BaseReadAloudService.AUDIO_CACHE_KEEP_FLOOR}，跳过"
            )
            return
        }
        val excess = total - BaseReadAloudService.AUDIO_CACHE_KEEP_FLOOR
        val quota = minOf(excess, BaseReadAloudService.AUDIO_CACHE_MAX_PER_RUN)
        val book = ReadBook.book ?: return
        val currentIdx = ReadBook.durChapterIndex
        val limit = AppConfig.audioPreDownloadNum
        val protectedPrefixes = mutableSetOf<String>()
        val currentTitle = this.textChapter?.chapter?.title ?: ""
        if (currentTitle.isNotEmpty()) {
            protectedPrefixes.add(MD5Utils.md5Encode16(currentTitle.trim()))
        }
        // 开始朗读时 textChapter 可能还没就绪，再按章号补一次当前章
        appDb.bookChapterDao.getChapter(book.bookUrl, currentIdx)?.let {
            protectedPrefixes.add(MD5Utils.md5Encode16(it.title.trim()))
        }
        // 保护上一章，避免回退时被清理
        appDb.bookChapterDao.getChapter(book.bookUrl, currentIdx - 1)?.let {
            protectedPrefixes.add(MD5Utils.md5Encode16(it.title.trim()))
        }
        for (i in 1..limit) {
            appDb.bookChapterDao.getChapter(book.bookUrl, currentIdx + i)?.let {
                protectedPrefixes.add(MD5Utils.md5Encode16(it.title.trim()))
            }
        }
        var deleted = 0
        var failed = 0
        var stoppedByLimit = false
        // 最旧优先：只删多出来的那部分时，必须保证先淘汰最早的缓存
        val candidates = audioFiles.sortedBy { it.lastModified() }
        for (index in candidates.indices) {
            if (deleted >= quota ||
                System.currentTimeMillis() - startedAt >= BaseReadAloudService.AUDIO_CACHE_MAX_DURATION_MS
            ) {
                stoppedByLimit = true
                break
            }
            val fileItem = candidates[index]
            val fName = fileItem.name
            // 文件名固定以 16 位章标题 MD5 开头，直接查集合即可
            val isProtected = fName.take(16) in protectedPrefixes
            val shouldDelete = !isProtected &&
                    System.currentTimeMillis() - fileItem.lastModified() > keepTime
            if (!shouldDelete) continue
            val ok = runCatching { FileUtils.delete(fileItem.absolutePath) }.getOrDefault(false)
            if (!ok) {
                failed++
                continue
            }
            // .mp3 的段落信息文件一并删掉
            if (fName.endsWith(".mp3")) {
                runCatching { FileUtils.delete(fileItem.absolutePath + ".seginfo") }
            }
            deleted++
            // 每批歇 1 秒；最后一项和已达配额时不再白等
            if (deleted % BaseReadAloudService.AUDIO_CACHE_BATCH_SIZE == 0 &&
                deleted < quota && index < candidates.lastIndex
            ) {
                delay(BaseReadAloudService.AUDIO_CACHE_BATCH_DELAY_MS)
            }
        }
        val tail = if (stoppedByLimit) "，已达单次限额或时间预算，剩余下次继续" else "，本轮扫描完毕"
        AppLog.put(
            "音频缓存清理: 共 $total 个、超出水位 $excess 个，" +
                    "本次删除 $deleted 个、失败 $failed 个，" +
                    "耗时 ${System.currentTimeMillis() - startedAt}ms$tail"
        )
    }

    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        kotlin.runCatching {
            playIndexJob?.cancel()
            stopSubtitleSync()
            // 恢复同步调用，确保状态切换及时。若有线程问题，Legado BaseService 通常在主线程调用。
            exoPlayer.pause()
            BgmManager.pause()
        }
    }

    override fun resumeReadAloud() {
        super.resumeReadAloud()
        kotlin.runCatching {
            if (pageChanged) {
                play()
            } else {
                // 恢复同步调用
                exoPlayer.play()
                if (AppConfig.isBgmEnabled && !BgmManager.isPlaying()) {
                    startBgm()
                }
                upPlayPos()
                startSubtitleSync()
            }
        }
    }

    private fun upPlayPos() {
        playIndexJob?.cancel()
        if (isPlaybackLandingPending()) return
        val textChapter = textChapter ?: return
        playIndexJob = lifecycleScope.launch(Dispatchers.Main) {
            if (isPlaybackLandingPending()) return@launch
            upTtsProgress(readAloudNumber + 1)
            if (exoPlayer.duration <= 0) {
                return@launch
            }
            val speakTextLength = contentList[nowSpeak].length
            if (speakTextLength <= 0) {
                return@launch
            }
            val sleep = exoPlayer.duration / speakTextLength
            val start = (speakTextLength * exoPlayer.currentPosition / exoPlayer.duration).toInt()
            for (i in start..contentList[nowSpeak].length) {
                if (isPlaybackLandingPending()) break
                if (pageIndex + 1 < textChapter.pageSize && readAloudNumber + i > textChapter.getReadLength(pageIndex + 1) ) {
                    pageIndex++
                    ReadBook.moveToNextPage()
                    upTtsProgress(readAloudNumber + i)
                }
                delay(sleep)
            }
        }
    }

    override fun upSpeechRate(reset: Boolean) {
        downloadTask?.cancel()
        exoPlayer.stop()
        speechRate = AppConfig.speechRatePlay + 5
        if (AppConfig.streamReadAloudAudio) {
            downloadAndPlayAudiosStream()
        } else {
            downloadAndPlayAudios()
        }
    }

    private fun startSubtitleSync() {
        if (subtitleSyncJob?.isActive == true) return
        subtitleSyncJob = lifecycleScope.launch {
            while (isActive) {
                if (!pause && exoPlayer.isPlaying) {
                    if (nowSpeak != lastNowSpeak) {
                        prepareSubtitles()
                        lastNowSpeak = nowSpeak
                    }
                    updateSubtitle()
                    // 检查并触发音效
                    checkAndPlayEffects(exoPlayer.duration, exoPlayer.currentPosition)
                }
                delay(200)
            }
        }
    }

    private fun stopSubtitleSync() {
        subtitleSyncJob?.cancel()
        subtitleSyncJob = null
        effectCalcJob?.cancel()
        effectCalcJob = null
        lastNowSpeak = -1
        currentSubtitles = emptyList()
        currentSubtitleCharRanges = emptyList()
        currentParagraphTotalChars = 0
    }

    private fun prepareSubtitles() {
        if (nowSpeak >= contentList.size) return
        val raw = contentList[nowSpeak]
        var text = raw
        // 短段落要靠上一段衔接才能匹配上正则；从段落中间起播时，上文就是本段被截掉的那部分
        val prevText: String
        if (paragraphStartPos > 0 && paragraphStartPos < raw.length) {
            prevText = raw.substring(0, paragraphStartPos)
            text = raw.substring(paragraphStartPos)
        } else {
            prevText = contentList.getOrNull(nowSpeak - 1).orEmpty()
        }
        // 字幕用原始文本立即构建并交给本轮 updateSubtitle 发送。
        // 注意本函数不能挂起：调用方 while 循环里 updateSubtitle 排在它之后，
        // 一旦挂起等待音效计算，字幕就会被推迟到计算结束才显示。
        val baseText = purifySpeakText(text)
        buildSubtitles(baseText)

        // 视觉小说舞台：段落开始朗读即推送（说话人归属由 UI 侧反查章节角色缓存）
        postEvent(EventBus.VN_PARAGRAPH, VnParagraph(text, nowSpeak))

        val effectiveMode = io.legado.app.model.ReadBook.book?.bookUrl?.let {
            AppConfig.getEffectiveSoundEffectMode(it)
        } ?: AppConfig.soundEffectMode
        if (effectiveMode != "off") {
            scheduleSoundEffects(text, baseText, nowSpeak, prevText)
        }
        // AI 音效：按字数区间调度，永远多备一个区间，
        // 保证读到某一段时它的音效早已分析完
        scheduleAiEffects()
        // AI 弹幕：同一套区间调度（按字数切区间、领先预排、到位触发）
        scheduleDanmaku()
    }

    /**
     * 异步计算音效规则，不阻塞字幕同步循环。
     * 替换结果只用于 MediaPlayer 音效播放，不影响合成文本。
     */
    private fun scheduleSoundEffects(
        text: String,
        baseText: String,
        index: Int,
        prevText: String = ""
    ) {
        effectCalcJob?.cancel()
        effectCalcJob = lifecycleScope.launch(Dispatchers.IO) {
            val (cleanText, effects) = parseSoundEffects(applySoundEffectRules(text, prevText))
            val effectText = purifySpeakText(cleanText)
            withContext(Dispatchers.Main) {
                // 计算期间段落已切换，丢弃结果，交由下一轮重新计算
                if (index != nowSpeak) return@withContext
                paragraphEffects[index] = effects
                // 规则若改写了正文（不只是插入音效标记），按替换后文本刷新一次字幕
                if (effectText != baseText) {
                    buildSubtitles(effectText)
                }
            }
        }
    }

    /** 按净化后的文本切片字幕并统计字数区间 */
    private fun buildSubtitles(purifiedText: String) {
        currentSubtitles = SubTitleUtils.splitToSubtitles(purifiedText, 15)
        var acc = 0
        currentSubtitleCharRanges = currentSubtitles.map { subtitle ->
            val chars = SubTitleUtils.countChinese(subtitle)
            val range = acc to (acc + chars)
            acc += chars
            range
        }
        currentParagraphTotalChars = acc
    }

    private fun updateSubtitle() {
        if (currentSubtitles.isEmpty()) return
        // 兜底：若 ExoPlayer 读不出时长，按字数估算总时长，避免字幕完全不更新
        val totalDuration = if (exoPlayer.duration > 0) {
            exoPlayer.duration
        } else {
            val rate = speechRate.coerceAtLeast(1)
            val msPerChar = (1250f / rate).toLong()
            (currentParagraphTotalChars * msPerChar).coerceAtLeast(1)
        }
        if (totalDuration <= 0) return
        val ratio = exoPlayer.currentPosition.toFloat() / totalDuration
        val currentCharCount = (ratio * currentParagraphTotalChars).toInt()

        var currentSubtitle = currentSubtitles.lastOrNull() ?: ""
        var currentRange = currentSubtitleCharRanges.lastOrNull() ?: (0 to 0)
        for (i in currentSubtitleCharRanges.indices) {
            val (startChars, endChars) = currentSubtitleCharRanges[i]
            if (currentCharCount in startChars until endChars) {
                currentSubtitle = currentSubtitles[i]
                currentRange = startChars to endChars
                break
            }
        }
        postEvent(EventBus.READ_ALOUD_SUBTITLE, currentSubtitle)
        // 视觉小说舞台：片段位置（段内字符区间），驱动对话文字跟随朗读进度
        postEvent(
            EventBus.VN_SUBTITLE_POS,
            VnSubtitlePos(currentSubtitle, currentRange.first, currentRange.second)
        )

        // 章节整体进度（千分比 0~1000）
        val textChapter = textChapter ?: return
        val totalChapterChars = textChapter.getContent().length.coerceAtLeast(1)
        val paragraphReadChars = (ratio * currentParagraphTotalChars).toInt()
        val currentTotalRead = readAloudNumber + paragraphReadChars
        val progress = (currentTotalRead.toFloat() / totalChapterChars * 1000)
            .toInt()
            .coerceIn(0, 1000)
        postEvent(EventBus.READ_ALOUD_CHAPTER_PROGRESS, progress)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        super.onPlaybackStateChanged(playbackState)
        if (isPlaybackLandingPending()) {
            AppLog.putDebug("落点在途，忽略旧播放状态回调: state=$playbackState")
            return
        }
        when (playbackState) {
            Player.STATE_READY -> {
                if (pause) return
                // 同步调用 play
                exoPlayer.play()
                // 朗读开始播放后再启动BGM匹配，避免和朗读启动争抢资源
                if (AppConfig.isBgmEnabled && !BgmManager.isPlaying()) {
                    startBgm()
                }
                upPlayPos()
                startSubtitleSync()
                postEvent(EventBus.READ_ALOUD_AUDIO_CACHE_REFRESH, true)
            }
            Player.STATE_ENDED -> {
                playErrorNo = 0
                if (singleParagraphMode) {
                    singleParagraphMode = false
                    pauseReadAloud()
                    return
                }
                // 重置当前段落音效
                paragraphEffects[nowSpeak]?.forEach { it.triggered = false }
                updateNextPos()
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
            }
            else -> {}
        }
    }

    /**
     * 静音超时检测：防止播放器卡在静音文件
     */
    private fun checkSilentPlay() {
        silentPlayCheckJob?.cancel()
        val currentFileName = exoPlayer.currentMediaItem?.mediaId
        if (currentFileName != null && isSilentFile(currentFileName)) {
            silentPlayCheckJob = lifecycleScope.launch {
                delay(1000L)
                try {
                    if (exoPlayer.playbackState == Player.STATE_READY && exoPlayer.playWhenReady &&
                        exoPlayer.currentMediaItem?.mediaId == currentFileName && isSilentFile(currentFileName)
                    ) {
                        AppLog.putDebug("静音播放超时，强制跳过: $currentFileName")
                        playErrorNo = 0
                        if (exoPlayer.hasNextMediaItem()) {
                            exoPlayer.seekToNextMediaItem()
                        } else {
                            updateNextPos()
                            exoPlayer.stop()
                            exoPlayer.clearMediaItems()
                        }
                    }
                } catch (e: Exception) {
                    // 忽略异常
                }
            }
        } else {
            silentPlayCheckJob?.cancel()
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
            if (!timeline.isEmpty && exoPlayer.playbackState == Player.STATE_IDLE) {
                exoPlayer.prepare()
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (isPlaybackLandingPending()) {
            AppLog.putDebug("落点在途，忽略旧媒体切换: mediaId=${mediaItem?.mediaId}")
            return
        }
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
            // 正常切到下一段，重置当前段重试标志，允许下一段各自重试一次
            itemRetryPending = false
        }
        if (mediaItem != null) {
            val mediaIndex = mediaItem.mediaId.toIntOrNull() ?: -1
            if (mediaIndex >= 0 && mediaIndex < contentList.size) {
                // 记录旧段落索引，用于计算跳过的字数触发 AI 生图切换
                val oldIndex = nowSpeak
                syncToParagraph(mediaIndex)
                // syncToParagraph 路径也需要触发 AI 生图检查（正常播放走此路径）
                if (mediaIndex > oldIndex) {
                    var advancedLen = 0
                    for (i in oldIndex until mediaIndex) {
                        if (i < contentList.size) advancedLen += contentList[i].length + 1
                    }
                    checkAiImageTrigger(advancedLen)
                }
            } else {
                updateNextPos()
            }
            checkSilentPlay()
            // 检测到静音文件（章节末尾50ms占位）时触发淡出过渡
            val currentFileName = mediaItem.mediaId
            if (currentFileName != null && isSilentFile(currentFileName)) {
                postEvent(EventBus.READ_ALOUD_FADE_OUT, true)
            }
        }
        upPlayPos()
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)
        if (isPlaybackLandingPending()) {
            AppLog.putDebug("落点在途，忽略旧播放错误: ${error.localizedMessage}")
            return
        }
        AppLog.put("朗读错误\n${contentList[nowSpeak]}", error)
        playErrorNo++
        if (playErrorNo >= 5) {
            AppLog.put("朗读连续5次错误，静默重置错误计数器(${error.localizedMessage})", error)
            restartTtsService()
        }
        // 同一段出错只重试一次：重建当前段 MediaSource（新解码器实例）并从实际报错位置续播
        // 注意：渲染层致命错误后解码器已失效，必须提供新的 MediaSource 才能继续，否则 play() 会卡死
        val currentItem = exoPlayer.currentMediaItem
        if (!itemRetryPending && currentItem != null) {
            val errorPosition = exoPlayer.currentPosition
            val index = exoPlayer.currentMediaItemIndex
            AppLog.putDebug("朗读出错，从实际报错位置(${errorPosition}ms)重建续播当前段")
            val freshSource = createLocalMediaSource(currentItem)
            exoPlayer.removeMediaItem(index)
            exoPlayer.addMediaSource(index, freshSource)
            exoPlayer.seekTo(index, errorPosition)
            exoPlayer.play()
            itemRetryPending = true
            return
        }
        // 已重试过或无可重试项，跳到下一段
        if (exoPlayer.hasNextMediaItem()) {
            exoPlayer.seekToNextMediaItem()
            exoPlayer.prepare()
        } else {
            exoPlayer.clearMediaItems()
            updateNextPos()
        }
    }

    private fun deleteCurrentSpeakFile() {
        if (AppConfig.streamReadAloudAudio) return
        val mediaItem = exoPlayer.currentMediaItem ?: return
        val filePath = mediaItem.localConfiguration?.uri?.path ?: return
        File(filePath).delete()
        File("$filePath.seginfo").delete()
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<HttpReadAloudService>(actionStr)
    }

    /**
     * 重写上一章逻辑，发送章节变化事件
     */
    override fun prevChapter() {
        super.prevChapter()
        postEvent(EventBus.READ_ALOUD_CHAPTER_CHANGED, ReadBook.curTextChapter?.title ?: "")
    }

    /**
     * 重写章节切换逻辑，添加自动合并音频功能
     * 当朗读完当前章节时，如果开启了自动合并开关，则自动将当前章节的缓存音频合并为WAV文件
     */
    override fun nextChapter() {
        // 保存当前章节信息（切换前）
        val currentBook = ReadBook.book
        val currentChapter = textChapter?.chapter
        val currentChapterIndex = ReadBook.durChapterIndex

        // 11-19 21:4x：与 TTSReadAloudService 对齐——切章前清空旧章残留队列。
        // 旧章末尾那个 " "（章末占位）若在切章后才播完，会再判一次章末 → 连跳两章。
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        playIndexJob?.cancel()

        // 切换章节前重置AI生图状态，新章节 sceneIndex 从0开始，避免跨章 sceneIndex 错位导致缓存/保存错乱
        resetAiImageState()

        // 先切换章节，再触发朗读，避免 resumeReadAloud 时 contentList 还是旧章节内容
        ReadBook.upReadTime()
        AppLog.putDebug("${currentChapter?.title} 朗读结束跳转下一章并朗读")
        isAutoSwitchingChapter = true
        // 12-12：切章即开保护窗口（与 TTSReadAloudService 对齐，理由见那边的注释）
        beginChapterSwitchGuard()
        val hasNext = ReadBook.moveToNextChapter(true)

        // 发送章节变化事件
        postEvent(EventBus.READ_ALOUD_CHAPTER_CHANGED, ReadBook.curTextChapter?.title ?: "")

        // 如果开启了自动合并开关且当前章节有效，则异步合并音频
        if (AppConfig.autoMergeAudioOnChapterEnd && currentBook != null && currentChapter != null) {
            Coroutine.async {
                io.legado.app.service.HttpTtsAudioCache.mergeChapterAudioAuto(currentBook, currentChapter, currentChapterIndex, this@HttpReadAloudService)
            }
        }

        if (hasNext) {
            // 切章时的「取消旧分析 + 按新章号重新排期」已由 ReadBook 的统一钩子完成。
            // 这里不能再取消：moveToNextChapter 内部已经同步启动新一轮分析，
            // 在此取消会把刚排出来的新任务杀掉，朗读自动换章就永远处理不了后续章节。
            // ===== 12-12（复核 B 实证）：删掉这处 force 落盘 =====
            // 旧注释「自动切章不会走 newReadAloud，所以必须在这里补落盘」是错的。
            // 实测链路：moveToNextChapter → curPageChanged → readAloud → ReadAloud.play
            //   → onStartCommand(play) → newReadAloud → force 落盘(2222) → play()
            // newReadAloud 已保证「先落盘、再合成」，本处是冗余第二份；
            // 保留只会每切一章多一次全量重算并排队等锁，反而拖慢首段。
            // 跨章接续：上一章放到一半的歌，本章接着放后半段
            recordBgmChapterStart(ReadBook.durChapterIndex)
            resumeReadAloud()
        } else {
            stopSelf()
        }
    }

    /**
     * 估算段落朗读时长（毫秒）
     * 优先读取缓存音频的准确时长，无缓存时按字数估算
     * 正确处理 paragraphStartPos：当前段落可能从中间位置开始朗读
     */
    /**
     * Http 朗读能取到播放器位置，BGM 记录用它作为段内偏移，切换点更精确。
     * 系统 TTS 无播放器概念，沿用基类的 0（按段落开头算）。
     */
    override fun getCurrentParaPosMs(): Long {
        return try {
            exoPlayer.currentPosition.coerceAtLeast(0)
        } catch (_: Exception) {
            0L
        }
    }

    override fun estimateParagraphDuration(index: Int): Long {
        if (index < 0 || index >= contentList.size) return 0L
        var text = contentList[index]
        if (text.isEmpty()) return 0L

        // 处理 paragraphStartPos：当前段落可能从中间位置开始朗读
                    if (paragraphStartPos > 0 && paragraphStartPos < text.length && index == nowSpeak) {
                        text = text.substring(paragraphStartPos)
                    }
        if (text.isEmpty()) return 0L

        // 尝试读取缓存音频时长（用处理后的text，与朗读时保持一致）
        val fileName = getFileNameHelper(textChapter?.chapter?.title ?: "", text, -1)
        val file = getSpeakFileAsMd5(fileName)
        if (file.exists() && file.length() > 0) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val duration = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull()
                if (duration != null && duration > 0) return duration
            } catch (_: Exception) {
            } finally {
                retriever.release()
            }
        }

        // 无缓存则按字数估算：语速5约250ms/字，语速15约83ms/字
        val rate = speechRate.coerceAtLeast(1)
        val msPerChar = (1250f / rate).toLong()
        return text.length * msPerChar
    }

    class CustomLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(0) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            return C.TIME_UNSET
        }
    }
}
