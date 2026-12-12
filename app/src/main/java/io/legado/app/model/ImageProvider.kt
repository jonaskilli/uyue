package io.legado.app.model

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Size
import androidx.collection.LruCache
import io.legado.app.R
import io.legado.app.constant.AppLog.putDebug
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isMobi
import io.legado.app.help.book.isPdf
import io.legado.app.help.config.AppConfig
import io.legado.app.model.localBook.EpubFile
import io.legado.app.model.localBook.MobiFile
import io.legado.app.model.localBook.PdfFile
import io.legado.app.utils.BitmapUtils
import io.legado.app.utils.FileUtils
import io.legado.app.utils.SvgUtils
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

object ImageProvider {

    private val errorBitmap: Bitmap by lazy {
        BitmapFactory.decodeResource(appCtx.resources, R.drawable.image_loading_error)
    }

    /**
     * 缓存bitmap LruCache实现
     * filePath bitmap
     */
    private const val M = 1024 * 1024
    val cacheSize: Int
        get() {
            if (AppConfig.bitmapCacheSize !in 1..<2048) {
                AppConfig.bitmapCacheSize = 50
            }
            return AppConfig.bitmapCacheSize * M
        }

    val bitmapLruCache = BitmapLruCache()

    class BitmapLruCache : LruCache<String, Bitmap>(cacheSize) {

        private var removeCount = 0

        val count get() = putCount() + createCount() - evictionCount() - removeCount

        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.byteCount
        }

        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: Bitmap,
            newValue: Bitmap?
        ) {
            if (!evicted) {
                synchronized(this) {
                    removeCount++
                }
            }
            //错误图片不能释放,占位用,防止一直重复获取图片
            if (oldValue != errorBitmap) {
                oldValue.recycle()
                //putDebug("ImageProvider: trigger bitmap recycle. URI: $filePath")
                //putDebug("ImageProvider : cacheUsage ${size()}bytes / ${maxSize()}bytes")
            }
        }

    }

    fun put(key: String, bitmap: Bitmap) {
        ensureLruCacheSize(bitmap)
        bitmapLruCache.put(key, bitmap)
    }

    fun get(key: String): Bitmap? {
        return bitmapLruCache[key]
    }

    fun remove(key: String): Bitmap? {
        return bitmapLruCache.remove(key)
    }

    private fun getNotRecycled(key: String): Bitmap? {
        val bitmap = bitmapLruCache[key] ?: return null
        if (bitmap.isRecycled) {
            bitmapLruCache.remove(key)
            return null
        }
        return bitmap
    }

    private fun ensureLruCacheSize(bitmap: Bitmap) {
        val lruMaxSize = bitmapLruCache.maxSize()
        val lruSize = bitmapLruCache.size()
        val byteCount = bitmap.byteCount
        val size = if (byteCount > lruMaxSize) {
            min(256 * M, (byteCount * 1.3).toInt())
        } else if (lruSize + byteCount > lruMaxSize && bitmapLruCache.count < 5) {
            min(256 * M, (lruSize + byteCount * 1.3).toInt())
        } else {
            lruMaxSize
        }
        if (size > lruMaxSize) {
            bitmapLruCache.resize(size)
        }
    }

    /**
     *缓存网络图片和epub图片
     */
    suspend fun cacheImage(
        book: Book,
        src: String,
        bookSource: BookSource?
    ): File {
        return withContext(IO) {
            val vFile = BookHelp.getImage(book, src)
            // ===== 12-12：`idata:` 短引用——正文里已抽离到缓存文件的 data URI 图片 =====
            // BookHelp.saveContent 把内嵌 base64 图解码存盘后，正文只留 `idata:<md5>.<后缀>`。
            // 这里**必须提前返回**：文件已经存在，不能再走下面的 saveImage 下载逻辑
            // （否则又会被当成 URL 去请求，抛 Expected URL scheme 'http' or 'https'）。
            if (src.startsWith("idata:", ignoreCase = true)) {
                return@withContext vFile
            }
            if (!BookHelp.isImageExist(book, src)) {
                // ===== 12-12：内嵌 data URI 图片（段评气泡底图等）就地解码落盘 =====
                // 用户实报「魔丸书源开了段评就加载不出正文（等 30s+），关掉段评立刻正常」。
                // 根因：这类书源把**段评气泡模板的 SVG**内嵌在正文 HTML 里，形如
                //   data:“image/svg+xml;base64,PHN2Zy...,{"style":"text"}
                //   冒号 U+FF1A、引号 U+201C 是全角（od 验字节确认）；
                //   末尾还拼了 JSON 展示参数（分隔符 = AnalyzeUrl.paramPattern）。
                // 旧逻辑把它当网络地址交给 BookHelp.saveImage → AnalyzeUrl → okhttp 抛
                //   IllegalArgumentException: Expected URL scheme 'http' or 'https'
                // 异常被 catch（正文理论上照常），但**下载失败⇒文件不存在⇒下次又重试**，
                // 而且解码时把 JSON 参数也当 base64 解 ⇒ SvgUtils 报 Unsupported image type
                // ⇒ 每次进章反复重试，实测 06:58:54 打开、07:00:08 才出正文（75 秒）。
                //
                // 正确做法：data URI 是**自带内容**的资源，不需要网络——
                // 剥掉 JSON 参数、解出真实字节、写进缓存文件，后续 getImage /
                // ImageColumn 就能按普通图片解码绘制（SVG 走 SvgUtils 分支）。
                // ⇒ 不再重试拖慢加载，**段评气泡图也能正常显示**（此前是坏图占位）。
                val dataBytes = decodeDataUriToBytes(src)
                if (dataBytes != null) {
                    runCatching {
                        FileUtils.createFileIfNotExist(vFile.absolutePath).writeBytes(dataBytes)
                    }.onFailure {
                        putDebug("ImageProvider: data URI 解码写盘失败 ${it.localizedMessage}")
                    }
                    return@withContext vFile
                }
                val inputStream = when {
                    book.isEpub -> EpubFile.getImage(book, src)
                    book.isPdf -> PdfFile.getImage(book, src)
                    book.isMobi -> MobiFile.getImage(book, src)
                    else -> {
                        BookHelp.saveImage(bookSource, book, src)
                        null
                    }
                }
                inputStream?.use { input ->
                    val newFile = FileUtils.createFileIfNotExist(vFile.absolutePath)
                    FileOutputStream(newFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
            return@withContext vFile
        }
    }

    /**
     * 12-12：把 `data:` URI 解成字节。不是 data URI（或解不出来）返回 null。
     *
     * ⚠️ 必须处理**全角标点**：书源实际给的是 `data：“image/svg+xml;base64,...`，
     * 冒号是 U+FF1A、引号是 U+201C。只判 startsWith("data:") 会全部失配；
     * 引号还夹在 `data:` 与 `image` **中间**，`trim` 首尾对它无效，必须整串过滤。
     * （沙盒 4/4 验证：普通 http 串不受影响，全角串能正确归一。）
     */
    private fun decodeDataUriToBytes(raw: String): ByteArray? {
        return try {
            var normalized = raw
                .replace('\uFF1A', ':')
                .filter { it != '\u201C' && it != '\u201D' && it != '"' && it != '\'' }
                .trim()
            // ===== 12-12（真机实锤）：必须**先剥掉书源附加的 JSON 参数** =====
            // 正文里的 img src 不只含 URL，后面还拼了展示参数：
            //   data:image/svg+xml;base64,PHN2Zy...,{"style":"text"}
            // 分隔符定义在 AnalyzeUrl.paramPattern = `\s*,\s*(?=\{)`。
            // TextChapterLayout 传进来的是**完整串**（它解析参数是为了拿 style/width，
            // 并没有把剥好的 URL 回传）。若不先剥，整段会被当成 base64 一起解码，
            // 得到的字节不是合法 SVG ⇒ SvgUtils.getSize 报 Unsupported image type
            // ⇒ 每次进章都要重试一遍（06:59:28 连续 5 条 Unsupported image type 即此）。
            val paramMatch = Regex("\\s*,\\s*(?=\\{)").find(normalized)
            if (paramMatch != null) {
                normalized = normalized.substring(0, paramMatch.range.first).trim()
            }
            if (!normalized.startsWith("data:", ignoreCase = true)) return null
            val commaIdx = normalized.indexOf(',')
            if (commaIdx < 0) return null
            val meta = normalized.substring(0, commaIdx)
            // 只处理 base64 形态；其余（如 data:text/plain,abc）不当作图片
            if (!meta.contains("base64", ignoreCase = true)) return null
            val payload = normalized.substring(commaIdx + 1)
            if (payload.isBlank()) return null
            Base64.decode(payload, Base64.DEFAULT)
        } catch (e: Exception) {
            putDebug("ImageProvider: data URI 解析失败 ${e.localizedMessage}")
            null
        }
    }

    /**
     *获取图片宽度高度信息
     */
    suspend fun getImageSize(
        book: Book,
        src: String,
        bookSource: BookSource?
    ): Size {
        val file = cacheImage(book, src, bookSource)
        val op = BitmapFactory.Options()
        // inJustDecodeBounds如果设置为true,仅仅返回图片实际的宽和高,宽和高是赋值给opts.outWidth,opts.outHeight;
        op.inJustDecodeBounds = true
        BitmapFactory.decodeFile(file.absolutePath, op)
        if (op.outWidth < 1 && op.outHeight < 1) {
            //svg size
            val size = SvgUtils.getSize(file.absolutePath)
            if (size != null) return size
            putDebug("ImageProvider: $src Unsupported image type")
            //file.delete() 重复下载
            return Size(errorBitmap.width, errorBitmap.height)
        }
        return Size(op.outWidth, op.outHeight)
    }

    /**
     *获取bitmap 使用LruCache缓存
     */
    fun getImage(
        book: Book,
        src: String,
        width: Int,
        height: Int? = null
    ): Bitmap {
        //src为空白时 可能被净化替换掉了 或者规则失效
        if (book.getUseReplaceRule() && src.isBlank()) {
            book.setUseReplaceRule(false)
            appCtx.toastOnUi(R.string.error_image_url_empty)
        }
        // ===== 12-12：`idata:` 短引用由 BookHelp.getImage 入口统一处理 =====
        // （真机教训：上一版只在 cacheImage 加分支、漏了这里 ⇒ 进程内靠 LruCache 侥幸正常，
        //   APP 重启后缓存清空 ⇒ 全部段评图变坏图。现在收在 getImage 入口一处，见 BookHelp。）
        val vFile = BookHelp.getImage(book, src)
        if (!vFile.exists()) return errorBitmap
        //epub文件提供图片链接是相对链接，同时阅读多个epub文件，缓存命中错误
        //bitmapLruCache的key同一改成缓存文件的路径
        val cacheBitmap = getNotRecycled(vFile.absolutePath)
        if (cacheBitmap != null) return cacheBitmap
        return kotlin.runCatching {
            val bitmap = BitmapUtils.decodeBitmap(vFile.absolutePath, width, height)
                ?: SvgUtils.createBitmap(vFile.absolutePath, width, height)
                ?: throw NoStackTraceException(appCtx.getString(R.string.error_decode_bitmap))
            put(vFile.absolutePath, bitmap)
            bitmap
        }.onFailure {
            //错误图片占位,防止重复获取
            put(vFile.absolutePath, errorBitmap)
        }.getOrDefault(errorBitmap)
    }

    fun clear() {
        bitmapLruCache.evictAll()
    }

}
