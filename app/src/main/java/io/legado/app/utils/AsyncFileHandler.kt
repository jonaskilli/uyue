package io.legado.app.utils

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.FileHandler
import java.util.logging.LogRecord

/**
 * 异步文件日志处理器。
 *
 * ⚠️ 12-12 修复（用户报「连正常打开书源小说都成问题」）：
 * 旧版写的是 `globalExecutor.execute { super.publish(record) }`——而
 * `globalExecutor = Executors.newSingleThreadExecutor()`（**全 App 只有一条线程**）。
 * 那条线程同时承担章节保存、阅读时长写入、图片回收等业务。
 * 一旦某个业务任务耗时数秒（典型：saveTtsTextJson 读 5 章正文 + 9 条正则），
 * **所有日志都排在它后面写不出去**——12-12 05:23:30 之后再无任何日志输出，
 * 排查时看起来像「App 死了」，实际是在排队。
 *
 * 日志是排查的最后一道证据链，**必须与业务隔离**：
 * 这里改成自己独占一条 DAEMON 线程（单线程保证日志行序不乱）。
 * 即使主业务全线卡死，日志仍会照常落盘。
 *
 * 为什么仍用单线程而不是线程池：FileHandler 内部不是线程安全的，
 * 且日志行序有意义（排查要按发生顺序读）。单线程 = 串行 + 有序。
 */
class AsyncFileHandler(pattern: String) : FileHandler(pattern) {

    private companion object {
        /** 所有日志处理器共用一条 daemon 线程：不许因为业务繁忙而丢日志。 */
        private val logExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(0)
            Executors.newSingleThreadExecutor(object : ThreadFactory {
                override fun newThread(r: Runnable): Thread =
                    Thread(r, "applog-${counter.incrementAndGet()}").apply { isDaemon = true }
            })
        }
    }

    override fun publish(record: LogRecord?) {
        if (!isLoggable(record)) {
            return
        }
        val r = record ?: return
        logExecutor.execute {
            // 日志线程自己绝不能再抛出去（否则整条日志线程会死）
            kotlin.runCatching { super.publish(r) }
        }
    }

}
