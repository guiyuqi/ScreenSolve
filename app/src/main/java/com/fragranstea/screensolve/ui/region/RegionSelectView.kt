package com.fragranstea.screensolve.ui.region

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.fragranstea.screensolve.R
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 选区视图。
 *
 * 交互模型（M3 真机反馈后改成这版）：**先给一个预选框，再让用户拖四个角**。
 * 比"空白画布上重新拖一个框"自然得多 —— 用户多数时候只需要微调，而不是从头画。
 *
 * 手势约定：
 * - 拖角：调整该角（四角各自独立，命中判定给 34dp 的手指容差，比视觉半径大得多）
 * - 框内拖动：整体平移
 * - 框外拖动：重新画一个新框（保留旧的拖拽习惯）
 */
class RegionSelectView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** 选区变化回调；null 表示当前没有有效选区。 */
    var onSelectionChanged: ((Rect?) -> Unit)? = null

    private var frame: Bitmap? = null

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint().apply { color = DIM_COLOR }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        color = ContextCompat.getColor(context, R.color.brand)
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
        color = ContextCompat.getColor(context, R.color.brand)
    }

    private val density = resources.displayMetrics.density
    private val dstRect = RectF()

    /** 选区（视图坐标系）。 */
    private val selRect = RectF()
    private var hasSelection = false

    private var mode = DragMode.NONE
    private var lastX = 0f
    private var lastY = 0f

    /** 手指命中半径：远大于绘制的圆点半径，避免"看起来点到了却拖不动"。 */
    private val touchRadius = 34f * density
    private val handleRadius = 9f * density
    private val minSize = 32f * density

    private enum class DragMode { NONE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, MOVE, NEW }

    fun setFrame(bitmap: Bitmap) {
        frame = bitmap
        computeDstRect()
        applyDefaultSelection()
        notifySelection()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val previous = RectF(dstRect)
        computeDstRect()
        if (hasSelection && !previous.isEmpty) {
            // 旋转或窗口缩放后仍框住原图的同一部分。
            val transform = Matrix()
            transform.setRectToRect(previous, dstRect, Matrix.ScaleToFit.FILL)
            transform.mapRect(selRect)
        } else {
            applyDefaultSelection()
        }
        mode = DragMode.NONE
        notifySelection()
    }

    /**
     * 计算位图在视图里的目标矩形：**等比缩放居中**，多余部分留黑边。
     *
     * 之前是把位图直接铺满整个视图（dstRect = 视图矩形）：截屏时位图比例和屏幕一致所以看不出来，
     * 换成拍照（4:3）后画面被横向拉伸 —— 看着变形，框选手感也不对。
     */
    private fun computeDstRect() {
        val bmp = frame
        val w = width
        val h = height
        if (bmp == null || w <= 0 || h <= 0) {
            dstRect.setEmpty()
            return
        }
        // 选框拖到图片边界时也要留得下四个圆点。
        val margin = handleRadius + handleStrokePaint.strokeWidth / 2f
        val scale = minOf(
            (w - 2 * margin).coerceAtLeast(1f) / bmp.width,
            (h - 2 * margin).coerceAtLeast(1f) / bmp.height,
        )
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (w - drawW) / 2f
        val top = (h - drawH) / 2f
        dstRect.set(left, top, left + drawW, top + drawH)
    }

    /** 预选框落在图片区域内，有黑边时不能按整个视图算。 */
    private fun applyDefaultSelection() {
        hasSelection = !dstRect.isEmpty
        if (!hasSelection) return
        val left = dstRect.left
        val top = dstRect.top
        val right = dstRect.right
        val bottom = dstRect.bottom
        val insetX = (right - left) * 0.04f
        val insetY = (bottom - top) * 0.08f
        selRect.set(left + insetX, top + insetY, right - insetX, bottom - insetY * 1.2f)
    }

    /** 当前选区（位图坐标系）；不存在时返回 null。 */
    fun selectionInBitmap(): Rect? {
        if (!hasSelection || dstRect.isEmpty) return null
        val bmp = frame ?: return null
        if (selRect.width() < 4f || selRect.height() < 4f) return null
        val scaleX = bmp.width / dstRect.width()
        val scaleY = bmp.height / dstRect.height()
        return Rect(
            ((selRect.left - dstRect.left) * scaleX).roundToInt().coerceIn(0, bmp.width),
            ((selRect.top - dstRect.top) * scaleY).roundToInt().coerceIn(0, bmp.height),
            ((selRect.right - dstRect.left) * scaleX).roundToInt().coerceIn(0, bmp.width),
            ((selRect.bottom - dstRect.top) * scaleY).roundToInt().coerceIn(0, bmp.height),
        ).takeUnless { it.isEmpty }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = frame ?: return

        canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)

        if (!hasSelection) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            return
        }

        // 只压暗选区之外的四个矩形，比 PorterDuff.CLEAR 更省事也更稳
        canvas.drawRect(0f, 0f, width.toFloat(), selRect.top, dimPaint)
        canvas.drawRect(0f, selRect.bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, selRect.top, selRect.left, selRect.bottom, dimPaint)
        canvas.drawRect(selRect.right, selRect.top, width.toFloat(), selRect.bottom, dimPaint)

        canvas.drawRect(selRect, borderPaint)

        // 四角拖拽点
        drawHandle(canvas, selRect.left, selRect.top)
        drawHandle(canvas, selRect.right, selRect.top)
        drawHandle(canvas, selRect.left, selRect.bottom)
        drawHandle(canvas, selRect.right, selRect.bottom)
    }

    private fun drawHandle(canvas: Canvas, x: Float, y: Float) {
        canvas.drawCircle(x, y, handleRadius, handleFillPaint)
        canvas.drawCircle(x, y, handleRadius, handleStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (frame == null || dstRect.isEmpty) return false
        val x = event.x.coerceIn(dstRect.left, dstRect.right)
        val y = event.y.coerceIn(dstRect.top, dstRect.bottom)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = x
                lastY = y
                mode = resolveMode(event.x, event.y)
                if (mode == DragMode.NEW) {
                    // 黑边上的触摸可以够到角点，但不能从黑边新建选框。
                    if (!dstRect.contains(event.x, event.y)) return false
                    // 从框外开始拖：清掉旧框，重新画
                    hasSelection = false
                    notifySelection()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    DragMode.NONE -> return false
                    DragMode.NEW -> {
                        selRect.set(minOf(lastX, x), minOf(lastY, y), maxOf(lastX, x), maxOf(lastY, y))
                        hasSelection = selRect.width() >= minSize && selRect.height() >= minSize
                    }

                    DragMode.MOVE -> {
                        val dx = (x - lastX).coerceAtLeast(dstRect.left - selRect.left)
                            .coerceAtMost(dstRect.right - selRect.right)
                        val dy = (y - lastY).coerceAtLeast(dstRect.top - selRect.top)
                            .coerceAtMost(dstRect.bottom - selRect.bottom)
                        selRect.offset(dx, dy)
                        lastX = x
                        lastY = y
                    }

                    else -> resizeFromCorner(x, y)
                }
                notifySelection()
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 拖出来的新框太小，或者被拖成了零面积：恢复预选框，别让用户面对"什么都没有"
                if (!hasSelection) applyDefaultSelection()
                mode = DragMode.NONE
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                notifySelection()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun resizeFromCorner(x: Float, y: Float) {
        // 窗口缩小后原框可能已小于最小拖动尺寸，仍允许用户向外拉大。
        val minWidth = minOf(minSize, selRect.width())
        val minHeight = minOf(minSize, selRect.height())
        if (mode == DragMode.TOP_LEFT || mode == DragMode.BOTTOM_LEFT) {
            selRect.left = minOf(x, selRect.right - minWidth)
        } else {
            selRect.right = maxOf(x, selRect.left + minWidth)
        }
        if (mode == DragMode.TOP_LEFT || mode == DragMode.TOP_RIGHT) {
            selRect.top = minOf(y, selRect.bottom - minHeight)
        } else {
            selRect.bottom = maxOf(y, selRect.top + minHeight)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun resolveMode(x: Float, y: Float): DragMode {
        if (!hasSelection) return DragMode.NEW
        // 小选框的触摸范围可能重叠，优先调整离手指最近的角。
        val left = x < selRect.centerX()
        val top = y < selRect.centerY()
        val cornerX = if (left) selRect.left else selRect.right
        val cornerY = if (top) selRect.top else selRect.bottom
        if (hypot(x - cornerX, y - cornerY) <= touchRadius) {
            return when {
                top && left -> DragMode.TOP_LEFT
                top -> DragMode.TOP_RIGHT
                left -> DragMode.BOTTOM_LEFT
                else -> DragMode.BOTTOM_RIGHT
            }
        }
        return if (selRect.contains(x, y)) DragMode.MOVE else DragMode.NEW
    }

    private fun notifySelection() {
        onSelectionChanged?.invoke(selectionInBitmap())
    }

    private companion object {
        const val DIM_COLOR = 0x99000000.toInt()
    }
}
