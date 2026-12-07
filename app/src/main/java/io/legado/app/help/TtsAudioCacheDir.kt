package io.legado.app.help

import io.legado.app.constant.AppLog
import splitties.init.appCtx
import java.io.File

/**
 * 系统 TTS 音频缓存目录——**唯一权威解析器**（11-28 抽取）。
 *
 * ## 为什么要有这一个 object
 *
 * 缓存目录此前有多份独立写法，全部写死 `externalCacheDir/systemTTS`：
 *   · [io.legado.app.service.TTSReadAloudService.ttsFolderPath]（写入侧）
 *   · [io.legado.app.ui.book.read.page.AudioCacheIndicatorManager]（阅读页缓存标记扫描侧）
 *   · [io.legado.app.help.config.AppConfig]（清空缓存侧）
 *   · [io.legado.app.service.HttpTtsAudioCache]（音频拼接读取侧）
 *
 * 收成一个函数，四处同源，改落点只改这里。
 *
 * ## 落点：`externalCacheDir/systemTTS`（私有，f2fs 直挂）
 *
 * **12-07 用户拍板搬回这里**，起因是「清空音频缓存太慢」。
 *
 * 12-04~12-07 之间缓存放在 `Download/chajian/uyue-utts/audio-cache`（共享根，
 * 文件管理器可见、方便排障），代价是那个位置在 `/storage/emulated` 上，走 **FUSE
 * 用户态转发**：每次 unlink 是一次往返，实测 **约 5 ms/个**，且**并发撬不动**
 * （本机实测 8 线程只省 10%、16 线程反而更慢、`.nomedia` 与拆子目录均无效）。
 * 保留水位是 2000 个文件 ⇒ 清一次约 10 秒。
 *
 * 而 `Android/data/<包名>` 在系统里是 **f2fs 直挂**（`/proc/mounts` 可见
 * `dm-59 /mnt/installer/0/emulated/0/Android/data f2fs`），不走 FUSE ⇒
 * 12-06 实测约 **0.05~0.06 ms/个**，2000 个约 0.1 秒，**比 FUSE 快约 130~150 倍**。
 * ⚠️ 这个数**不是我重测的**：本机 proot 里写不进 `/data`，`Android/data` 也无权限，
 * 所以沿用 12-06 的实测区间（详见 [io.legado.app.utils.FileUtils.delete] 的 KDoc）。
 * 12-07 我只在 `/sdcard` 侧复测过（4.2~7.0 ms/个，与 12-06 同量级）。
 * 另外别把倍数算错：本会话我曾口报「快 80 倍」，那是拿 0.06 与 4.8 混算的，
 * 两侧口径不同；按同一份数据算是 130~150 倍。
 *
 * 代价：目录不再被文件管理器看到。需要一段具体音频取证时，用「导出当前章音频」
 * （见挂起清单）而不是直接翻目录。
 *
 * ⚠️ **不要再用 `cacheDir`（内部私有）当落点**：App 自己的「清理缓存」
 * （[io.legado.app.help.book.BookHelp.clearInternalCache]）会清空整个 cacheDir，
 * 朗读缓存会被顺手清掉、下次全书重合成。`externalCacheDir` 不在那条清理路径上。
 *
 * ⚠️ 兜底状态**粘到进程结束**：一旦某次解析落到内部 `cacheDir`（externalCacheDir 不可用），
 * [resolved] 会一直指着它，[invalidate] 目前全仓无调用点，只有重启进程才恢复。
 * 这是刻意留的简单做法——那种状态本身就意味着外部存储整个不可用，重算也大概率还是不可用；
 * 但落兜底时会打一条 AppLog，排障时能确认不是别的原因。
 */
object TtsAudioCacheDir {

    /** 私有缓存子目录名（externalCacheDir 下）：/data 侧 f2fs 直挂 */
    private const val PRIVATE_SUB_DIR = "systemTTS"

    /** 12-04~12-07 的共享落点（/sdcard FUSE）。现在**只用于反向迁移**，不再写入。 */
    private const val SHARED_SUB_DIR = "chajian/uyue-utts/audio-cache"

    /** 反向迁移完成标记，放在私有目录里，避免每次启动重扫共享目录 */
    private const val MIGRATED_MARKER = ".migrated_out_of_shared"

    /**
     * 反向迁移的中间文件后缀：先写 `名.migrating`，写完再原子改名到正式名。
     *
     * 不用 `.tmp`：播放侧与坏缓存清理会扫 `.tmp` 并直接删掉，那正好会踩到本文件要避开的坑。
     */
    private const val MIGRATING_SUFFIX = ".migrating"

    /** 「本进程内解析过一次」——解析含 IO 探测，不宜每笔都跑 */
    @Volatile
    private var resolved: File? = null

    /** 反向迁移只起一个线程，防止并发解析时重复触发 */
    @Volatile
    private var migrateStarted = false

    /**
     * 解析当前应使用的缓存目录（带末尾分隔符的绝对路径，可直接字符串拼接文件名）。
     *
     * 优先级：外部私有目录（f2fs 直挂）> 内部 cache 兜底。
     * 结果按进程缓存；[refresh] = true 强制重算。
     */
    fun path(refresh: Boolean = false): String {
        if (!refresh) resolved?.let { return it.absolutePath + File.separator }
        val dir = resolve().also { resolved = it }
        if (!dir.exists()) dir.mkdirs()
        return dir.absolutePath + File.separator
    }

    /** 当前实际使用的目录对象（诊断/清空缓存用） */
    fun dir(): File = resolved?.takeIf { it.exists() } ?: resolve().also { resolved = it }

    private fun resolve(): File = privateDir() ?: internalFallbackDir()

    /**
     * 外部私有目录：`externalCacheDir/systemTTS`。
     *
     * 不需要「所有文件访问」权限，也不需要写探针——分区存储下 App 对自己的
     * `Android/data/<包名>/cache` 恒有读写权。实在拿不到 externalCacheDir
     * 才退到内部 cacheDir。
     */
    private fun privateDir(): File? = runCatching {
        val base = appCtx.externalCacheDir
        if (base == null) {
            // 12-07 复核：兜底路径会被 App 自己的「清理缓存」整目录删掉，必须留痕，
            // 否则出现过「朗读缓存莫名全 MISS」时无法从日志判断是不是落到了兜底。
            AppLog.put("音频缓存: externalCacheDir 不可用，临时落到内部 cacheDir（该目录会被「清理缓存」清掉）")
            return@runCatching null
        }
        val folder = File(base, PRIVATE_SUB_DIR)
        if (!folder.isDirectory && !folder.mkdirs()) return@runCatching null
        migrateBackFromShared(folder)
        folder
    }.getOrNull()

    /** 兜底：内部私有缓存（一定可写）。正常情况下走不到这里。 */
    private fun internalFallbackDir(): File {
        val folder = File(appCtx.cacheDir, PRIVATE_SUB_DIR)
        if (!folder.isDirectory) folder.mkdirs()
        return folder
    }

    /**
     * 把 12-04~12-07 期间落在共享目录里的音频**搬回私有目录**（12-07）。
     *
     * 为什么必须搬：用户已经缓存的章节如果留在共享目录，改版后播放会全部 MISS、
     * 白烧一整本书的合成。搬完在私有目录留标记，之后不再重扫。
     *
     * **必须异步**：共享目录走 FUSE，2000 个文件约 10 秒；在 [path] 的调用线程里
     * 同步搬会直接卡住朗读。所以只起一个 daemon 线程，搬的过程中新缓存照旧写私有目录
     * （文件名是 MD5，不会与新写入撞名；目标已存在就跳过，不覆盖）。
     */
    private fun migrateBackFromShared(target: File) {
        if (migrateStarted) return
        if (File(target, MIGRATED_MARKER).exists()) return
        migrateStarted = true
        val thread = Thread(Runnable { doMigrateBackFromShared(target) }, "uyue-cache-migrate")
        thread.isDaemon = true
        runCatching { thread.start() }.onFailure { migrateStarted = false }
    }

    private fun doMigrateBackFromShared(target: File) {
        val marker = File(target, MIGRATED_MARKER)
        val shared = runCatching {
            File(
                android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                ),
                SHARED_SUB_DIR
            )
        }.getOrNull()
        if (shared == null || !shared.isDirectory) {
            runCatching { marker.writeText("no-shared-dir") }
            return
        }
        var moved = 0
        var failed = 0
        runCatching {
            shared.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val name = f.name
                // 只搬正式缓存；.tmp 半截文件、探针、旧标记一律不动
                if (!name.endsWith(".wav") && !name.endsWith(".mp3") &&
                    !name.endsWith(".seginfo")
                ) return@forEach
                val dest = File(target, name)
                if (dest.exists()) {
                    // 目标已有（上次搬过）：源留着只会占 FUSE 空间，删掉
                    runCatching { f.delete() }
                    return@forEach
                }
                // ⚠️ 12-07 复核：`/sdcard`(FUSE) → `/data` 是**跨文件系统**，
                // renameTo 必抛 EXDEV，生产上永远走复制。而直接往最终文件名写，
                // 若此刻播放侧或坏缓存清理扫到这个半截文件，会把它删掉——
                // 于是 copyTo 写的是已 unlink 的 inode，接着源文件也被删 ⇒ 两边都没了。
                // 所以先写 `名.migrating`，写完再原子改名到正式名（同目录 rename 是原子的）。
                val tmp = File(target, "$name$MIGRATING_SUFFIX")
                val copied = runCatching { f.copyTo(tmp, overwrite = true) }.isSuccess
                val renamed = copied && runCatching { tmp.renameTo(dest) }.getOrDefault(false)
                if (renamed) {
                    runCatching { f.delete() }
                    moved++
                } else {
                    runCatching { tmp.delete() }
                    failed++
                }
            }
        }
        // ⚠️ 12-07 复核：原来**无条件**写完成标记 —— 部分失败也会标成「搬完了」，
        // 没搬成的那几段永久搁在共享目录、播放永远 MISS，且再也不会重试。
        // 只有全部成功才写标记；有失败就留给下次启动重试。
        if (failed == 0) {
            runCatching { marker.writeText("moved=$moved failed=0") }
        }
        // 搬空了就把共享目录本身也删掉（非空则静默失败，下次启动还会试着删）
        runCatching { if (shared.listFiles()?.isEmpty() != false) shared.delete() }
        if (moved > 0 || failed > 0) {
            AppLog.put("音频缓存迁移: 共享目录 → 私有目录，成功 $moved 个、失败 $failed 个")
        }
    }

    /**
     * 清掉 12-04~12-07 遗留的共享缓存目录（现在只用于反向迁移）。
     *
     * **「清空音频缓存」必须调它**：否则后台迁移线程会把刚被清掉的旧音频又搬回私有目录，
     * 用户「清了缓存却仍听到旧音频」。（12-07 复核指出这条并发路径）
     */
    fun clearLegacySharedDir() {
        runCatching {
            val base = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            val shared = File(base, SHARED_SUB_DIR)
            if (shared.isDirectory) {
                io.legado.app.utils.FileUtils.delete(shared.absolutePath, false)
            }
        }
    }

    /** 权限/存储状态变化时调用，让下次 [path] 重新探测 */
    fun invalidate() {
        resolved = null
    }
}
