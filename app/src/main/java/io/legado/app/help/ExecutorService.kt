package io.legado.app.help

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全局单线程执行器（历史遗留，**不要再用它跑重活**）。
 *
 * ⚠️ 12-12 实锤（用户报「连正常打开书源小说都成问题」，日志 05:23:30 后 2 分钟零输出）：
 * 这里只是 `newSingleThreadExecutor`——**整个 App 只有这一条线程**，而下面这些全挂在它上面：
 *   · [io.legado.app.utils.AsyncFileHandler]  ← 所有日志写盘
 *   · [io.legado.app.utils.LogUtils]          ← 日志目录清理
 *   · ReadBook.executor                       ← 章节保存 saveRead / 阅读时长等
 *   · ReadManga / AudioPlay / AsyncRecycleBitmapPool
 * 只要其中任何一件耗时数秒（典型：saveTtsTextJson 的「读 5 章正文 + 9 条正则 + 写盘」），
 * 整条链就被堵死：**日志写不出来、章节加载排不上队、小说打不开**。
 * 12-11 那版曾把 contentLoadFinish 挪到 IO，但漏了 saveRead 这条更热的路径。
 *
 * ⇒ 新代码请用 [heavyIoExecutor]（读正文/正则/落盘这类秒级重活）或
 *   `CoroutineScope(SupervisorJob() + Dispatchers.IO)`。
 *   本执行器仅保留给「极轻、必须串行」的小任务。
 */
val globalExecutor: ExecutorService by lazy { Executors.newSingleThreadExecutor() }

/**
 * 12-12：重 IO 专用线程池（DAEMON，2~4 条）。
 *
 * 为什么要单独一个池：见 [globalExecutor] 上方的事故说明。
 * 「读多章正文 → 替换净化 → 正则 → 写文件」这类活必须与日志/章节调度隔离，
 * 否则任何一次重算都会把界面链路拖停。
 *
 * 为什么不无限大：这些任务会竞争同一批磁盘与 CPU，2~4 条足够且能避免抖动；
 * 上限取 4 与 [globalExecutor] 的旧串行假设折中——串行语义由
 * ReadBook.dataJsonLock 保证，不依赖线程数。
 */
val heavyIoExecutor: ExecutorService by lazy {
    val counter = AtomicInteger(0)
    Executors.newFixedThreadPool(4, object : ThreadFactory {
        override fun newThread(r: Runnable): Thread =
            Thread(r, "heavy-io-${counter.incrementAndGet()}").apply { isDaemon = true }
    })
}
