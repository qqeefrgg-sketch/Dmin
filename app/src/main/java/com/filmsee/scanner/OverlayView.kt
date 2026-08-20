package com.filmsee.scanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 取景框 + 各种读数。裁切框是在"预览画面"内部的归一化坐标里定义的，
 * 这样不管画面怎么等比缩放塞进屏幕，框和统计区域始终对得上。
 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // ---- 外部状态 ----
    var previewRect = RectF(0f, 0f, 1f, 1f)
        set(v) { field = v; invalidate() }

    /** 框在屏幕上的宽高比。3:2 横 = 1.5 */
    var frameAspect = 1.5f
        set(v) { field = v; clampCrop(); notifyCrop(); invalidate() }

    var cropCX = 0.5f
    var cropCY = 0.5f
    var cropW = 0.86f

    var showGrid = true
        set(v) { field = v; invalidate() }
    var showHistogram = true
        set(v) { field = v; invalidate() }
    var showLevel = true
        set(v) { field = v; invalidate() }
    var cropFill = false
        set(v) { field = v; invalidate() }

    var analysis: Analysis? = null
    var sharpness = 0f
    var sharpPeak = 0f
    var tiltX = 0f     // 归一化倾斜，0 = 水平
    var tiltY = 0f
    var statusText = ""
    var afLocked = false
    var debugText = ""
    var showDebug = false
        set(v) { field = v; invalidate() }

    // ---- 回调 ----
    var onCropChanged: ((l: Float, t: Float, r: Float, b: Float) -> Unit)? = null
    var onTapFocus: ((u: Float, vDown: Float) -> Unit)? = null
    var onPinchZoom: ((factor: Float) -> Unit)? = null

    // ---- 画笔 ----
    private val dp = resources.displayMetrics.density
    private val pScrim = Paint().apply { color = 0x9E000000.toInt() }
    private val pFrame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f * dp; color = Color.WHITE
    }
    private val pCorner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.2f * dp; color = 0xFFFFD27A.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val pGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 0.8f * dp; color = 0x55FFFFFF
    }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 11f * dp
    }
    private val pTextDim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB0FFFFFF.toInt(); textSize = 10f * dp
    }
    private val pWarn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6B4A.toInt(); textSize = 11f * dp
    }
    private val pPanel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C000000.toInt() }
    private val pHist = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pBar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pReticle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = 0xFFFFD27A.toInt()
    }
    private val pLevel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * dp; color = 0x66FFFFFF
    }
    private val path = Path()
    private val touchRect = RectF()

    // ---- 手势 ----
    private enum class Drag { NONE, MOVE, RESIZE }
    private var drag = Drag.NONE
    private var dragCorner = 0
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var startCX = 0f
    private var startCY = 0f
    private var startW = 0f
    private var moved = false

    private var reticleX = 0f
    private var reticleY = 0f
    private var reticleAt = 0L

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                onPinchZoom?.invoke(d.scaleFactor)
                return true
            }
        })

    // ---------------------------------------------------------------- 裁切框

    /** 框的归一化高度，由屏幕宽高比反推。 */
    private fun cropH(): Float {
        val pw = max(previewRect.width(), 1f)
        val ph = max(previewRect.height(), 1f)
        return cropW * pw / frameAspect / ph
    }

    fun cropLeft() = cropCX - cropW / 2f
    fun cropTop() = cropCY - cropH() / 2f
    fun cropRight() = cropCX + cropW / 2f
    fun cropBottom() = cropCY + cropH() / 2f

    private fun clampCrop() {
        cropW = cropW.coerceIn(0.12f, 1f)
        var h = cropH()
        if (h > 1f) {
            cropW *= 1f / h
            h = cropH()
        }
        cropCX = cropCX.coerceIn(cropW / 2f, 1f - cropW / 2f)
        cropCY = cropCY.coerceIn(h / 2f, 1f - h / 2f)
    }

    private fun notifyCrop() {
        onCropChanged?.invoke(cropLeft(), cropTop(), cropRight(), cropBottom())
    }

    fun pushCrop() { clampCrop(); notifyCrop(); invalidate() }

    private fun screenCrop(out: RectF) {
        val pw = previewRect.width()
        val ph = previewRect.height()
        out.set(
            previewRect.left + cropLeft() * pw,
            previewRect.top + cropTop() * ph,
            previewRect.left + cropRight() * pw,
            previewRect.top + cropBottom() * ph,
        )
    }

    // ---------------------------------------------------------------- 触摸

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount > 1) { drag = Drag.NONE; return true }
        if (cropFill) {
            // 满屏预览下不动框，只保留点按对焦
            if (event.actionMasked == MotionEvent.ACTION_UP) tapFocus(event.x, event.y)
            return true
        }

        val r = touchRect; screenCrop(r)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; downTime = System.currentTimeMillis()
                moved = false
                startCX = cropCX; startCY = cropCY; startW = cropW
                dragCorner = nearCorner(event.x, event.y, r)
                drag = if (dragCorner >= 0) Drag.RESIZE else Drag.MOVE
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (hypot(dx, dy) > 6f * dp) moved = true
                if (!moved) return true
                val pw = max(previewRect.width(), 1f)
                val ph = max(previewRect.height(), 1f)
                when (drag) {
                    Drag.MOVE -> {
                        cropCX = startCX + dx / pw
                        cropCY = startCY + dy / ph
                        clampCrop(); notifyCrop(); invalidate()
                    }
                    Drag.RESIZE -> {
                        // 角上拖动，按到中心的距离变化等比缩放，宽高比锁死
                        val sign = if (dragCorner == 0 || dragCorner == 2) -1f else 1f
                        cropW = startW + sign * 2f * dx / pw
                        clampCrop(); notifyCrop(); invalidate()
                    }
                    else -> {}
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!moved && System.currentTimeMillis() - downTime < 400) tapFocus(event.x, event.y)
                drag = Drag.NONE
            }
        }
        return true
    }

    private fun tapFocus(x: Float, y: Float) {
        if (previewRect.width() < 1f) return
        val u = ((x - previewRect.left) / previewRect.width()).coerceIn(0f, 1f)
        val v = ((y - previewRect.top) / previewRect.height()).coerceIn(0f, 1f)
        reticleX = x; reticleY = y; reticleAt = System.currentTimeMillis()
        onTapFocus?.invoke(u, v)
        invalidate()
    }

    /** 返回最近的角序号（0 左上 1 右上 2 左下 3 右下），不在角上返回 -1。 */
    private fun nearCorner(x: Float, y: Float, r: RectF): Int {
        val tol = 30f * dp
        val cs = arrayOf(
            floatArrayOf(r.left, r.top), floatArrayOf(r.right, r.top),
            floatArrayOf(r.left, r.bottom), floatArrayOf(r.right, r.bottom)
        )
        for (i in cs.indices) {
            if (hypot(x - cs[i][0], y - cs[i][1]) < tol) return i
        }
        return -1
    }

    // ---------------------------------------------------------------- 绘制

    private val tmpRect = RectF()

    override fun onDraw(canvas: Canvas) {
        if (!cropFill) {
            screenCrop(tmpRect)
            drawScrim(canvas, tmpRect)
            drawFrame(canvas, tmpRect)
        }
        drawReadouts(canvas)
        drawReticle(canvas)
        if (showLevel) drawLevel(canvas)
        if (reticleAt > 0 && System.currentTimeMillis() - reticleAt < 1500) {
            postInvalidateDelayed(60)
        }
    }

    private fun drawScrim(c: Canvas, r: RectF) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRect(0f, 0f, w, r.top, pScrim)
        c.drawRect(0f, r.bottom, w, h, pScrim)
        c.drawRect(0f, r.top, r.left, r.bottom, pScrim)
        c.drawRect(r.right, r.top, w, r.bottom, pScrim)
    }

    private fun drawFrame(c: Canvas, r: RectF) {
        c.drawRect(r, pFrame)
        if (showGrid) {
            val w3 = r.width() / 3f
            val h3 = r.height() / 3f
            for (i in 1..2) {
                c.drawLine(r.left + w3 * i, r.top, r.left + w3 * i, r.bottom, pGrid)
                c.drawLine(r.left, r.top + h3 * i, r.right, r.top + h3 * i, pGrid)
            }
        }
        // 角标，同时也是缩放手柄
        val len = min(r.width(), r.height()) * 0.12f
        path.reset()
        path.moveTo(r.left, r.top + len); path.lineTo(r.left, r.top); path.lineTo(r.left + len, r.top)
        path.moveTo(r.right - len, r.top); path.lineTo(r.right, r.top); path.lineTo(r.right, r.top + len)
        path.moveTo(r.left, r.bottom - len); path.lineTo(r.left, r.bottom); path.lineTo(r.left + len, r.bottom)
        path.moveTo(r.right - len, r.bottom); path.lineTo(r.right, r.bottom); path.lineTo(r.right, r.bottom - len)
        c.drawPath(path, pCorner)
    }

    private fun drawReticle(c: Canvas) {
        val age = System.currentTimeMillis() - reticleAt
        if (reticleAt == 0L || age > 1500) return
        val t = age / 1500f
        pReticle.alpha = (255 * (1f - t)).toInt().coerceIn(0, 255)
        val s = (34f - 10f * min(t * 4f, 1f)) * dp
        c.drawRect(reticleX - s, reticleY - s, reticleX + s, reticleY + s, pReticle)
        pReticle.alpha = 255
    }

    /** 直方图 + 清晰度条 + 状态行，都堆在左上角。 */
    private fun drawReadouts(c: Canvas) {
        val a = analysis
        val pad = 10f * dp
        var x = pad
        val y = pad

        if (showHistogram && a != null) {
            val hw = 132f * dp
            val hh = 56f * dp
            c.drawRoundRect(x, y, x + hw, y + hh, 6f * dp, 6f * dp, pPanel)
            drawHist(c, a, x + 3f * dp, y + 3f * dp, hw - 6f * dp, hh - 6f * dp)
            x += hw + 8f * dp
        }

        // 清晰度：条越长越实。峰值保持一小道白线，方便手动对焦时找极值。
        val bw = 16f * dp
        val bh = 56f * dp
        c.drawRoundRect(x, y, x + bw, y + bh, 6f * dp, 6f * dp, pPanel)
        val norm = min(sharpness / SHARP_FULL, 1f)
        pBar.color = when {
            norm > 0.62f -> 0xFF6FDC8C.toInt()
            norm > 0.32f -> 0xFFFFD27A.toInt()
            else -> 0xFFFF6B4A.toInt()
        }
        val inner = 3f * dp
        c.drawRect(x + inner, y + bh - inner - (bh - 2 * inner) * norm, x + bw - inner, y + bh - inner, pBar)
        val pk = min(sharpPeak / SHARP_FULL, 1f)
        pBar.color = Color.WHITE
        c.drawRect(x + inner, y + bh - inner - (bh - 2 * inner) * pk - 1f * dp,
            x + bw - inner, y + bh - inner - (bh - 2 * inner) * pk + 1f * dp, pBar)
        c.drawText("焦", x + 2.2f * dp, y + bh + 11f * dp, pTextDim)
        x += bw + 10f * dp

        // 状态行
        var ty = y + 12f * dp
        if (statusText.isNotEmpty()) {
            c.drawText(statusText, x, ty, pText); ty += 14f * dp
        }
        if (a != null) {
            c.drawText(
                "曝光 %+.2f  反差 %.2f  色温 %dK  色调 %+.0f  饱和 %.2f"
                    .format(a.exposure, a.contrast, a.tempK.toInt(), a.tint, a.saturation),
                x, ty, pTextDim
            )
            ty += 14f * dp
            if (a.baseDensityRange < 0.75f) {
                c.drawText("密度跨度偏小：光源太暗，或框里不全是底片", x, ty, pWarn)
            } else if (a.clipHigh > 1.2f) {
                c.drawText("高光溢出 %.1f%%：调低相机 EV".format(a.clipHigh), x, ty, pWarn)
            } else if (a.clipLow > 2.5f) {
                c.drawText("暗部死黑 %.1f%%：抬高黑场或加曝光".format(a.clipLow), x, ty, pWarn)
            }
        }
        if (afLocked) {
            c.drawText("对焦已锁", width - 62f * dp, y + 12f * dp, pText)
        }
        if (showDebug && debugText.isNotEmpty()) {
            c.drawText(debugText, pad, height - 10f * dp, pTextDim)
        }
    }

    private fun drawHist(c: Canvas, a: Analysis, x: Float, y: Float, w: Float, h: Float) {
        val n = Analysis.HIST_BINS
        val bw = w / n
        val mx = max(a.histMax, 1).toFloat()
        val chans = arrayOf(a.histR to 0x80FF5A4A.toInt(), a.histG to 0x8060E070.toInt(), a.histB to 0x805A9CFF.toInt())
        for ((data, color) in chans) {
            pHist.color = color
            for (i in 0 until n) {
                val v = (data[i] / mx).coerceIn(0f, 1f)
                if (v <= 0f) continue
                c.drawRect(x + i * bw, y + h - h * v, x + (i + 1) * bw, y + h, pHist)
            }
        }
    }

    /**
     * 水平仪。翻拍时手机没端平会同时带来梯形畸变和一侧虚焦，
     * 这个泡泡比肉眼判断准得多。
     */
    private fun drawLevel(c: Canvas) {
        val r = 26f * dp
        val cx = width - r - 16f * dp
        val cy = height - r - 16f * dp
        c.drawCircle(cx, cy, r, pLevel)
        c.drawCircle(cx, cy, 3.5f * dp, pLevel)
        val bx = cx + (tiltX.coerceIn(-1f, 1f)) * r
        val by = cy + (tiltY.coerceIn(-1f, 1f)) * r
        val level = hypot(tiltX, tiltY) < 0.06f
        pBar.color = if (level) 0xFF6FDC8C.toInt() else 0xFFFFD27A.toInt()
        c.drawCircle(bx, by, 6f * dp, pBar)
    }

    companion object {
        /** 清晰度条满格对应的梯度能量。经验值，够用就行。 */
        private const val SHARP_FULL = 0.055f
    }
}
