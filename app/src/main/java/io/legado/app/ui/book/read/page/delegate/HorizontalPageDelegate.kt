package io.legado.app.ui.book.read.page.delegate

import android.view.MotionEvent
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.entities.PageDirection
import io.legado.app.utils.canvasrecorder.CanvasRecorderFactory
import io.legado.app.utils.screenshot
import kotlin.math.abs

abstract class HorizontalPageDelegate(readView: ReadView) : PageDelegate(readView) {

    protected var curRecorder = CanvasRecorderFactory.create()
    protected var prevRecorder = CanvasRecorderFactory.create()
    protected var nextRecorder = CanvasRecorderFactory.create()
    private val slopSquare get() = readView.pageSlopSquare2
    //本次翻页动画是否来自一次已完成的翻页手势（点击/按键或松手后的滑页）：
    //快速连翻时被打断就先把这一翻落地，保证两下手势各翻一页
    private var turnAnimPending = false

    override fun setDirection(direction: PageDirection) {
        super.setDirection(direction)
        setBitmap()
    }

    open fun setBitmap() {
        when (mDirection) {
            PageDirection.PREV -> {
                prevPage.screenshot(prevRecorder)
                curPage.screenshot(curRecorder)
            }

            PageDirection.NEXT -> {
                nextPage.screenshot(nextRecorder)
                curPage.screenshot(curRecorder)
            }

            else -> Unit
        }
    }

    fun upRecorder() {
        curRecorder.recycle()
        prevRecorder.recycle()
        nextRecorder.recycle()
        curRecorder = CanvasRecorderFactory.create()
        prevRecorder = CanvasRecorderFactory.create()
        nextRecorder = CanvasRecorderFactory.create()
    }

    override fun onTouch(event: MotionEvent) {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                abortAnim()
            }

            MotionEvent.ACTION_MOVE -> {
                onScroll(event)
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                // 松手后进入翻页回弹/收尾动画：标记为一次已完成的翻页手势
                turnAnimPending = event.action == MotionEvent.ACTION_UP && !isCancel
                onAnimStart(readView.defaultAnimationSpeed)
            }
        }
    }

    private fun onScroll(event: MotionEvent) {
        val action: Int = event.action
        val pointerUp =
            action and MotionEvent.ACTION_MASK == MotionEvent.ACTION_POINTER_UP
        val skipIndex = if (pointerUp) event.actionIndex else -1
        // Determine focal point
        var sumX = 0f
        var sumY = 0f
        val count: Int = event.pointerCount
        for (i in 0 until count) {
            if (skipIndex == i) continue
            sumX += event.getX(i)
            sumY += event.getY(i)
        }
        val div = if (pointerUp) count - 1 else count
        val focusX = sumX / div
        val focusY = sumY / div
        //判断是否移动了
        if (!isMoved) {
            val deltaX = (focusX - startX).toInt()
            val deltaY = (focusY - startY).toInt()
            val distance = deltaX * deltaX + deltaY * deltaY
            //起点落在屏幕顶部 10% 内时不翻页：该区域让给下拉状态栏，避免误触。
            //注意只能在这里（!isMoved 分支）判定：一旦翻页开始，startY 会被
            //setStartPoint 重置为当前触点，届时再判定会误伤正在进行的翻页。
            //必须横向主导才算翻页拖拽：原先只算欧氏距离、不分方向，纯竖滑
            //第一帧也会点亮 isMoved，使 ReadView 的 pageDragging 为真并自第 2 帧
            //起吞掉中底部上滑/下滑手势，ACTION_UP 还会被误当翻页收尾。
            //加横向主导后竖滑不进入翻页，横滑（含略斜）照常成立，12-26 的
            //「翻页已成立就不被上下滑抢走」锁继续生效。
            isMoved = distance > slopSquare
                    && abs(deltaX) >= abs(deltaY)
                    && startY >= viewHeight * 0.1f
            if (isMoved) {
                if (sumX - startX > 0) {
                    //如果上一页不存在
                    if (!hasPrev()) {
                        noNext = true
                        return
                    }
                    setDirection(PageDirection.PREV)
                } else {
                    //如果不存在表示没有下一页了
                    if (!hasNext()) {
                        noNext = true
                        return
                    }
                    setDirection(PageDirection.NEXT)
                }
                readView.setStartPoint(event.x, event.y, false)
            }
        }
        if (isMoved) {
            isCancel = if (mDirection == PageDirection.NEXT) sumX > lastX else sumX < lastX
            isRunning = true
            //设置触摸点
            readView.setTouchPoint(sumX, sumY)
        }
    }

    override fun abortAnim() {
        // 中断前是否正处于交互中：拖拽时 scroller 是空闲的（isFinished=true），
        // 但 isRunning 仍为 true、屏幕上正画着被拖到一半的翻页帧。
        val animating = isRunning || !scroller.isFinished
        // 快速连翻（12-27）：上一次点击或滑页已松手、动画还在走，新手势的
        // ACTION_DOWN 就会进来 abortAnim。每次完整手势都应各翻一页，打断前先把
        // 上一翻落地，否则快速连点/连滑只会重开同一翻、净翻 1 页。
        // 仅「已完成的翻页手势」才落地；拖拽中的手势、回弹（isCancel）仍作废，
        // 避免一次手势因被上下滑接管或多点触控而多翻。
        val commitInterruptedTurn =
            turnAnimPending && !scroller.isFinished && !isCancel
        turnAnimPending = false
        isStarted = false
        isMoved = false
        isRunning = false
        if (!scroller.isFinished) {
            readView.isAbortAnim = true
            scroller.abortAnimation()
            // 12-23：拖拽/回弹被打断的翻页作废，不提交（避免一次手势被接管或一个
            // 手势多提交）。12-27：已松手或点击完成的翻页动画被新手势打断时，
            // 先把这一翻落地，保证快速连点/连滑两下各翻一页、不吞翻页。
            if (commitInterruptedTurn) {
                readView.fillPage(mDirection)
            }
            readView.invalidate()
        } else {
            readView.isAbortAnim = false
            // 拖拽进行中被别的识别接管（上滑进朗读面板、顶部下滑、朗读面板上下滑等
            // 都会调 abortAnim）：此时 scroller 早已空闲，但画面上还留着拖到一半的
            // 半页帧。不重绘的话这一帧会一直停在屏幕上 = 覆盖翻页「卡在中间」。
            if (animating) {
                readView.invalidate()
            }
        }
    }

    override fun nextPageByAnim(animationSpeed: Int) {
        abortAnim()
        if (!hasNext()) return
        setDirection(PageDirection.NEXT)
        val y = when {
            startY > viewHeight / 2 -> viewHeight.toFloat() * 0.9f
            else -> 1f
        }
        readView.setStartPoint(viewWidth.toFloat() * 0.9f, y, false)
        turnAnimPending = true
        onAnimStart(animationSpeed)
    }

    override fun prevPageByAnim(animationSpeed: Int) {
        abortAnim()
        if (!hasPrev()) return
        setDirection(PageDirection.PREV)
        readView.setStartPoint(0f, viewHeight.toFloat(), false)
        turnAnimPending = true
        onAnimStart(animationSpeed)
    }

    override fun onDestroy() {
        super.onDestroy()
        prevRecorder.recycle()
        curRecorder.recycle()
        nextRecorder.recycle()
    }

}
