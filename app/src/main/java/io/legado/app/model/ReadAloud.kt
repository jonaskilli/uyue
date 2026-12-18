package io.legado.app.model

import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.data.appDb
import io.legado.app.data.entities.HttpTTS
import io.legado.app.help.config.AppConfig
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.HttpReadAloudService
import io.legado.app.service.TTSReadAloudService
import io.legado.app.utils.LogUtils
import io.legado.app.utils.StringUtils
import io.legado.app.utils.postEvent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx

object ReadAloud {
    private var aloudClass: Class<*> = getReadAloudClass()
    val ttsEngine get() = ReadBook.book?.getTtsEngine() ?: AppConfig.ttsEngine
    var httpTTS: HttpTTS? = null

    /**
     * 12-18：**play 意图的发出计数**（每次调 [play] 同步 +1）。
     *
     * 为什么要它：服务侧的 `playRequestSeq` 是在 `onStartCommand` 里自增的，而
     * `startForegroundService` 是**异步派发**——调用方刚发完 play、紧接着读
     * `playRequestSeq` 读到的还是旧值，判不出「刚才这一串动作里到底有没有发出新 play」。
     * 本计数在 [play] 入口同步自增，调用方（如 `newReadAloud` 的纯尾巴页跳章分支）
     * 只要前后各读一次，就能确定自己这次调用有没有触发新的 play，从而避免
     * 盲目补发冗余 play —— 冗余 play 会 stop()+clearMediaItems() 把正在播的段
     * 硬切在波形中间（用户实报「跳段跳页时有一段很短的断声」），并推迟出声。
     */
    private val playIntentCount = java.util.concurrent.atomic.AtomicLong(0)

    /** 已发出的 play 意图数（单调递增，仅用于前后比较，不要当序号语义用） */
    fun playIntentSeq(): Long = playIntentCount.get()
    /**
     * TTS 缓存开关
     * 启用后会在朗读时使用 synthesizeToFile 保存音频到缓存
     */
    val ttsCacheEnabled: Boolean
        get() = AppConfig.ttsCacheEnabled

    private fun getReadAloudClass(): Class<*> {
        val ttsEngine = ttsEngine
        if (ttsEngine.isNullOrBlank()) {
            return TTSReadAloudService::class.java
        }
        if (StringUtils.isNumeric(ttsEngine)) {
            httpTTS = appDb.httpTTSDao.get(ttsEngine.toLong())
            if (httpTTS != null) {
                return HttpReadAloudService::class.java
            }
        }
        return TTSReadAloudService::class.java
    }

    fun upReadAloudClass() {
        stop(appCtx)
        aloudClass = getReadAloudClass()
    }

    fun play(
        context: Context,
        play: Boolean = true,
        pageIndex: Int = ReadBook.durPageIndex,
        startPos: Int = 0,
        singleParagraph: Boolean = false,
        /**
         * 从当前段落开头开始连续朗读：播完当前段不停止，继续朗读后续段落（可跨章节）。
         * 与 [singleParagraph] 互斥，两者同时为 true 时以单段模式为准。
         */
        continueFromParagraph: Boolean = false,
        /**
         * 本次播放是「翻页跟随」触发的（ReadBook.curPageChanged → readAloud）。
         *
         * 与用户主动点朗读/长按小喇叭不同：翻页是朗读自己在往前走，落点段
         * **还没有被读过**，必须从段首照读。此前没有这个区分，跳段判断只看
         * `nowSpeak != 0`，于是每翻一页都把该页首段整段跳过（11-13 真机日志：
         * 5 次翻页 5 次「nowSpeak!=0，跳过当前段」，用户实报「每页缺一段」）。
         */
        fromPageTurn: Boolean = false,
        /**
         * 起始段落号（1 基，与 TextLine.paragraphNum 一致）。
         * 滚动模式传屏幕可见首行的段落号，让服务按段落定位而非依赖 chapterPosition。
         * <=0 表示未提供。
         */
        startParagraph: Int = 0,
        /**
         * 12-09（点卡起读）：落点段从该毫秒起播（段内第 N 笔的起点，来自旁挂表）。
         * 0 = 从段首播（正常路径）。只对落点段生效一次。
         */
        startAtMs: Int = 0,
        /**
         * 12-17：日志页「点卡起读」的笔序（0-based，段内第几笔；-1=没给）。
         * 高亮笔号以它为权威起播值，不再只靠播放毫秒反推（反推在起播瞬间恒是 0）。
         */
        penIndex: Int = -1,
        /**
         * 12-17：[startAtMs] 归属的段号（0-based，与日志 paraIndex 同口径；-1=没给）。
         * 必须由调用方显式给出：旧实现由 play() 用当时的 nowSpeak 自动绑定，
         * 并发到来的翻页 play 会把另一条命令的偏移绑到自己的段上（12-17 真机实锤）。
         */
        startAtMsSeg: Int = -1
    ) {
        // 12-18：同步记账（见 playIntentSeq 注释）——必须在下面异步派发之前。
        playIntentCount.incrementAndGet()
        postEvent(EventBus.READ_ALOUD_STARTING, true)
        val intent = Intent(context, aloudClass)
        intent.action = IntentAction.play
        intent.putExtra("play", play)
        intent.putExtra("pageIndex", pageIndex)
        intent.putExtra("startPos", startPos)
        intent.putExtra("singleParagraph", singleParagraph)
        intent.putExtra("continueFromParagraph", continueFromParagraph)
        intent.putExtra("fromPageTurn", fromPageTurn)
        intent.putExtra("startParagraph", startParagraph)
        intent.putExtra("startAtMs", startAtMs)
        intent.putExtra("penIndex", penIndex)
        intent.putExtra("startAtMsSeg", startAtMsSeg)
        LogUtils.d("ReadAloud", intent.toString())
        try {
            context.startForegroundServiceCompat(intent)
        } catch (e: Exception) {
            val msg = "启动朗读服务出错\n${e.localizedMessage}"
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    fun playByEventBus(
        play: Boolean = true,
        pageIndex: Int = ReadBook.durPageIndex,
        startPos: Int = 0
    ) {
        val bundle = Bundle().apply {
            putBoolean("play", play)
            putInt("pageIndex", pageIndex)
            putInt("startPos", startPos)
        }
        postEvent(EventBus.READ_ALOUD_PLAY, bundle)
    }

    fun pause(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.pause
            context.startForegroundServiceCompat(intent)
        }
    }

    fun resume(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.resume
            context.startForegroundServiceCompat(intent)
        }
    }

    fun stop(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.stop
            context.startForegroundServiceCompat(intent)
        }
    }

    fun prevParagraph(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.prevParagraph
            context.startForegroundServiceCompat(intent)
        }
    }

    fun nextParagraph(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.nextParagraph
            context.startForegroundServiceCompat(intent)
        }
    }

    fun upTtsSpeechRate(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.upTtsSpeechRate
            context.startForegroundServiceCompat(intent)
        }
    }

    /**
     * 朗读未开始时设置的定时（分钟），服务 onCreate 里套用后清空。
     * 解决「面板打开但还没朗读，设了定时却被静默丢弃」的问题。
     */
    var pendingTimer: Int? = null

    fun setTimer(context: Context, minute: Int) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.setTimer
            intent.putExtra("minute", minute)
            context.startForegroundServiceCompat(intent)
        } else {
            // 服务没起来：先暂存，开始朗读时自动套用，并给出提示，避免"设了没反应"
            pendingTimer = minute
            postEvent(EventBus.READ_ALOUD_DS, minute)
            if (minute > 0) {
                context.toastOnUi("未开始朗读，定时将在开始朗读后生效")
            }
        }
    }

}
