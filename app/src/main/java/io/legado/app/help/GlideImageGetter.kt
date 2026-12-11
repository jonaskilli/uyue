package io.legado.app.help

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.text.Html
import android.util.Size
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.gif.GifDrawable
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import io.legado.app.model.analyzeRule.AnalyzeUrl.Companion.paramPattern
import io.legado.app.utils.GSON
import io.legado.app.utils.dpToPx
import io.legado.app.utils.fromJsonObject
import java.lang.ref.WeakReference
import io.legado.app.utils.lifecycle
import java.io.ByteArrayInputStream
import kotlin.io.encoding.Base64
import io.legado.app.utils.SvgUtils
import java.util.concurrent.ConcurrentHashMap
import kotlin.text.dropLast
import kotlin.text.endsWith
import kotlin.text.toIntOrNull

class GlideImageGetter(
    context: Context,
    textView: TextView,
    private  val lifecycle: Lifecycle
) : Html.ImageGetter, Drawable.Callback {
    private val textViewRef = WeakReference(textView)
    private val contextRef = WeakReference(context)
    private val cacheDrawable = ConcurrentHashMap<String, GlideUrlDrawable>()
    private val pendingImages = mutableSetOf<String>()
    private val emptyDrawable by lazy {
        object : Drawable() {
            override fun draw(canvas: Canvas) = Unit
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: ColorFilter?) = Unit
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSPARENT
            override fun getIntrinsicWidth(): Int = 0
            override fun getIntrinsicHeight(): Int = 0
        }
    }
    private val availableWidth by lazy {
        val textView = textViewRef.get() ?: return@lazy 800
        textView.width - textView.paddingLeft - textView.paddingRight - 8.dpToPx() //8是为了文字对齐额外的右边距
    }

    override fun getDrawable(rawSource: String?): Drawable {
        val context = contextRef.get()
        if (context == null || rawSource.isNullOrBlank()) {
            return emptyDrawable
        }
        // ===== 12-12：归一化被中文标点污染的 data URI（**目的：让段评图能正常显示**）=====
        // 实测（《拉群掉马后》第3章，od 验字节）书源返回的内嵌段评图是：
        //   data：“image/svg+xml;base64,PHN2Zy...
        // 冒号是中文 U+FF1A、引号是中文 U+201C。
        // 而下面本来就有 `startsWith("data:image/svg")` 的解码分支——只因为这两个
        // 中文标点，判断失败，图片被当成普通网络 URL 交给 Glide，最终解析失败显示空图。
        // ⇒ **只清标点、不动任何逻辑**：清完以后它就能走进原有的 SVG 解码分支正常渲染。
        // （这与「关掉图片显示」完全是两回事：关掉是不画图；这里是修好让图能画出来。）
        // ⚠️ 引号必须**整串删除**而不是 trim 首尾：实测串是 `data：“image…`，
        //    引号夹在 `data:` 与 `image` **中间**，trim 首尾对它无效（沙盒 4/4 验证）。
        val source = rawSource
            .replace('\uFF1A', ':')   // 中文冒号 → 英文冒号
            .filter { it != '\u201C' && it != '\u201D' && it != '"' && it != '\'' }
            .trim()
        var style: Map<String, String>? = null
        if (source.startsWith("data:image/svg")) {
            var data:String? = null
            val urlMatcher = paramPattern.matcher(source)
            if (urlMatcher.find()) {
                val urlOptionStr = source.substring(urlMatcher.end())
                style = GSON.fromJsonObject<Map<String, String>>(urlOptionStr).getOrNull()
                data = source.take(urlMatcher.start())
            }
            val inputStream = ByteArrayInputStream(Base64.decode((data ?: source).substringAfter(",")))
            val (pictureDrawable, size) = SvgUtils.createDrawable(inputStream) ?: return emptyDrawable
            val rect = getDrawableRect(size, style)
            pictureDrawable.bounds = rect
            return pictureDrawable
        }
        cacheDrawable[source]?.let {
            return it
        }
        val urlDrawable = GlideUrlDrawable()
        cacheDrawable[source] = urlDrawable
        pendingImages.add(source)
        val urlMatcher = paramPattern.matcher(source)
        if (urlMatcher.find()) {
            val urlOptionStr = source.substring(urlMatcher.end())
            style = GSON.fromJsonObject<Map<String, String>>(urlOptionStr).getOrNull()
        }
        val target = ImageTarget(urlDrawable, source, style)
        Glide.with(context).lifecycle(lifecycle)
            .load(source)
            .into(target)
        return urlDrawable
    }

    private fun getDrawableRect(size: Size, style: Map<String, String>?): Rect {
        val drawableWidth = size.width.coerceAtLeast(1)
        val drawableHeight = size.height.coerceAtLeast(1)
        if (style == null) {
            return Rect(0, 0, drawableWidth, drawableHeight)
        }
        val styleWidth = style["width"]
        val styleType = style["style"]
        if (styleWidth == null && styleType == null) {
            return Rect(0, 0, drawableWidth, drawableHeight)
        }
        val imgWidth = if (styleWidth?.endsWith("%")  == true) {
            val sWidth = styleWidth.dropLast(1).toIntOrNull() ?: 80
            availableWidth * sWidth / 100
        } else {
            val sWidth = styleWidth?.toIntOrNull() ?: 0
            if (sWidth > 0) {
                sWidth
            } else {
                drawableWidth
            }
        }
        val showWidth = availableWidth.takeIf { it in 1..<imgWidth } ?: imgWidth
        val showHeight = (drawableHeight * showWidth / drawableWidth.toFloat()).toInt()
        val left = when (styleType) {
            "center" -> (availableWidth - showWidth) / 2
            "right" -> availableWidth - showWidth
            else -> 0
        }
        return Rect(left, 0, left + showWidth, showHeight)
     }

    private fun notifyImageLoaded(source: String) {
        pendingImages.remove(source)
        if (pendingImages.isEmpty()) {
            val textView = textViewRef.get() ?: return
            textView.text = textView.text
        }
    }

    override fun invalidateDrawable(who: Drawable) {
        textViewRef.get()?.invalidate()
    }

    override fun scheduleDrawable(
        who: Drawable,
        what: Runnable,
        `when`: Long
    ) {
    }

    override fun unscheduleDrawable(
        who: Drawable,
        what: Runnable
    ) {
    }

    private inner class GlideUrlDrawable(): Drawable(), Animatable {
        private var mDrawable: Drawable? = null
        private var gDrawable: GifDrawable? = null

        fun setDrawable(drawable: Drawable?) {
            if (drawable is GifDrawable) {
                gDrawable?.apply{
                    callback = null
                    stop()
                }
                gDrawable = drawable.apply{
                    if (!isRunning) {
                        callback = this@GlideImageGetter
                        start()
                    }
                }
                mDrawable = null
            } else {
                gDrawable?.apply{
                    callback = null
                    stop()
                }
                gDrawable = null
                mDrawable = drawable
            }
        }

        fun clear() {
            gDrawable?.apply{
                callback = null
                stop()
            }
            gDrawable = null
            mDrawable = null
        }

        override fun draw(canvas: Canvas) {
            (mDrawable ?: gDrawable)?.draw(canvas)
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            (mDrawable ?: gDrawable)?.bounds = bounds
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int {
            return (mDrawable ?: gDrawable)?.opacity ?: PixelFormat.TRANSLUCENT
        }

        override fun setAlpha(alpha: Int) {
            mDrawable?.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            mDrawable?.colorFilter = colorFilter
        }

        override fun getIntrinsicWidth(): Int {
            return (mDrawable ?: gDrawable)?.intrinsicWidth ?: 0
        }

        override fun getIntrinsicHeight(): Int {
            return (mDrawable ?: gDrawable)?.intrinsicHeight ?: 0
        }

        override fun isRunning(): Boolean {
            return gDrawable?.isRunning == true
        }

        override fun start() {
            gDrawable?.start()
        }

        override fun stop() {
            gDrawable?.stop()
        }
    }

    private inner class ImageTarget(
        private val urlDrawable: GlideUrlDrawable,
        private val source: String,
        private val style: Map<String, String>?
    ) : CustomTarget<Drawable>() {

        override fun onResourceReady(
            drawable: Drawable,
            transition: Transition<in Drawable>?
        ) {
            urlDrawable.setDrawable(drawable)
            val rect = getDrawableRect(Size(drawable.intrinsicWidth, drawable.intrinsicHeight), style)
            urlDrawable.bounds = rect
            notifyImageLoaded(source)
        }

        override fun onLoadCleared(placeholder: Drawable?) {
            urlDrawable.clear()
            cacheDrawable.remove(source)
        }

        override fun onLoadFailed(errorDrawable: Drawable?) {
            urlDrawable.setDrawable(errorDrawable)
            notifyImageLoaded(source)
        }
    }

    fun start() {
        cacheDrawable.values.forEach { drawable ->
            drawable.start()
        }
    }

    fun stop() {
        cacheDrawable.values.forEach { drawable ->
            drawable.stop()
        }
    }

    fun clear() {
        cacheDrawable.values.forEach { drawable ->
            drawable.clear()
        }
        cacheDrawable.clear()
        contextRef.clear()
        textViewRef.clear()
    }
}