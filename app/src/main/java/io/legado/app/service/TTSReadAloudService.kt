package io.legado.app.service

import android.app.PendingIntent
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import io.legado.app.R
import io.legado.app.exception.SynthesisGiveUpException
import io.legado.app.constant.AppConst
import io.legado.app.help.audio.GainAudioProcessor
import io.legado.app.constant.AppLog
import io.legado.app.model.VnParagraph
import io.legado.app.model.VnSubtitlePos
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.help.MediaHelp
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.TtsAudioCacheDir
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.tts.TtsEngineActivator
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.toc.AiCacheFileUtil
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.utils.AudioCacheValidator
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.SubTitleUtils
import io.legado.app.utils.buildMainHandler
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.observeEvent
import io.legado.app.utils.postEvent
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地朗读（系统TTS合成 + 转发器播放/缓存架构）
 *
 * 系统TTS仅负责把文本 synthesizeToFile 合成到本地缓存文件，
 * 播放调度、ExoPlayer 管理、字级进度、缓存清理全部复用 HttpReadAloudService 模式。
 * 音频缓存目录：Download/chajian/uyue-utts/audio-cache/（11-28 起与日志、synth-cache
 * 同住共享根，文件管理器可见；无「所有文件访问」权限时自动回落 externalCacheDir/systemTTS/）。
 */
class TTSReadAloudService : BaseReadAloudService(), TextToSpeech.OnInitListener, Player.Listener {

    companion object {
        private const val TAG = "TTSReadAloudService"
        // 12-05：`PRELOAD_TRIGGER_REMAIN`（本章剩 N 段才开跑跨章备货）已随
        // 「跨章备货并入主合成协程」删除——现在本章备完立刻接着往下备，
        // 不再靠「剩几段」这个阈值另起一条链。

        /**
         * 12-14：跨章备货前「等段表跟上当前章」的轮询粒度与总上限（毫秒）。
         *
         * 切章瞬间 play() 起的合成协程拿到的是**上一章段表**，扫完旧章缓存命中就会
         * 误判「本章已备完」→ 跨章跳到下下章（真机 08:35:43 第12章一段未备就提交了
         * 第13章）。段表通常由紧随其后的那次 play()（UI 的 curPageChanged）重建，
         * 所以先等一拍；等不到才让路，交给自愈守卫重拉。
         *
         * 上限取 1800ms：真机切章时 `newReadAloud` 走 IO 协程，常见 100~600ms 完成；
         * 1800ms 足够覆盖「段表要重新解析正文」的慢盘，又不至于让备货白停太久。
         */
        private const val PRELOAD_STALE_WAIT_MS = 300L
        private const val PRELOAD_STALE_MAX_WAIT_MS = 1800L

        /** 12-23：跨章备货的 utteranceId 前缀（与预载提交处拼接同源）。 */
        private const val PRELOAD_UTTERANCE_PREFIX = "PRELOAD_"

        /**
         * 12-23：`onError(-3)` 到达时，临时音频「算不算成品」的最低字节数。
         *
         * 44 字节只是 WAV 头，连 100ms 静音占位都比它大；取 1 KiB 是保守下限，
         * 真正能不能播仍由 [isValidAudioFile] 判定。本值只用来挡「空壳/半截文件」。
         */
        private const val MIN_SALVAGE_AUDIO_BYTES = 1024L

        /**
         * 12-23：抢救临时音频时要求的「写入已静止」时长（毫秒）。
         *
         * 引擎是边解码边把 PCM 写进 fd 的，若 stop() 砍在**写的中途**，临时文件会是
         * 半截音频——虽然能被 MediaMetadataRetriever 读出时长，但念到一半就断，
         * 比没声音更糟（12-08 那条「半截音频比没有更糟」的老教训）。
         * 故只收「文件最后修改时间比这条 -3 至少早 800ms」的成品：那说明写已经收工，
         * 迟到的是取消通知而不是写入被打断。真机两笔实测该间隔是 3.4s / 12s。
         */
        private const val SALVAGE_QUIET_MS = 800L

        /**
         * 12-23：等待引擎回调期间，每隔多久回看一眼磁盘上那笔临时文件（毫秒）。
         *
         * 为什么要有这个回看：真机 20:18 第148章第13段，UTTS 侧日志明确打出
         * `synthesize done`（12 秒音频、写了 segmap），**音频早就落盘了**，
         * 可 U阅 侧只收到 onStart、永远没等到 onDone ⇒ 一直干等到
         * `sysTtsSynthesizeTimeout`（120 秒）判失败 ⇒ 用户听到 62 秒空白 + 跳句。
         * 也就是说这次卡顿既不是引擎慢、也不是引擎失败，纯粹是**跨进程回调丢了**。
         *
         * 回调会丢，磁盘却不会骗人。所以等待时定期瞄一眼临时文件：
         * 若它已「写好且不再增长」（判据见 [isSalvageableAudio]），就当成品收下，
         * 不再陪一个不会来的回调干耗。取 400ms 是因为音频写入本身是连续的，
         * 400ms 内的二次采样足够看出「已停笔」，又不会给播放链添明显延迟。
         */
        private const val CALLBACK_MISSING_POLL_MS = 400L

        /**
         * 11-16：播放请求的「首回调看门狗」（毫秒）。
         *
         * 引擎提交返回 SUCCESS 却连 onStart 都不回调时，旧逻辑要等满
         * `sysTtsSynthesizeTimeout`（默认 120 秒）——真机 06:20 就是这样卡住的。
         *
         * 11-17 二调（03:28 Legado24 实锤「慢被误判成死」）：固定 8 秒对快插件够用，
         * 但慢链路会冤枉——规则姓名分析 31.2s + UTTS 内部排队 3s，UTTS 实际已在
         * 处理（内部 onSynthesizeStart 有记录），系统 onStart 却没在窗口内到达。
         *
         * 11-17 三调：改为**跟随总超时联动**，但不低于 8s。
         *
         * 11-18 五调（用户令「这个 30s 是你觉得合理的时间」+「不要等太久」）：
         * **去掉 30 秒硬上限**。旧公式 `min(总超时, 30s)` 里的 30s 是拍脑袋写的，
         * 与用户任何设置都无关——用户把总超时设成 120s，看门狗照样 30s 就判死，
         * 于是「慢但还能成」的请求被清引擎重来（实测：规则姓名分析 31.2s +
         * UTTS 排队，onStart 必然晚于 30s；02:26:38 Legado53 首回调超时即此形态）。
         *
         * 新公式：**总超时的 80%**，下限 8s、上限留 1s 给总超时兜底。实际取值：
         *   总超时 120s（默认）→ 看门狗 **96s**；
         *   总超时 60s → **48s**；20s → **16s**；10s → **8s**（撞下限）。
         * 语义不变：看门狗只是总超时的**前置快筛**——占总超时的大头，
         * 留一点尾巴给总超时本身（onStart 到了之后还有完整总超时等结果）。
         *
         * 代价（如实记）：总超时设得越大，真·死引擎被发现得越晚。
         * 用户当前按「不想等太久」方向调总超时，本公式会跟着收敛，不会反向拖长。
         *
         * 11-17 四调（用户问「要不要专门设个键」）：**不设键**。理由——
         * ① 它是内部快筛，不承载用户意图；用户真正想调的是「最多等多久」＝总超时，
         *    看门狗跟着它走就够，多一个键等于让用户面对两个含义重叠的超时；
         * ② 加键就要加文案、加范围校验、加「两者不许打架」的约束，成本远大于收益；
         * ③ 实际需要调的场景已有出口：想让它更宽容 → 调大总超时。
         */
        /**
         * 12-08（用户定案）：**外置 TTS 引擎走「薄模式」，本地的重试与超时全部让位。**
         *
         * 分工：外置引擎（UTTS）自己管合成、重试、兜底音色、超时与「跳过」，
         * 它承诺每段必回结果；U阅 只负责把这笔请求送出去、拿到结果就播。
         * 依据（12-08 真机一天 1176 笔）：U阅 侧重试 3 次 **全败**——它撞的是 UTTS
         * 同一把合成锁，重试多少次都是同一个死局；而 UTTS 内部重试一次就过。
         * 也就是说这套重试对外置引擎**零收益、纯等待**，正是「卡几分钟续不上」的主因
         * （96 秒看门狗 × 3 次 ≈ 4.8 分钟）。
         *
         * 保留的只有一条**保险丝**：65 秒（见下方 EXTERNAL_TTS_INSURANCE_MS）。它防的是 UTTS 进程崩了/被系统杀了/被冻结
         * 之后**永远不回话**——那种情况没有超时就永久挂住。正常永远不触发
         * （UTTS 侧单段硬上限最多 60 秒必回结果，到点回空音频，那也算「已回话」）。
         */
        private val EXTERNAL_TTS_PACKAGES = setOf("com.utts.app")

        /**
         * 保险丝：外置引擎从提交到回话的最长容忍（固定 65 秒）。
         *
         * **必须大于 UTTS 的「单段硬上限」**，且两者必须同步改（12-09 复核定）：
         *   · UTTS 单次尝试上限 50s（ATTEMPT_BUDGET_CEIL_MS，12-09 由 40s 再抬升——
         *     出版书的超长段按 250ms/字 需要更长，30/40s 封顶都会让它被判死跳句）；
         *   · UTTS 单段硬上限 = 60s（SEGMENT_BUDGET_CEIL_MS）；
         *   · 解码阶段另有 3s 最低兜底（DECODE_FLOOR_MS），最坏越界到 63s；
         *   · 本保险丝 65s = 单段上限 + 5s 余量，仍恒在 UTTS 之外。
         * 仍然**不随任何设置漂移**：UTTS 侧不管怎么调，这条线恒在它之外，
         * 于是「U阅 判死跳过」永远发生在「UTTS 自己已收过尾」之后。
         * ⚠️ 只改一边 = 两边互相判死：UTTS 调到 60s 而这里还是 50s 时，
         * 长段会在 40s 同时被两边判死，听感上表现为「念到一半突然跳句」。
         * 正常路径永远不触发（UTTS 到点会回空音频，那笔也算回了结果）。
         */
        private const val EXTERNAL_TTS_INSURANCE_MS = 65_000L

        /**
         * 12-10 晚：外置引擎「静默跳过」的连续段数上限。
         *
         * 单段失败跳过是为了不让一段拖死整本（用户 12-10 实报「卡住后停止播放」）；
         * 但引擎整体死掉时每段都会失败，一路跳完整章 = 用户听不到声、界面也无提示，
         * 比停住更难发现。连续 3 段（约 1 分钟内毫无声音）就判定整体不可用，停手。
         */
        private const val SILENT_SKIP_BREAKER = 3

        /**
         * 空音频占位的时长上限（毫秒）。
         * UTTS 侧「超重试后处理＝仅生成空音频」塞的是 100 毫秒静音；真正的短段
         * （「是的。」）也有 0.6~1.5 秒，400 毫秒在两者中间，判据不会打架。
         */
        private const val PLACEHOLDER_MAX_MS = 400L

        /** 当前朗读用的引擎是不是外置 TTS（包名对照 [EXTERNAL_TTS_PACKAGES]）。 */
        private val isExternalTtsEngine: Boolean
            get() = AppConfig.sysTtsPackageName?.let { it in EXTERNAL_TTS_PACKAGES } ?: false

        private fun firstCallbackTimeoutMs(textLength: Int): Long {
                // 外置引擎：交回 UTTS 自己的链路，这里只留一条固定保险丝。
                // 形参 textLength 只有外置分支会用（历史上按段长放大），内置分支算法
                // 与段长无关；保留同一个签名，调用点不必区分引擎。
                if (isExternalTtsEngine) return EXTERNAL_TTS_INSURANCE_MS
                val total = AppConfig.sysTtsSynthesizeTimeout * 1000L
                // 80% 给看门狗；至少留 1s 给总超时兜底（用户设得极小时也不例外）
                val cap = (total - 1_000L).coerceAtLeast(1_000L)
                // 原 8s 保底保留，但不能顶穿 cap（用户设 5s 时 8s 会比总超时还长）
                val floor = 8_000L.coerceAtMost(cap)
                return (total * 4 / 5).coerceIn(floor, cap)
        }

        /**
         * 单个预热段的等待上限（毫秒）。
         *
         * 远短于播放侧（`sysTtsSynthesizeTimeout`，默认 120 秒）：预热是纯优化，
         * 一段卡住就跳过，绝不能让后台挂 2 分钟（真机 06:40 就是这样假死 6 分钟的）。
         */
        /**
         * 11-17：慢重试总预算——「永不跳句」模式下给失败段原地重来的总时长。
         *
         * 为什么要有上限：用户原话「只能满足一定的条件它才跳，不然一直等着一个不会合成的
         * 卡在那儿也不行」。真合不出来的段（插件永久拒绝该文本等）不能无限占着播放队列。
         *
         * 11-18 六调（用户令「第一个按你推荐的来」）：**不再写死 60 秒，改为跟随
         * 朗读设置里的「系统TTS合成超时」**——而且是从**进入本段合成**就起算的
         * 整段预算，快重试那几次也计入。理由：
         *   ① 用户设那个值的语义就是「一段最多等多久」，慢重试另开一个 60 秒
         *      等于让实际等待比他设的值更久（设 20s 照样能等到 60s+），自相矛盾；
         *   ② 写死常量界面上看不到，用户无从调节，只能找我改代码；
         *   ③ 现在「设 60 就 60 秒见分晓」，一个数字管全部。
         *
         * 已知不精确（如实记）：单轮合成一旦发出就无法中途掐断（看门狗/网络都已
         * 在里面），所以最后可能**超出预算不到一轮**的时间才进终局。一轮的下限
         * 是「一次快重试链」，快速失败型约 1~2 秒，卡死型约 看门狗×次数。
         * 判据仍用「发新一轮之前」检查，不做中途打断——那样要改 synthesizeText
         * 的签名把剩余时间透传进去，收益不抵复杂度。
         *
         * 超预算后的行为仍看用户那个开关（「失败后跳过继续朗读」）：
         *   开 → 静音占位跳过；关 → 暂停朗读。与开关文案完全一致。
         */
        private val slowRetryBudgetMs: Long
            get() = AppConfig.sysTtsSynthesizeTimeout * 1000L
    }

    // ====== TTS 核心 ======
    private var textToSpeech: TextToSpeech? = null
    private var ttsInitFinish = false
    /** 标记主线程已经请求播放但 TTS 尚未初始化完成，onInit 回调中据此补救调用 play() */
    private var pendingPlay = false

    // ====== ExoPlayer & 播放（完全复制转发器模式）======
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
                return DefaultAudioSink.Builder(this@TTSReadAloudService)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(gainAudioProcessor))
                    .build()
            }
        }
        ExoPlayer.Builder(this, renderersFactory).build()
    }
    private var playIndexJob: Job? = null
    /** 11-16：STATE_ENDED 后重新拉起合成时的重入守卫（见该分支注释）。 */
    private var resumeGuardAfterEnded = false

    /**
     * 11-19：章末判定拦下后的自愈重播计数。
     *
     * 「段表只有章名」时不能跳章（否则整章被吞），也不能就此停住（用户听感是
     * 「突然没声了」）。这里安排一次延迟重播：重新走 play() 会重建 contentList，
     * 正文若已就位就能正常接着念。计数防死循环——连续 [TITLE_ONLY_RETRY_MAX] 次
     * 仍只有章名，说明这本源真的给不出正文，打日志停手，不再空转。
     * 正常开播成功（走到合成循环并产出段落）时清零。
     */
    private var titleOnlyRetryCount = 0
    private val TITLE_ONLY_RETRY_MAX = 5
    private val TITLE_ONLY_RETRY_DELAY_MS = 800L

    /** 11-16：首回调看门狗超时的内部信号（不走 Exception 抛给上层，仅用于跳出等待）。 */
    private class SynthesisFirstCallbackTimeout : Exception("first callback timeout")

    /**
     * 12-23：等回调的窗口正常走完（既没回调、也没等到可收的磁盘成品）的内部信号。
     *
     * 为什么要新建一个类而不是直接抛 [kotlinx.coroutines.TimeoutCancellationException]：
     * 后者的构造函数是 `internal`，跨模块 throw 不了，写了会直接编译失败。
     * 这个类只用于在本文件内跳到既有的超时处置分支（清引擎/抢救/重试），
     * 与首回调看门狗那条信号同一套做法。
     */
    private class SynthesisTotalTimeout : Exception("synthesis total timeout")
    private var playErrorNo = 0
    // 11-13：framework 双 onError 重载去重（见 onError 内注释）
    private val handledErrorCallbacks = java.util.Collections.synchronizedSet(HashSet<String>())
    private var itemRetryPending = false

    /**
     * 11-13：主动中断代次。
     *
     * play()（翻页/跳段/重放）每次 +1 并 stop() 引擎，在途那笔随即收到 -3。
     * 但它的重试循环跑在 synthScope（与播放任务刻意解耦，见 inFlightSyntheses 注释），
     * 不看这个代次就会把"我们自己掐的"当成失败继续重试：
     * 真机日志 08:06 段实测——8 个 -3 全部紧跟在跳段后 0.01~1.2 秒内，
     * 用户越点下一段越卡，三次耗尽后写静音占位（那段就哑了）。
     *
     * 判据：进入 doSynthesizeText 时记下代次，等待回调为空时若代次已变
     * → 抛 CancellationException 走取消分支（不重试、不占位、不重建引擎）。
     */
    /** 连续静默跳过的段数（成功合成一段即清零）。见 [SILENT_SKIP_BREAKER]。 */
    @Volatile
    private var silentSkipStreak = 0

    @Volatile
    private var abortGeneration = 0

    /**
     * 11-13 深夜：上一动作刚调过 playStop()（已 abortGeneration++ 并 textToSpeech.stop()）。
     *
     * 背景（真机日志实锤「每次跳段必然多一次重复提交」）：
     *   nextP(): stopReadAloudInternal() → playStop()
     *                ↑ abortGeneration++、textToSpeech.stop()
     *            nowSpeak++
     *            playReadAloudInternal() → play()
     *                ↑ **又** abortGeneration++、**又** textToSpeech.stop()
     *
     * play() 里那次 stop() 本意是掐掉「正在朗读的那一笔」，但紧接着的上一步
     * playStop() 已经掐过并自增过代次了，这次是重复动作。而 stop() 是异步的：
     * 引擎收到 stop 会把队列里的 utterance 全部回 -3——此时新段的请求可能已经
     * 提交进去了，于是新段刚提交就被自己这记 stop 打断，回一个 -3，
     * 再被重试链重新提交一次。
     *
     * 真机日志（23:27:34）：
     *   .095 nextP: 9→10        .099 play: nowSpeak=10
     *   .109 onError Legado10 -3     ← 10ms 后新段被自己掐掉
     *   .429 提交引擎 index=10   ← 0.3s 后重新提交
     * 一轮操作 15 次提交只覆盖 9 个段落，5 个段落被取消后重提。
     *
     * 修法：playStop() 置位，play() 消费一次后复位并跳过那两行。
     * 不影响「play() 单独被调用」（如首次播放、resume）的路径——那时标志是 false，
     * 照旧执行 stop + 代次自增。
     */
    private var lastActionWasStop = false

    // ====== 缓存目录 ======
    private val ttsFolderPath: String by lazy {
        // 11-28：目录解析收敛到 TtsAudioCacheDir（唯一权威）——共享目录
        // Download/chajian/uyue-utts/audio-cache，与日志/synth-cache 同根、
        // 文件管理器可见；无「所有文件访问」权限时自动回落到旧 externalCacheDir/systemTTS。
        TtsAudioCacheDir.path()
    }

    // ====== 合成核心 ======
    /**
     * 合成专用服务级协程作用域（10-12 在途去重配套）。
     * 与调用方 job 解耦：某一方（翻页时的老 play 任务）被 cancel 时，
     * 已提交给引擎的那笔合成仍要跑完并落缓存，等在它上面的人也要拿到结果。
     * 生命周期与 service 同步，onDestroy 里取消。
     */
    private val synthScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            // 兜底：任何漏网的未捕获异常只记日志，不走默认 handler 崩应用
            AppLog.put("TTS合成作用域未捕获异常\n${e.localizedMessage}", e)
        }
    )
    /** 把 TTS onDone/onError 回调转成挂起函数的 CompletableDeferred */
    private val synthesisCompleters = ConcurrentHashMap<String, CompletableDeferred<File?>>()
    /**
     * 12-22：在途请求 → 它属于哪一章。
     * 用途只有一个：play() 判断「在途那笔是不是本次要播的这一段」时，必须能排除
     * 上一章 / 跨章备货的残留请求 —— 那种请求掐掉正是 textToSpeech.stop() 的本意
     *（否则引擎被它占着，新章首段要干等 2~8 秒）。缺这一条时，仅凭
     * utteranceId（`Legado<段号>`）不含章序，会把旧章的段 5 认成新章的段 5。
     */
    private val synthesisChapterOf = ConcurrentHashMap<String, Int>()

    /**
     * 12-23：从 utteranceId 里取段号（只给 [inFlightForNow] 判重入用）。
     *
     * 两套 id 形态都要认：
     *  · 本段直接合成 `Legado<seg>`，超时重试 `Legado<seg>_retry<n>`
     *  · 跨章预取 `PRELOAD_Legado_<ts>_<offset>_<seg>`，重试同样带 `_retry<n>`
     * 取不出来返回 -1。
     *
     * 为什么非加不可：088 的 inFlightForNow 只认 `Legado<seg>` 前缀，可 12-23 真机
     * 日志里被 play() 掐掉的在途笔恰恰是预取形态——`PRELOAD_Legado_1798014274610_1_52`
     * （16:24:50 play → 51.5 onError -3 → 53.8 同段重提，一轮 5s，段 52 连做三次），
     * 判据恒不成立 ⇒ 「在途正是本段就不掐」这条等于没生效。
     */
    private fun segmentOfUtteranceId(id: String): Int {
        val core = id.substringBefore("_retry")
        return core.substringAfterLast('_').toIntOrNull()
            ?: core.removePrefix(AppConst.APP_TAG).toIntOrNull()
            ?: -1
    }
    /**
     * 12-22（复核 rev-uyue-play 补）：在途请求 → 它属于哪本书。
     * 只有章序挡不住「换书」：两本书的章序都可能从 0 起，判据会把旧书那笔
     * 认成新书的同一段 ⇒ 不掐 ⇒ 新书首段排在它后面（2~8 秒，上限单笔 60 秒）。
     * 键用 bookUrl（换书时必变），取不到时落空串，空串之间不互相认。
     */
    private val synthesisBookOf = ConcurrentHashMap<String, String>()
    /**
     * 11-16 用户实报（06:20 卡死）：`Legado51` 提交返回 SUCCESS 后，
     * 引擎**既没有 onStart 也没有 onDone/onError**，播放链一直等到
     * `sysTtsSynthesizeTimeout`（默认 120 秒）才放弃，用户看到的就是「卡住不动」。
     *
     * 所以补一个「首回调看门狗」：提交后 [firstCallbackTimeoutMs] 内
     * 连 onStart 都没来，就判定引擎根本没接收这笔请求 → 立刻清实例走重试，
     * 不必陪它干等两分钟。
     *
     * 为什么盯 onStart 而不是 onDone：onStart 是「引擎已接手」的最早信号；
     * 长句合成本身可能超过看门狗时长，所以只在**没有任何回调**时才触发。
     */
    private val startedCallbacks = ConcurrentHashMap.newKeySet<String>()
    /** utteranceId -> 合成目标临时文件 */
    private val synthesisTargetFiles = ConcurrentHashMap<String, File>()
    /**
     * 在途合成（10-12 修「同一段文字被合成两次」）：key = 目标缓存文件绝对路径。
     *
     * 为什么必须加：`synthesizeText` 开头只查「缓存文件是否已存在且有效」，
     * **在途那一笔查不出来**——上一笔还没写盘（合成中/等待回调），新的调用就会
     * 判定「没缓存」再提交一次，同一段文字被送进引擎两遍、各合成一次。
     * 翻页/跳段时命中率最高：`seekToParagraphByProgress` 改完 `nowSpeak` 直接 `play()`，
     * 而 `play()` 的 `synthesisTask?.cancel()` 只能撤协程，撤不掉**已提交给 TTS 引擎**的请求，
     * 于是老任务在途的那一笔与新任务重头那一笔撞成两笔（真机日志：同文本间隔 74ms 两笔，
     * 两笔都成功、都没有 `_retry` 后缀 ⇒ 不是超时重试，是两次独立提交）。
     * 预加载走自己的 utteranceId 也会撞上同一段，按「缓存文件」而非 utteranceId 做键才能一起盖住。
     */
    private val inFlightSyntheses = ConcurrentHashMap<String, CompletableDeferred<File?>>()

    /**
     * 11-14 修「连点跳段时同一段被反复重提」（方案 A：取消后短期保留登记 + 冷却）。
     *
     * 现场（真机 01:08:34~50，用户连点下一段 16 次）：i17 被提交 6 次、取消 5 次。
     * 原因不是去重失效，而是**去重表被自己的 stop() 绕过**：
     *   play() → stop() → 在途那笔收到 -3 → 走取消分支 → inFlightSyntheses.remove()
     *   → 下一次 play() 进来查表为空 → 判「这段没在合」→ 又提交一遍 → 再被 stop 掐…
     * 于是每点一次就多一笔完整请求（UTTS 侧同一句「已取消」后重来）。
     *
     * 修法：取消时**不立即销账**，改为留一个冷却记录（cacheKey → 取消时刻）。
     * 之后同 key 的调用方先短路等待一小会儿、再看一眼缓存：
     *   · 上一笔其实已经合成完（只是没走到 renameTo 就被掐）→ 命中缓存/tmp 直接复用；
     *   · 仍在冷却窗口内 → 不重复提交，等窗口过去再定；
     *   · 冷却过期 → 正常重新提交（保证不会永久卡住）。
     * 判据只用「时间」，不猜内容，失败时最坏退化成现状（多等 ~200ms），不会更糟。
     */
    private val canceledAt = ConcurrentHashMap<String, Long>()
    /** 取消后的冷却窗口：短到用户感觉不到，长到足以覆盖连续点击的间隔 */
    private val canceledCooldownMs = 1200L
    /**
     * 12-23（用户令）：合成没成功时**立刻**补做的次数与间隔。
     *
     * 次数只给 2：UTTS 那边是串行队列，补太多次会跟新的播放请求抢队（越点越卡）。
     * 间隔 300ms 是留给「被掐那笔其实快写完了」的时间，比 [canceledCooldownMs] 短，
     * 因为这里补的是**同一笔自己**，不涉及别的调用方复查缓存。
     */
    private val immediateRetryLimit = 2
    private val immediateRetryDelayMs = 300L

    /**
     * 11-15 用户实况（原话）：「我基本上没有老老实实的听，我都是听着动着翻页呀、
     * 跳章呀，然后朗读上一段、下一段就这样一直不停的动」——即**连续操作是常态**，
     * 不是偶发。真机日志实锤（appLog-26-11-15_01-27，13 秒内 8 次跳转）：
     * 80 次提交只覆盖 59 个段，其中 `Legado59` 被提交 **7 次**，每次 SUCCESS
     * 后立刻 -3（被下一次 play() 的 stop() 掐掉），音频没落盘、下次还得重来。
     *
     * 机制：合成循环是 `for (i in nowSpeak until endIndex)`，从当前段一路往后合成
     * 到章末。每点一次跳转，这个循环就**从头重跑**，把后面几十段重新提交一遍；
     * 而每笔都要等引擎回调、每次都花钱。
     *
     * 修法（不动播放速度）：**当前段立即合成**（用户感到"点哪播哪"的关键），
     * 后面的段落等这么久没有新跳转才开始预合成。连续操作时每跳转只合成 1 段，
     * 停下来后才一次性补齐后续；不操作时行为与原来完全一致（多等 500ms，
     * 而那时用户正在听当前段，感知不到）。
     */
    private val forwardSynthQuietMs = 500L    /** 主合成协程 */
/** 主合成协程 */
    private var synthesisTask: Job? = null

    /**
     * 12-05（翻页收窄）：位置没变的 play() 不再掐在途合成。
     *
     * lastPlaySegIndex：上一次 play() 进来时的 nowSpeak；现在这次若位置没变 →
     * 大概率只是同一段的重入（翻页却没翻段），掐掉在途合成只会白烧一笔。
     * engineRebuildToken / lastPlayRebuildToken：引擎实例/通道被换掉的唯一信号源是
     * clearTTS() 与 initTts() 两处 ++。若 token 没变 ⇒ 通道大概率还活着，
     * 在途请求跑完就能落缓存。三个字段都 @Volatile，play() 与合成协程不同线程。
     */
    @Volatile
    private var lastPlaySegIndex: Int = -1
    @Volatile
    private var engineRebuildToken: Int = 0
    @Volatile
    private var lastPlayRebuildToken: Int = -1

    /** 12-05：显示章名的两格缓存（见 [displayTitleOfCurrentChapter]，避免每段重算替换规则） */
    private var logChapterRawCache: String = ""
    private var logChapterDisplayCache: String = ""
    /**
     * 12-05（用户令「缓存从当前朗读段一直不停到预加载章末尾」）：本章是否已备完。
     *
     * 跨章补货已**并入主合成协程**（[preloadSubsequentChapters]），不再有第二条链，
     * 于是「合成协程还活着」不再等于「本章还没备完」——`STATE_ENDED` 的自愈守卫
     * （队列播空但段未合成 ⇒ 重新拉起一轮）必须靠本标志区分，
     * 否则跨章补货期间会被误判成「有人在填本章」而不再自愈。
     */
    @Volatile
    private var chapterFillDone = true

    // ====== 缓冲段数（吸顶进度条「缓冲 N 段」的数据源，12-06 口径重定）======
    //
    // 这里先后有两代实现，都已被取代，别按它们排查：
    //  · 12-04「逐段扫缓存文件存在性」——要 400+ 次 FUSE stat，且依赖段表重算，
    //    而缓存键含 index，预下载与播放两套切分不同 ⇒ 键对不上 ⇒ 数字忽大忽小；
    //  · 12-05「500ms 结果缓存 + 缓存代次」——只是给上面那套打补丁，没动口径。
    //
    // 12-06 现行口径（用户令「日志行某一段成功了，减去当前正在朗读的段数」）：
    // **成功段记账 + 一次减法**，见 [countBufferedAhead]。
    /**
     * 12-06 口径重定（用户令「先按正常的、不停地往后备货来算」）：
     * **最近一次成功落盘的段** = 章序 + 章内段号。
     *
     * 单链顺序补货下，段是逐段往后提交、逐段成功的，成功段号单调推进、**不存在空洞**
     * ⇒「从当前播放段往后还能连着听多少」= 成功段号 − 当前段号，一次减法。
     * 不扫文件（旧实现最多 400+ 次 FUSE stat）、不重算段表（那才是漂移的根）。
     *
     * 并发完成（播放并发数 > 1）时取**更靠后者**，防止慢的那笔把账本拉回旧值。
     */
    private class SynthFrontMark(val bookUrl: String, val chapterIdx: Int, val segIdx: Int)

    @Volatile
    private var successFront: SynthFrontMark? = null

    /**
     * 12-09（点卡起读）：上次上报的段内笔号。字幕循环里做变化检测用——
     * 笔号没变就不写盘；段切换时 [ReadProgressFile.report] 随段号一起重写，
     * 这里只在**段内推进**时单独刷（见 startSubtitleSync 循环）。
     */
    @Volatile
    private var lastSubIndex: Int = 0

    /**
     * 章序 → 该章**真实段数**（不含章末占位段）。合成时顺手记下，
     * 跨章累加直接取，避免为了拿段数去重解析正文（`ContentProcessor` 正则，主线程杀手）。
     */
    private val chapterSegCount = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    /**
     * 从 [fromSeg] 之后起算，**往后连着还能听多少段**（本章 → 预加载范围内的后续章）。
     *
     * ===== 12-06 口径重定（用户令「先按正常的、不停地往后备货来算」）=====
     *
     * ## 旧实现错在哪
     * 逐段 `stat` 缓存文件（一章 100 段、跨 3 章 = 400+ 次 FUSE stat，还要重跑
     * `ContentProcessor` 正则），而且取的是「往后**所有**已备段数」——遇空洞继续扫。
     * 于是两个问题：
     *  ① 数字回答的是「缓存进度」而不是「还能连着听多久」；
     *  ② 每次重算都要用**当前段表**重新算缓存键，而缓存键含 index（见
     *     [TtsCacheFileName.sysTts]），预下载（`offset≥2` 退回正文重解析）与播放
     *     （`contentList`）两套切分不同 ⇒ 键对不上 ⇒ 数不到已落盘的音频
     *     ⇒ 数字忽大忽小。真机 1726 次请求里 262 次白合成就是这条链的后果。
     *
     * ## 新口径：成功段记账 + 一次减法
     * 单链顺序补货下，段逐段往后提交、逐段成功，成功段号单调推进、**不存在空洞**。
     * 所以「从当前播放段往后还能连着听多少」= 成功段号 − 当前段号。
     *
     * 只维护一个二元组 [successFront]（最近成功落盘的 章序 + 段号），由三处更新：
     * 合成落盘、命中缓存、静音占位（纯符号段不需要引擎，但实实在在占一个段位）。
     *
     * ## 四种情况一律重置（不兼容、不补偿）
     * 跳章回跳、换书、缓存被清、预下载章数调小 —— 记账过期就置空，数字从 0 重新涨。
     * 宁可显示 0，也不拿过期账本拍一个假数。
     *
     * 返回 -1 = 算不出（段表章号与当前章不一致、缺中间章段数、入参无效），
     * UTTS 侧对 -1 的处理是「不显示这个数字」。
     */
    /**
     * 12-09（点卡起读）：当前段内播到**第几笔**（0-based，段首笔=0）。
     *
     * 按播放毫秒位置对照旁挂表（SegMapFile.read）：
     *   subIndex = 最后一个 startMs <= positionMs 的笔。
     * 表缺失（旧缓存/UTTS 未升级）/只有一笔/段号无效 → 0，行为与改动前一致
     *（UTTS 拿 0 当「段首笔」，整段点亮与旧口径相同）。
     *
     * 结果不缓存：字幕循环 200ms 一跳、表最多几笔，线性扫的开销可忽略；
     * 缓存反而要在 seek/切段时失效，得不偿失。
     */
    /**
     * 12-09（复核建议 ⑨）：当前段**一共几笔**（旁挂表的笔数；算不出返回 -1）。
     *
     * 与 [currentSubIndex] 同一个键、同一份表（表有单槽缓存）。
     * UTTS 拿它取「最后一轮」的那几张卡：同一张卡被再点一次会产出第二轮卡，
     * 只按 `entryIdxList2[subIndex]` 取会点亮**旧轮**那张。
     */
    private fun currentPenCount(seg: Int): Int {
        return runCatching {
            if (seg < 0) return@runCatching -1
            if (contentListChapterIndex != (textChapter?.chapter?.index ?: -1)) return@runCatching -1
            val raw = getRawText(seg)
            if (raw.isBlank() || raw == " ") return@runCatching -1
            val cacheName = getCacheFileForText(raw, seg, chapterTitleOrRaw()).name
            io.legado.app.help.SegMapFile.read(cacheName).size.takeIf { it >= 2 } ?: -1
        }.getOrDefault(-1)
    }

    private fun currentSubIndex(seg: Int): Int {
        return runCatching {
            if (seg < 0) return@runCatching 0
            // ===== 12-09 复核修（键不同源）=====
            // 合成写入侧用的是 getRawText()：落点段在 paragraphStartPos>0 时会被**截断**
            // （见 getRawText 实现）。这里原用 contentList 全文算键，于是
            // 「点行起读 / 滚动定位起读」的那一段**永远查不到表**，静默退回段首——
            // 功能看起来「有时生效有时不生效」，正是这个差。
            //
            // 另一个洞：切章窗口里 contentList 可能还是旧章的段表，配新章段号算出的键
            // 是垃圾。countBufferedAhead 那边已有同样的守卫，这里补齐。
            if (contentListChapterIndex != (textChapter?.chapter?.index ?: -1)) {
                return@runCatching 0
            }
            val raw = getRawText(seg)
            if (raw.isBlank() || raw == " ") return@runCatching 0
            val cacheName = getCacheFileForText(raw, seg, chapterTitleOrRaw()).name
            val segs = io.legado.app.help.SegMapFile.read(cacheName)
            if (segs.size < 2) return@runCatching 0
            val posMs = exoPlayer.currentPosition.toInt()
            var sub = 0
            for (s in segs) {
                if (s.startMs <= posMs) sub = s.index else break
            }
            sub
        }.getOrDefault(0)
    }

    /** 缓存键用的章名：原始章名（与 getCacheFileForText 调用点同口径，见 synthesizeSingle 注释） */
    private fun chapterTitleOrRaw(): String =
        textChapter?.chapter?.title ?: textChapter?.title ?: ""

    // 12-07 复核清：原第二个形参 `chapterTitle` 函数体内**一次都没用到**（旧扫文件实现
    // 的遗留），删掉。缓存键含章名那套顾虑早已随口径重定消失。
    private fun countBufferedAhead(fromSeg: Int): Int {
        return runCatching {
            if (fromSeg < 0 || contentList.isEmpty()) return -1
            // 切章窗口保护：contentList 未必属于当前章，拿新章段号索引旧段表会全错位。
            if (contentListChapterIndex >= 0 &&
                contentListChapterIndex != ReadBook.durChapterIndex
            ) return -1
            val curIdx = if (contentListChapterIndex >= 0) contentListChapterIndex
            else ReadBook.durChapterIndex
            val mark = successFront ?: return 0
            // 换书：账本属于旧书，直接作废（章号换书后会重新从 1 数，不能比大小）。
            if (mark.bookUrl != (ReadBook.book?.bookUrl ?: "")) {
                clearFrontIfStill(mark)
                return 0
            }
            // 回跳：成功前沿在当前章之前 ⇒ 那章的段号不能拿来减，账本过期。
            if (mark.chapterIdx < curIdx) {
                clearFrontIfStill(mark)
                return 0
            }
            // 上界＝用户设的预下载章数；超出说明设置被调小或账本过期。
            val limit = AppConfig.audioPreDownloadNum.coerceAtLeast(0)
            if (mark.chapterIdx - curIdx > limit) {
                clearFrontIfStill(mark)
                return 0
            }
            // 本章最后一个真实段：contentList 末位是章末占位段（newReadAloud 里 add(" ")），
            // 不属于真实段数（卡片分母、段号范围都按真实段数算），故减掉。
            val lastRealIdx = if (contentList.isNotEmpty() && contentList.last().isBlank()) {
                contentList.size - 2
            } else {
                contentList.lastIndex
            }
            // 本章真实段数入账：本章推进成「中间章」时跨章累加要用。
            chapterSegCount[curIdx] = lastRealIdx + 1
            // 本章：fromSeg+1 到「成功段」为止（成功段还没到章末就以它为准）。
            val chapterEnd = if (mark.chapterIdx == curIdx) {
                minOf(mark.segIdx, lastRealIdx)
            } else {
                lastRealIdx
            }
            var n = (chapterEnd - fromSeg).coerceAtLeast(0)
            if (mark.chapterIdx > curIdx) {
                // 中间章整章：段数取合成时记的账，绝不重解析正文。
                // 缺账 = 算不出，宁可不显示也不拍假数。
                for (ch in curIdx + 1 until mark.chapterIdx) {
                    n += chapterSegCount[ch] ?: return -1
                }
                // 成功段所在章：第 0 段到第 mark.segIdx 段。
                n += mark.segIdx + 1
            }
            n.coerceAtLeast(0)
        }.getOrElse { -1 }
    }

    /**
     * 12-06：记一段「已备」——三个落点共用（合成落盘 / 命中缓存 / 静音占位）。
     *
     * 取**更靠后者**而不是盲目覆盖：播放并发数 > 1 时，第 11 段可能先于第 10 段完成，
     * 盲覆盖会让账本从 11 退回 10，缓冲数跟着掉一格（用户看到的就是「数字往回跳」）。
     *
     * [chapterIdx] 口径：播放路径 = `ReadBook.durChapterIndex`；
     * 跨章预下载路径 = 调用方显式传的 `synthChapterIdx`。
     */
    /**
     * 12-06 复核修：清账前先确认「当前账本还是我刚才判过期的那一份」。
     *
     * ## 为什么不能直接 `successFront = null`
     * [countBufferedAhead] 是**读函数**，却在里面清共享状态；它被三处并发调用
     * （段切换的 IO 线程、onDone 的 synthScope、主链）。直接置空会出现这个竞态：
     *   ① A 线程判「账本属于旧书/上一章」→ 准备清；
     *   ② B 线程刚为新书新章记下一笔账；
     *   ③ A 执行 `successFront = null` ⇒ **把 B 刚记的账清掉** ⇒ 缓冲数无谓归零。
     * 用引用比较（`===`）只在「仍是同一份过期账本」时清，就不会误伤新账。
     */
    private fun clearFrontIfStill(expected: SynthFrontMark) {
        synchronized(bufferedLedgerLock) {
            if (successFront === expected) successFront = null
        }
    }

    /**
     * 12-07 独立复核补：**磁盘缓存被整批删掉时必须清账本**，否则会出现
     * 「磁盘空了、吸顶还显示缓冲 30 段」——方向与本次要治的「偏小」相反，会直接误导排障。
     *
     * 与 [clearFrontIfStill] 的分工：那个是「判过期后清同一份账本」（读函数里顺手清，要引用比较防误伤）；
     * 这个是「已知整批缓存作废」的显式重置，无条件清——因为调用点本身就代表磁盘状态已变。
     * 加锁口径与 [countBufferedAhead] 的清账一致，避免把并发刚记下的新账一并抹掉。
     */
    private fun clearBufferedLedger(reason: String) {
        synchronized(bufferedLedgerLock) {
            successFront = null
            chapterSegCount.clear()
        }
        AppLog.put("缓冲账本: 已清空（$reason）")
    }

    private fun markSegmentPrepared(chapterIdx: Int, segIdx: Int) {
        if (chapterIdx < 0 || segIdx < 0) return
        // 书身份必须进账本：换书后章序可能重新从 1 数起，
        // 光比章号会把「旧书第 5 章」当成「新书的第 5 章」。
        val bookUrl = ReadBook.book?.bookUrl ?: ""
        // 12-06 复核修：「读-比较-写」必须原子。`@Volatile` 只保证可见性、**不保证复合原子**：
        // 两段几乎同时落盘时，后写的那笔可能拿着更旧的 `cur` 覆盖掉更靠后的值
        // ⇒ 账本倒退 1 段 ⇒ 正是「数字往回跳」那个症状。故整段加锁。
        synchronized(bufferedLedgerLock) {
            val cur = successFront
            if (cur == null || cur.bookUrl != bookUrl || chapterIdx > cur.chapterIdx ||
                (chapterIdx == cur.chapterIdx && segIdx > cur.segIdx)
            ) {
                successFront = SynthFrontMark(bookUrl, chapterIdx, segIdx)
            }
        }
        // ===== 12-06 修：刷新**必须**排在本笔记账之后 =====
        //
        // 用户症状：「缓冲段数总是有误差」（恒小 1，并发落两笔时小 2）、
        // 「换新书开头几段显示 0」。
        //
        // 旧实现把刷新放在 `onDone` 回调里，而那个回调是**先** `completer.complete()`
        // 唤醒等待方、**再** launch 刷新——记账（本节）却在等待方恢复后走完
        // `renameTo(cacheFile)` 才发生。于是在 IO 线程上出现稳定竞态：
        //   ① onDone: complete(targetFile) → 等待方被唤醒（尚未记账）
        //   ② onDone: launch{ countBufferedAhead() } → 很可能先跑完（O(1) 减法）
        //   ③ 等待方: renameTo → markSegmentPrepared()
        // ⇒ 每次刷新都用**上一笔**的账本算，显示值系统性落后一个成功段；
        // 新书开头账本本就在当前段附近，落后一段就等于**恒为 0**。
        //
        // 现在由记账处触发：落盘 → 记账 → 刷新，三步定序，算进去的必然是刚成功的这段。
        // 刷新内部仍是异步（只为一件事：写盘别压在主链/引擎回调线程上）。
        refreshBufferedAheadAsync()
    }

    /** 缓冲账本的互斥锁：`markSegmentPrepared` 的读-比较-写 与 [countBufferedAhead] 的清账共用。 */
    private val bufferedLedgerLock = Any()

    /**
     * 12-06 修：**记账之后**异步算一次缓冲段数并上报（原来放在 onDone 里，见下）。
     *
     * ## 为什么还留异步
     * 口径重定后 [countBufferedAhead] 已是 **O(1) 减法**（成功段账本，不扫文件、不重算段表），
     * 12-04 时代「400+ 次 FUSE stat、单次 0.5~2 秒主线程停顿、极端 ANR」的顾虑已不存在。
     * 保留异步只为一件正事：结果要经 [ReadProgressFile.reportBufferedAhead] **写盘**，
     * 写盘不该压在主链/引擎回调线程上。
     *
     * ## 什么时候调（12-06 修后）
     * 只有一处： [markSegmentPrepared] 记账之后。**不要**再放回 `onDone` 回调——
     * 那里跑在记账之前，会稳定落后一个成功段（见该函数注释）。
     * 播放段切换时由 `report()` 同笔写盘，不再走这里。
     *
     * ## ⚠️ 误差有两个来源，方向相反（12-06 收尾自检修正）
     *
     * 用户报的是「**偏小** 1~3 段」。先把两种效应分开，别再把它们混成一句：
     *
     * **A. 账本落后 ⇒ 偏小**（用户报的就是这个，主因）
     *    某段已经成功落盘、但账本还没记上，`countBufferedAhead` 算出来的就是旧账本
     *    ⇒ 显示值 < 「最后成功段 − 当前段」。落后几段就少几段。
     *
     * **B. 算数点落后 ⇒ 偏大**（反方向）
     *    本函数算数用**取 `nowSpeak` 那一刻**的播放位置，写盘却只写 `bufferedAheadSegs`、
     *    不动 `segIndex`。等它落盘，`segIndex` 已是新值 ⇒ 读方拿「新段号 + 按旧段号算的差值」
     *    画，差值是相对旧位置的，套到新位置上是**多算了**，不是少算。
     *
     * 旧代码里 A、B 同时存在、互相抵消；用户看到的净偏小 1~3 ⇒ **A 才是主因**。
     * 本轮修的是两条都治：A 靠「刷新排在记账之后 + 补齐漏记账点」，
     * B 靠「`bufferedAheadAtSeg` 段差换算」。
     *
     * **不是并发造成的**（12-06 用户纠正后核实）：播放并发只发生在**同一段内**
     * （一段被旁白/对话拆成两笔，段号相同、相隔几毫秒），段号本身是逐段单调推进的。
     *
     * **修法**：落盘时把「算这个数时的段号」一起写进去（`bufferedAheadAtSeg`），
     * 读方按段差精确换算 `余量 = n − (当前段 − 算数段)`，推进几段就扣几段。
     * 见 [ReadProgressFile.reportBufferedAhead]。
     *
     * ## 去重（12-07 复核修正：原注释「cancel 上一笔即可」是错的）
     *
     * 旧注释说「cancel 上一笔，中途被 cancel 的那笔不会写盘」。**这后半句不成立**：
     * 协程体里**没有任何挂起点**（`countBufferedAhead` 与 `reportBufferedAhead` 都是阻塞调用），
     * `cancel()` 只能拦住「还没被调度执行」的那笔，**一旦开始跑就会一路跑完并写盘**。
     * 于是并发落盘时（播放并发 3 路，几毫秒内连进 3 笔）会出现：
     *   A 先读到账本 L、B 后读到 L+1；若 A 的写盘排在 B 之后 ⇒ 文件被写回 n(L)
     *   ⇒ 显示比真值小 1~2 段，**直到下一次段切换才自愈** —— 正是用户报的「总有误差」。
     *
     * 修法：每笔带一个**单调递增的序号**，写盘前比对文件里已落的序号，
     * 旧序号不覆盖新序号。序号判定在 `ReadProgressFile` 内与写盘同锁完成，天然原子。
     */
    private fun refreshBufferedAheadAsync() {
        // AtomicInteger 不能用 ++：先自增再取值，保证序号单调唯一
        val seq = bufferedRefreshSeq.incrementAndGet()
        bufferedRefreshJob?.cancel()
        bufferedRefreshJob = lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val fromSeg = nowSpeak
                val n = countBufferedAhead(fromSeg)
                if (n < 0) return@runCatching
                // 12-04 复核备注：cancel 是 best-effort——正在跑的 countBufferedAhead 是
                // 阻塞式（旧实现 File.exists 链），取消信号中途不会打断它，算完仍会走到这里。
                // stopSubtitleSync 里 cancel 之后 ReadProgressFile.clear() 已把 playing 置 false
                // （12-15 起保留其余字段），若这笔恰好在清空后才 reportBufferedAhead，
                // 它只会改缓冲字段、**不会**把 playing 写回 true，所以不会让「正在朗读」复活。
                // 自查一次 isActive 挡掉绝大多数无谓写盘。
                if (!isActive) return@runCatching
                // 12-06：把「算这个 n 时的段号」一起落盘，读方据此校验是否过期。
                // 12-07：seq 用来挡「旧序号覆盖新值」（见上方注释）。
                io.legado.app.help.ReadProgressFile.reportBufferedAhead(n, fromSeg, seq)
                // 【12-06 诊断，验完可删】核对口径用：写进 appLog 的
                // `缓冲刷新 n=.. nowSpeak=..` 应与同一时刻日志页「最后成功卡号 − 播放卡号」相等。
                AppLog.putDebug("缓冲刷新 n=$n nowSpeak=$fromSeg seq=$seq")
            }
        }
    }

    /** 缓冲刷新序号：挡「旧序号覆盖新值」，见 [refreshBufferedAheadAsync] 的「去重」段。 */
    private val bufferedRefreshSeq = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 12-04 补回：构建某一章的朗读段列表（预下载与缓冲计数共用同一口径）。
     *
     * 抽出来的原因：段表口径分叉会让缓存键 index 对不上，预加载白合成、
     * 缓冲数也会数不准。这里保证两边走**同一个函数、同一套过滤**。
     * [offset] 是相对当前章的前跳章数（1=下一章），用于 ReadBook.textChapter 取已排版章节。
     */
    private fun buildPreloadSegments(
        book: io.legado.app.data.entities.Book,
        chapter: io.legado.app.data.entities.BookChapter,
        segmentTitle: String,
        offset: Int,
    ): List<String>? {
        val textChapter = ReadBook.textChapter(offset)
        if (textChapter != null && textChapter.pages.isNotEmpty()) {
            return textChapter.getNeedReadAloud(0, false, 0)
                .split("\n")
                .filter { it.isNotEmpty() }
        }
        val rawContent = BookHelp.getContent(book, chapter) ?: return null
        val contentProcessor = ContentProcessor.get(book)
        val bookContent = contentProcessor.getContent(
            book = book,
            chapter = chapter,
            content = rawContent,
            includeTitle = true,
            useReplace = AppConfig.replaceEnableDefault && book.getUseReplaceRule(),
            chineseConvert = AppConfig.chineseConverterType != 0,
            fixQuote = book.getFixQuote(),
            reSegment = book.getReSegment()
        )
        return bookContent.toString()
            .replace(Regex("[袮꧁]"), " ")
            .split("\n")
            .filter { it.isNotEmpty() }
    }

    // ====== 字幕同步 ======
    private var subtitleSyncJob: Job? = null
    /** 12-04 复核补：缓冲段数的异步刷新任务（见 refreshBufferedAheadAsync 的注释）。 */
    private var bufferedRefreshJob: Job? = null
    /** 音效规则计算任务。与字幕同步循环解耦，避免长段落计算阻塞字幕显示 */
    private var effectCalcJob: Job? = null
    private var currentSubtitles: List<String> = emptyList()
    private var currentSubtitleCharRanges: List<Pair<Int, Int>> = emptyList()

    // ====== 静音超时检测 ======
    private var silentPlayCheckJob: Job? = null

    // ====== 生命周期 ======

    override fun onCreate() {
        super.onCreate()
        exoPlayer.addListener(this)
        BgmManager.init(this)
        // loadBgmFiles 移到 play() / playByIndex() 的协程中后台执行，
        // 避免 onCreate 主线程同步遍历文件阻塞朗读启动
        initTts()
        // ⚠️ 这里**不能**调 upSpeechRate()：它末行无条件 play()。
        // onCreate 期 TextToSpeech 尚未初始化完成，那次 play() 只会置 pendingPlay 等
        // onInit 回调补播；而 onStartCommand(play) → newReadAloud() 随后还会再 play() 一次。
        // 两次都从 nowSpeak=0 起跑，play() 开头的 synthesisTask?.cancel() 只能撤协程、
        // 撤不掉已提交给 TTS 引擎的合成请求 ⇒ 第 0 段（章首）被合成两遍。
        // 真机日志实证：同一 utteranceId:Legado0 连续两轮 onStart/onDone（无 _retry 后缀
        // ⇒ 非重试，是两次独立提交），且「TtsEngineActivator 尝试激活」连打两次
        // （该调用在 play() 内仅一处）。仅新起服务时命中（服务已在跑则 onCreate 不再执行）。
        // 语速改到 onInit 里应用（见下），播放一律交给 onStartCommand 链路。
        observeEvent<Int>(EventBus.READ_ALOUD_SEEK_PARAGRAPH) { progress ->
            seekToParagraphByProgress(progress)
        }
    }

    /** 只把当前语速应用到 TTS 引擎，不触发 [play]（须在引擎初始化完成后调用） */
    private fun applySpeechRateToEngine() {
        if (!AppConfig.ttsFlowSys) {
            val rate = (AppConfig.ttsSpeechRate + 5) / 10f
            textToSpeech?.setSpeechRate(rate)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        exoPlayer.release()
        clearTTS()
        BgmManager.release()
        synthesisTask?.cancel()
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        // 合成专用作用域：与 service 同生命周期（10-12 在途去重配套）
        synthScope.cancel()
        stopSubtitleSync()
        // 停止朗读后在后台清理过期音频缓存：进程级协程，界面/服务销毁都不受影响；
        // 单次删除有数量与时间上限，不会和朗读 / AI 章节分析抢磁盘
        Coroutine.async { removeCacheFile() }
    }

    // ====== TTS 初始化 ======

    @Synchronized
    private fun initTts() {
        // 12-05：引擎实例/通道即将重建，翻页收窄的「通道还活着」判据必须失效。
        engineRebuildToken++
        ttsInitFinish = false
        val ttsEngineStr = ReadAloud.ttsEngine
        val engine = when {
            ttsEngineStr.isNullOrBlank() -> null
            ttsEngineStr.startsWith("{") -> {
                GSON.fromJsonObject<SelectItem<String>>(ttsEngineStr).getOrNull()?.value
            }
            else -> ttsEngineStr
        }
        val finalEngine = engine?.takeIf { it.isNotBlank() } ?: AppConfig.sysTtsPackageName
        LogUtils.d(TAG, "initTts engine:$engine finalEngine:$finalEngine")
        textToSpeech = if (finalEngine.isNullOrBlank()) {
            TextToSpeech(this, this)
        } else {
            AppConfig.sysTtsPackageName = finalEngine
            TextToSpeech(this, this, finalEngine)
        }
    }

    @Synchronized
    fun clearTTS() {
        // 12-05：引擎实例/通道即将关闭，翻页收窄的「通道还活着」判据必须失效。
        engineRebuildToken++
        textToSpeech?.runCatching {
            stop()
            shutdown()
        }
        textToSpeech = null
        ttsInitFinish = false
        pendingPlay = false
        // 11-18 用户报障修复（15:09 实锤卡 96 秒）：清实例时**顺手了结所有在途请求**。
        //
        // 为什么必须做：系统 TTS 引擎一旦 shutdown，已提交的那几笔就**再也不会回调**
        //（onStart/onDone/onError 全无）。以前只把实例置空，于是每一笔只能各自等满
        // 「首回调看门狗」（默认 96 秒 = 总超时 80%）：
        //   15:08:00 提交 Legado54 → 15:08:02 用户点播放、跳过该段 → 请求悬挂
        //   15:09:36 提交 Legado75（正常段）
        //   15:09:36 Legado54 看门狗到点 → clearTTS() → 把刚提交 750ms 的 Legado75 一起作废
        //   15:11:12 Legado75 也等满 96 秒 → 重试 0.8 秒成功
        // 用户听到的就是中间那 98 秒空白（UTTS 侧一行日志都没有：请求根本没到）。
        //
        // 现在：清实例的同时把这些请求全部 complete(null) ⇒ 立刻走「失败→重试」，
        // 由重建后的引擎重新合成，不再白等看门狗。
        // 安全性：clearTTS 的每个调用点都意味着「这个引擎实例不要了」，在途请求本就收不到
        // 回调，主动了结只是让失败路径提前，不会误杀仍然有效的请求。
        val pending = synthesisCompleters.values.toList()
        synthesisCompleters.clear()
        synthesisChapterOf.clear()
        synthesisBookOf.clear()
        synthesisTargetFiles.clear()
        pending.forEach { d -> runCatching { d.complete(null) } }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            textToSpeech?.let {
                it.setOnUtteranceProgressListener(ttsUtteranceListener)
                if (AppConfig.sysTtsPackageName.isNullOrBlank()) {
                    val actualEngine = it.defaultEngine
                    if (!actualEngine.isNullOrBlank()) {
                        AppConfig.sysTtsPackageName = actualEngine
                        LogUtils.d(TAG, "系统TTS引擎包名已保存: $actualEngine")
                    }
                }
                val voiceName = it.voice?.name
                if (!voiceName.isNullOrBlank()) {
                    AppConfig.sysTtsVoiceName = voiceName
                    LogUtils.d(TAG, "系统TTS voice 已保存: $voiceName")
                }
                ttsInitFinish = true
                // 引擎就绪后再应用语速（原在 onCreate 经 upSpeechRate 应用，但那里的
                // play() 副作用会导致章首重复合成，故语速挪到这里，只设语速不起播）
                applySpeechRateToEngine()
                if (pendingPlay) {
                    pendingPlay = false
                    play()
                }
            }
        } else {
            toastOnUi(R.string.tts_init_failed)
        }
    }

    // ====== 合成回调监听 ======

    private val ttsUtteranceListener = object : UtteranceProgressListener() {
        override fun onStart(s: String?) {
            LogUtils.d(TAG, "onStart synthesis utteranceId:$s")
            // 11-16：首回调看门狗用（见 startedCallbacks 注释）
            s?.let { startedCallbacks.add(it) }
        }

        override fun onDone(s: String?) {
            LogUtils.d(TAG, "onDone synthesis utteranceId:$s")
            // 【诊断日志】回调到达（10-12 加，只记录不改逻辑）
            AppLog.putDebug("TTS回调 onDone id=$s")
            s ?: return
            startedCallbacks.remove(s)
            synthesisChapterOf.remove(s)
            val targetFile = synthesisTargetFiles.remove(s)
            val completer = synthesisCompleters.remove(s)
            if (completer != null) {
                if (targetFile != null && targetFile.exists() && targetFile.length() > 0) {
                    completer.complete(targetFile)
                } else {
                    completer.complete(null)
                }
            }
            // ===== 12-06 修：这里**不再**刷新缓冲段数（竞态根因）=====
            //
            // ## 用户症状
            // 「吸顶区缓冲段数总是有误差」——实测总是比「最后成功卡号 − 正在播放卡号」
            // 小 1（并发落两笔时小 2）；换新书开头几段因此恒为 0。
            //
            // ## 根因：刷新跑在记账**之前**
            // 旧代码在本回调里先 `completer.complete(targetFile)` 唤醒等待方，紧接着
            // `synthScope.launch{ countBufferedAhead(...); reportBufferedAhead(n) }`。
            // 但**账本不是在这里记的**：`markSegmentPrepared()` 在等待方协程恢复后、
            // 走完 `renameTo(cacheFile)` 才执行。两条都在 IO 线程上抢跑，刷新那笔往往
            // 先跑（它只做 O(1) 减法，对方要 rename + 校验文件）⇒ 每次刷新都用**上一笔**
            // 的账本算 ⇒ 显示值系统性落后一个成功段，且这个值会一直撑到下一次段切换。
            //
            // ## 修法
            // 刷新改由 [markSegmentPrepared] 在**记账之后**触发（见该函数尾部），
            // 保证「已落盘的段」一定先进入账本、再被算进缓冲数。本回调只管交付结果。
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            LogUtils.d(TAG, "onError utteranceId:$utteranceId errorCode:$errorCode")
            // 【诊断日志】回调到达（10-12 加，只记录不改逻辑）
            AppLog.putDebug("TTS回调 onError id=$utteranceId code=$errorCode")
            // 11-13 巡检实锤：framework 会先回调新签名 onError(utteranceId, errorCode)
            // 再回调旧签名 onError(s)（同一事件两次），日志每条 -3 出现两行。
            // 这里登记已处理 id，旧重载据此幂等跳过（completer 只 complete 一次）。
            if (utteranceId != null) {
                handledErrorCallbacks.add(utteranceId)
                startedCallbacks.remove(utteranceId)
            }
            val target = synthesisTargetFiles.remove(utteranceId)
            synthesisChapterOf.remove(utteranceId)
            synthesisBookOf.remove(utteranceId)
            val completer = synthesisCompleters.remove(utteranceId)
            // 12-23：**-3 不等于「没合成出来」。** 真机 16:56:48.405 引擎已经把这一段
            // 写成 40653 字节音频，3.4 秒后播放端自己发 stop() 才补来一条 -3
            //（UTTS 侧是「破窗」：新请求一到就给上一笔回 error(-3)+done，见
            //  SystemTtsService.kt:741）。旧写法一律 complete(null) ⇒ 成品被当失败扔掉
            // → 重提 → 再被掐 → 日志页那张卡永远停在「请求中」，用户反复点播放键、
            // 清空音频、换章都救不回来（只有重启让这条链从头走一遍才成功）。
            //
            // 现在：临时文件已经是能播的音频就直接当成功交付，调用方会走「落缓存」分支，
            // 那一段立刻从「请求中」变成已备；真的没写出音频时才按失败重提。
            val salvaged = target?.takeIf { isSalvageableAudio(it) }
            if (salvaged != null) {
                AppLog.putDebug("TTS回调 onError 但音频已落盘，按成功收: $utteranceId")
                completer?.complete(salvaged)
            } else {
                completer?.complete(null)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(s: String?) {
            LogUtils.d(TAG, "onError utteranceId:$s")
            // 新签名已处理过同一事件则跳过（防双 complete/双日志，见上方注释）
            if (s != null && s in handledErrorCallbacks) {
                handledErrorCallbacks.remove(s)
                return
            }
            startedCallbacks.remove(s)
            val target = synthesisTargetFiles.remove(s)
            synthesisChapterOf.remove(s)
            synthesisBookOf.remove(s)
            synthesisChapterOf.remove(s)
            val completer = synthesisCompleters.remove(s)
            // 12-23：与上面新签名同一口径——音频已落盘就按成功收（见那段注释）。
            val salvaged = target?.takeIf { isSalvageableAudio(it) }
            if (salvaged != null) {
                AppLog.putDebug("TTS回调 onError(旧签名) 但音频已落盘，按成功收: $s")
                completer?.complete(salvaged)
            } else {
                completer?.complete(null)
            }
        }
    }

    // ====== 核心合成方法 ======

    /**
     * 12-23（用户令）：「没成功就立马重试合成。不要朗读到了用缓存时才说哎呀原来没成功
     * 然后现场合成。」
     *
     * 于是 [synthesizeText] 在持有者内部给失败/被掐的那笔**立刻补做 1~2 次**（间隔 300ms），
     * 而不是把活留给「播放真的走到这一段」时的下一轮 `play()`。本函数回答的唯一问题是：
     * **这笔活现在还值不值得重做**——不值得就宁可放弃，否则只是白烧引擎、
     * 还会跟新的播放请求抢 UTTS 那条串行队列（越点越卡）。
     *
     * 三条判据（都要满足）：
     *   ① 服务还活着（`isRun`）：`onDestroy` 才置 false；
     *   ② 用户没停播、也没暂停（`!pause`）：`pause` 在 `pauseReadAloud()`/`onDestroy` 置 true，
     *      在 `play()`/恢复时置 false。**暂停就不再补做**——用户可能已经走开，
     *      补做只是白烧引擎（12-17「暂停时备货照跑」说的是跨章预取，不是把失败段重做）；
     *   ③ 刚刚那次 stop 之后还没有新的 play() 接手（`!lastActionWasStop`）：
     *      用户点停止/上一段/下一段时 `playStop()` 会先置它 true 再 `stop()`，
     *      这个窗口里补做是最没意义的（正是「我停了你还补」）；
     *   ④ 还是同一本书；
     *   ⑤ 章没被离开：当前章要求段号没被播放位置越过（`index >= nowSpeak`），
     *      跨章备货要求目标章仍在预下载窗口 [cur+1, cur+audioPreDownloadNum] 内。
     *      换章窗口里 nowSpeak 还是旧章的段号，此时按段表是否已跟上判：
     *      段表未跟上（isContentListStale）就不拿旧 nowSpeak 比新章段号，放行补做
     *      （12-26 第89章第5段真机：旧章 nowSpeak=74 判 5>=74 为假，被掐那笔
     *      直接放弃，拖到播放走到该段才现场合成，空窗 35 秒）。
     *
     * ⚠️ 判据里**不要**用 `landedPlaySeq`／`isContentListStale` 做「已离开」的否决：
     * 前者同章重播也会换号；后者切章窗口内恒为 true，只用来识别「nowSpeak 不可用」。
     */
    private fun stillWorthSynthesizing(index: Int, chapterIdx: Int?, bookUrl: String): Boolean {
        if (!isRun) return false
        if (pause) return false
        // 用户刚点过停止/跳段、新的 play() 还没接手：这段活归下一个播放会话，别在这儿补
        if (lastActionWasStop) return false
        if ((ReadBook.book?.bookUrl ?: "") != bookUrl) return false
        val cur = ReadBook.durChapterIndex
        // 调用方没报章序（历史调用点）时按当前章算——保守：宁可不重试，也不跨章乱补
        val ch = chapterIdx ?: cur
        if (ch != cur) {
            val limit = AppConfig.audioPreDownloadNum.coerceAtLeast(0)
            return ch in (cur + 1)..(cur + limit)
        }
        // 换章窗口内段表还是旧章，nowSpeak 也是旧章段号：拿它比新章 index 会恒假
        // ⇒ 被换章 stop 掐掉的那笔被当成「已播放过」直接放弃。此时段表未跟上就
        // 放行补做（仍受 immediateRetryLimit 限制），不把活留到播放该段时现场合成。
        if (isContentListStale()) return true
        return index < 0 || index >= nowSpeak
    }

    /**
     * 合成入口（10-12 加「在途去重」）：同一段文字若已有一笔在合成，本次**不再提交第二笔**，
     * 直接等那一笔的结果——主播放、跨章预加载、翻页重发三条路都走这里，天然共用。
     *
     * 去重键 = 目标缓存文件绝对路径，与 `doSynthesizeText` 内部的缓存键完全同源，
     * 只按「段落文本 + 下标 + 章节标题」判同一段，不受 utteranceId（各调用方自己生成）影响。
     */
    private suspend fun synthesizeText(
        text: String,
        utteranceId: String,
        index: Int = -1,
        chapterTitle: String = "",
        rawText: String = text,
        // 11-14 合成前沿上报用：该笔所属章的 index 与总段数。null=调用方没报，
        // 上报时退回 ReadBook.durChapterIndex/contentList.size（主播放路径恒正确；
        // 跨章预加载路径必须显式传自己的章序与段数，否则前沿章/段全是播放章的值）。
        synthChapterIdx: Int? = null,
        synthTotalSegs: Int? = null,
        // 12-05：日志归属用的**显示章名**；默认同 chapterTitle（跨章备货链传的本就是显示章名）。
        // 缓存键仍用 chapterTitle，与它无关。见 doSynthesizeText 的同名参数注释。
        logChapterTitle: String = chapterTitle,
    ): File? {
        val cacheFile = getCacheFileForText(rawText, index, chapterTitle)
        // 12-23：立刻重试前的「还是不是同一本书」判据快照（见 stillWorthSynthesizing）
        val bookUrlAtEntry = ReadBook.book?.bookUrl ?: ""
        if (cacheFile.exists() && cacheFile.length() > 0 && isUsableCacheFile(cacheFile)) {
            // B 方案 + 判定以文字为准（11-16 用户定稿）：**段里有文字**（汉字/英文字母/
            // 数字等可读内容，即 isNotReadAloud 为 false）时，静音/超短音频才可能是
            // 「合成失败」留下的垃圾缓存——空文件/半截/全零静音，每次命中都播静音。
            // 此时深检（复用 AudioCacheValidator：阈值=「超短音频判定阈值」设置，0=关闭），
            // 判坏删除，落到下面重新合成。
            // 纯标点段读出来就是静音，是合法产物，**永不判坏**——文字为准，不看文件。
            // （AudioCacheValidator 里另有 844B 静音占位豁免：那是给看不到文字的
            // HTTP 侧兜底用的；本入口拿得到 text，文字判据更硬，两处口径见各自注释。）
            // 深检只在命中瞬间做：合成新音频的验收仍是宽松口径，不会循环打回。
            if (!AppPattern.isNotReadAloud(text) &&
                AudioCacheValidator.isBadCache(cacheFile)
            ) {
                AppLog.put("TTS缓存无效（有文字但空/超短/全静音），删除重新合成: ${cacheFile.name}")
                cacheFile.delete()
            } else {
                // 12-06 复核修：**这里必须记账**——`synthesizeText` 是全部合成请求的统一入口
                // （播放路径 synthesizeSingle → 这里；跨章预下载 → 这里），命中就在此 return，
                // 根本进不到 doSynthesizeText。漏了这一处，「播放命中缓存」这条最常见路径
                // 完全不记账 ⇒「重启后靠命中建账本」不成立、数字长期偏小。
                markSegmentPrepared(synthChapterIdx ?: ReadBook.durChapterIndex, index)
                return cacheFile
            }
        }
        val cacheKey = cacheFile.absolutePath

        // ① 已有在途登记：本次不提交第二笔，只等那一笔的结果。
        // 用 NonCancellable 包住**等待**（只包等待，不包合成）：翻页时老任务被 cancel
        // 不该把「这一笔的结果」丢掉；而真正的合成仍归提交它的那个调用方管，可被 cancel。
        inFlightSyntheses[cacheKey]?.let { pending ->
            return withContext(NonCancellable) { pending.await() }
        }

        // ①-b 11-14（方案 A）：刚被取消过的那一笔不立刻重提。
        // 连点跳段时上一笔往往**已经合成完**、只差交付就被 stop() 掐掉，若直接重提
        // 等于把成品扔掉再花 2~3 秒重来（真机：i17 一次连点被提交 6 次）。
        // 这里先等一小会儿（给上一笔留出落盘时间），再复查缓存：
        //   · 命中 → 直接复用，省掉整次请求；
        //   · 没命中 → 清掉记录、正常走下面的提交（不能无限等，否则真失败就卡死）。
        // 只用时间判据，不赌内容；最坏情况退化成现状（多等最多 0.6 秒），不会更糟。
        canceledAt[cacheKey]?.let { at ->
            val waited = System.currentTimeMillis() - at
            if (waited < canceledCooldownMs) {
                delay((canceledCooldownMs - waited).coerceAtMost(canceledCooldownMs / 2))
                val recheck = getCacheFileForText(rawText, index, chapterTitle)
                if (recheck.exists() && recheck.length() > 0 && isUsableCacheFile(recheck)) {
                    AppLog.putDebug("TTS冷却期内缓存已就绪，直接复用: ${recheck.name}")
                    canceledAt.remove(cacheKey)
                    // 12-06 复核补：**这是第五处「拿到已备文件」的返回点，原漏记账**。
                    // 连续点跳段时最常见的就是这条路径（上一笔已合成完、只差交付就被
                    // stop() 掐掉，冷却窗口内复查直接复用）——漏了它，跳段后重读的段
                    // 不涨账本，缓冲数会连着少 2~3 段，正是用户报的「n 减二、n 减三」。
                    markSegmentPrepared(synthChapterIdx ?: ReadBook.durChapterIndex, index)
                    return recheck
                }
                // 缓存仍没出来（或窗口已过）→ 放行，交给下面的正常提交
                canceledAt.remove(cacheKey)
            } else {
                canceledAt.remove(cacheKey)
            }
        }
        // ② 自己成为这一笔的持有者
        val mine = CompletableDeferred<File?>()
        val winner = inFlightSyntheses.putIfAbsent(cacheKey, mine)
        if (winner != null) {
            // 输给并发调用（与 ① 之间只隔一瞬）：改为等对方那笔
            return withContext(NonCancellable) { winner.await() }
        }
        // 【诊断日志】真正提交引擎的一笔（10-12 加，只记录不改逻辑）
        AppLog.putDebug("TTS提交引擎 index=$index id=$utteranceId text=${text.take(20)}")
        // 11-14：合成前沿上报（UTTS 进度行「多合几段/正在合第几段」的数据源）。
        // 每提交一笔就刷新前沿；幂等由 ReadProgressFile 内部处理。失败静默。
        io.legado.app.help.ReadProgressFile.reportSynthFront(
            synthChapterIdx ?: ReadBook.durChapterIndex,
            index,
            chapterTitle,
            // 12-05：分母同 Bundle 口径（真实段数，不含末尾章末占位段）。
            synthTotalSegs ?: (contentList.size - 1).coerceAtLeast(0),
        )
        // 登记后跑的**局部协程**：用服务级 scope（不挂在任何调用方的 job 下），
        // 这样某一方被 cancel 不会掐断这一笔——否则 mine 永不 complete，等它的人会永久挂住。
        // 外层 NonCancellable 只为「把子协程启起来」：调用方在 launch 这一瞬被取消，
        // 也要保证这笔合成有归属、mine 一定被 complete。服务销毁时在 onDestroy 取消它。
        val job = withContext(NonCancellable) {
            synthScope.launch {
                // 必须**无条件** complete：doSynthesizeText 若抛异常（而非返回 null），
                // 一旦跳过 complete，持有者与所有等待方就会永久挂在 mine.await() 上；
                // 且裸 SupervisorJob 子协程的未捕获异常会走默认 handler 直接崩应用。
                //
                // 11-13 关键修正：`runCatching` 会把 CancellationException 一并吞成 null，
                // 调用方拿到 null 就判「合成失败」并写静音占位——于是「用户点停止 /
                // 翻页 / 切章」这类正常的主动取消，会把在途那几段永久静音
                // （真机日志：stop → onDestroy → 「TTS合成异常 Job was cancelled」→ 静音占位）。
                // 取消必须原样抛出，让调用方走取消分支而不是失败分支。
                //
                // 12-04 复核补：**收尾放进 finally**，不能只靠 catch(Exception)。
                // 原来三行清理（remove inFlight / remove canceledAt / complete mine）
                // 写在 try/catch 之后，而 `catch (e: Exception)` 接不住 Error
                // （OOM、StackOverflow 在长文本正则/大字节数组上并非不可能）——
                // 一旦抛 Error，这三行全跳过：
                //   ① `inFlightSyntheses` 残留 ⇒ 该段被永久排除在预下载之外，缓存永不生成；
                //   ② `mine` 永不 complete ⇒ 所有 `mine.await()` 的持有者永久挂住。
                // 两条都比「这一笔合成失败」严重得多。finally 无条件收尾。
                var result: File? = null
                // 取消标记：取消路径要**留着** canceledAt 做 1.2s 冷却（11-14 方案 A），
                // 其它路径才清。finally 无条件删会把冷却立刻抹掉 ⇒ 回到「掐掉→重提→再掐」空转。
                var isCancelled = false
                // 12-23（用户令）：这一笔已经「立刻补做」过几次（见下方循环与 stillWorthSynthesizing）
                var quickRetried = 0
                // 12-27：提交这一笔时的中断代次，用来分辨「这次失败是不是 play() 主动掐的」
                val genAtSubmit = abortGeneration
                try {
                    // ===== 12-23（用户令）：没成功就**立刻**重试，别等到播放该段才现场合成 =====
                    //
                    // 用户原话：「成功就是真的成功，没成功就立马重试合成。不要朗读到了用
                    // 缓存时才说哎呀原来没成功然后现场合成。」
                    //
                    // 旧行为（真机 20:41:30.288 第 73/81 段）：在途合成被切换/停播掐掉 →
                    // 收到 -3 → 直接丢弃 → 用户播放真走到这一段时才重提，听感就是
                    // 「读到这里卡一下、现合一段」。现在失败（含被掐）当场补做
                    // [immediateRetryLimit] 次，只在这一段/这一章仍值得做时才补
                    //（判据见 [stillWorthSynthesizing]，用户已经翻走就不硬做）。
                    //
                    // 12-27 收窄：被 play() 主动掐掉的**跨章预取**（PRELOAD_）不再补做，
                    // 见下方 abortedPreload 注释；主播放链的段仍照旧当场补做。
                    //
                    // ⚠️ 重试**必须在持有者内部**跑：期间 inFlightSyntheses 一直挂着同一个
                    // mine、也不写 canceledAt，现有去重表/等待方/缓存键口径全部不变。
                    while (true) {
                        // 这笔是不是「被掐」结束的（play() 重置 / 客户端撤单）：只有它才在
                        // 重试无果后走取消收尾（留冷却窗），普通失败仍是 finally 里的 null。
                        var cancelledByReset: CancellationException? = null
                        result = try {
                            doSynthesizeText(
                                text, utteranceId, index, chapterTitle, rawText, synthTotalSegs,
                                // 12-06：章序一并透传——缓冲段数账本按它记账（跨章备货时是目标章）。
                                synthChapterIdx = synthChapterIdx,
                                // 12-05：日志归属的显示章名一路透传给 Bundle（见同名参数注释）
                                logChapterTitle = logChapterTitle,
                            )
                        } catch (e: CancellationException) {
                            cancelledByReset = e
                            null
                        } catch (e: Exception) {
                            AppLog.put("TTS合成异常\n${e.localizedMessage}", e)
                            null
                        }
                        if (result != null) break
                        // 12-27：被 play()/stop() 主动掐掉（abortGeneration 已变）的
                        // **跨章预取**，不再走「立刻补做」。它会重排回 UTTS 那条串行
                        // 队列的末尾，既堵住后续段，又让自己成功落盘的行晚于后续段
                        // 几十秒出现在日志页（12-27 13:24 第 8 章 35/38 vs 56；
                        // 当时播放还在第 6 章，35/38 直到 13:25:38/44 才成，而播放
                        // 13:28 才走到第 8 章，补做换不来听感收益）。
                        // 播放真走到那一章时，主循环 for (i in nowSpeak until endIndex)
                        // 会按段序滚动补，不会漏。
                        //
                        // 放行条件仍保留两类：① 没被主动掐（真实合成失败/引擎超时，
                        // 12-23「读到这里不现场合成」那条成果不动）；② 主播放链
                        // 的段（非 PRELOAD_），马上就要念，照旧当场补做。
                        val abortedPreload = utteranceId.startsWith(PRELOAD_UTTERANCE_PREFIX) &&
                            abortGeneration != genAtSubmit
                        if (!abortedPreload &&
                            quickRetried < immediateRetryLimit &&
                            stillWorthSynthesizing(index, synthChapterIdx, bookUrlAtEntry)
                        ) {
                            quickRetried++
                            AppLog.put(
                                "合成未成功，立刻重试第 $quickRetried 次（不等到播放该段）" +
                                    "：index=$index text=${text.take(12)}",
                            )
                            delay(immediateRetryDelayMs)
                            if (stillWorthSynthesizing(index, synthChapterIdx, bookUrlAtEntry)) continue
                        }
                        cancelledByReset?.let { e ->
                            // 11-14（方案 A）：取消不立即销账——留一个冷却记录，让紧接着的
                            // 同 key 调用方先复查缓存再决定，避免「掐掉→重提→再掐」空转。
                            // 只登记时间，不保留 CompletableDeferred（那个已完成，留着会误导等待方）。
                            canceledAt[cacheKey] = System.currentTimeMillis()
                            isCancelled = true
                            mine.completeExceptionally(e)
                            throw e
                        }
                        break
                    }
                } finally {
                    // 无条件收尾：账簿清干净 + 等待方一定被放行。
                    if (!mine.isCompleted) mine.complete(result)
                    inFlightSyntheses.remove(cacheKey)
                    // 正常出结果（成功或失败）才清冷却；取消路径要留着它做冷却窗口。
                    if (!isCancelled) canceledAt.remove(cacheKey)
                }
            }
        }
        // 持有者（即提交这一笔的人）可被取消，发给引擎的那笔请求照旧跑完并落缓存
        return try {
            job.join()
            mine.await()
        } catch (e: CancellationException) {
            throw e
        }
    }

    /**
     * 通用 TTS 合成方法。
     * 先写入 .tmp 临时文件，合成成功且验证为有效音频后，再重命名为正式缓存文件。
     * 若验证失败，会自动重试最多2次。
     */
    private suspend fun doSynthesizeText(
        text: String,
        utteranceId: String,
        index: Int = -1,
        chapterTitle: String = "",
        rawText: String = text,
        // 12-04 修：该笔所属章的段总数。null=调用方没报，退 contentList.size（播放章）。
        // 跨章预加载必须显式传目标章的段数——此前这里漏传，导致预加载第N章时
        // para_total 被写成"当前播放章"的段数，UTTS 日志的 N/M 分母张冠李戴。
        synthTotalSegs: Int? = null,
        // 12-06：该笔所属**章序**。与 [synthTotalSegs] 同一个理由——跨章备货必须显式传目标章，
        // 否则缓冲段数账本会把「预下载的第 N 章」记成「当前播放章」，
        // 跨章累加立刻错位（数出的段数比真实值大或小一整章）。
        synthChapterIdx: Int? = null,
        // 12-05：给 UTTS **日志归属**用的章名。与 [chapterTitle] 分开的原因：
        // 缓存键那条（chapterTitle）恒用**原始章名**（`synthesizeSingle` 注释：改它全量缓存失效），
        // 而日志另一侧写章名的是朗读规则——它从 U阅 处理后的正文取章名，
        // 拿到的是**显示章名**（替换规则+引号修复之后的那份）。两者若各写一种拼法，
        // 同一章会在日志里被拆成两组。默认取 chapterTitle：跨章备货链传的本就是显示章名。
        logChapterTitle: String = chapterTitle
    ): File? {
        val cacheFile = getCacheFileForText(rawText, index, chapterTitle)
        if (cacheFile.exists() && cacheFile.length() > 0 && isUsableCacheFile(cacheFile)) {
            // 12-06：命中也是「已备」——重启后第一次朗读靠它把账本建起来，
            // 否则缓冲区会一直是 0（明明磁盘上有音频）。
            markSegmentPrepared(synthChapterIdx ?: ReadBook.durChapterIndex, index)
            return cacheFile
        }

        // 11-13：进入时的主动中断代次（见 abortGeneration 注释）。
        // 之后任何返回点只要发现代次已变，一律抛 CancellationException——
        // 这次失败是我们自己 stop() 掐的，不重试、不写占位、不重建引擎。
        val genAtEntry = abortGeneration

        suspend fun ensureNotAborted() {
            if (abortGeneration != genAtEntry) {
                throw CancellationException("synthesis aborted by play() reset: $utteranceId")
            }
        }

        suspend fun tryOnce(attempt: Int): File? {
            val tts = textToSpeech ?: return null
            val currentUtteranceId = if (attempt == 0) utteranceId else "${utteranceId}_retry$attempt"
            val tempFile = File(ttsFolderPath, "${cacheFile.name}.${currentUtteranceId}.tmp")

            // 已存在但结构损坏的正式缓存当场删掉（isUsableCacheFile 内部负责删除与记账），
            // 这样下面的 .tmp 收编和重新合成不会被一笔坏缓存挡住。
            if (cacheFile.exists()) isUsableCacheFile(cacheFile)
            // 11-14 修「跳段白花 API」（用户实测：跳段 1:1 掐在途合成，UTTS 侧
            // 同一句请求两次、第一次「已取消」）：
            // 被 stop() 掐掉的那笔，音频常常**已经写完**，只是没走到下面的
            // renameTo 就被取消。旧写法在这里无条件删除所有 .tmp，
            // 等于把刚合成好的音频扔掉再花 2~3 秒重新请求一遍。
            // 真机实证（01:08:32.994 请求 → 33.7s 已成 → 34.111「已取消」→
            // 45.444 重新请求同一句）：那次「已取消」的体积已接近正常音频。
            // 改法：删之前先认领——同 cacheFile 名下若有**有效音频**的 .tmp，
            // 直接收编成正式缓存，省掉一次完整 API 请求；
            // 无效/半截的照旧删掉重来（不赌，只认 isValidAudioFile 的判定）。
            // 收编用**严格**校验（isVerifiedAudioFile + isWavStructurallyIntact）：
            // 半截 .tmp 若被宽松放过，会变成"看起来有效的正式缓存"，之后每次命中都让
            // ExoPlayer 报 UnrecognizedInputFormatException（11-14 20:55 实证；
            // 12-23 20:18 第148章第13段是同一病根的第二次实锤）。
            // 12-23：isVerifiedAudioFile 内部已并入 wav 结构自洽检查（见该函数注释），
            // 这里不用再单独核一遍。
            val reusableTmp = FileUtils.listDirsAndFiles(ttsFolderPath)?.firstOrNull {
                it.isFile && it.name.startsWith(cacheFile.name) && it.name.endsWith(".tmp") &&
                    isVerifiedAudioFile(it)
            }
            if (reusableTmp != null && reusableTmp.renameTo(cacheFile)) {
                AppLog.putDebug("TTS收编上次中断的临时音频: ${cacheFile.name}")
                // 12-06 复核修：收编也等于「这段音频已落到正式缓存」，
                // 不记账的话，中断/跳段后重读这一段时缓冲数会漏涨。
                markSegmentPrepared(synthChapterIdx ?: ReadBook.durChapterIndex, index)
                return cacheFile
            }
            FileUtils.listDirsAndFiles(ttsFolderPath)?.filter {
                it.isFile && it.name.startsWith(cacheFile.name) && it.name.endsWith(".tmp")
            }?.forEach { it.delete() }

            val completer = CompletableDeferred<File?>()
            synthesisCompleters[currentUtteranceId] = completer
            synthesisTargetFiles[currentUtteranceId] = tempFile
            synthesisChapterOf[currentUtteranceId] = synthChapterIdx ?: ReadBook.durChapterIndex
            synthesisBookOf[currentUtteranceId] = ReadBook.book?.bookUrl ?: ""

            val params = Bundle().apply {
                putInt("stream", AudioManager.STREAM_MUSIC)
                // 11-14：段落位置（用户令「每个请求音频日志都标 1/5 这种段落标记」）。
                // UTTS 日志页按这个给每张请求卡标 N/M；paraIndex 0-based。
                // 12-05：分母口径统一为**真实段数**（不含末尾章末占位段）——
                // 旧口径 `contentList.size` 含那个「 」占位段，用户看到的是
                // 「79/80 收尾」（最后一张卡永远到不了 80/80）；跨章备货链本来
                // 传的 segments.size 就不含占位，两链各拍一个数 ⇒ 同一章 96/95 交替。
                // 现在两条链都传真实段数，UTTS 日志、readProgress 的 totalSegs
                //（见 startSubtitleSync 处同步改）三处同源。
                // index<0（无段上下文的调用方）不写，UTTS 侧落盘该两段为空，渲染跳过。
                if (index >= 0) {
                    putInt("para_index", index)
                    putInt("para_total", synthTotalSegs ?: (contentList.size - 1).coerceAtLeast(0))
                }
                // 12-05：书/章随 Bundle 显式传给 UTTS（此前只读 para_index/para_total，
                // 书/章全靠朗读规则解析——规则对「章名段」会沿用上一章，导致
                // 026 的章名卡被记到 025 名下、每章列表从 2/M 开始）。
                // UTTS 侧有值即优先用（SystemTtsService.PARAM_BOOK_NAME/CHAPTER_TITLE）。
                putString("book_name", ReadBook.book?.name ?: "")
                putString("chapter_title", logChapterTitle.ifBlank { chapterTitle })
                // 12-09（点卡起读）：把本笔最终落盘的缓存文件名随 Bundle 递给 UTTS。
                // UTTS 拿它当键，把「本段拆成哪几笔、每笔从第几毫秒起」写进共享目录
                // Download/chajian/uyue-utts/segmap/<名>.json——缓存名算法只在 U阅
                //（TtsCacheFileName），UTTS 自己算不出，必须由这里递过去。
                // cacheFile 已在上面算好（getCacheFileForText），直接取名字。
                putString("cache_file_name", cacheFile.name)
            }

            val result = tts.runCatching {
                synthesizeToFile(text, params, tempFile, currentUtteranceId)
            }.getOrElse {
                AppLog.put("tts合成提交失败(attempt=$attempt)\n${it.localizedMessage}", it, true)
                TextToSpeech.ERROR
            }
            // 【诊断日志】提交结果（10-12 加，只记录不改逻辑）：
            // 用来回答「超时那一刻引擎到底收到请求没有」——SUCCESS 表示已交给引擎，
            // 之后若既无 onDone/onError 又超时，就是引擎侧没回调；ERROR 则是提交就失败。
            //
            // ⚠️ 12-23 改措辞（用户令「如果成功了才标成功，不能一开始就标成功」）：
            // `synthesizeToFile` 的返回值只代表**引擎受理了这笔请求**，音频一个字节都还没有。
            // 原来打成 `result=SUCCESS`，日志里看着像「已成功」，实际后面可能被 stop 掐掉、
            // 也可能超时没回调 ⇒ 用户看到「标成功却没念，然后又在合成一遍」。
            // 现在这行只叫「已受理」，**成功只认落盘那一行**（见下方「TTS完成：已落盘」）。
            AppLog.putDebug(
                "TTS已受理（不代表合成完成）id=$currentUtteranceId attempt=$attempt " +
                    (if (result == TextToSpeech.SUCCESS) "引擎已接手" else "提交被拒 ERROR($result)") +
                    " text=${text.take(20)}"
            )

            // 12-23：超时处置只写**这一份**，两条超时路径共用。
            //
            // 为什么抽出来：等待窗口现在有两个出口——协程 withTimeoutOrNull 自己到点
            //（抛 TimeoutCancellationException），以及窗口内判定「回调没来」主动抛
            // SynthesisTotalTimeout。两者语义完全相同（都是「等够了、引擎没回话」），
            // 若各写一份 body，将来改一处忘一处，就会变成同一件事两套口径
            //（用户最恨的那种「日志说一套、代码做一套」）。
            //
            // 处置顺序：先按严格口径抢救临时文件（引擎可能早已写完、只是 onDone 丢了，
            // 12-23 20:18 那笔就是），救不回来才清引擎等重试。
            fun synthesizeTimeoutFallback(): File? {
                synthesisCompleters.remove(currentUtteranceId)
                synthesisTargetFiles.remove(currentUtteranceId)
                synthesisChapterOf.remove(currentUtteranceId)
                synthesisBookOf.remove(currentUtteranceId)
                // 12-23：超时抢救也走严格口径——半截 wav 一旦拿去播放就是
                // 「卡 62 秒再跳一句」，宁可判失败重合成。
                if (tempFile.exists() && isPlayableAudioFile(tempFile)) {
                    return tempFile
                }
                clearTTS()
                AppLog.put(
                    "TTS合成超时，引擎无响应，已清除实例待重试: $currentUtteranceId" +
                        "（提交时 result 见上一条「TTS已受理」；到此刻仍无 onDone/onError）"
                )
                return null
            }

            val synthesizedFile = if (result == TextToSpeech.SUCCESS) {
                try {
                    // 11-16：先等「首回调」——引擎若根本没接手，没必要陪它等满 120 秒。
                    // 判据：窗口内既无 onStart、completer 也未完成 ⇒ 引擎没反应。
                    val firstCb = withTimeoutOrNull(firstCallbackTimeoutMs(text.length)) {
                        while (!completer.isCompleted && !startedCallbacks.contains(currentUtteranceId)) {
                            delay(100L)
                        }
                        true
                    }
                    if (firstCb == null && !completer.isCompleted) {
                        synthesisCompleters.remove(currentUtteranceId)
                        synthesisTargetFiles.remove(currentUtteranceId)
                        synthesisChapterOf.remove(currentUtteranceId)
                        synthesisBookOf.remove(currentUtteranceId)
                        clearTTS()
                        AppLog.put(
                            "TTS首回调超时：提交 ${firstCallbackTimeoutMs(text.length) / 1000} 秒内引擎无 onStart，" +
                                "已清除实例待重试: $currentUtteranceId"
                        )
                        throw SynthesisFirstCallbackTimeout()
                    }
                    // 12-23：等待期间**同时盯着磁盘**，不再只听回调。
                    //
                    // 真机 20:18 第148章第13段的病根就在这里：UTTS 日志明确打出
                    // `synthesize done`、音频 131661 字节全部落盘、segmap 也写了，
                    // 但跨进程的 onDone 丢了 —— U阅 侧只见到 onStart，之后一片空白，
                    // 直到 120 秒总超时才判失败（用户听感：念到那句前突然没声，
                    // 62 秒后跳到下一句，那句永久缺失）。
                    //
                    // 回调可能丢，磁盘不会骗人。所以这里改成「哪个先到听哪个」：
                    //   · completer 完成（正常回调）→ 立刻返回，行为与旧代码一致；
                    //   · 临时文件已写好且不再增长（[isSalvageableAudio] 全部闸门，
                    //     含「静默 800ms」「结构完整」「非静音占位」）→ 当成品收下。
                    //
                    // 判据很严，宁可继续等也不误收半截文件：假阳性的代价是
                    // 「半截音频被当成品」→ 念到一半断掉，比多等几秒糟得多
                    //（12-08 那条「半截音频比没有更糟」的老教训）。
                    // 收编仍走下面统一的 isPlayableAudioFile 转正闸，坏文件逃不掉。
                    val outcome: File? = withTimeoutOrNull(
                        AppConfig.sysTtsSynthesizeTimeout * 1000L
                    ) {
                        while (true) {
                            if (completer.isCompleted) {
                                // 正常回调已到：沿用旧的 await 语义，不改变任何既有行为
                                return@withTimeoutOrNull completer.await()
                            }
                            // 回调还没来，先看看引擎是不是其实早就写完了。
                            // ⚠️ 两级判据，顺序不能反：先做**便宜**的闸门（体积/静默/结构），
                            // 全过了才做**贵**的 isSalvageableAudio（内含
                            // MediaMetadataRetriever，每 400ms 一次会给 IO 添抖动）。
                            // 绝大多数轮次会停在第一级，代价只有两次 stat。
                            if (isCallbackMissingCandidate(tempFile) && isSalvageableAudio(tempFile)) {
                                AppLog.put(
                                    "TTS回调丢失但音频已落盘，直接收下（不再空等超时）: " +
                                        "$currentUtteranceId ${tempFile.length()}B"
                                )
                                // 摘掉登记表，避免迟到的回调再去 complete 一笔已交付的合成
                                synthesisCompleters.remove(currentUtteranceId)
                                synthesisTargetFiles.remove(currentUtteranceId)
                                synthesisChapterOf.remove(currentUtteranceId)
                                synthesisBookOf.remove(currentUtteranceId)
                                return@withTimeoutOrNull tempFile
                            }
                            delay(CALLBACK_MISSING_POLL_MS)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        null
                    }
                    // 窗口结束却「没完成」= 超时；完成但值为 null = 引擎明确报错。
                    // 两者处置不同（超时要清引擎重试、报错走原有的 null 分支），必须分开。
                    //
                    // ⚠️ 超时这里**不能自己 new 一个 TimeoutCancellationException 抛**：
                    // 它的构造函数是 internal，跨模块用不了（会直接编译失败）。
                    // 故抛本文件内的 [SynthesisTotalTimeout]，由下面的 catch 接住，
                    // 复用既有的超时处置（抢救半成品 / 清引擎重试），逻辑一行不用改。
                    if (outcome == null && !completer.isCompleted) {
                        throw SynthesisTotalTimeout()
                    }
                    outcome
                } catch (_: SynthesisFirstCallbackTimeout) {
                    null
                } catch (_: SynthesisTotalTimeout) {
                    // 12-23：窗口内判定「回调没来」——与下面 TimeoutCancellationException
                    // 同一套处置，共用 synthesizeTimeoutFallback()，不许各写一份。
                    synthesizeTimeoutFallback()
                } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                    // 超时：引擎可能已死，清除实例以便重试时重新初始化
                    synthesizeTimeoutFallback()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // 真正的协程取消（用户暂停/停止）
                    synthesisCompleters.remove(currentUtteranceId)
                    synthesisTargetFiles.remove(currentUtteranceId)
                    synthesisChapterOf.remove(currentUtteranceId)
                    synthesisBookOf.remove(currentUtteranceId)
                    throw e
                } catch (_: Exception) {
                    synthesisCompleters.remove(currentUtteranceId)
                    synthesisTargetFiles.remove(currentUtteranceId)
                    synthesisChapterOf.remove(currentUtteranceId)
                    synthesisBookOf.remove(currentUtteranceId)
                    null
                }
            } else {
                synthesisCompleters.remove(currentUtteranceId)
                synthesisTargetFiles.remove(currentUtteranceId)
                synthesisChapterOf.remove(currentUtteranceId)
                synthesisBookOf.remove(currentUtteranceId)
                null
            }

            // 11-13：等回的是 null（-3 / 超时），先确认不是被自己 stop 掐的。
            // 引擎日志实测：一次失败常是 play() 里 stop() 引发的回调丢失，不是合成真的挂了；
            // 直接抛取消走上级分支，避免"重试→再被掐→耗尽→静音占位"的死循环。
            if (synthesizedFile == null) ensureNotAborted()

            // 12-08：外置引擎「重试用尽」时塞回来的是 **100 毫秒空音频占位**（UTTS 侧
            // 「超重试后处理＝仅生成空音频」）。它会被 isValidAudioFile 放行（确实是有效
            // WAV），于是当成正常音频**写进长期缓存** —— 之后每次朗读这一段都是静音，
            // 而日志页上它显示「成功」，用户根本查不出来。这里当场认出来：删掉、
            // 记为失败，让上层走「静音占位跳过」，卡片上标跳过而不是成功。
            if (synthesizedFile != null && isSilentPlaceholder(synthesizedFile)) {
                AppLog.put(
                    "[阅读→引擎] 引擎返回空音频（重试用尽占位），本段跳过、不写缓存" +
                        "（第 ${index + 1} 段，文本：${text.take(20)}）"
                )
                synthesizedFile.delete()
                return null
            }

            // 12-23：转正闸改用 [isPlayableAudioFile]（严格）。旧写法用宽松的
            // [isValidAudioFile]，真机 20:18:16 那一笔半截 wav 就是这样被 rename 成
            // 正式缓存的：宽校验放行 → 之后每次命中都播不出来 → ExoPlayer 卡 62 秒 → 跳句。
            // 这里判坏只删临时文件、按失败重提，不会污染缓存（口径同 11-14 收编那处）。
            val playableFile = synthesizedFile?.takeIf { isPlayableAudioFile(it) }
            if (playableFile != null) {
                // 12-10 晚：真拿到有效音频 ⇒ 连续静默跳过计数清零（熔断只认「一路上都没声」）
                silentSkipStreak = 0
                return if (playableFile.renameTo(cacheFile)) {
                    // 12-06：落盘那一刻的 (章序, 段号) 才权威——事后再按段表重算
                    // 一遍 index 正是旧口径会漂移的根源。
                    markSegmentPrepared(synthChapterIdx ?: ReadBook.durChapterIndex, index)
                    // 12-23：**唯一**的「成功」标志（用户令「如果成功了才标成功」）。
                    // 到这一步音频才真正在磁盘上、长度有效、后面播放有东西可放；
                    // 提交时那条「TTS已受理」只代表引擎接了单，不算成功。
                    AppLog.putDebug(
                        "TTS完成：已落盘 ${cacheFile.length() / 1024} KB" +
                            "（第 ${index + 1} 段，${text.take(20)}）"
                    )
                    cacheFile
                } else {
                    playableFile.delete()
                    null
                }
            }
            if (synthesizedFile != null && synthesizedFile.exists()) {
                AppLog.put(
                    "TTS成品结构不完整（wav 头声明与实际大小不符），丢弃重合成: " +
                        "${synthesizedFile.name} ${synthesizedFile.length()}B" +
                        "（第 ${index + 1} 段，${text.take(20)}）"
                )
                synthesizedFile.delete()
            }
            return null
        }

        // 12-08（用户定案）：外置引擎**只提交一次**。
        // 它内部已经是「原音色 2 次 → 兜底 1 次 → 空音频」，再让 U阅 重来一遍
        // 只是把同一份等待再乘 3（真机实测 3 次重试全败，收益为 0）。内置/HTTP 引擎
        // 不受影响，仍按「TTS合成失败重试次数」跑。
        val retryTimes = if (isExternalTtsEngine) 1 else AppConfig.ttsRetryCount
        repeat(retryTimes) { attempt ->
            // 11-13：代次已变 = 中途被 play() 重置过，本段放弃（不重试、不写占位）
            ensureNotAborted()
            // 如果引擎实例已丢失或未就绪，在主线程重新初始化并等待完成
            if (textToSpeech == null || !ttsInitFinish) {
                withContext(Dispatchers.Main) {
                    clearTTS()
                    initTts()
                }
                var waitCount = 0
                while (!ttsInitFinish && waitCount < 100) {
                    delay(50)
                    waitCount++
                }
            }
            val result = tryOnce(attempt)
            if (result != null) {
                // 11-17：重试后成功也要留痕（用户令「重试记录要有」）——
                // 否则日志上只看到一次成功，看不出前面失败过几轮。
                if (attempt > 0) {
                    AppLog.put("[阅读→引擎] 重试成功：第 ${attempt + 1} 次尝试拿到音频（第 ${index + 1} 段，前 ${attempt} 次失败）")
                }
                return result
            }
            // 11-17：每次失败都留一行（用户令「日志上要有重试记录，不然搞不清楚为啥停顿」）。
            // 这是**段级**日志（非 debug），会进日志页——用户就是靠它看懂「卡在哪一轮」。
            AppLog.put(
                "[阅读→引擎] 合成失败：第 ${attempt + 1}/${retryTimes} 次尝试（第 ${index + 1} 段，文本：${text.take(20)}）"
            )

            // 合成失败（非最后一次重试）：清除实例，让下一次重试时强制重建
            if (attempt < retryTimes - 1) {
                clearTTS()
                delay(500)
            }
        }
        return null
    }

    private fun getRawText(index: Int): String {
        var text = contentList.getOrNull(index) ?: return ""
        if (paragraphStartPos > 0 && paragraphStartPos < text.length && index == nowSpeak) {
            text = text.substring(paragraphStartPos)
        }
        return text
    }

    /**
     * @param precomputedText 调用方已跑过规则脚本的结果（省一次 Rhino 执行）。
     *   传 null 则本函数自己跑。11-14 晚：合成主循环改为「命中缓存不跑脚本」后，
     *   未命中的段由调用方算好再传进来，避免同一段脚本跑两遍。
     */
    /**
     * 12-05：当前章的**显示章名**（替换规则 + 引号修复之后的那一份），只供 UTTS 日志归属用。
     *
     * ## 为什么要跟缓存键的章名分开
     * `synthesizeSingle` 里缓存键恒用**原始章名**（`textChapter?.chapter?.title`）——
     * 那是 11-2x 定的，改了会让全量缓存失效，不能动。
     * 但日志里**另一侧**写章名的是朗读规则：它从 U阅 处理后的正文里取章名，
     * 拿到的就是显示章名。若请求行用原始、规则行用显示，碰上章名带替换/引号的书，
     * 同一章在日志页会被拆成两组（本会话 12-05 修的就是这类「同名不同写法」的坑）。
     * 故日志这一路统一到显示章名：请求行、子行（都从 RequestPayload 取）口径一致，
     * 跨章备货链本来就传 [AiCacheFileUtil.chapterCacheTitle]，三处同源。
     *
     * 失败/取不到时返回空串：调用方（Bundle 写入处）会退回原始章名，UTTS 侧再退回规则值。
     */
    private fun displayTitleOfCurrentChapter(): String {
        val raw = textChapter?.chapter?.title ?: ""
        // 同章内多次调用（每段一次）不必重算：显示章名在同一章里是常量
        if (raw.isNotEmpty() && raw == logChapterRawCache && logChapterDisplayCache.isNotEmpty()) {
            return logChapterDisplayCache
        }
        val display = runCatching {
            val book = ReadBook.book
            val chapter = textChapter?.chapter
            if (book != null && chapter != null) {
                AiCacheFileUtil.chapterCacheTitle(book, chapter)
            } else {
                ""
            }
        }.getOrDefault("")
        if (display.isNotBlank()) {
            logChapterRawCache = raw
            logChapterDisplayCache = display
        }
        return display
    }

    private suspend fun synthesizeSingle(
        index: Int,
        precomputedText: String? = null,
        // 12-23：**发起这一笔时**的播放章序。别用执行时刻的 ReadBook.durChapterIndex：
        // 用户切章后重试会把旧章的段盖上**新章**章号，立刻重试的「还算不算数」判据随之被骗
        //（会把已经翻走的旧章段当成本章段重做）。
        playChapterIdx: Int? = null,
    ): File? {
        val rawText = getRawText(index)
        // 12-22：送规则、送引擎之前先剥掉标签与内嵌参数（段评 <img …>、base64、showPara JSON、
        // HTML 实体、宿主占位符）。判据 isNotReadAloud 只回答「这段念不念」，剥完的文本若不再
        // 交出去，标签里的字母数字照样会进引擎（真机 61 笔带 <img …> 的请求就是这么来的）；
        // 显示与缓存键仍用 rawText，一个字都不改。
        // precomputedText 由播放循环算好（已剥已过规则），这里只在没有现成结果时才剥+跑规则。
        val text = precomputedText ?: applyTtsScripts(purifySpeakText(rawText), paragraphIndex = index)
        if (AppPattern.isNotReadAloud(text)) {
            // 11-18 用户令（02:25 排查实证）：纯符号段走静音文件，此前**零日志**——
            // 用户只听到空一下、日志页 0 行，完全查不出「为什么这段没声」
            //（29 章实测：47/53~55/70~85/89 等 20+ 段全静默消失）。
            // 补一行：段号 + 原文缩略，明确指出「静音跳过」而非合成失败。
            AppLog.put("纯符号段静音跳过: index=$index text=${rawText.trim().take(12)}")
            val fileName = getFileNameHelper(textChapter?.chapter?.title ?: "", rawText, index)
            if (!hasSpeakFile(fileName)) createSilentSound(fileName)
            // 12-06：纯符号/空白段不需要引擎（本地静音文件随时可得），但实实在在占一个
            // 段位（卡片序号、段号分母都算它）——不记账的话，缓冲数会在这里断掉。
            markSegmentPrepared(ReadBook.durChapterIndex, index)
            return getSpeakFileAsMd5(fileName)
        }
        val utteranceId = "${AppConst.APP_TAG}$index"
        // 音频缓存哈希统一按原始章节名，替换/修复后的显示标题不参与。
        val chapterTitle = textChapter?.chapter?.title ?: ""        // 11-18 六调：整段预算从**进入本段**就起算（快重试也计入），这样「设 60 秒」
        // 就是真的 60 秒见分晓，而不是「快重试 3 次 + 慢重试再 60 秒」。
        val segmentDeadline = SystemClock.elapsedRealtime() + slowRetryBudgetMs
        // 11-17 用户红线「绝对不能接受跳句」+ 用户二修「但也不能一直等一个合不出来的段」：
        // 重试耗尽后不再**立刻**写静音占位，改「原地慢速循环重合成」，但**有总时长上限**。
        //
        // 链路（三档，全部沿用朗读设置里已有的键，不新增）：
        //   ① 快重试：synthesizeText 内部按「TTS合成失败重试次数」（用户设，默认 3）跑，
        //      每轮带首回调看门狗 + 引擎重建；
        //   ② 慢重试：①全失败后，每 10 秒再来一轮，累计到 segmentDeadline 为止
        //      （= 朗读设置里的「系统TTS合成超时」，11-18 起不再写死 60 秒）；
        //      —— 这一档覆盖「插件抖一下、几十秒后恢复」的绝大多数情况；
        //   ③ 超限 → 看用户那个开关怎么设：
        //        「失败后跳过继续朗读」= 开 → 静音占位跳过，继续下一段（旧行为）；
        //        = 关 → **暂停朗读**（与该开关键文案「关闭后将暂停朗读」一致），
        //              不写占位、不漏内容，用户手动继续后会重新合成。
        var attemptRound = 0
        // 11-18 全量核对实锤：这行原本无条件打在 while 之前，于是**每段**都先冒一条
        // 「开始慢重试」，哪怕第一次提交就成功（99 条慢重试行对 99 条提交行，98 条
        // 在 0.16 秒内 attempt=0 SUCCESS）——日志在说谎，看起来像全程在重试。
        // 现在挪到**第一次合成真返回 null 之后**才打：那时确实「快重试已耗尽」。
        // 证据链仍是「开始 + 每轮 + 结局」三处，只是开始行不再预告不存在的事。
        var slowRetryAnnounced = false
        while (true) {
            val result = synthesizeText(
                text, utteranceId, index, chapterTitle, rawText,
                // 12-23：章序按「发起时」的播放章盖章（见 playChapterIdx 参数注释）
                synthChapterIdx = playChapterIdx,
                // 12-05：只给日志归属换用**显示章名**（缓存键保持上面的原始章名不动）。
                // 为什么日志必须用显示章名：日志里另一侧写章名的是朗读规则，
                // 它从 U阅 处理后的正文取章名 ⇒ 拿到的是显示章名；两处各写一种拼法
                // 就会把同一章拆成两组（见 displayTitleOfCurrentChapter 注释）。
                logChapterTitle = displayTitleOfCurrentChapter(),
            )
            if (result != null) {
                if (attemptRound > 0) {
                    AppLog.put("[阅读→引擎] 慢重试成功：第 $attemptRound 轮后拿到音频（第 ${index + 1} 段）")
                }
                return result
            }
            // ===== 12-10（用户定案）：外置引擎**不走慢重试** =====
            // 用户原话：「阅读它有自己的内置引擎，咱们现在用的是外置引擎来朗读，
            // 这边的重试呀、失败后用静音音频呀，都是用 TTS，那边的设置主要是控制
            // 他们的内置 TTS，咱们是外置的，应该可以自己做主。」
            //
            // 事实核对（12-10 复核）：慢重试这段**从来没有 isExternalTtsEngine 门**，
            // 外置引擎（UTTS）也一路走到底。而 UTTS 内部已经是
            // 「原音色 2 次 → 兜底 1 次 → 空音频占位」完整一条链，且单段硬上限 60 秒必回结果；
            // U阅 再原地重来（每 10 秒一轮、总预算 = 系统TTS合成超时默认 120 秒）
            // 等于把同一份等待乘一遍，还会比 UTTS 的 60 秒更晚收场——
            // 真机 12-09 18:42:48~18:44:57 段62 刷出 4 轮就是它（日志页显示「失败 ×4」）。
            //
            // 所以外置引擎在这里**只做一次终局处理**：拿到空/失败 →
            //   · 开关「失败后跳过继续朗读」开 → 静音占位跳过（与内置引擎同一出口，行为不变）；
            //   · 关 → 暂停朗读（与开关文案一致）。
            // 内置/HTTP 引擎仍按原样走慢重试（它们没有 UTTS 那条内部重试链）。
            val externalNoSlowRetry = isExternalTtsEngine
            if (!slowRetryAnnounced) {
                slowRetryAnnounced = true
                if (externalNoSlowRetry) {
                    AppLog.put(
                        "[阅读→引擎] 外置引擎不慢重试（重试由 UTTS 内部负责）：" +
                            (if (AppConfig.ttsRetrySkipOnFail) "走静音占位跳过"
                            else "开关已关闭 → 暂停朗读") +
                            "（第 ${index + 1} 段，文本：${text.take(20)}）"
                    )
                } else {
                    AppLog.put(
                        "[阅读→引擎] 开始慢重试：快重试已耗尽，" +
                            (if (AppConfig.ttsRetrySkipOnFail) "开关已开启 → 走静音占位跳过"
                            else "开关已关闭 → 每 10 秒重来一轮，总预算 ${slowRetryBudgetMs / 1000} 秒") +
                            "（第 ${index + 1} 段，文本：${text.take(20)}）"
                    )
                }
            }
            attemptRound++
            val overBudget = SystemClock.elapsedRealtime() >= segmentDeadline ||
                externalNoSlowRetry   // 外置引擎：一次就是终局，不等满预算
            if (AppConfig.ttsRetrySkipOnFail) {
                // ===== 12-10 晚复核（must-fix）：这条出口**也**要计入熔断 =====
                // 复核实锤的缺口：熔断原先只加在下面 overBudget 那条，而开关「失败后跳过
                // 继续朗读」打开时走的是**本条** return ——于是 UTTS 整体死掉时（每段都回
                // 100ms 空音频占位），这里会一路静默跳完整章：没有熔断、没有暂停、
                // 只有每段一行「走静音占位跳过」，用户只看到播放"在动"却全程没声。
                // 而用户 12-10 恰恰刚把这个开关打开 ⇒ 必须补上，否则新加的熔断等于没加。
                // 计数口径与下面 overBudget 分支完全一致：一段一次（两条出口都立即 return，
                // 不会同一段被数两遍）。
                silentSkipStreak++
                if (silentSkipStreak >= SILENT_SKIP_BREAKER) {
                    AppLog.put(
                        "[阅读→引擎] 连续 $silentSkipStreak 段无有效音频——判定引擎整体不可用，" +
                            "停止朗读（不是单段问题；检查 UTTS 是否还活着）" +
                            "（第 ${index + 1} 段）"
                    )
                    silentSkipStreak = 0
                    throw SynthesisGiveUpException(index, text)
                }
                AppLog.put(
                    (if (externalNoSlowRetry) "[阅读→引擎] 外置引擎合成失败，"
                    else "[阅读→引擎] 慢重试第 $attemptRound 轮耗尽，") +
                        "走静音占位跳过（已连续跳过 $silentSkipStreak/$SILENT_SKIP_BREAKER 段，" +
                        "第 ${index + 1} 段）"
                )
                val fileName = silentPlaceholderName(rawText, chapterTitle, index)
                // 12-07 独立复核：这处漏记账。开关「失败后跳过继续朗读」打开时，这里返回的
                // 静音占位**真的会被播**、实实在在占一个段位，与上面 :1370 纯符号静音同性质。
                // 不记账的话，连续失败段期间缓冲数会偏小；补上与 :1370 一致的记账。
                markSegmentPrepared(ReadBook.durChapterIndex, index)
                return getSpeakFileAsMd5(fileName)
            }
            if (overBudget) {
                // 关开关 + 超预算（外置引擎则为「一次失败即终局」）：不写占位，交上层暂停朗读
                if (externalNoSlowRetry) {
                    // 12-10 晚复核修：原来这里写「→ 暂停朗读」，但下面外置引擎分支**并不暂停**
                    // （改为静音跳过继续念）。同一段先写「暂停」再写「不暂停继续」，日志自相矛盾。
                    AppLog.put(
                        "[阅读→引擎] 外置引擎合成失败（一次终局）：" +
                            "本段静音跳过、继续朗读" +
                            "（第 ${index + 1} 段，文本：${text.take(20)}）"
                    )
                } else {
                    AppLog.put(
                        "[阅读→引擎] 慢重试第 $attemptRound 轮耗尽、已等满 ${slowRetryBudgetMs / 1000} 秒，" +
                            "开关「失败后跳过继续朗读」已关闭 → 暂停朗读（第 ${index + 1} 段，文本：${text.take(20)}）"
                    )
                }
                // ===== 12-10 晚（用户实报「卡住之后就停止播放了，造成很大困扰」）=====
                // 外置引擎的一次终局**不暂停朗读**，改为「静音占位跳过、继续往后念」。
                //
                // 为什么不能停：UTTS 那边只是**一段**失败（原音色→兜底→空音频，已按定案
                // 一次判终局），下一段往往当场就成功。真机 12-10 11:27:28 就是这样：
                // 第 68 段两句都超时→空音频，这里抛 SynthesisGiveUpException → 上层
                // pauseReadAloud()，朗读整本停住；而 0.2 秒后用户再点播放，UTTS 对下一段
                // 一次就合成了。代价却是用户只看到「播放停了」——U阅 侧一行界面提示都没有
                // （全仓 AsyncTtsService/TTSReadAloudService 均无对应文案），
                // 而 UTTS 日志页那边显示的是「获取成功」，两边观感正好相反，用户只能干等。
                //
                // 为什么不是纯跳过：`?: → 静音占位` 那条出口（上面 ttsRetrySkipOnFail=true
                // 分支）会把**失败段也记成成功**，就是用户 12-08 实报的「日志上显示成功、
                // 实际是哑的」。所以这里单独走一条「失败但继续」：本段返回**非空**
                // （主循环照常往后推，不会重合成失败段），但**留一行段落级日志**说明是失败，
                // 且文件不存在时 mainLoop 的 `hasSpeakFile` 兜底会自然回落到合成，不受影响。
                // 开关仍由「失败后跳过继续朗读」控制：它关着 = 用户明确要求失败就停，
                // 那就照旧暂停（下面这条 throw）。
                if (externalNoSlowRetry) {
                    // ===== 12-10 晚复核修（must-fix）：静默跳过要**有熔断** =====
                    // 复核指出：单段失败继续念是对的，但若引擎整体死了（每段都失败），
                    // 这段代码会一路静默跳完整章——用户听不到声音、界面也没有任何提示，
                    // 比「停住」更难察觉。所以连续静默跳过达阈值就停手并留可见日志。
                    silentSkipStreak++
                    if (silentSkipStreak >= SILENT_SKIP_BREAKER) {
                        AppLog.put(
                            "[阅读→引擎] 连续 $silentSkipStreak 段合成失败——判定引擎整体不可用，" +
                                "停止朗读（不是单段问题；检查 UTTS 是否还活着）" +
                                "（第 ${index + 1} 段）"
                        )
                        silentSkipStreak = 0
                        throw SynthesisGiveUpException(index, text)
                    }
                    val skipName = silentPlaceholderName(rawText, chapterTitle, index)
                    AppLog.put(
                        "[阅读→引擎] 外置引擎本段失败（UTTS 已按一次终局返回空音频），" +
                            "本段静音跳过、继续朗读" +
                            "（已连续跳过 $silentSkipStreak/$SILENT_SKIP_BREAKER 段，" +
                            "第 ${index + 1} 段，文本：${text.take(20)}）"
                    )
                    // 与 ttsRetrySkipOnFail 那条出口同一口径：静音占位确实占一个段位，要记账
                    markSegmentPrepared(ReadBook.durChapterIndex, index)
                    return getSpeakFileAsMd5(skipName)
                }
                throw SynthesisGiveUpException(index, text)
            }
            val remainMs = (segmentDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val remainSec = remainMs / 1000
            // 11-17 用户令「按你推荐的来」：每轮都打太吵（满预算会打 6 条），
            // 只在**跨过整十秒节点**时打一条（60/50/40/30/20/10），保留进展感又不刷屏。
            if (remainSec % 10 == 9L || remainSec <= 10) {
                AppLog.put(
                    "[阅读→引擎] 慢重试第 $attemptRound 轮耗尽，${remainSec.coerceAtMost(10)} 秒后重来（剩余 ${remainSec} 秒预算，第 ${index + 1} 段）"
                )
            }
            // 11-18 六调配套：睡到预算耗尽为止，不盲目睡满 10 秒。
            // 否则用户把总超时设成 20s 时，最后一轮会「预算只剩 3 秒却先睡 10 秒」，
            // 白等 7 秒才进终局——又变成「设多少都不准」。
            delay(remainMs.coerceAtMost(10_000L))
        }
    }

    // ====== 播放调度（复制/适配转发器）======

    /** 本次服务生命周期内，开始朗读时只补清一次，避免切章 / 恢复播放反复触发 */
    private var startCleanDone = false

    @Synchronized
    override fun play(affectBgm: Boolean) {
        // 兜底上次直接杀后台（没走 onDestroy）没清成的缓存；延后几秒，让朗读先启动
        if (!startCleanDone) {
            startCleanDone = true
            Coroutine.async {
                delay(3000)
                removeCacheFile()
            }
        }
        if (!ttsInitFinish) {
            pendingPlay = true
            // ⚠️ 早退也要消费掉「刚停过」标记：否则它会泄漏到下一次 play()，
            // 让那次本该执行的 stop()+代次自增被跳过（在途合成没被掐、代次没变，
            // 旧段 -3 会被误判成新段的真失败）。见 lastActionWasStop 注释。
            lastActionWasStop = false
            // 12-18：这次没走到 stop()，别让之前为停播淡出的音量留在 0（否则旧段变静音）
            restorePlayerOutputVolumeIfFaded()
            // 12-15 复核：prev/next/seek 已改成「不清进度再 play」，但这里早退后
            // 没有循环在跑，文件会停在 playing=true ⇒ 读方要等 15 秒才收。
            io.legado.app.help.ReadProgressFile.clear()
            // 12-26（用户实报：朗读时手动翻页，声音仍播旧页）：
            // 合成超时 / 首回调超时走 clearTTS() 后实例被清空、ttsInitFinish=false，
            // 而翻页跟随只会再调本函数 ⇒ 永远等不到 onInit，早期旧队列也没人 stop。
            // 实例为 null 说明没人会再把它建回来，这里主动在主线程重建（已有实例在
            // 初始化中则不重复建，等它自己的 onInit 回来即可）；就绪后 onInit 的
            // pendingPlay 分支会补调本函数，从新落点重建队列并停掉旧页声音。
            if (textToSpeech == null) {
                buildMainHandler().post {
                    if (textToSpeech == null) initTts()
                }
            }
            return
        }
        pendingPlay = false
        pageChanged = false
        // 12-05（翻页收窄）：位置没变的 play() 掐在途合成是纯浪费
        //
        // ===== 12-22（用户实报 19:24 第 63 章段 30）：判据再放宽一档 =====
        // 病：同一段被合成两次，第二次的来由是「第一次被自己掐掉后重提」。
        // 真机日志 1104 笔 / 911 段里 55 组重复，其中 46 组是「前一笔〖已取消〗→重提」，
        // 取消时刻与 play() 一一对应（19:10:00.293 play → 00.972 取消）。
        // 根因：声音推进到**新的一段**后，页面跟随重定位会再发一次 play()，
        // 此时 nowSpeak 已变成新段号、而 lastPlaySegIndex 还是上一段
        // ⇒ `nowSpeak == lastPlaySegIndex` 不成立 ⇒ 掐掉在途合成 ⇒ 同一段白合成一次。
        // 而在途那一笔要的恰恰就是这一段（也可能就是它的重试轮）。
        // 修法：老判据（位置没变）之外，再加「在途那笔就是本次要播的这一段」——
        // 靠 utteranceId 认段号——两种形态都认：主链 `Legado<段号>`（重试 `..._retry<n>`）
        // 与预取 `PRELOAD_Legado_<ts>_<offset>_<段号>`，解析见 segmentOfUtteranceId()，
        // 再靠 synthesisChapterOf 认章序：单看段号会把上一章的段 5 认成新章的段 5，
        // 那种残留请求该掐（否则引擎被占着，新章首段要干等好几秒）。
        val nowChapter = ReadBook.durChapterIndex
        val nowBook = ReadBook.book?.bookUrl ?: ""
        // 12-23：段号不再用 `Legado<seg>` 前缀硬匹配——在途笔常是预取形态
        //（PRELOAD_Legado_<ts>_<offset>_<seg>），硬匹配永远不为真，判据形同虚设。
        val inFlightForNow = nowBook.isNotEmpty() && synthesisCompleters.keys.any { k ->
            segmentOfUtteranceId(k) == nowSpeak &&
                (synthesisChapterOf[k] ?: -1) == nowChapter &&
                (synthesisBookOf[k] ?: "") == nowBook
        }
        // ===== 12-23（19:55 实锤）：在途全是「本章后面还要用到」的段，play() 不该掐 =====
        //
        // 现场：段68 两笔并发（旁白+对话），对话那笔 52.716 已合成完 75.5 KB；
        // 53.073 用户点卡起读段52 → 本处判据全不成立（在途是 68、要播的是 52）
        // → stop() → 整段 -3 → 54.396 整段重提 → 同一句重新要一遍。
        //
        // 为什么这类在途不该掐：它合成的是本章**后面**的段，滚动补货迟早要用到；
        // 掐掉的唯一效果就是把已经花掉的网络时间扔掉再重花。
        // 判据三条同时成立才算「本章后续」：同书、同章、段号 >= nowSpeak。
        // 反例仍照旧掐：换章/换书（残留请求该清）、往回翻（那些段之后不会再用）。
        val inFlightAllAhead = nowBook.isNotEmpty() && synthesisCompleters.keys.isNotEmpty() &&
            synthesisCompleters.keys.all { k ->
                segmentOfUtteranceId(k) >= nowSpeak &&
                    (synthesisChapterOf[k] ?: -1) == nowChapter &&
                    (synthesisBookOf[k] ?: "") == nowBook
            }
        val sameSegRestart = ((nowSpeak == lastPlaySegIndex) || inFlightForNow) &&
            synthesisTask?.isActive == true
        val engineAlive = engineRebuildToken == lastPlayRebuildToken
        lastPlaySegIndex = nowSpeak
        lastPlayRebuildToken = engineRebuildToken
        // 12-17：起读偏移的归属段由调用方（ReadCommandWatcher）显式给出、并在
        // BaseReadAloudService 的唯一落点处校验后绑定；服务这里不再用当时的 nowSpeak
        // 盲目补绑——并发到来的翻页 play 会先把偏移绑到自己的段（如段 0 章名段）。
        // 12-18 复核 C：**先掐合成循环、再清队列**。旧顺序是先 clearMediaItems
        // 后 cancel，旧协程若正停在 addMediaItem 那一刻，会把**旧落点 tag** 的
        // 媒体项塞进刚清空的队列；之后它的回调又因 tag 对不上被丢弃 ⇒
        // 该段不推进、不翻页（且 onTimelineChanged 会 prepare 起播）。
        synthesisTask?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        // 12-18：停完把输出音量复位——淡出只是为这次停播准备的，新段必须满音量起播
        resetPlayerOutputVolumeAfterStop()
        if (!requestFocus()) {
            lastActionWasStop = false
            // 12-15：拿不到焦点也早退，同上——立刻标「不在播了」
            io.legado.app.help.ReadProgressFile.clear()
            return
        }
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            lastActionWasStop = false
            io.legado.app.help.ReadProgressFile.clear()
            ReadBook.readAloud()
            return
        }
        super.play(affectBgm)
        // 12-15 复核：lastNowSpeak 原来只在 stopSubtitleSync 复位；经 onStartCommand(play)
        // 换书/换章或变速重启时，若新段号恰好等于旧段号，段报告整段不写、4s 心跳只给旧
        // 快照续命 ⇒ 整段显示旧书/旧章。play() 是「重新起播」的权威入口，这里复位一次
        //（代价只是多写一次进度文件）。
        lastNowSpeak = -1
        // 12-17：段内笔号变化检测必须复位：同一段连点两次不同的笔时，旧值若与
        // 本次起播笔号相同，字幕循环的 `subNow != lastSubIndex` 会恒不成立，
        // UTTS 高亮就停在上一次那张卡。
        lastSubIndex = -1
        // 12-15：播放一起就把字幕/心跳循环拉起来——合成等待期间 exoPlayer 还没出声，
        // 但心跳必须先跑，否则「正在朗读」在等首段时就会过期消失。
        // startSubtitleSync 自带 isActive 守卫，重复调用无副作用。
        startSubtitleSync()
        val sysTtsPkg = AppConfig.sysTtsPackageName
        if (!sysTtsPkg.isNullOrBlank()) {
            TtsEngineActivator.activateTtsEngine(this, sysTtsPkg)
        }
        // BGM移到onPlaybackStateChanged(STATE_READY)中触发，避免和朗读启动争抢资源

        // 12-18 复核 C：synthesisTask 已在上面（清队列之前）掐掉，此处不重复。
        playIndexJob?.cancel()
        // 12-05：跨章备货已并入上面这条合成协程（见 preloadSubsequentChapters），
        // 取消它即可，不再有独立的预加载协程需要单独 cancel。
        // 已提交到TTS引擎的请求继续完成并写入缓存，
        // 新章节合成时检查缓存命中则直接复用。
        // 11-13：翻页/重新定位时同步掐掉引擎在途请求。
        // 此前只 cancel 协程，撤不掉已提交给 TTS 引擎的那笔——UTTS 的
        // onSynthesizeText 是 runBlocking 串行队列，旧段网络耗时（2~8s）期间
        // 新段只能干等（真机日志：翻页后新段 onStart 迟 4s+）。
        // textToSpeech.stop() 让引擎侧 onCancel 掐掉在途合成，新段立即上队。
        // 注意只在此处 stop：onDestroy/pauseReadAloud 各有自己的 stop 时机。
        //
        // 11-13 补：先把「中断代次」+1，让在途那笔知道这次 -3 是"我们自己掐的"，
        // 走取消而不是失败重试（否则翻页/跳段 → -3 → 重试 → 再被掐，用户越点越卡）。
        //
        // 11-13 深夜修（真机日志 23:27:34 实锤「每次跳段必然多一次重复提交」）：
        // 如果紧接着上一步是 playStop()（prevP/nextP 都是这个模式），它已经
        // abortGeneration++ 且 textToSpeech.stop() 过了，这里再停一次是**重复动作**。
        // 而 stop() 是异步的 —— 引擎收到 stop 会把队列里所有 utterance 回 -3，
        // 此时下面刚提交的新段请求可能已在队列里，于是新段刚提交就被自己掐掉、
        // 回 -3、再被重试链重新提交（日志：15 次提交只覆盖 9 个段落）。
        // 故：上一个动作是 stop 就跳过这两行（代次已加过、stop 已发过），
        // 否则（首次播放/resume 等直接调 play 的路径）照旧执行。
        val skipRedundantStop = lastActionWasStop
        lastActionWasStop = false
        // 12-05（翻页收窄）：sameSegRestart 且引擎通道还活着 ⇒ 在途那笔是马上要播的，
        // 掐掉纯浪费。abortInFlight=false 时跳过 abortGeneration++ 与 textToSpeech.stop()，
        // 让在途合成继续跑完落缓存。lastActionWasStop 已在上面无条件置 false（语义见上方注释）。
        // 12-23：再加一条「本章后续备货不掐」——见上面 inFlightAllAhead 的实锤说明。
        val abortInFlight = !((sameSegRestart || inFlightAllAhead) && engineAlive)
        if (!skipRedundantStop && abortInFlight) {
            abortGeneration++
            textToSpeech?.runCatching { stop() }
        }
        if (inFlightAllAhead && engineAlive) {
            AppLog.putDebug("在途合成全是本章后续段，不掐: nowSpeak=$nowSpeak keys=${synthesisCompleters.keys}")
        } else if (sameSegRestart && engineAlive) {
            AppLog.putDebug(
                if (inFlightForNow) "在途合成正是本段，不掐: nowSpeak=$nowSpeak"
                else "翻页重入位置未变，不掐在途合成: nowSpeak=$nowSpeak"
            )
        }
        playErrorNo = 0
        itemRetryPending = false

        // 音频缓存哈希统一按原始章节名，替换/修复后的显示标题不参与。
        val chapterTitle = textChapter?.chapter?.title ?: ""
        val endIndex = if (singleParagraphMode) (nowSpeak + 1).coerceAtMost(contentList.size) else contentList.size
        // 11-16 用户令：「开头我不想要预热，我想在朗读一段时间后才有」。
        // 原此处「点朗读就把开头 4 段打包预热」已删除——真机实证它会与首段播放请求
        // 抢同一插件引擎，撞上「请等待当前请求完成」后进入 6 分钟重试链（06:40:18–06:46:07），
        // 期间日志页一行不显示，表现为「点了很久没声音」。
        // 预热改由合成循环里的**滚动补货**触发，且加播放门槛（见下方 preloadAllowedNow）。
        // v1.7.43 U阅侧（11-18 22:4x 定位）：切章/翻页重建引擎（TtsEngineActivator / initTts /
        // clearTTS）时 UTTS 合成通道被 close，已提交的在途请求从此**不再回调**（onStart/onDone/
        // onError 全无），只能各自等满首回调看门狗（默认 96s）才判死——22:09:44 段22播完到
        // 22:10:19 的 35s 静默就是这么来的。这里在进入合成循环前主动对在途 synthesisCompleters
        // 全部 complete(null)：通道若已被重建、这些请求本就收不到回调，主动了结让失败路径
        // 立刻走「失败→重试」，不再白等看门狗。安全性同 clearTTS()：只有「引擎实例要换」才走
        // play() 重建路径，正常排队（通道未断）不影响；误了结也只触发一次无害重试。
        // ===== 12-23：批量判死的判据改成「这一笔还回不回得来」，不再看「要不要掐」 =====
        //
        // 旧写法把两件事捆在一起：只要 abortInFlight（要掐），就把整张登记表
        // complete(null) + clear。可这两个判据根本不是一回事：
        //   · 「要掐」是**播放链**的事——给新段腾出引擎队列；
        //   · 「这批等待方还等不等得到回调」是**另一条链**的事——只看引擎实例有没有被换掉
        //     （clearTTS/initTts 之后在途那笔永远不回调，才会白等 96 秒看门狗）。
        // 捆在一起的后果（真机 12-23 16:55–17:02 第 36 段卡「请求中」二十多分钟）：
        // stop() 明确回了一条 -3、音频已经写全（40653 字节），可登记表早被这里清空
        // ⇒ onError 里 `synthesisCompleters.remove()` 拿到 null，成品救不回来，
        // 只能按失败重提 → 再被下一次 play() 掐 → 同一段无限循环。
        //
        // 现在：只有**引擎实例真被换过**（!engineAlive，这笔注定收不到任何回调）才主动了结；
        // 实例还活着就一律留着——stop() 会让引擎对每一笔回一条 -3，由 onError 收了
        // （音频写好了按成功交付、没写好才判失败重提）。这样「跨章备货 / 本章补货 /
        // 本该播但被跳过的段」在所有情形下同一口径：缓存产出与章节无关。
        //
        // 挂死风险兜底：若某个引擎对 stop() 不回任何回调，等满「系统TTS合成超时」
        // 仍会在 tryOnce 的超时分支里 clearTTS() + 重试，不会永久卡住。
        if (!engineAlive) {
            synthesisCompleters.values.toList().forEach { d -> runCatching { d.complete(null) } }
            synthesisCompleters.clear()
            synthesisChapterOf.clear()
            synthesisBookOf.clear()
        }

        // 12-05：本章「已备完」标志——跨章备货与本章补货现在同在这条协程里，
        // STATE_ENDED 的自愈守卫靠它区分「本章还在填」与「本章填完了、正在备后面几章」
        //（见 onPlaybackStateChanged）。
        //
        // ⚠️ 必须**同步**置 false（放在 launch 之外）：协程体要等 IO 线程调度才跑，
        // 而切章时 updateNextPos() → newReadAloud() → play() 是同一次调用栈里同步发生的，
        // 若把这个标志留在协程体里改，中间那个窗口里标志还是上一章留下的 true
        // ⇒ 紧随其后的自愈守卫会再拉一次 play()，把新章第 0 段提交两遍
        //（11-18 修过的「章首被合成两遍」正是这种重入）。
        chapterFillDone = false
        // 12-18 复核 C：这条队列属于哪个落点。循环里每加一项前都比一次，
        // 防止被取代的旧循环把旧章段塞进新队列（只靠 cancel 有时间窗）。
        val queueLandingSeq = landedPlaySeq
        synthesisTask = lifecycleScope.launch(Dispatchers.IO) {
            // 11-19：正常开播（段表已重建）时清零「只有章名」的重播计数，
            // 否则计数会跨章累积，遇到下一章偶发未就绪就直接判死不再自愈。
            titleOnlyRetryCount = 0
            // 首段=用户正要听的那段，立即做；其余是「往后备货」，见下方
            // forwardSynthQuietMs 处的等待（**只等一次、且只在真要花钱时等**）。
            var firstIteration = true
            // 12-23：本轮合成属于**哪一个章**——在循环前钉死，别让切章后的
            // ReadBook.durChapterIndex 把旧章的段盖上章号（立刻重试的判据靠它，见 synthesizeSingle）。
            val playChapterIdx = ReadBook.durChapterIndex
            for (i in nowSpeak until endIndex) {
                ensureActive()

                val rawText = getRawText(i)
                // 12-22：规则只该看「会念出来的字」——先把段评标签/内嵌 JSON 剥掉再送规则，
                // 否则标签里的 `"`、`{}` 会被引号拆分当成台词，一段正文被切成十几段碎片
                //（真机实测：带段评的长段被切成 13 段，其中 11 段是 img/idata/showPara 残渣）。
                val speakSource = purifySpeakText(rawText)
                val speakText = applyTtsScripts(speakSource, paragraphIndex = i)
                val isEndMarker = i == contentList.lastIndex
                // ⚠️ **12-07 复核修正：下面这段 11-14 的注释与代码不符，如实改掉。**
                //
                // 旧注释声称「**缓存命中时直接排队播放，不再跑规则脚本**」。
                // 实际代码是：`applyTtsScripts()` 在上面就**无条件执行**了（Rhino 同步，
                // 每次几十~几百 ms，脚本里还可能触发 AI 姓名分析），**然后**才去判缓存。
                // 也就是说这个优化**并没有落地**，注释写的是一个不存在的现状。
                //
                // 为什么先不动代码：真要落地得把「脚本结果」与「静音判定」一起挪到
                // 缓存判定之后，而 `isEndMarker` 分支与 `AppPattern.isNotReadAloud` 都依赖它，
                // 牵动播放顺序，属独立改动、需单独验证。本轮只做缓冲数，不夹带。
                //
                // 现状（如实的）：每段都先跑规则脚本 → 再判缓存 → 命中则直接排队。
                // 安全性仍然成立：缓存键由 getCacheFileForText(rawText, i, chapterTitle)
                // 决定，**不含规则脚本结果**，故先跑脚本不会影响命中/漏判。
                val file = if (isEndMarker) {
                    // 章末占位段**优先于缓存判定**（与改造前顺序一致）：它永远走静音文件，
                    // 不能因为磁盘上恰好有同名缓存就去播它。
                    AppLog.putDebug("章节末尾静音占位符，使用静音文件")
                    val fileName = getFileNameHelper(chapterTitle, rawText, i)
                    if (!hasSpeakFile(fileName)) createSilentSound(fileName)
                    getSpeakFileAsMd5(fileName)
                } else {
                    val cachedFile = getCacheFileForText(rawText, i, chapterTitle)
                    val cacheHit = cachedFile.exists() &&
                        cachedFile.length() > 0 && isUsableCacheFile(cachedFile)
                    if (cacheHit) {
                        // 11-18 全量核对实锤：命中行不带段号，导致「段序缺号」无法对冲——
                        // 29 章有 47/53~55/70~85/89 等 86 段在日志里既无提交行也无命中行，
                        // 只能靠文件名 hash 反推，等于查不了。补 index 后才能直接对账：
                        // 缺号数 == 命中数即可判定「不是缺失，是秒回」。
                        AppLog.putDebug("TTS缓存命中: index=$i ${cachedFile.name}")
                        // ===== 12-06 复核补：**主循环的缓存命中也要记账** =====
                        //
                        // 这条分支**直接拿文件、根本不进 `synthesizeText`**（那才是记账
                        // 入口），于是重听已缓存的书时账本一段都不涨 ⇒ 缓冲数恒为 0，
                        // 要等碰到第一个未缓存的段才跳起来。
                        // 用户报的「换新书刚开始前几段缓冲都是零」正是这种：开头几段
                        // 命中上次留下的缓存，账本空着，UTTS 就画 0。
                        //
                        // 口径与 synthesizeText 主命中点完全一致（同一段 = 同一账），
                        // 不是新增字段、不是另算一份。
                        markSegmentPrepared(ReadBook.durChapterIndex, i)
                        cachedFile
                    } else {
                        // ===== 11-15：往后备货前等一次静默期（只等一次）=====
                        // 位置刻意放在「确认未命中缓存」之后——命中的段不花钱，
                        // 等它反而拖慢翻页时播放队列的填充（用户要求「点哪播哪要快」）。
                        // 首段（用户马上要听的）永远不等。
                        // 等待可被取消：期间有新 play() → synthesisTask cancel →
                        // delay 立即抛 CancellationException，这次备货整体作废。
                        if (!firstIteration && forwardSynthQuietMs > 0) {
                            delay(forwardSynthQuietMs)
                        }
                        // 未命中缓存才跑规则脚本：它决定「这段该不该念」和送引擎的文本。
                        // 12-22：规则入参用上面剥好的 speakSource（与开播前那次同一口径，不重剥）。
                        val speakText = applyTtsScripts(speakSource, paragraphIndex = i)
                        if (AppPattern.isNotReadAloud(speakText)) {
                            // 11-18：主播放循环同一处静音分支也补日志（上面 synthesizeSingle
                            // 那处与之口径一致，两处都要，否则命中缓存的段仍无痕迹）。
                            AppLog.put("纯符号段静音跳过: index=$i text=${rawText.trim().take(12)}")
                            val fileName = getFileNameHelper(chapterTitle, rawText, i)
                            if (!hasSpeakFile(fileName)) createSilentSound(fileName)
                            // 12-06 复核补：静音占位也实实在在占一个段位（卡片序号与分母
                            // 都算它），主循环这处与 synthesizeSingle 那处口径一致，两处都要记。
                            markSegmentPrepared(ReadBook.durChapterIndex, i)
                            getSpeakFileAsMd5(fileName)
                        } else {
                            try {
                                // 传已算好的 speakText：上面刚跑过一次脚本，别跑第二遍
                                synthesizeSingle(i, speakText, playChapterIdx) ?: run {
                                    // 11-17 永不跳句模式下这里只在 ttsRetrySkipOnFail=true 时到达；
                                    // false 时 synthesizeSingle 内部已原地循环，永不返回 null。
                                    AppLog.put("TTS合成失败，使用静音文件占位: index=$i")
                                    // 占位走独立文件名，绝不覆盖正式缓存，下次仍会重新合成
                                    getSpeakFileAsMd5(silentPlaceholderName(rawText, chapterTitle, i))
                                }
                            } catch (e: SynthesisGiveUpException) {
                                // 11-17：「失败后跳过继续朗读」= 关，且慢重试 1 分钟预算耗尽。
                                // 按该开关的文案「关闭后将暂停朗读」执行——暂停而不是静音占位，
                                // 那段不会被写成哑文件，用户手动继续后会重新合成。
                                withContext(Dispatchers.Main) {
                                    pauseReadAloud(abandonFocus = false)
                                }
                                return@launch
                            } catch (e: Exception) {
                                // 11-13：主动停止/翻页/切章导致的协程取消**不是合成失败**，
                                // 绝不能写静音占位——此前统一走 withDefault 的静音兜底，
                                // 真机日志实测「用户点停止 → onDestroy 取消 → 写静音占位」，
                                // 那几段就永久哑了（占位文件写进正式缓存路径，重读也命中静音）。
                                // 11-17 永不跳句模式：synthesizeSingle 不再抛"超过最大重试"，
                                // 此 catch 只会接到真正的意外异常（磁盘满等）——按取消上报，
                                // 不再吞掉写占位（旧逻辑吞异常导致开关"关闭后暂停朗读"形同虚设）。
                                if (e is CancellationException) throw e
                                throw e
                            }
                        }
                    }
                }

                if (file != null && file.exists()) {
                    // 落点已换人 ⇒ 这一步属于旧队列，丢掉（见 queueLandingSeq 注释）
                    if (landedPlaySeq != queueLandingSeq) {
                        AppLog.putDebug(
                            "旧落点合成段丢弃: index=$i 队列落点=$queueLandingSeq " +
                                "当前落点=$landedPlaySeq"
                        )
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        val mediaItem = MediaItem.Builder()
                            .setMediaId("$i")
                            .setUri(Uri.fromFile(file))
                            // 12-18：媒体项带上建队列时的落点序号。切章/翻页后
                            // 旧队列排队到达的媒体事件靠这个 tag 被丢弃。
                            // 12-18 复核二轮：与上面的落点 guard 同源取值。
                            // 这里在 withContext(Main) 里，若重读 landedPlaySeq，
                            // 恰好落点已换人就会给旧队列项打上新 tag（反向错杀）。
                            .setTag(queueLandingSeq)
                            .build()
                        exoPlayer.addMediaItem(mediaItem)
                    }
                }

                firstIteration = false
            }
            // ===== 12-05（用户令「缓存从当前朗读段一直不停到预加载章末尾」）=====
            //
            // 本章已备完（=段表里每一段都已进播放列表），跨章备货**接着同一条协程**往下走。
            //
            // ## 为什么要并入这一条链
            // 旧结构是两条链：本章补货（本协程 `for (i in nowSpeak until endIndex)`）+
            // 独立的 `preloadNextChapter()` 协程（本章剩 5 段时另起，备后面 N 章）。
            // 两者共用 UTTS 那一口全局合成队列，于是**抢同一段**：真机 12-05 21:18
            // 实录 026 章第 31 段被重复提交 5 次（每次间隔 3~9 秒，全是白烧的 API），
            // 同一章还出现 96/95 两种分母（两条链传的分母不同）。
            // 合成不是瓶颈，串着走即可；只要不空转，缓存就是连续往后长。
            chapterFillDone = true
            if (!singleParagraphMode) {
                // 备货阶段的异常只记账，不让它掀掉整条合成协程；
                // 但取消信号必须原样抛（否则 play()/playStop() 撤不掉这条链）。
                try {
                    preloadSubsequentChapters()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.putDebug("跨章备货异常: ${e.localizedMessage}")
                }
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

    /**
     * 12-18：新落点开始，立刻停掉旧段/旧页的进度跟随任务。
     * 它们若继续跑，会在新落点计算期间按旧章 readAloudNumber 调
     * followPageFor → 翻动界面，并把旧进度推给界面。
     */
    override fun onNewPlayLandingStarted() {
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
    }

    /**
     * 12-18：手动翻页跨章 / 目录跳章时，旧章的声音立刻停、队列清空。
     *
     * 自动切章走 `nextChapter()`，那条链自己已经 stop；这里覆盖的是它没管到的入口。
     * `stopSubtitleSync(clearProgress = false)` 与 playStop 同口径：紧接着就会 play()，
     * 不能把「正在朗读」读数清掉（否则等新段出声的整段时间里进度行会消失）。
     */
    override fun onChapterSwitchedLanding(prevChapterIndex: Int, newChapterIndex: Int) {
        AppLog.putDebug(
            "跨章落点：立刻停旧章播放 第${prevChapterIndex + 1}章→第${newChapterIndex + 1}章"
        )
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        resetPlayerOutputVolumeAfterStop()
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        // 12-18 复核 E：**必须连合成循环一起掐**。只停播放器的话，旧章的合成
        // 循环还在往刚清空的队列里塞段，onTimelineChanged 一遇 IDLE+非空就
        // prepare() ⇒ 旧章声音立刻又响，「立刻停旧章」被整个回填掉。
        // Http 侧有 playGeneration++ 兜住，TTS 侧没有等价物。
        synthesisTask?.cancel()
        stopSubtitleSync(clearProgress = false)
    }

    /**
     * 12-18：该媒体项是否属于当前落点。
     *
     * 旧队列里已经排好的媒体项带着**建队列时**的 landedPlaySeq；切章/翻页后
     * 若还有它的切换/状态事件排队到达，tag 对不上就丢弃，绝不能拿旧段号去
     * syncToParagraph 改新落点。tag 为 null 的（理论上没有）按“无法判断”放行，
     * 保持旧行为，不冒误杀当前队列的险。
     */
    private fun isMediaFromCurrentLanding(mediaItem: MediaItem?): Boolean {
        val tag = mediaItem?.localConfiguration?.tag as? Long ?: return true
        return tag == landedPlaySeq
    }

    override fun playStop(affectBgm: Boolean) {
        exoPlayer.stop()
        resetPlayerOutputVolumeAfterStop()
        synthesisTask?.cancel()
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        // 12-15：playStop 的调用方（prevP/nextP）紧接着会 play()，不清进度文件（见 stopSubtitleSync 注释）
        stopSubtitleSync(clearProgress = false)
        // 11-13 S1/S2 实锤：nextP() 先走 playStop() 再进 play()，代次自增却只挂在
        // play() 里——stop() 掐出的 -3 回调抢先到达，合成协程查代次未变，
        // 把「自己掐的」误判成真失败 → 原段 _retry 重合成（白付一次 API），
        // 且同插件串行门让下一段排在重试后面干等（日志实测乱序+卡 15 秒）。
        // 所以代次必须先于 stop() 自增，覆盖 nextP/nextChapter/停止等一切走本函数的入口。
        abortGeneration++
        textToSpeech?.runCatching { stop() }
        // 11-13 深夜：标记「刚停过」。紧随其后的 play() 会消费它、跳过重复的
        // stop()+代次自增，避免新段刚提交就被这记 stop 打断（真机每次跳段都中招）。
        // 见 lastActionWasStop 字段注释与 play() 里的消费点。
        lastActionWasStop = true
        if (affectBgm) {
            BgmManager.pause()
        }
    }

    override fun pauseReadAloud(abandonFocus: Boolean) {
        // 预加载需要 TTS 引擎继续工作，放弃音频焦点会导致某些引擎清空合成队列，
        // 所以暂停朗读时保留焦点，避免跨章节预加载被中断。
        super.pauseReadAloud(false)
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        // 12-17：暂停 —— 保留读数（`paused=true`），吸顶进度行继续显示。
        // 备货照常进行（用户 12-17 明确「备货是一直要有的」），缓冲数仍在涨。
        stopSubtitleSync(stoppingForGood = false)
        exoPlayer.pause()
        BgmManager.pause()
    }

    override fun resumeReadAloud() {
        super.resumeReadAloud()
        if (AppConfig.isBgmEnabled && !BgmManager.isPlaying()) {
            startBgm()
        }
        kotlin.runCatching {
            // 12-26：引擎实例被超时清掉时不能走 exoPlayer 快路径——那条路只把
            // 旧队列续播、不重建引擎，后续翻页又会撞回 play() 早退。有未就绪引擎
            // 就整条交给 play()（必要时重建并重建队列）。
            if (pageChanged || !ttsInitFinish) {
                play()
            } else {
                if (exoPlayer.playbackState == Player.STATE_READY) {
                    exoPlayer.play()
                    upPlayPos()
                    // 12-15：暂停恢复走这里（不经 play()），同段恢复要立刻重报一次，
                    // 否则 lastNowSpeak 没复位、段号没变，要等 4s 心跳（touch 会复活但更慢）。
                    lastNowSpeak = -1
                    startSubtitleSync()
                } else {
                    play()
                }
            }
        }
    }

    override fun upSpeechRate(reset: Boolean) {
        if (AppConfig.ttsFlowSys) {
            if (reset) {
                clearTTS()
                initTts()
            }
        } else {
            val rate = (AppConfig.ttsSpeechRate + 5) / 10f
            textToSpeech?.setSpeechRate(rate)
        }
        play()
    }

    // ====== ExoPlayer 监听器（完全复制转发器）======

    override fun onPlaybackStateChanged(playbackState: Int) {
        super.onPlaybackStateChanged(playbackState)
        // 12-18：落点在途时旧播放仍在跑，它的 READY/ENDED 回调不许再推进段号、
        // 更不许触发自动切章。新落点完成前一切以 newReadAloud 为准。
        if (isPlaybackLandingPending()) {
            AppLog.putDebug("落点在途，忽略旧播放状态回调: state=$playbackState")
            return
        }
        when (playbackState) {
            Player.STATE_READY -> {
                if (!isMediaFromCurrentLanding(exoPlayer.currentMediaItem)) {
                    AppLog.putDebug(
                        "旧落点播放状态丢弃: state=READY " +
                            "tag=${exoPlayer.currentMediaItem?.localConfiguration?.tag} " +
                            "landed=$landedPlaySeq"
                    )
                    return
                }
                if (pause) return
                // ===== 12-09（点卡起读）：落点段从指定笔的起点起播 =====
                // 三个条件缺一不可：
                //  ① startAtMs > 0（查表命中；未命中/旧缓存是 0，正常整段播）
                //  ② exoPlayer.currentMediaItemIndex == 0（play() 会 clearMediaItems，
                //     落点段恒为首项，所以首项就绪 = 落点段就绪）
                //  ③ nowSpeak == startAtMsSeg（**段号必须对上**）——队列会被内部 play()
                //     重建（变速重启/STATE_ENDED 自愈/pendingPlay 恢复），那些路径不重设
                //     startAtMs；少了这一条，一次没消费掉的偏移会在后面某次重建时被
                //     seek 进别的段的中段，听感是「突然从半句话中间开始念」。
                // upPlayPos 的字级循环与段推进仍以本段为基准，seek 不改变它们的口径；
                // 消费后两个字段一起清零，后续段落照常整段播。
                // seekTo 必须在 prepare 完成后（STATE_READY）调才可靠。
                if (startAtMs > 0 && startAtMsSeg == nowSpeak &&
                    exoPlayer.currentMediaItemIndex == 0
                ) {
                    // ===== 12-17（用户实报「偏移 3599ms 在 2395ms 的段上被 clamp 成 2195，
                    // 从章名尾巴开始念」）：表值超出实际时长 ⇒ 偏移已过期/绑错段，
                    // 必须放弃 seek 从段首整段读，绝不再钳到片尾。
                    // 旧写法 coerceAtMost(dur-200) 会把越界值钳成"片尾前 200ms"，
                    // 听感就是一句完全没念、从尾巴起播。留 200ms 余量防正好停在结尾。
                    val durMs = exoPlayer.duration
                    val offsetOutOfRange = durMs > 0 &&
                        startAtMs > durMs - 200L
                    if (offsetOutOfRange) {
                        AppLog.putDebug(
                            "点卡起读: 段$nowSpeak 表值=${startAtMs}ms 超出时长=${durMs}ms，" +
                                "放弃 seek 从段首整段播（pen=$startPenIndex）"
                        )
                        startAtMs = 0
                        startAtMsSeg = -1
                        startPenIndex = -1
                    } else {
                        AppLog.putDebug(
                            "点卡起读: 段$nowSpeak 从 ${startAtMs}ms 起播（跳过前面几笔，" +
                                "表值=${startAtMs}ms 时长=${if (durMs > 0) "${durMs}ms" else "未知"} " +
                                "pen=$startPenIndex）"
                        )
                        exoPlayer.seekTo(startAtMs.toLong())
                        // seek 后按命令笔号立刻补报一次，高亮不等 200ms 轮询的毫秒反推。
                        if (startPenIndex >= 0) {
                            lastSubIndex = startPenIndex
                            io.legado.app.help.ReadProgressFile.reportSubIndex(
                                if (contentListChapterIndex >= 0) contentListChapterIndex
                                else ReadBook.durChapterIndex,
                                nowSpeak, startPenIndex, currentPenCount(nowSpeak)
                            )
                        }
                        startAtMs = 0
                        startAtMsSeg = -1
                        startPenIndex = -1
                    }
                }
                exoPlayer.play()
                upPlayPos()
                startSubtitleSync()
                postEvent(EventBus.READ_ALOUD_AUDIO_CACHE_REFRESH, true)
                // 朗读开始播放后再启动BGM匹配，避免和朗读启动争抢资源
                if (AppConfig.isBgmEnabled && !BgmManager.isPlaying()) {
                    startBgm()
                }
            }
            Player.STATE_ENDED -> {
                if (!isMediaFromCurrentLanding(exoPlayer.currentMediaItem)) {
                    AppLog.putDebug(
                        "旧落点播放状态丢弃: state=ENDED " +
                            "tag=${exoPlayer.currentMediaItem?.localConfiguration?.tag} " +
                            "landed=$landedPlaySeq"
                    )
                    return
                }
                playIndexJob?.cancel()
                silentPlayCheckJob?.cancel()
                playErrorNo = 0
                if (singleParagraphMode) {
                    singleParagraphMode = false
                    pauseReadAloud()
                    return
                }
                updateNextPos()
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
                // 11-16 用户实报（06:20 卡死）：「队列播空后整段死等，只能手动停」。
                //
                // 根因：合成循环是 `for (i in nowSpeak until endIndex)`，**只跑一轮**。
                // 二次点朗读会把 nowSpeak 重置回当前落点（如 37），循环从 37 跑到 51；
                // 若这段全命中缓存、秒回入队，循环很快结束。等 51 播完触发 STATE_ENDED，
                // updateNextPos 把 nowSpeak 推到 52 —— **但 52 段从未被合成**，
                // 且已无循环在跑，队列永远空着，表现为「播完一句就静音，等很久也不动」。
                //
                // 修法：推进段号后，若还有后续段落而合成循环已结束，就**重新拉起一轮**
                // （复用 play() 这条已验证的主路径，它从当前 nowSpeak 起合成到章末）。
                // 守卫避免递归：仅在「确实还有段 + 无循环在跑」时触发，且清空标志防重入。
                //
                // 12-05：判据补 `chapterFillDone`。跨章备货并入合成协程后，
                // 「协程还活着」不再等于「本章还在填」——本章填完、正在备后面几章时
                // 协程照样活着，若沿用旧判据（只看 isActive）就**永远不会自愈**，
                // 于是回到 06:20 那个「队列播空、整段死等」的老毛病。
                // 现口径：协程已死 ⇒ 自愈；协程活着但本章已填完 ⇒ 也自愈
                //（这一轮 play() 会取消跨章备货、先把本章剩下该进队列的段补上，
                //  备货随后自然重来）。
                if (!singleParagraphMode &&
                    nowSpeak < contentList.lastIndex &&
                    (synthesisTask?.isActive != true || chapterFillDone) &&
                    !resumeGuardAfterEnded
                ) {
                    resumeGuardAfterEnded = true
                    AppLog.putDebug("播放队列播空但段未合成，重新拉起合成: nowSpeak=$nowSpeak") 
                    play(affectBgm = false)
                    resumeGuardAfterEnded = false
                }
            }
            else -> {}
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        when (reason) {
            Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> {
                if (!timeline.isEmpty && exoPlayer.playbackState == Player.STATE_IDLE) {
                    exoPlayer.prepare()
                }
            }
            else -> {}
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        // 12-18：同上。旧媒体切换会 syncToParagraph 改共享段号（真机实锤把
        // 新章落点该是 0 的 readAloudNumber 改成了上一章的 3073）。
        if (isPlaybackLandingPending()) {
            AppLog.putDebug("落点在途，忽略旧媒体切换: mediaId=${mediaItem?.mediaId}")
            return
        }
        // 12-18：落点完成后仍可能有旧队列的切换事件排队到达；媒体项 tag 是
        // 建队列时的落点序号，对不上就丢弃，不能拿旧段号改新落点。
        if (!isMediaFromCurrentLanding(mediaItem)) {
            AppLog.putDebug(
                "旧落点媒体切换丢弃: mediaId=${mediaItem?.mediaId} " +
                    "tag=${mediaItem?.localConfiguration?.tag} landed=$landedPlaySeq"
            )
            return
        }
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
            itemRetryPending = false
        }
        if (mediaItem != null) {
            val mediaIndex = mediaItem.mediaId.toIntOrNull() ?: -1
            if (mediaIndex >= 0 && mediaIndex < contentList.size) {
                // 记录旧段落索引，用于计算跳过的字数触发 AI 生图切换
                val oldIndex = nowSpeak
                syncToParagraph(mediaIndex)
                // ===== 12-27（用户实报「日志页高亮有些段落后 ~1s，阅读页没事」）=====
                // 段切换的进度写盘原本只靠字幕同步循环（200ms 一拍）检测段号变化，
                // 起播到写盘平均多等 ~100ms；而 UTTS 读侧的 mtime+size 缓存年龄上限
                // 又依赖写盘新鲜度（12-27 已把 400→120ms）。这里 transition 即段起播
                // 时刻，紧跟一次 report 把起播与写盘的间隔压到 0：report 内部有同段
                // 去重，字幕循环下一拍 segNow==lastNowSpeak 会跳过，不会双写。
                // 暂停态不写（与字幕循环同一扇门）。
                if (!pause && isPlay()) {
                    reportProgress(mediaIndex)
                }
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
        AppLog.put("TTS播放错误", error)
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        playErrorNo++
        // 同一段出错只重建重试一次：从实际报错位置重建当前项并续播，不丢内容
        val currentItem = exoPlayer.currentMediaItem
        if (playErrorNo < 5 && !itemRetryPending && currentItem != null) {
            val errorPosition = exoPlayer.currentPosition
            val index = exoPlayer.currentMediaItemIndex
            AppLog.putDebug("TTS朗读出错，从实际报错位置(${errorPosition}ms)重建续播当前段")
            // 11-14 晚：解析失败（UnrecognizedInputFormatException）说明**文件本身坏了**，
            // 重建同一样东西必然再报一次（真机 20:55:20.834 与 20:55:20.908 连报两次
            // 就是这个原因）。这种坏缓存要删掉，否则每次重读都命中它、每次都报错，
            // 只能靠用户手动清缓存恢复。
            // 判定：Source error + UnrecognizedInputFormatException ⇒ 删文件 + 判下一段。
            if (isCorruptAudioError(error)) {
                deleteCorruptCacheFor(currentItem)
                exoPlayer.removeMediaItem(index)
                itemRetryPending = false
                if (exoPlayer.hasNextMediaItem()) {
                    exoPlayer.seekToNextMediaItem()
                    exoPlayer.prepare()
                } else {
                    exoPlayer.clearMediaItems()
                    updateNextPos()
                }
                return
            }
            exoPlayer.removeMediaItem(index)
            exoPlayer.addMediaItem(index, currentItem)
            exoPlayer.seekTo(index, errorPosition)
            exoPlayer.play()
            itemRetryPending = true
            return
        }
        if (playErrorNo >= 5) {
            pauseReadAloud()
        } else {
            if (exoPlayer.hasNextMediaItem()) {
                exoPlayer.seekToNextMediaItem()
                exoPlayer.prepare()
            } else {
                exoPlayer.clearMediaItems()
                updateNextPos()
            }
        }
    }

    /**
     * 播放错误是否属于「音频文件本身损坏/不可解析」。
     *
     * 这类错误重建同一个 mediaItem 没有意义（文件没变，必然再报），
     * 与「读取超时/解码抖动」那种重试一下能过去的错误要分开处理。
     */
    private fun isCorruptAudioError(error: PlaybackException): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is androidx.media3.exoplayer.source.UnrecognizedInputFormatException) return true
            // 类名匹配兜底：混淆构建下类型判断可能失效（R8 keep 未覆盖时）
            if (cause.javaClass.simpleName.contains("UnrecognizedInputFormat")) return true
            cause = cause.cause
        }
        return false
    }

    /**
     * 删除播放失败的坏缓存。只删 `.wav` 正式缓存，且必须能在缓存目录里对上
     * mediaItem 的 uri——防止误删用户其它文件。
     */
    private fun deleteCorruptCacheFor(mediaItem: MediaItem) {
        val uri = mediaItem.localConfiguration?.uri ?: return
        val path = uri.path ?: return
        if (!path.startsWith(ttsFolderPath)) return
        runCatching {
            val f = File(path)
            if (f.exists()) {
                val size = f.length()
                if (f.delete()) {
                    AppLog.put("已删除损坏的音频缓存（下次重读会重新合成）: ${f.name} ${size}B")
                }
            }
            // in-flight 登记的键是 cacheFile.absolutePath（见 cacheKey），
            // 用 File.absolutePath 清才命中，直接拿 uri.path 可能差一层前缀
            inFlightSyntheses.remove(f.absolutePath)
        }.onFailure {
            AppLog.put("删除损坏音频缓存失败: ${it.localizedMessage}")
        }
    }

    // ====== 状态推进 ======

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
            // ===== 11-19（真机 13:18:36 / 13:23:15 两连）：章末判定必须确认「真读完了」 =====
            //
            // 现场：切章后 contentList 只有 [章名, " "]（正文一段都没进来），
            // 末尾 " " 是章末标记 → 第一段音频播完 STATE_ENDED → 走到这里 →
            // nextChapter()，整章一个字没念就被跳过（两次分别只用了 255ms / 600ms）。
            // 日志铁证：那两次 newReadAloud 都打出 `readAloudNumber=2→0`
            //（段表只有 2 字的章名一项），且 `排版未完成` 一次都没打
            // ——说明不是排版慢，是段表就那样被建出来了。
            //
            // 修法：段表只剩章名时不认章末，**按未就绪处理**——不跳章、不清队列，
            // 等下一轮 play（翻页/重进/自动重试都会重新构建内容）再来。
            // 宁可少念一次，也不能把整章吞掉：用户要的是「正文什么样就读成什么样」。
            if (isContentListTitleOnly()) {
                val size = contentList.size
                AppLog.putDebug(
                    "章末判定拦下：段表只有章名（contentList=$size，" +
                        "首段=${contentList.firstOrNull()?.take(12)}），不跳章，等正文就位"
                )
                // 队列已空：停止播放等重来，避免空转刷屏
                playIndexJob?.cancel()
                // 自愈：延迟重播一次。play() 会重新读 curTextChapter 重建 contentList，
                // 正文一旦就位就能正常念；有上限，防止源站真给不出正文时无限空转。
                if (titleOnlyRetryCount < TITLE_ONLY_RETRY_MAX) {
                    titleOnlyRetryCount++
                    val attempt = titleOnlyRetryCount
                    AppLog.putDebug(
                        "章末判定拦下后 ${TITLE_ONLY_RETRY_DELAY_MS}ms 重播" +
                            "（第 $attempt/$TITLE_ONLY_RETRY_MAX 次）"
                    )
                    lifecycleScope.launch(Dispatchers.Main) {
                        delay(TITLE_ONLY_RETRY_DELAY_MS)
                        play(affectBgm = false)
                    }
                } else {
                    titleOnlyRetryCount = 0
                    AppLog.put("章末判定连续 $TITLE_ONLY_RETRY_MAX 次只拿到章名，停止自动重播" +
                        "（本章内容可能源站未返回，请手动翻页或换源）")
                }
                return
            }
            // ===== 12-12（真机 11:56:55 / 11:58:45 两连跳章）：接回切章保护闸 =====
            //
            // 12-12 上午用户报「读完第 3 章直接跳到第 5 章开头」，日志逐毫秒对得上：
            //   11:58:45.247 第3章播完 → nextChapter() 切到第4章 + resumeReadAloud()
            //   11:58:45.258 打出「章节末尾静音占位符」（播的是**第3章段表末尾那个 " "**，
            //                因为 resumeReadAloud 只发状态、不重建 contentList）
            //   11:58:45.542 空标记播完 → STATE_ENDED → 又判章末 → 再跳一次 → 第5章
            // 第4章整章一个字没念。与 11-19 13:18:36 那次是同一个病。
            //
            // 真根因不是这套逻辑写错了，而是它**从未进入交付线首父链**：
            // BaseReadAloudService 里 chapterSwitchGuardUntilMs / tryRebuildAfterChapterSwitch()
            // 都还在（8 处引用），但 TTS / Http 两个子类的 updateNextPos 末段与
            // nextChapter 里那两处调用点一个都没有——全仓 grep 只剩 Base 的定义，
            // 于是闸永远不判，日志里连「切章保护」一行都搜不到
            //（12-12 全天 appLog 实测：0 行）。
            //
            // 为什么会这样（12-12 复核核实过的 git 事实，**别照旧注释那样说成「丢了」**）：
            //   · 首父链上 -S 该符号只有本笔（0dc5b61c），此前计数恒为 0
            //     ⇒ 没有「被删掉」的那一步，「丢失」这个说法不成立。
            //   · 27cf58dd「merge: 把 master 历史并入交付线（-s ours，不取任何内容）」
            //     两父 753dc2c5 / 6e86b7ec，树全取 p1；旧 master 侧（6e86b7ec）树里
            //     TTS=3 / Http=1 处调用点是**接着的**，被这次 -s ours 剔出了树外。
            //   · 6ce21228（接线那笔）不在首父链上，只经 27cf58dd 第二父进入历史；
            //     e50b9ad3 本身**在**首父链上（pickaxe --first-parent 命中它），
            //     只是它只改了 BaseReadAloudService.kt 一个文件（+104 行）——「半截」属实。
            //
            // 这里先问闸：段表章号 ≠ 当前章 ⇒ 不跳章、等 newReadAloud 把段表换掉。
            if (tryRebuildAfterChapterSwitch()) {
                // 不 cancel playIndexJob：那一轮已经播完（走到末段才会来这儿），
                // 取消只会误伤 400ms 后补发的那次
                return
            }
            nextChapter()
            return
        }
    }

    override fun nextChapter() {
        val currentBook = ReadBook.book
        val currentChapter = textChapter?.chapter
        val currentChapterIndex = ReadBook.durChapterIndex

        // 11-19 21:4x 加：切章前**清空播放队列里的旧章残留**。
        //
        // 背景（真机 18:21:30 / 20:15 反复复现）：切章是「先播完末段→STATE_ENDED→
        // updateNextPos→nextChapter」，而 ExoPlayer 队列里往往还排着旧章末尾那个
        // " "（章末静音占位符）。它一旦在切章之后才被播出去，就再触发一次
        // STATE_ENDED → 又判一次章末 → 连跳两章。
        // 旧章的东西已经不该再出声，这里直接停播+清队列，让「旧章尾巴」根本播不到。
        //
        // 为什么放在 moveToNextChapter 之前：那时段表还是旧章（contentList 未重建），
        // 清掉不会伤到新章任何音频；新章的合成与入队由随后的 newReadAloud 从头来。
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        resetPlayerOutputVolumeAfterStop()
        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()

        // 切换章节前重置AI生图状态，新章节 sceneIndex 从0开始，避免跨章 sceneIndex 错位导致缓存/保存错乱
        resetAiImageState()
        // 先切换章节，再触发朗读，避免 resumeReadAloud 时 contentList 还是旧章节内容
        ReadBook.upReadTime()
        AppLog.putDebug("${currentChapter?.title} 朗读结束跳转下一章并朗读")
        isAutoSwitchingChapter = true
        // 12-12：切章即开保护窗口（与 11-19 的原设计一致）。
        // 这道窗口与上面 updateNextPos 里的判据配套：resumeReadAloud() 只发状态、
        // 不重建 contentList，从这一刻到下一次 newReadAloud 之间，旧章段表末尾那个
        // " "（章末标记）若被播完就会再判一次章末 → 连跳两章。开窗后该判定被拦住。
        // 窗口只负责**上限**（5s 超时落回原逻辑），不会永久不跳章。
        beginChapterSwitchGuard()
        val hasNext = ReadBook.moveToNextChapter(true)

        postEvent(EventBus.READ_ALOUD_CHAPTER_CHANGED, ReadBook.curTextChapter?.title ?: "")

        if (AppConfig.autoMergeAudioOnChapterEnd && currentBook != null && currentChapter != null) {
            Coroutine.async {
                HttpTtsAudioCache.mergeChapterAudioAuto(currentBook, currentChapter, currentChapterIndex, this@TTSReadAloudService)
            }
        }

        if (hasNext) {
            // 切章时的「取消旧分析 + 按新章号重新排期」已由 ReadBook 的统一钩子完成。
            // 这里不能再取消：moveToNextChapter 内部已经同步启动新一轮分析，
            // 在此取消会把刚排出来的新任务杀掉，朗读自动换章就永远处理不了后续章节。
            // ===== 12-12（复核 B 实证）：删掉这处 force 落盘 =====
            // 旧注释「自动切章不会走 newReadAloud，所以必须在这里补落盘」是错的。
            // 实测链路（appLog 12-12 01:53:13.159 三行紧邻）：
            //   moveToNextChapter → curPageChanged → readAloud → ReadAloud.play
            //   → onStartCommand(play) → newReadAloud → force 落盘(2222) → play()
            // 即 newReadAloud 已保证「先落盘、再合成」，本处是冗余第二份；
            // 保留只会每切一章多一次全量重算（读 5 章正文 + 正则 + 写盘）并排队等锁，
            // 反而拖慢首段。prevChapter 从来没有这行，也一直正常。
            // 跨章接续：上一章放到一半的歌，本章接着放后半段
            recordBgmChapterStart(ReadBook.durChapterIndex)
            resumeReadAloud()
        } else {
            stopSelf()
        }
    }

    // ====== 字级进度同步（完全复制转发器）======

    private fun upPlayPos() {
        playIndexJob?.cancel()
        if (isPlaybackLandingPending()) return
        val textChapter = textChapter ?: return
        playIndexJob = lifecycleScope.launch {
            if (isPlaybackLandingPending()) return@launch
            upTtsProgress(readAloudNumber + 1)
            if (exoPlayer.duration <= 0) {
                return@launch
            }
            val segLength = contentList[nowSpeak].length
            if (segLength <= 0) {
                return@launch
            }
            // ===== 11-13 深夜：翻页改为「追踪字」驱动（用户令「你就做到追踪字翻页」）=====
            //
            // 旧实现的问题：只在「本段内字数 i 越过下一页起点」时翻一次页，
            // 且 i 的起点由播放进度倒推、终点是段末。一旦跨页点正好落在段尾/段交界，
            // 或播放中途重启，i 走不到那个值 —— 页就不翻，屏幕停在第 N 页而声音已进第 N+1 页。
            //
            // 现改为**每 tick 都按真实播放位置算一次『章节内绝对位置』**：
            //   absPos = readAloudNumber + (真实播放进度换算的字数)
            // 再让 followPageFor() 把 pageIndex 追平到 absPos 所属那页。
            //
            // 与参考版（墨听 syncPageForProgress）对照：
            //   翻页判据的**思路**一致（按绝对位置追平页码、往后翻用 >=）；
            //   但边界口径有一处**刻意不同**，见 followPageFor 的注释。
            // 架构差异（不能照抄的部分）：墨听走系统 TTS，能用 onRangeStart 拿到真实字偏移；
            // U阅 走 ExoPlayer 播音频文件，没有 onRangeStart，只能用播放进度换算。
            // 故这里**每次循环都重读 exoPlayer.currentPosition**，而不是用固定的 delay(sleep)
            // 累加推算——累加会随时间漂移，重读真实位置不会。
            //
            // ===== 11-14（用户令「给口令」）：高亮与翻页拆开喂 =====
            //
            // 真机症状（用户实报）：「高亮不对准，错位一两段，然后又校准恢复」。
            // 根因：本循环的 absPos 是**线性估算**（段长×播放进度比例）——声音和字数
            // 不是均匀对应（标点停顿、数字念得慢、段尾静音），估算在段内漂，漂过段
            // 边界时 upTtsProgress(absPos) 把**别的段的位置**推给了高亮，红字就画到
            // 隔壁段；下一段切换时 upPlayPos 开头那笔精确值（readAloudNumber+1，
            // 段表累加，必然对）接管，又弹回来。时序迟滞治不了「指错」。
            //
            // 修法（用户拍板「整段常亮」）：**高亮只吃精确口径**——tick 里不再调
            // upTtsProgress（TTS_PROGRESS 全仓唯一消费方就是界面高亮），段切换时
            // 开头那笔精确值照推，红字整段常亮、绝不指错段。
            // 线性估算**只留给 followPageFor 翻页**：页跟随本来就该平滑，且页翻错
            // 会被下一 tick 立即拉回，用户不盯页看红字，漂移无感。
            while (isActive) {
                if (isPlaybackLandingPending()) break
                val position = exoPlayer.currentPosition
                val duration = exoPlayer.duration
                if (duration <= 0) break
                // 本段内已播到第几个字（按播放进度线性换算）。
                // ⚠️ position/duration 都是 Long，整式结果是 Long——必须显式 toInt()，
                // 否则 absPos 被推断成 Long，传给 followPageFor/upTtsProgress（均收 Int）
                // 直接编译错（CI 实锤 1029:81 / 1031:31 / 1032:31）。
                val playedChars = (segLength * position / duration)
                    .toInt()
                    .coerceIn(0, segLength)
                val absPos = readAloudNumber + playedChars
                followPageFor(absPos, textChapter)
                // 段已播完就退出，让下一段自己的 upPlayPos 接手
                if (playedChars >= segLength) break
                delay(60L)
            }
        }
    }

    /**
     * 11-13 深夜：把 pageIndex / 屏幕页追平到「absPos 所在的那一页」。
     *
     * 与旧实现的区别：旧代码假设「一次最多翻一页、且只在跨页那一刻翻」；
     * 这里允许**连续翻多页**（长段跨三页也能跟上），也允许**往回翻**
     * （播放进度估算抖动时不至于卡住）。
     * 每翻一页都同步 pageIndex 并驱动界面换页，两者必须一起动——
     * 只改 pageIndex 不改界面就会出现「页没变但高亮跳了」。
     *
     * 边界口径（**与墨听不完全相同，这里是我踩过的坑**）：
     *   往后翻 `absPos >= getReadLength(pageIndex+1)`（到达页首即翻）
     *   往回翻 `absPos <  getReadLength(pageIndex)`（**严格小于**）
     *
     * ⚠️ 为什么往回翻不能用墨听的 `<=`：墨听那两处循环是分开在不同上下文里调用的
     *（onStart / onRangeStart / syncPageForProgress），从不连在一起跑。
     * 而我这里是同一个函数里先后执行两段循环，若两边都用「含等号」：
     *   absPos 正好等于页首时 → 前一段翻到下一页、后一段立刻翻回来，
     *   下一 tick 再翻过去……**来回振荡**，界面疯狂闪。
     * 实测八种边界场景验证过：改用严格小于后，absPos==页首只往前翻一次、不再回弹。
     *
     * 上限 64 页防御异常数据导致的死循环；正常一段最多跨 2~3 页。
     */
    private fun followPageFor(absPos: Int, textChapter: TextChapter) {
        var flipped = false
        var guard = 0
        while (pageIndex + 1 < textChapter.pageSize
            && absPos >= textChapter.getReadLength(pageIndex + 1)
            && guard++ < 64
        ) {
            pageIndex++
            ReadBook.moveToNextPage()
            flipped = true
        }
        guard = 0
        while (pageIndex > 0
            && absPos < textChapter.getReadLength(pageIndex)
            && guard++ < 64
        ) {
            pageIndex--
            ReadBook.moveToPrevPage()
            flipped = true
        }
        // 11-14 晚（用户实报「第 2 页末尾的半截段自然朗读到翻页后，后半截没有红字」）：
        // 翻页后**必须补推一次高亮**，否则翻过去那半截永远不亮。
        //
        // 为什么：高亮（TTS_PROGRESS）只吃两笔精确值——upPlayPos 开头的
        // readAloudNumber+1，和段切换。ba5df9f 把 tick 里的估算推送删掉后，
        // **段内跨页就没有任何高亮事件了**：
        //   · 覆盖了本页的旧高亮被 moveToNextPage → removePageAloudSpan() 清掉
        //     （它假设翻页后马上会重新推，见 TextPageFactory.nextPage 的注释）；
        //   · 而本段是跨页段，段还没结束 ⇒ upPlayPos 不会重进 ⇒ 不会重推；
        //   · 于是新页上一个 isReadAloud 都没有 ⇒ 整段后半截无红字。
        // 自然朗读只有「段切换」时才会补齐，所以症状恰好是「翻页那一下之后到本段
        // 结束前都不亮，下一段开始又正常」。
        //
        // 推的值必须是**当前页内**的位置——这里传 absPos（估算的本章绝对位置），
        // 它由上面两段循环的不变式保证落在当前页区间内
        //（往后翻：页起点 ≤ absPos < 下一页起点；往回翻：同理）。
        // ⚠️ 绝不能传 `readAloudNumber + 1`（段真实起点）：跨页段的段起点在**上一页**，
        // 而消费端 ReadBookActivity 收到 TTS_PROGRESS 第一句就是
        // `ReadBook.durChapterPos = chapterStart`，再用 durPageIndex 反查页——
        // 传段起点会把页面翻回上一页，触发 curPageChanged → fromPageTurn
        // → 在跨页段两侧来回翻，死循环（newReadAloud 注释里记过同一个坑）。
        // absPos 落在当前页内 ⇒ 反查页仍是本页 ⇒ 不翻页；
        // 高亮落点 = absPos − 页起点，而 upPageAloudSpan 会从落点行向回扩到段首、
        // 向后扩到段末，故本页这半截整段点亮。
        if (flipped) {
            // +1 与段开头那一笔 `upTtsProgress(readAloudNumber + 1)` 保持同一口径。
            // 但要再夹一道「别等于下一页起点」：消费端会把这个值直接写进
            // ReadBook.durChapterPos 并按它反查页，等于下一页起点就会让界面提前
            // 翻过一页（声音还没到），所以钳到下一页起点 −1。
            val nextStart = if (pageIndex + 1 < textChapter.pageSize) {
                textChapter.getReadLength(pageIndex + 1)
            } else {
                Int.MAX_VALUE
            }
            // 下限也夹一次：页表异常时 nextStart−1 可能小于本页起点，不能让 anchor
            // 掉到上一页去（否则又变成"翻回上页"）。
            val anchor = maxOf((absPos + 1).coerceAtMost(nextStart - 1), textChapter.getReadLength(pageIndex))
            upTtsProgress(anchor)
        }
    }

    // ====== 字幕同步 ======

    private fun startSubtitleSync() {
        if (subtitleSyncJob?.isActive == true) return
        subtitleSyncJob = lifecycleScope.launch {
            while (isActive) {
                // ===== 12-15（用户实报「正在朗读标记仍会突然消失」）：段报告挪出「出声」门 =====
                //
                // 旧结构把 report() 放在 `if (!pause && exoPlayer.isPlaying)` 里：暂停恢复、
                // 跳段/切章后，新段要等第一帧音频**真正出声**才写盘；这段等待可能好几秒
                // （等合成/缓冲），读方（UTTS）15 秒判过期后「正在朗读」高亮/跟随/复位键
                // 就整段消失。现在只要服务在播且未暂停：段号一变就报，不等声音；
                // 字幕更新/音效这类只能跟声音走的逻辑仍留在 isPlaying 门内。
                if (!pause && isPlay()) {
                    val segNow = nowSpeak
                    if (segNow != lastNowSpeak) {
                        prepareSubtitles()
                        reportProgress(segNow)
                        lastNowSpeak = segNow
                        lastProgressHeartbeatMs = System.currentTimeMillis()
                    }
                    // 心跳：4 秒一跳（读方 STALE_MS=15s，留 11 秒余量）。
                    // 主路径是首轮 report 重写 playing=true（play()/resume 都会复位
                    // lastNowSpeak）；revive=true 是兜底——report 写失败/文件被外部删时
                    // 靠它复活（见 ReadProgressFile.touch 注释）。
                    val nowHb = System.currentTimeMillis()
                    if (nowHb - lastProgressHeartbeatMs >= PROGRESS_HEARTBEAT_MS) {
                        if (!io.legado.app.help.ReadProgressFile.touch(revive = true)) {
                            // 文件被清/写失败时 touch 补不回来，而段号没变又不会再走
                            // 上面的 report 分支——这里直接用当前段强制补写一次
                            //（force=true 跳过同段去重，否则 touch 失败后 report 也会被挡）。
                            reportProgress(segNow, force = true)
                        }
                        lastProgressHeartbeatMs = nowHb
                    }
                    if (exoPlayer.isPlaying) {
                        // 段内笔变化 → 只刷新 subIndex（整段字段上面已写过）
                        if (segNow == lastNowSpeak) {
                            val subNow = currentSubIndex(segNow)
                            if (subNow != lastSubIndex) {
                                lastSubIndex = subNow
                                io.legado.app.help.ReadProgressFile.reportSubIndex(
                                    // 12-15：章序与 report() 同源（段表属于哪一章），
                                    // 旧值用 ReadBook.durChapterIndex，切章窗口里会与
                                    // report 写的章号打架，subIndex 因此被读方丢弃。
                                    if (contentListChapterIndex >= 0) contentListChapterIndex
                                    else ReadBook.durChapterIndex,
                                    segNow, subNow, currentPenCount(segNow)
                                )
                            }
                        }
                        updateSubtitle()
                        // 检查并触发音效
                        checkAndPlayEffects(exoPlayer.duration, exoPlayer.currentPosition)
                    }
                }
                delay(200)
            }
        }
    }

    /**
     * 12-15：把「当前段播放进度」整体写盘。
     *
     * 段切换与心跳补写**共用这一份参数**——章序/总段数/正文/书章/缓冲/笔号必须逐项一致；
     * 各写一套必然漂移（历史教训：章序与段表不同源，导致「正在朗读」对不上卡）。
     */
    private fun reportProgress(segNow: Int, force: Boolean = false) {
        io.legado.app.help.ReadProgressFile.report(
            // ===== 12-12（用户报「日志章节判断不准、正在朗读对不上」）：章序与段表同源 =====
            //
            // 旧写 `ReadBook.durChapterIndex`：那是**当前播放章**，段表却可能还是
            // 上一章的（切章空窗——`resumeReadAloud()` 只发状态不重建段表）。
            // 于是这份快照四个字段互相打架：
            //   chapterIndex = 新章（如第5章）
            //   chapterTitle = 段表所属章（第3章）
            //   segIndex / segText / totalSegs = 第3章段表里的东西
            // UTTS 日志页拿 chapterIndex 画「第N章」（TtsLogScreen.kt:2876），
            // 又拿「段号+章名」去锚「正在朗读」卡（LogScreen.kt 的 matchesSeg）⇒
            // 显示第5章、锚的却是第3章的卡，就是用户看到的「对不上」；
            // 顺带 `synthChapterIndex != chapterIndex` 那几处交叉判断也会误判。
            //
            // 本函数其余字段全部来自 contentList / textChapter，章序也必须同源，
            // 统一取「段表建于第几章」；未建过表（-1）才退回当前章。
            // 正常播放时两者恒等，行为不变；只在切章窗口里有差别，而那正是要修的。
            if (contentListChapterIndex >= 0) contentListChapterIndex
            else ReadBook.durChapterIndex,
            segNow,
            // 12-05：与 UTTS 日志分母同源（真实段数，不含末尾章末占位段）。
            // 旧口径 contentList.size 把那个「 」占位段也算进总段数，
            // UTTS 进度行的分母因此比日志卡上的分母大 1，两个数各拍一个。
            (contentList.size - 1).coerceAtLeast(0),
            contentList.getOrNull(segNow).orEmpty(),
            // 11-23 21:5x：书名/章名与段表同源（黄条指错书的根治）。
            // bookName 来自 readAloudBookName（与 textChapter 同一次快照，
            // bookUrl 对不上时为空串=UTTS 不显示黄条）；chapterTitle 就是
            // 本服务段表所属那一章的标题，不再让读方另读 ReadBook.curTextChapter。
            readAloudBookName,
            // ===== 12-14（用户实报「正在朗读那条日志偶尔消失」）：章名改用显示章名 =====
            //
            // 旧值取 `textChapter.chapter.title`（**原始**章名），而日志行那一侧的
            // 章名是 `displayTitleOfCurrentChapter()`（替换规则 + 引号修复后的
            // **显示**章名，见 12-05 那次同源修复）。
            // UTTS 侧 matchesSeg 的判据是「段号相等 **且** 章名相等」——
            // 只要这本书配了改标题的替换规则（或开了引号修复），两个字符串
            // 就不相等 ⇒ 当前段一张卡都匹配不上 ⇒「正在朗读」高亮、跟随锚点、
            // 复位浮钮一起消失，且**只在有替换规则的书上复现**，正是用户说的
            // 「偶尔消失、不清楚怎么触发」。
            // 缓存键仍用原始章名（改它会让全量缓存失效，见 synthesizeSingle），
            // 这里只统一**上报给日志页**的那一份。
            displayTitleOfCurrentChapter()
                .ifBlank { textChapter?.chapter?.title ?: textChapter?.title ?: "" },
            // 12-04 补回：段切换时同步刷新缓冲段数。
            // 不传的话数字会卡在旧值上，而 UTTS 是拿它往**新播放位置**上画的，
            // 越听越偏（长段更明显，只靠 15s touch() 续命时整段纹丝不动）。
            // 算不出来时 countBufferedAhead 返回 -1 = 保持旧值不动。
            //
            // ===== 12-06 修：**同步算好，与播放位置同一次写盘** =====
            //
            // 旧写法这里传 -1（=本笔不动这个字段），数字靠另一笔异步
            // `reportBufferedAhead()` 补写。于是有一个必然的错位窗口：
            // 段号先跳到新段、缓冲数还停在上一个段号算出来的值 ⇒
            // UTTS 拿「新播放位置 + 旧缓冲数」画，**数字永远偏小一段**。
            // 用户报的「缓冲段数总是有误差」有一半来自这里。
            //
            // 口径重定后 countBufferedAhead 已是 O(1) 减法，12-04 时代
            // 「扫 400+ 次 stat 会卡主线程 0.5~2 秒」的前提已不存在，
            // 直接算完随 report 一起落盘，两字段天然同一时刻。
            // 返回 -1（算不出）时 report 内部仍按「本笔没算」处理，保持旧值。
            countBufferedAhead(segNow),
            // 12-09（点卡起读）：当前播到本段**第几笔**。
            // 按播放毫秒位置对照旁挂表（SegMapFile）：落在哪一笔的
            // [startMs, endMs) 区间就是第几笔。表缺失/单笔段 = 0（段首笔）。
            // UTTS 日志页按 (segIndex, subIndex) 只点亮那一张卡，
            // 不再整段全亮。缓存文件名与写入侧同键（getCacheFileForText 口径）。
            // 12-17：起播笔号以命令为准（startPenIndex）；毫秒反推只在没有命令笔号时用。
            // 起播瞬间 position=0，反推恒得 0 → UTTS 先亮第 1 张再跳到实际那笔。
            (if (startAtMs > 0 && startAtMsSeg == segNow && startPenIndex >= 0) {
                startPenIndex
            } else currentSubIndex(segNow)).also { lastSubIndex = it },
            // 12-09（复核建议 ⑨）：本段笔数，UTTS 只点亮最后一轮那几张卡
            currentPenCount(segNow),
            // 12-15：心跳兜底强制重写（跳过同段去重）
            force = force,
        )
    }

    /**
     * 停掉字幕/心跳循环。
     *
     * @param clearProgress 是否动 `readProgress.json`（内部重启如 prev/next/seek 传 false）
     * @param stoppingForGood 12-17：`clearProgress=true` 时，这次是**真停止**（true）还是
     *   **暂停**（false）。两者对读方的含义完全不同：
     *   · 停止 → 读数作废，吸顶进度行立刻收；
     *   · 暂停 → 读数保留，吸顶进度行继续显示（标「已暂停」）。
     *   调用点只有两个，各自显式传：`onDestroy` 传 true、`pauseReadAloud` 传 false。
     *   默认 true = 停止（更保守：宁可收掉，也不让过期读数挂在吸顶）。
     */
    private fun stopSubtitleSync(
        clearProgress: Boolean = true,
        stoppingForGood: Boolean = true,
    ) {
        subtitleSyncJob?.cancel()
        subtitleSyncJob = null
        effectCalcJob?.cancel()
        effectCalcJob = null
        // 12-04 复核补：异步刷缓冲数的任务也要一起停——否则停止朗读后它算完
        // 还会调 reportBufferedAhead()，把 bufferedAheadSegs 写回一个「刚清空」
        // 的进度文件里，日志页那条「正在朗读」可能因此复活成幽灵行。
        bufferedRefreshJob?.cancel()
        bufferedRefreshJob = null
        lastNowSpeak = -1
        lastSubIndex = 0
        currentSubtitles = emptyList()
        currentSubtitleCharRanges = emptyList()
        currentParagraphTotalChars = 0
        // 11-14：停止/暂停时立刻把 playing 置 false——否则 UTTS 要等 15 秒超时
        // 才知道「不在播了」，日志页那条「正在朗读」会挂着旧内容不动。
        // 12-15：内部重启（prev/next 段落、进度条 seek）**不清**——它们紧接着 play()，
        // 清一次会让「正在朗读」在等新段出声的整段时间里消失（用户实报的突然消失）。
        // 真正的停止走 onDestroy（clearProgress=true），暂停走 pauseReadAloud（true）。
        //
        // ===== 12-17（用户口径「暂停保持，不朗读就不要」）：两个语义分开写 =====
        // 传入 clearProgress=true 的调用点只有两个，语义本来就不同：
        //   · pauseReadAloud() → 暂停，读数要留着（吸顶进度行继续显示）；
        //   · onDestroy()      → 停止，读数作废（吸顶进度行立刻收）。
        // 由调用方显式声明是哪一个，别在这一层猜。
        if (clearProgress) {
            if (stoppingForGood) io.legado.app.help.ReadProgressFile.clear()
            else io.legado.app.help.ReadProgressFile.pause()
        }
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
            val rate = (AppConfig.ttsSpeechRate + 5).coerceAtLeast(1)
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

        val textChapter = textChapter ?: return
        val totalChapterChars = textChapter.getContent().length.coerceAtLeast(1)
        val paragraphReadChars = (ratio * currentParagraphTotalChars).toInt()
        val currentTotalRead = readAloudNumber + paragraphReadChars
        val progress = (currentTotalRead.toFloat() / totalChapterChars * 1000)
            .toInt()
            .coerceIn(0, 1000)
        postEvent(EventBus.READ_ALOUD_CHAPTER_PROGRESS, progress)
    }

    // ====== 静音超时检测 ======

    private fun checkSilentPlay() {
        silentPlayCheckJob?.cancel()
        val currentFileName = exoPlayer.currentMediaItem?.mediaId
        if (currentFileName != null && isSilentFile(currentFileName)) {
            silentPlayCheckJob = lifecycleScope.launch {
                delay(200L)
                try {
                    if (exoPlayer.playbackState == Player.STATE_READY && exoPlayer.playWhenReady
                        && exoPlayer.currentMediaItem?.mediaId == currentFileName
                        && isSilentFile(currentFileName)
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
                } catch (_: Exception) {}
            }
        } else {
            silentPlayCheckJob?.cancel()
        }
    }

    // ====== 跨章节备货（12-05 并入主合成协程）======

    /**
     * 12-05（用户令「缓存从当前朗读段一直不停到预加载章末尾」）：
     * 从下一章起逐章备货，**只落缓存、不进播放列表**。
     *
     * 由 [play] 的合成协程在本章备完后**直接调用**（不再是独立协程），
     * 因此：
     *   · 与本章补货天然串行，永远不会再与播放链抢同一段（12-05 21:18 实录
     *     026 第 31 段被双链重复提交 5 次的问题就此消失）；
     *   · 每次 play() 都会取消重建这条协程——与旧行为一致（旧 preloadJob 同样
     *     被取消），但**不再有「第二段链从章末才开跑」的时序问题**：本章内它
     *     也在跑，翻页重建后从当前位置继续往后备即可。
     *
     * 其余口径（12-04 X2 在途去重、显式报章序/分母）原样保留。
     */
    private suspend fun preloadSubsequentChapters() {
        val book = ReadBook.book ?: return
        // ===== 12-14 修（用户实报「第12章还没合成完，日志就打第13章【书章就绪】」）=====
        //
        // ## 病象（真机 08:35:43 逐行对得上）
        //   08:35:43.160 第11章播完 → moveToNextChapter 切到第12章 → play()
        //   08:35:43.176 「章节末尾静音占位符」← 播的是**第11章段表**末尾那个 " "
        //   08:35:43.322 提交 `PRELOAD_..._1_0 text=第13章 病态美丽` ← 第12章一段都没合成
        //   08:35:43.425 「切章保护：段表仍属于第11章（当前第12章）」← 闸自己也认了没跟上
        // 于是规则在合成「第13章标题」时宣告第13章，日志页把这条行归到第13章块，
        // 吸顶跟着跳到第13章——而第12章 75 段只备了 3 段。
        //
        // ## 根因不是备货逻辑，是**它在本章还没真正开始合成时就被调用了**
        // play() 起的合成协程拿到的是**上一章的段表**（contentList 尚未重建），
        // 主循环 `for (i in nowSpeak until endIndex)` 扫的全是旧章缓存命中（秒回），
        // 扫完就判「本章已备完」→ 直接跨章备货；而 `durChapterIndex` 已经是新章
        // ⇒ currentIdx 取到新章、再 `+1` 就整整跳过一章。
        //
        // ## 修法：段表不属于当前章 ⇒ 让路（复用 countBufferedAhead 的同源判据）
        // 该判据全仓已有（`contentListChapterIndex != ReadBook.durChapterIndex` 即
        // 切章窗口内、数据不可用），这里不另造口径。
        // 先**等一下**再判：切章时 UI 的 curPageChanged 往往已经发过一次 play()，
        // 段表会被那一轮重建；给它一拍就不用白让一轮（等不到才真让路）。
        // 让路时把 `chapterFillDone` 还原成 false——语义必须如实「本章没备完」，
        // 否则 onPlaybackStateChanged 的自愈守卫会以为在备后面几章而不救这次切章。
        // ⚠️ 判据复用 Base.isContentListStale()，**不自己只比章号**。
        // 12-14 复核实测抓到过这个缺口：换书后章号重新从 0 数，旧书第5章与新书第5章
        // 章号相等 ⇒ 只比章号会误判「段表已跟上」，于是主循环扫旧书缓存秒回、又跳过整章，
        // 与实报的病同一形态，只是触发面从「切章」变成「换书」。
        // 那条判据在 Base 里本来是「先比书、再比章号」（12-12 就为这件事补过），
        // 一份判据只能有一个定义处，故把 isContentListStale() 放宽成 protected 后直接复用。
        var staleWaitedMs = 0L
        while (isContentListStale() && staleWaitedMs < PRELOAD_STALE_MAX_WAIT_MS) {
            delay(PRELOAD_STALE_WAIT_MS)
            staleWaitedMs += PRELOAD_STALE_WAIT_MS
        }
        if (isContentListStale()) {
            AppLog.putDebug(
                "跨章备货让路：段表属于「${contentListBookUrl}」第${contentListChapterIndex + 1}章，" +
                    "当前是「${ReadBook.book?.bookUrl ?: ""}」第${ReadBook.durChapterIndex + 1}章，" +
                    "本章还没真正合成，跳过本轮备货（已等 ${staleWaitedMs}ms）"
            )
            chapterFillDone = false
            return
        }
        val currentIdx = ReadBook.durChapterIndex
        val limitChapter = AppConfig.audioPreDownloadNum

        for (offset in 1..limitChapter) {
            // 12-05：本函数现在是没有 CoroutineScope 接收者的 suspend 函数，
            // `ensureActive()` 取不到接收者 ⇒ 显式用当前协程上下文。
            currentCoroutineContext().ensureActive()
            val nextIdx = currentIdx + offset
            val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, nextIdx)
                ?: continue

            // 标题统一取 data.json 首行同口径：替换规则 + 双引号修复。
            // 后续章节可能没有 TextChapter，不能依赖当前页排版或原始 chapter.title。
            val segmentTitle = AiCacheFileUtil.chapterCacheTitle(book, chapter)
            // 12-04：段表构建抽到 buildPreloadSegments()，与缓冲计数共用同一口径
            //（口径分叉会让缓存键 index 对不上，预加载白合成、缓冲数数不准）。
            val segments: List<String> = buildPreloadSegments(book, chapter, segmentTitle, offset)
                ?: continue

            if (segments.isEmpty()) continue
            // 12-06：跨章累加要用「中间章整章段数」，合成时顺手记下，
            // 免得将来为了拿段数去重解析正文（ContentProcessor 正则，主线程杀手）。
            chapterSegCount[nextIdx] = segments.size

            // 12-22：跨章备货与播放路径同一口径——规则入参先剥标签/内嵌 JSON。
            // 段表本身留着原文（缓存键、段号都与播放路径对齐），只把「念出来的字」交出去。
            val speakSegments: List<String> = segments.map { purifySpeakText(it) }
            for (i in segments.indices) {
                currentCoroutineContext().ensureActive()
                val rawText = segments[i]
                val text = applyTtsScripts(
                    speakSegments[i],
                    paragraphIndex = i,
                    chapterTitle = segmentTitle,
                    chapterParagraphs = speakSegments
                )
                if (AppPattern.isNotReadAloud(text)) {
                    // 12-07 复核补：纯符号段**已备**（静音文件本地随时可得），占一个段位。
                    // 这里原来直接 `continue`，跨章预下载碰到纯符号段就不记账 ⇒
                    // 缓冲数少算。与主循环/`synthesizeSingle` 两处同口径。
                    markSegmentPrepared(currentIdx + offset, i)
                    continue
                }

                val cacheFile = getCacheFileForText(rawText, i, segmentTitle)
                if (cacheFile.exists() && cacheFile.length() > 0 && isUsableCacheFile(cacheFile)) {
                    // ===== 12-07 复核补：**跨章预下载的缓存命中必须记账** =====
                    //
                    // 原来这行直接 `continue`。而这条分支**根本不进 `synthesizeText`**
                    //（记账入口），于是「重听一本已缓存的书」时跨章预下载一段都不记账
                    // ⇒ 缓冲数明显偏小。这是本轮复核揪出的第三、四处漏记账点
                    //（前两处在主合成循环，12-06 那轮 `grep return cacheFile` 抓不到）。
                    //
                    // 章序用 `currentIdx + offset`（预下载章），不是播放章。
                    markSegmentPrepared(currentIdx + offset, i)
                    continue
                }
                // 12-04（X2 修）：**在途/冷却中的段不重提**。
                // 现场（12-04 04:02:19–51，用户连点 6 次播放）：同一段
                // 「村子最后边的牛棚…」被预下载提交 6 次，UTTS 每次都真去合成，
                // 前 5 次全部回「已取消」——纯白烧合成时间。
                //
                // 根因不是去重表缺失（inFlightSyntheses 早就盖住这个 key），
                // 而是**每次 play() 都 preloadJob.cancel() 再从头重扫**，
                // 上一笔被 -3 掐掉后进 canceledAt 冷却，但冷却只有 1.2s，
                // 而重扫从头走到这一段要几秒 ⇒ 冷却早已过期 ⇒ 判「没在合」重提。
                // 结果：每点一次播放，就把已提交过的段重新烧一遍。
                //
                // 修法：预下载这一侧不看时间窗，直接看「这笔到底有没有在飞」。
                // 在途登记仍在 ⇒ 跳过（有人正在合，等它落盘即可）。
                // 两者都不在 ⇒ 正常提交。
                //
                // ⚠️ 12-04 复核修正：**不能**用 canceledAt 做跳过判据。
                // 起初我写了 `if (canceledAt.containsKey(path)) continue`，
                // 以为冷却记录「会被清掉」——查证后是错的：
                //   · 取消分支（catch CancellationException）写 canceledAt 后**直接 throw**，
                //     跳过下面的 inFlightSyntheses.remove / canceledAt.remove；
                //   · canceledAt 唯一的清理点是 `synthesizeText()` 开头的惰性复查，
                //     **只有该段再次被播放请求时才会走到**。
                // 于是：某段在预下载途中被 play() 掐掉后，若用户再没读到这里
                // （跨章预下载的段经常如此），canceledAt 永久残留 ⇒ 我这条判据
                // 会把它**永久排除**在预下载之外 ⇒ 该段缓存永远不再生成。
                // 冷却窗口本身只有 1.2s，拿它挡预下载既不必要（时间窗已过期）
                // 又有残留风险，故只保留「在途」这一条。
                if (inFlightSyntheses.containsKey(cacheFile.absolutePath)) continue

                val utteranceId =
                    "$PRELOAD_UTTERANCE_PREFIX${AppConst.APP_TAG}_${System.currentTimeMillis()}_${offset}_$i"
                // 11-14：预加载跨章，显式报自己的章序/总段数——不传的话
                // 上报会退回播放章的值，进度行「第六章 3/25」会张冠李戴。
                synthesizeText(
                    text, utteranceId, i, segmentTitle, rawText,
                    synthChapterIdx = currentIdx + offset,
                    synthTotalSegs = segments.size,
                )
            }
        }
    }

    // ====== 缓存管理 ======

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
     * 系统 TTS 的静音占位文件沿用原有规则：无论是否过期都删。
     */
    private suspend fun removeCacheFile() {
        val startedAt = System.currentTimeMillis()
        val keepTime = AppConfig.audioCacheCleanTime
        // UTTS 共享 synth_cache 清旧与本地清理**独立进行**（11-16 复核修正）：
        // 本地缓存不足水位时本函数在下方提前 return，历史缓存少的用户永远走不到
        // 函数末尾——共享缓存清旧若挂在末尾就跟着失效（装机验证 G1 会验不出）。
        // 故挂在开头：无论本地清不清、本地目录可不可读，都执行。
        // 它有自己的单次限额与时间预算，不会挤占下面的本地清理。
        cleanUtssSynthCache(keepTime)
        val entries = FileUtils.listDirsAndFiles(ttsFolderPath) ?: return
        // 水位只按真正的音频文件算：.tmp / 子目录都不计入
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
            val isSilentSound = fileItem.length() == BaseReadAloudService.SILENT_SOUND_SIZE
            val shouldDelete = isSilentSound ||
                    (!isProtected && System.currentTimeMillis() - fileItem.lastModified() > keepTime)
            if (!shouldDelete) continue
            val ok = runCatching { FileUtils.delete(fileItem.absolutePath) }.getOrDefault(false)
            if (!ok) {
                failed++
                continue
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
        // 12-06：缓存被删 = 账本过期（那段音频已经不在磁盘上），清空账本。
        // 清空后从下一次成功落盘重新记账，数字从 0 重新涨——这是诚实的。
        // 加锁：本函数跑在清理协程，与合成落盘/段切换并发；不加锁可能把
        // 别的线程刚记下的新账一并抹掉（同 [clearFrontIfStill] 的竞态）。
        if (deleted > 0) {
            synchronized(bufferedLedgerLock) {
                successFront = null
                chapterSegCount.clear()
            }
        }
        AppLog.put(
            "音频缓存清理: 共 $total 个、超出水位 $excess 个，" +
                    "本次删除 $deleted 个、失败 $failed 个，" +
                    "耗时 ${System.currentTimeMillis() - startedAt}ms$tail"
        )
    }

    /**
     * 自动清理 UTTS 共享预合成缓存（/storage/emulated/0/Download/chajian/uyue-utts/synth-cache 的 .pcm/.raw）。
     *
     * 由 [removeCacheFile] **开头**调用（11-16 复核修正：挂末尾会随本地水位提前
     * return 而失效）；只有系统 TTS 链路调用——synth_cache 只由 UTTS 引擎产生，
     * HTTP 朗读服务不经过它。
     *
     * 与本地缓存清理的差异（为什么不同，两套口径都有意为之）：
     *  - 本地缓存按「水位 + 保留时间」清：水位防抖动，避免刚合成的段被马上清掉又重合成；
     *  - synth_cache 的缓存键是「文本+音色+参数」，没有章节概念，播放永远走本地缓存，
     *    对它没有任何依赖，旧 .pcm 只占磁盘——过了保留时间直接删，不吃水位；
     *  - 没有章节保护前缀可查（键里没有章节），也不存在静音占位文件。
     * 纪律与本地清理一致：最旧先删、单次限额、时间预算、每 50 个歇 1 秒，
     * 绝不因清理拖慢朗读；只删 .pcm/.raw（UTTS 缓存键文件），不碰子目录与其它文件。
     * 手动「清除全部缓存音频」走 [AppConfig.notifyUtssClearSynthCache] 整池清，与本函数无关。
     */
    private suspend fun cleanUtssSynthCache(keepTime: Long) {
        val startedAt = System.currentTimeMillis()
        val entries = AppConfig.listUtssSynthCacheEntries() ?: return
        // 12-23：UTTS 曾把「分笔原始音频缓存」（后缀 .raw）与旧成品缓存 .pcm 同放共享目录。
        // 12-26 起 UTTS 的 .raw 已迁它自己的私有 cacheDir，本目录不再有新写入，
        // 只剩 12-23~12-26 的历史遗留——按保留时间扫尾，扫完自然枯竭；
        // UTTS 收到清空握手后也会整目录删除（双保险）。
        val pcmFiles = entries.filter {
            it.isFile && (it.name.endsWith(".pcm") || it.name.endsWith(".raw"))
        }
        if (pcmFiles.isEmpty()) {
            // 扫尾完成：遗留共享目录只剩空壳时连壳删掉，不再留着一个死目录
            runCatching {
                val legacyRoot = File(AppConfig.LEGACY_SYNTH_DIR_FOR_SWEEP)
                if (legacyRoot.isDirectory && legacyRoot.listFiles()?.isEmpty() == true) {
                    legacyRoot.delete()
                    AppLog.put("UTTS共享缓存清理: 遗留空目录已删除")
                }
            }
            return
        }
        var deleted = 0
        var failed = 0
        var stoppedByLimit = false
        // 最旧优先。按修改时间升序排好后，一旦遇到未过期的文件即可整段收工：
        // 它后面的只会更新，不存在「后面的反而更旧」的情况（本地清理不能这样断，
        // 是因为那里还有保护前缀和静音占位两类与时间无关的删除条件）。
        val candidates = pcmFiles.sortedBy { it.lastModified() }
        for (index in candidates.indices) {
            val fileItem = candidates[index]
            if (System.currentTimeMillis() - fileItem.lastModified() <= keepTime) break
            if (deleted >= BaseReadAloudService.AUDIO_CACHE_MAX_PER_RUN ||
                System.currentTimeMillis() - startedAt >= BaseReadAloudService.AUDIO_CACHE_MAX_DURATION_MS
            ) {
                stoppedByLimit = true
                break
            }
            val ok = runCatching { FileUtils.delete(fileItem.absolutePath) }.getOrDefault(false)
            if (ok) deleted++ else failed++
            if (deleted % BaseReadAloudService.AUDIO_CACHE_BATCH_SIZE == 0 &&
                deleted < BaseReadAloudService.AUDIO_CACHE_MAX_PER_RUN &&
                index < candidates.lastIndex
            ) {
                delay(BaseReadAloudService.AUDIO_CACHE_BATCH_DELAY_MS)
            }
        }
        if (deleted == 0 && failed == 0 && !stoppedByLimit) return
        val tail = if (stoppedByLimit) "，已达单次限额或时间预算，剩余下次继续" else "，本轮扫描完毕"
        AppLog.put(
            "UTTS共享缓存清理: 共 ${pcmFiles.size} 个（遗留 .pcm/.raw），" +
                    "本次删除 $deleted 个、失败 $failed 个，" +
                    "耗时 ${System.currentTimeMillis() - startedAt}ms$tail"
        )
    }

    private fun deleteCurrentSpeakFile() {
        val mediaItem = exoPlayer.currentMediaItem ?: return
        val filePath = mediaItem.localConfiguration!!.uri.path!!
        File(filePath).delete()
    }

    // ====== 工具方法 ======

    private fun getSpeakText(index: Int): String {
        val rawText = getRawText(index)
        // 快速路径：后续段落的缓存已准备好时，跳过脚本执行，避免阻塞播放流程
        if (index > nowSpeak) {
            val chapterTitle = textChapter?.chapter?.title ?: ""
            val cacheFile = getCacheFileForText(rawText, index, chapterTitle)
            if (cacheFile.exists() && cacheFile.length() > 0 && isUsableCacheFile(cacheFile)) {
                return rawText
            }
        }
        // 12-22：与其它送口同口径（此函数目前无调用方，留着也不能成为漏网通道）。
        return applyTtsScripts(purifySpeakText(rawText), paragraphIndex = index)
    }

    private fun getFileNameHelper(title: String, content: String, index: Int = -1): String {
        // 11-21：算法收敛到 TtsCacheFileName（唯一权威实现），此处只剩转发。
        // voice 与 getCacheFileForText 同口径：引擎实例的 voice.name 优先。
        return TtsCacheFileName.sysTts(
            title = title,
            content = content,
            index = index,
            engine = ReadAloud.ttsEngine,
            voice = textToSpeech?.voice?.name,
        )
    }

    /**
     * gengxin 触发处理：删除所有系统TTS缓存（.wav）。
     */
    /**
     * 删除指定段之后的系统TTS缓存（.wav）。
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
            AppLog.put("gengxin: 已删除所有 系统TTS 缓存，共 $deleted 个文件")
            // 12-07 复核：整批缓存已删，账本必须跟着清（否则吸顶仍显示「缓冲 N 段」）
            if (deleted > 0) clearBufferedLedger("gengxin 删除全部缓存 $deleted 个")
            return
        }
        // 正在朗读：以当前朗读音频的生成时间为基准，删除所有生成时间晚于它的缓存（跨章节）
        val title = textChapter?.chapter?.title ?: textChapter?.title ?: return
        if (fromIndex > contentList.lastIndex) {
            AppLog.put("gengxin: fromIndex 越界 (fromIndex=$fromIndex)")
            return
        }
        val currentFn = getFileNameHelper(title, contentList[fromIndex], fromIndex)
        val currentWav = File("${ttsFolderPath}$currentFn.wav")
        val baseTime = if (currentWav.exists()) currentWav.lastModified() else 0L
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
                val wav = File("${ttsFolderPath}$fn.wav")
                if (wav.exists()) { wav.delete(); deleted++ }
            }
            AppLog.put("gengxin: 基准时间缺失，已删除本章段落 $deleteFrom..${contentList.lastIndex} 的 系统TTS 缓存，共 $deleted 个文件")
            if (deleted > 0) clearBufferedLedger("gengxin 按段删除 $deleted 个（基准时间缺失）")
            return
        }
        // 按生成时间删除：遍历整个缓存目录，删除所有 lastModified() 晚于基准时间的文件
        // 当前正在朗读的音频通过文件名排除，确保不被误删
        var deleted = 0
        FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach { fileItem ->
            if (!fileItem.isFile) return@forEach
            if (fileItem.name == "$currentFn.wav") return@forEach
            if (fileItem.lastModified() > baseTime) {
                FileUtils.delete(fileItem.absolutePath)
                deleted++
            }
        }
        AppLog.put("gengxin: 已按时间删除 baseTime=$baseTime 之后的 系统TTS 缓存，共 $deleted 个文件")
        if (deleted > 0) clearBufferedLedger("gengxin 按时间删除 $deleted 个")
    }

    private fun getCacheFileForText(text: String, index: Int = -1, chapterTitle: String = ""): File {
        // 11-21：算法收敛到 TtsCacheFileName（唯一权威实现），此处只剩转发。
        //
        // ⚠️ 12-09 订正（复核指出注释与代码不符）：这里**没有**传 engine/voice，
        // 走的是 sysTts() 的默认参数（`ReadAloud.ttsEngine` / `AppConfig.sysTtsVoiceName`）。
        // 旧注释写"voice 取引擎实例 voice.name 优先、扫描侧回落设置项"是错的。
        // 而"点卡起读"旁挂表的三处键（写入侧 / 递出去的 cache_file_name / 查询侧）
        // **正因为都不传 voice 才同源**——谁按旧注释把 voice 补进来，键立刻漂移、
        // 旁挂表永远查不到。要改这个口径必须三处一起改，不许单点补参数。
        // （另一个传 voice 的是 getFileNameHelper，它与本函数只在
        //  `textToSpeech?.voice?.name == AppConfig.sysTtsVoiceName` 时结果相同。）
        val name = TtsCacheFileName.sysTts(
            title = chapterTitle,
            content = text,
            index = index,
        )
        return File(ttsFolderPath, "$name.wav")
    }

    private fun hasSpeakFile(name: String): Boolean {
        return FileUtils.exist("${ttsFolderPath}$name.wav")
    }

    private fun isSilentFile(fileName: String): Boolean {
        val file = File("${ttsFolderPath}$fileName.wav")
        if (!file.exists()) return false
        return file.length() == BaseReadAloudService.SILENT_SOUND_SIZE.toLong()
    }

    private fun getSpeakFileAsMd5(name: String): File {
        return File("${ttsFolderPath}$name.wav")
    }

    private fun createSpeakFile(name: String): File {
        return FileUtils.createFileIfNotExist("${ttsFolderPath}$name.wav")
    }

    private fun createSilentSound(fileName: String) {
        val file = createSpeakFile(fileName)
        file.writeBytes(BaseReadAloudService.generateSilentWavBytes(50))
    }

    /**
     * 合成失败时的静音占位文件名。
     *
     * 必须与正式缓存**文件名不同**：正式缓存键由 [getCacheFileForText] 生成，
     * 一旦把静音写进同一个名字，这段文字以后每次播放都会「缓存命中」到静音——
     * 重读、重进章节、清了重下都救不回来（11-13 真机实锤：index=1/29 已写坏）。
     *
     * 这里加 `_silent` 后缀，与正式文件的纯 MD5 名字不冲突：
     * 播放队列照常用它占位（不会卡进度），但下一轮合成仍判定「无正式缓存」并重新请求引擎。
     */
    private fun silentPlaceholderName(rawText: String, chapterTitle: String, index: Int): String {
        val name = getFileNameHelper(chapterTitle, rawText, index) + "_silent"
        val file = File("${ttsFolderPath}$name.wav")
        if (!file.exists()) createSilentSound(name)
        return name
    }

    // 12-22：统一到 AppPattern.stripToSpeakable（标签 + 书源内嵌 JSON + HTML 实体 + 宿主占位符）。
    // 原来这里自己写着四条正则，与 AppPattern 的那份是**两套剥法**：内嵌 JSON 不在标签里时
    //（七猫/番茄某些书源把 `{"click":…}` 直接贴在行尾），这里只删标签 ⇒ 剩下的属性串当正文
    // 送引擎。判据与提交口必须是同一份剥法，否则「该不该念」和「念什么」会各判一次、各判各的。
    private fun purifySpeakText(text: String): String = AppPattern.stripToSpeakable(text)

    // ====== 音频验证 ======

    /**
     * 12-08：识别「空音频占位」（外置引擎重试用尽时的 100 毫秒静音）。
     *
     * 只对外置引擎生效，且**读不到时长时一律判否**（宁可放过，不要误杀真音频）：
     * 短段本来就短（「是的。」只有 0.6~1.5 秒），阈值必须远低于它，
     * 100 毫秒与 600 毫秒之间留足余量。
     */
    private fun isSilentPlaceholder(file: File): Boolean {
        if (!isExternalTtsEngine) return false
        if (!file.exists()) return false
        val durationMs = runCatching {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull()
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull() ?: return false
        return durationMs in 1L..PLACEHOLDER_MAX_MS
    }

    private fun isValidAudioFile(file: File): Boolean {
        if (!file.exists() || file.length() <= 44) return false
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
            retriever.release()
            // 宽松校验：只要 MediaMetadataRetriever 不抛异常即视为有效音频。
            // 很多 TTS 引擎合成的音频 ExoPlayer 能正常播放，但 Retriever 读不出时长，
            // 或不是标准 WAV 头，之前这种音频会被误判为无效而重新合成。
            true
        } catch (e: Exception) {
            // Retriever 抛异常也不直接判无效，只要文件大小合理就放行
            true
        }
    }

    /**
     * 12-23：**可播校验**——在 [isValidAudioFile] 之上，对 `.wav` 追加一道
     * 「RIFF 结构自洽」检查。
     *
     * ## 为什么宽松口径不够
     * 真机 12-23 20:18:16（第148章第13段）：音频已合成完、落成 484142B 的缓存，
     * ExoPlayer 打开就报
     * `UnrecognizedInputFormatException: None of the available extractors could read the stream`。
     * 这是**切章那一瞬被掐的半截 wav**（头没写全 / data 长度与实际不符），
     * 而 [isValidAudioFile] 是宽松口径（Retriever 抛异常也 `return true`），
     * 于是它被当成有效缓存反复命中，**播到那一刻才炸**，之后 62 秒无任何进展，
     * 最终只能把这一句跳掉。用户的验收判据是「不断、不跳段」，跳一句就算没过。
     *
     * ## 判据只认「头声明与实际文件对不上」这一种硬矛盾
     *
     * 前提：文件头确实是 `RIFF`+`WAVE`，才按 wav 结构核下去；否则一律放行。
     * （有些引擎写的是裸 PCM / mp3 却落在 `.wav` 名字里，那些 ExoPlayer 本来能播；
     * 贸然判坏会导致反复重合成、永远删不完，比不判更糟。）
     *
     * 认作损坏只有两种：
     *   ① 是 RIFF 头，但走完所有 chunk 都没找到 `data` 子块（头没写完就断了）；
     *   ② `data` 子块声明长度 + 数据起点 > 实际文件长度（头里的数据并不在文件里）——
     *      **本次卡住的这笔就是这种**：文件 484142B，头里声明的大小比实际大。
     *
     * `data` 长度字段写 0 但后面确有数据的（引擎占位未回填）**放行**——那种能播。
     */
    private fun isPlayableAudioFile(file: File): Boolean {
        if (!file.exists() || file.length() <= 44) return false
        if (!isValidAudioFile(file)) return false
        // ⚠️ 别按扩展名决定要不要核结构：合成中的临时文件叫
        // `xxx.wav.<utteranceId>.tmp`，扩展名是 .tmp 而不是 .wav，
        // 按名字放行会让**刚合成出来的那笔**完全绕过结构检查——而它正是
        // 12-23 半截 wav 的唯一来源。这里一律核，让文件头自己说话
        //（不是 RIFF/WAVE 头的在 [isWavStructurallyIntact] 里直接放行）。
        return isWavStructurallyIntact(file)
    }

    /** [isPlayableAudioFile] 的 wav 结构部分，见那边的判据说明。 */
    private fun isWavStructurallyIntact(file: File): Boolean {
        val total = file.length()
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(12)
                raf.readFully(head)
                // 不是 RIFF/WAVE 头 ⇒ 不是标准 wav（裸 PCM、mp3 等），交给 ExoPlayer 自己认，放行
                if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF") return true
                if (String(head, 8, 4, Charsets.US_ASCII) != "WAVE") return true

                var pos = 12L
                while (pos + 8 <= total) {
                    raf.seek(pos)
                    val idBytes = ByteArray(4)
                    raf.readFully(idBytes)
                    val sizeBytes = ByteArray(4)
                    raf.readFully(sizeBytes)
                    val size = java.nio.ByteBuffer.wrap(sizeBytes)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .int.toLong() and 0xFFFFFFFFL
                    val dataStart = pos + 8
                    if (String(idBytes, Charsets.US_ASCII) == "data") {
                        // data 长度写 0 = 占位未回填，但数据确实存在 → 能播，放行
                        if (size == 0L) return true
                        // 流式写入常把长度先写成 0xFFFFFFFF 之类，播放器按「读到文件尾」处理，
                        // 这种也放行，别把好文件误判成坏文件反复重合成
                        if (size >= 0xFFFFFF00L) return true
                        return dataStart + size <= total
                    }
                    pos = dataStart + size + (size and 1L)
                }
                // 走到文件尾也没见到 data 子块
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 缓存可用性的**统一入口**（12-23 起）：命中即用；结构性损坏则当场删掉，
     * 让调用方走重新合成，而不是让它留在盘上反复「命中 → 播到才报错 → 跳一句」。
     *
     * 删除是安全的：`.wav` 正式缓存删掉只会多花一次合成，不会丢用户数据；
     * 而留着它的代价是这段**每次都播不出来**（它已是「有效缓存」，永远优先命中）。
     */
    private fun isUsableCacheFile(file: File): Boolean {
        if (!file.exists() || file.length() <= 0) return false
        if (isPlayableAudioFile(file)) return true
        val size = file.length()
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        AppLog.put(
            "TTS缓存结构损坏（RIFF/WAVE 头不完整或 data 长度超出文件），" +
                "${if (deleted) "已删除、本段重新合成" else "删除失败，仍会尝试重合成"}: " +
                "${file.name} ${size}B"
        )
        return false
    }

    /**
     * 12-23：`onError(-3)` 到达时，判断这笔的临时文件是不是「已经是成品」。
     *
     * ## 为什么敢在 -3 上按成功收
     * UTTS 的 -3 有两种来路，都**不代表没合成出来**：
     *   ① 播放端/新请求「破窗」——`SystemTtsService.onSynthesizeText` 一进来就
     *     `lastTtsCallback.error(ERROR_SYNTHESIS)`，把上一笔打断（真机 16:56:48.405
     *     那笔音频已写全 40653 字节，51.798 才收到这条 -3）；
     *   ② U阅 自己 `stop()` 让路。
     * 两种情况音频都可能早已落盘，旧代码一律 `complete(null)` 等于把成品扔掉再重来。
     *
     * ## 为什么不能直接用 isValidAudioFile
     * 那个是**宽松**口径（Retriever 抛异常也放行），只适合「已有正式缓存」；
     * 这里要把它扶正成长期缓存，判错就留下永久坏缓存（11-14 20:55 实锤：
     * 半截 .tmp 被宽松放过 → ExoPlayer UnrecognizedInputFormatException，只能清缓存）。
     * 故这里三道闸，全过才算成品：
     *   ① 体积 > [MIN_SALVAGE_AUDIO_BYTES]（44 字节只是 WAV 头，挡空壳）；
     *   ② 文件最后修改时间比「现在」早 [SALVAGE_QUIET_MS]——引擎边解码边写，
     *      砍在写的中途时 mtime 是「刚刚」，这一闸专门挡半截文件；
     *   ③ [isVerifiedAudioFile]（严格）：Retriever 必须读出正时长。
     *
     * 任何一闸不过就返回 false → 调用方按失败重提，行为与旧代码一致，不会更糟。
     */
    private fun isSalvageableAudio(file: File): Boolean {
        if (!file.isFile) return false
        if (file.length() <= MIN_SALVAGE_AUDIO_BYTES) return false
        if (System.currentTimeMillis() - file.lastModified() < SALVAGE_QUIET_MS) return false
        // 12-08 的老坑：引擎重试用尽会塞回 100ms 静音占位，它也是「有效 WAV」。
        // 抢救时若把它扶正成缓存，这一段以后每次都播静音、日志却显示成功（用户查不出来）。
        if (isSilentPlaceholder(file)) return false
        return isVerifiedAudioFile(file)
    }

    /**
     * 12-23：[isSalvageableAudio] 的**便宜前置闸**（轮询期间每 400ms 调一次）。
     *
     * 与 [isSalvageableAudio] 的关系：这里是「能不能进入严格验证」的快速筛选，
     * 只读两次文件属性 + 一次文件头，不启动 MediaMetadataRetriever。
     * 通过之后再交给 [isSalvageableAudio] 做完整判定——真收不收仍由那边说了算，
     * 这个函数**不会**单独放行任何文件。
     *
     * 三级（全部只看文件系统，不看内容语义）：
     *   ① 存在且体积 > [MIN_SALVAGE_AUDIO_BYTES]；
     *   ② 已静默 [SALVAGE_QUIET_MS]（引擎还在写时 mtime 是「刚刚」，这一闸挡的是半截）；
     *   ③ wav 结构自洽（[isWavStructurallyIntact]：头里声明的 data 长度不能超出实际体积）。
     * 第 ③ 条放在这里是因为它只读几百字节，比 Retriever 便宜两个数量级，
     * 而它恰恰能挡掉 12-23 那个「data 声明大于实际」的坏文件。
     */
    private fun isCallbackMissingCandidate(file: File): Boolean {
        if (!file.isFile) return false
        if (file.length() <= MIN_SALVAGE_AUDIO_BYTES) return false
        if (System.currentTimeMillis() - file.lastModified() < SALVAGE_QUIET_MS) return false
        return isWavStructurallyIntact(file)
    }

    /**
     * 严格校验：用于「把上次中断的 .tmp 收编成正式缓存」这种**不可逆**的决定。
     *
     * 与 [isValidAudioFile] 的区别：后者是**宽松**的（Retriever 抛异常也放行），
     * 因为对「已存在的正式缓存」宁可放行也别白花一次 API。但把它用在收编半截
     * 临时文件上就出事了——真机 11-14 实锤（20:55:20.154 → 20:55:20.834）：
     *   20:55:20.154 TTS收编上次中断的临时音频: f8837cf519e16e0c_c9f9f119b9ea38fe.wav
     *   20:55:20.781 TTS缓存命中: 同一文件
     *   20:55:20.834 TTS播放错误 UnrecognizedInputFormatException:
     *                None of the available extractors ... could be found
     * 即：**半截的 .tmp 被宽松校验放过 → 扶正成正式缓存 → ExoPlayer 解析不了**。
     * 更麻烦的是它现在成了「有效缓存」，后续每次都命中、每次都报错，
     * 只能靠用户清缓存恢复。
     *
     * 故收编前要求：Retriever 能读出**正时长**。读不出就是半截/无头文件，宁可删掉
     * 重新合成（多花一次 API），也不能污染缓存。
     */
    private fun isVerifiedAudioFile(file: File): Boolean {
        if (!file.exists() || file.length() <= 44) return false
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
            retriever.release()
            // 12-23：严格口径再并上 wav 结构自洽。Retriever 对「头里 data 长度大于
            // 实际文件」的半截文件有时仍能读出正时长，光靠时长挡不住这一类
            //（12-23 20:18:16 那笔 484142B 就是这种）。非 .wav / 非 RIFF 头一律放行。
            duration != null && duration > 0 && isWavStructurallyIntact(file)
        } catch (e: Exception) {
            false
        }
    }

    private fun parseWavDurationMs(file: File): Long? {
        return try {
            file.inputStream().use { stream ->
                val header = ByteArray(44)
                if (stream.read(header) < 44) return null
                if (!(header[0] == 'R'.toByte() && header[1] == 'I'.toByte() &&
                            header[2] == 'F'.toByte() && header[3] == 'F'.toByte() &&
                            header[8] == 'W'.toByte() && header[9] == 'A'.toByte() &&
                            header[10] == 'V'.toByte() && header[11] == 'E'.toByte())) {
                    return null
                }
                val sampleRate = java.nio.ByteBuffer.wrap(header, 24, 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                val channels = java.nio.ByteBuffer.wrap(header, 22, 2)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).short.toInt()
                val bitsPerSample = java.nio.ByteBuffer.wrap(header, 34, 2)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).short.toInt()
                if (sampleRate <= 0 || channels <= 0 || bitsPerSample <= 0) return null
                val byteRate = sampleRate * channels * bitsPerSample / 8
                if (byteRate <= 0) return null
                val dataSize = file.length() - 44
                (dataSize * 1000L / byteRate)
            }
        } catch (_: Exception) {
            null
        }
    }

    // ====== 段落跳转 ======

    private fun seekToParagraphByProgress(progress: Int) {
        val tc = textChapter ?: return
        if (contentList.isEmpty()) return
        val totalChars = tc.getContent().length.coerceAtLeast(1)
        val targetPos = (totalChars * progress / 1000f).toInt()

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

        playIndexJob?.cancel()
        silentPlayCheckJob?.cancel()
        // 12-15：进度条 seek 也是「马上重新 play」，不清进度文件（见 stopSubtitleSync 注释）
        stopSubtitleSync(clearProgress = false)
        playErrorNo = 0

        nowSpeak = targetParagraph
        paragraphStartPos = 0

        readAloudNumber = 0
        for (i in 0 until targetParagraph) {
            readAloudNumber += contentList[i].length + 1
        }

        pageIndex = tc.getPageIndexByCharIndex(readAloudNumber)

        exoPlayer.stop()
        play()
    }

    // ====== 段落时长估算 ======

    override fun estimateParagraphDuration(index: Int): Long {
        if (index < 0 || index >= contentList.size) return 0L
        var text = contentList[index]
        if (text.isEmpty()) return 0L

        if (paragraphStartPos > 0 && paragraphStartPos < text.length && index == nowSpeak) {
            text = text.substring(paragraphStartPos)
        }
        if (text.isEmpty()) return 0L

        val fileName = getFileNameHelper(textChapter?.chapter?.title ?: "", text, index)
        val file = getSpeakFileAsMd5(fileName)
        if (file.exists() && file.length() > 0) {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val duration = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull()
                if (duration != null && duration > 0) return duration
            } catch (_: Exception) {
            } finally {
                retriever.release()
            }
        }

        val rate = AppConfig.speechRatePlay + 5
        val msPerChar = (1250f / rate).toLong()
        return text.length * msPerChar
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<TTSReadAloudService>(actionStr)
    }
}
