package com.cinemarawcam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Translucent Fujifilm-style real-time Luma Histogram with 41% IRE Log middle-grey marker.
 */
class FujiHistogramView(context: Context) : View(context) {
    private var bins = IntArray(64)
    private val path = Path()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(62, 18, 22, 28)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(228, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val ire41Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 251, 191, 36)
        strokeWidth = 1.5f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255)
        textSize = 18f
        isFakeBoldText = true
    }

    fun updateBins(newBins: IntArray) {
        bins = newBins
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val rect = RectF(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(rect, 10f, 10f, bgPaint)
        canvas.drawRoundRect(rect, 10f, 10f, borderPaint)

        val x41 = w * 0.41f
        canvas.drawLine(x41, 4f, x41, h - 4f, ire41Paint)

        var maxVal = 1
        for (v in bins) if (v > maxVal) maxVal = v

        path.reset()
        path.moveTo(4f, h - 4f)
        val drawW = w - 8f
        val drawH = h - 14f
        for (i in bins.indices) {
            val px = 4f + (i / 63f) * drawW
            val py = (h - 4f) - (bins[i].toFloat() / maxVal) * drawH
            path.lineTo(px, py)
        }
        path.lineTo(w - 4f, h - 4f)
        path.close()
        canvas.drawPath(path, curvePaint)

        labelPaint.color = Color.argb(190, 255, 255, 255)
        canvas.drawText("LUMA", 8f, 18f, labelPaint)
        labelPaint.color = Color.argb(220, 251, 191, 36)
        canvas.drawText("41%", w - 38f, 18f, labelPaint)
    }
}

/**
 * Cinema Metered Manual (MM) Exposure Meter displaying EV steps (0.0, +0.3, +0.5, -0.3, -0.5, etc.)
 * with live -2..0..+2 scale bar.
 */
class ExposureMeterView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val evSteps = floatArrayOf(
        -2.0f, -1.7f, -1.5f, -1.3f, -1.0f, -0.7f, -0.5f, -0.3f,
        0.0f,
        0.3f, 0.5f, 0.7f, 1.0f, 1.3f, 1.5f, 1.7f, 2.0f
    )
    private var currentEv = 0f
    private var snappedEv = 0f
    private var clippedHigh = false
    private var clippedLow = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(204, 10, 10, 13)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 161, 161, 170)
        textSize = 9f * density
        typeface = Typeface.MONOSPACE
        isFakeBoldText = true
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.RIGHT
        isFakeBoldText = true
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
        strokeWidth = 1.4f * density
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 255, 255, 255)
        strokeWidth = 1.6f * density
    }
    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 255, 255, 255)
        strokeWidth = 1f * density
    }
    private val scaleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 212, 212, 216)
        textSize = 7.5f * density
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val triPath = Path()

    fun updateEv(rawEv: Float) {
        clippedHigh = rawEv > 2.15f
        clippedLow = rawEv < -2.15f
        currentEv = rawEv.coerceIn(-2.0f, 2.0f)

        var best = 0f
        var bestDiff = Float.MAX_VALUE
        for (step in evSteps) {
            val d = abs(currentEv - step)
            if (d < bestDiff) {
                bestDiff = d
                best = step
            }
        }
        snappedEv = best
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 8f * density
        val radius = 9f * density

        val rect = RectF(0.5f * density, 0.5f * density, w - 0.5f * density, h - 0.5f * density)
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        canvas.drawRoundRect(rect, radius, radius, borderPaint)

        val absEv = abs(snappedEv)
        val accentColor = when {
            absEv <= 0.31f -> Color.parseColor("#34D399") // Emerald balanced
            absEv <= 1.35f -> Color.parseColor("#FBBF24") // Amber offset
            else -> Color.parseColor("#F87171")           // Red clipping warning
        }

        // Top row: MM label + formatted EV value
        val topBaseline = 15.5f * density
        canvas.drawText("EV", pad, topBaseline, titlePaint)

        val evText = when {
            clippedHigh -> "+2.0+"
            clippedLow -> "-2.0-"
            absEv < 0.05f -> " 0.0"
            snappedEv > 0f -> String.format(Locale.US, "+%.1f", snappedEv)
            else -> String.format(Locale.US, "%.1f", snappedEv)
        }
        valuePaint.color = accentColor
        canvas.drawText(evText, w - pad, topBaseline, valuePaint)

        // Middle scale bar (-2 to +2)
        val leftX = pad + 2f * density
        val rightX = w - pad - 2f * density
        val spanW = (rightX - leftX).coerceAtLeast(10f)
        val centerX = leftX + spanW * 0.5f
        val barY = h * 0.57f

        // Base hairline
        canvas.drawLine(leftX, barY, rightX, barY, trackPaint)

        // Live fill bar from 0 to current EV
        val norm = (currentEv + 2.0f) / 4.0f
        val posX = leftX + spanW * norm
        fillPaint.color = Color.argb(175, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        val fillHalfH = 2.6f * density
        if (abs(posX - centerX) > 1f) {
            val l = if (posX < centerX) posX else centerX
            val r = if (posX < centerX) centerX else posX
            canvas.drawRoundRect(RectF(l, barY - fillHalfH, r, barY + fillHalfH), 2f * density, 2f * density, fillPaint)
        }

        // Ticks: 13 ticks across -2..+2 (every 1/3 stop visually)
        for (i in 0..12) {
            val tx = leftX + (spanW * i) / 12f
            val isMajor = (i % 3 == 0)
            val tickH = if (i == 6) 5.5f * density else if (isMajor) 4.2f * density else 2.4f * density
            canvas.drawLine(tx, barY - tickH, tx, barY + tickH, if (isMajor) majorTickPaint else minorTickPaint)
        }

        // Crisp indicator marker above the bar
        needlePaint.color = accentColor
        val triHalf = 3.5f * density
        val triTop = barY - 9.5f * density
        val triBot = barY - 4.2f * density
        triPath.reset()
        triPath.moveTo(posX, triBot)
        triPath.lineTo(posX - triHalf, triTop)
        triPath.lineTo(posX + triHalf, triTop)
        triPath.close()
        canvas.drawPath(triPath, needlePaint)

        // Bottom scale labels (-2, -1, 0, +1, +2)
        val lblY = h - 5f * density
        canvas.drawText("-2", leftX, lblY, scaleTextPaint)
        canvas.drawText("-1", leftX + spanW * 0.25f, lblY, scaleTextPaint)
        canvas.drawText("0", centerX, lblY, scaleTextPaint)
        canvas.drawText("+1", leftX + spanW * 0.75f, lblY, scaleTextPaint)
        canvas.drawText("+2", rightX, lblY, scaleTextPaint)
    }
}

/**
 * Cinema Touch-to-Focus Reticle with animated snap-in brackets & green lock feedback.
 */
class FocusReticleView(context: Context) : View(context) {
    private val uiHandler = Handler(Looper.getMainLooper())
    private var fx = -1f
    private var fy = -1f
    private var animScale = 1f
    private var reticleAlpha = 0f
    private var focusedLocked = false
    private var labelText = "AF"

    private val density = context.resources.displayMetrics.density
    private var scaleAnim: ValueAnimator? = null
    private var fadeAnim: ValueAnimator? = null

    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.SQUARE
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 4.4f * density
        strokeCap = Paint.Cap.SQUARE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val hideRunnable = Runnable {
        fadeAnim?.cancel()
        fadeAnim = ValueAnimator.ofFloat(reticleAlpha, 0f).apply {
            duration = 320L
            addUpdateListener {
                reticleAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun showAt(x: Float, y: Float) {
        uiHandler.removeCallbacks(hideRunnable)
        fadeAnim?.cancel()
        scaleAnim?.cancel()
        fx = x
        fy = y
        focusedLocked = false
        labelText = "AF"
        reticleAlpha = 1f

        scaleAnim = ValueAnimator.ofFloat(1.38f, 1.0f).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                animScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        uiHandler.postDelayed(hideRunnable, 2200L)
        invalidate()
    }

    fun markFocused(locked: Boolean) {
        if (reticleAlpha <= 0.01f) return
        focusedLocked = locked
        labelText = if (locked) "AF LOCK" else "AF"
        uiHandler.removeCallbacks(hideRunnable)
        uiHandler.postDelayed(hideRunnable, 1300L)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (reticleAlpha <= 0.01f || fx < 0f || fy < 0f) return

        val baseHalf = 30f * density * animScale
        val cornerLen = 11f * density * animScale
        val a = (reticleAlpha * 255f).toInt().coerceIn(0, 255)
        val mainColor = if (focusedLocked) {
            Color.argb(a, 52, 211, 153)
        } else {
            Color.argb(a, 251, 191, 36)
        }

        bracketPaint.color = mainColor
        dotPaint.color = mainColor
        textPaint.color = mainColor
        shadowPaint.alpha = (reticleAlpha * 120f).toInt().coerceIn(0, 255)

        val l = fx - baseHalf
        val t = fy - baseHalf
        val r = fx + baseHalf
        val b = fy + baseHalf

        fun drawBrackets(p: Paint) {
            canvas.drawLine(l, t, l + cornerLen, t, p)
            canvas.drawLine(l, t, l, t + cornerLen, p)
            canvas.drawLine(r - cornerLen, t, r, t, p)
            canvas.drawLine(r, t, r, t + cornerLen, p)
            canvas.drawLine(l, b - cornerLen, l, b, p)
            canvas.drawLine(l, b, l + cornerLen, b, p)
            canvas.drawLine(r - cornerLen, b, r, b, p)
            canvas.drawLine(r, b - cornerLen, r, b, p)
        }

        drawBrackets(shadowPaint)
        drawBrackets(bracketPaint)
        canvas.drawCircle(fx, fy, 2.5f * density, dotPaint)
        canvas.drawText(labelText, fx, b + 14f * density, textPaint)
    }
}

/**
 * Reference guidelines overlay (3x3, 2.35:1, 2.39:1 REF NO CROP) strictly matched to active sensor viewport.
 */
class ReferenceGridView(context: Context) : View(context) {
    private var gridMode: GridMode = GridMode.OFF
    private var viewportRect: Rect = Rect()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 1.5f
    }
    private val maskPaint = Paint().apply {
        color = Color.argb(72, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(195, 245, 158, 11)
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 251, 191, 36)
        textSize = 22f
        isFakeBoldText = true
    }

    fun setGrid(mode: GridMode) {
        gridMode = mode
        postInvalidate()
    }

    fun setViewport(rect: Rect) {
        viewportRect = Rect(rect)
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (gridMode == GridMode.OFF || viewportRect.isEmpty) return

        val l = viewportRect.left.toFloat()
        val t = viewportRect.top.toFloat()
        val r = viewportRect.right.toFloat()
        val b = viewportRect.bottom.toFloat()
        val vw = viewportRect.width().toFloat()
        val vh = viewportRect.height().toFloat()

        if (gridMode == GridMode.THIRDS) {
            canvas.drawLine(l + vw / 3f, t, l + vw / 3f, b, linePaint)
            canvas.drawLine(l + (vw * 2f) / 3f, t, l + (vw * 2f) / 3f, b, linePaint)
            canvas.drawLine(l, t + vh / 3f, r, t + vh / 3f, linePaint)
            canvas.drawLine(l, t + (vh * 2f) / 3f, r, t + (vh * 2f) / 3f, linePaint)
        } else {
            val targetAspect = if (gridMode == GridMode.SCOPE_235) 2.35f else 2.39f
            val activeH = vw / targetAspect
            val barH = max(0f, (vh - activeH) / 2f)
            canvas.drawRect(l, t, r, t + barH, maskPaint)
            canvas.drawRect(l, b - barH, r, b, maskPaint)
            canvas.drawLine(l, t + barH, r, t + barH, dashPaint)
            canvas.drawLine(l, b - barH, r, b - barH, dashPaint)
            val txt = if (gridMode == GridMode.SCOPE_235) "2.35:1 REF (NO CROP)" else "2.39:1 REF (NO CROP)"
            canvas.drawText(txt, r - 230f, t + barH + 26f, badgePaint)
        }
    }
}

/**
 * Artificial Horizon Level (0 deg) turning emerald green when perfectly level.
 */
class HorizonLevelView(context: Context) : View(context) {
    private var rollDeg = 0f
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 22f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateRoll(degrees: Float) {
        rollDeg = degrees.coerceIn(-45f, 45f)
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val isLevel = abs(rollDeg) < 1.0f

        canvas.drawLine(cx - 140f, cy, cx - 105f, cy, tickPaint)
        canvas.drawLine(cx + 105f, cy, cx + 140f, cy, tickPaint)

        barPaint.color = if (isLevel) Color.parseColor("#34D399") else Color.argb(225, 255, 255, 255)
        canvas.save()
        canvas.rotate(rollDeg, cx, cy)
        canvas.drawLine(cx - 86f, cy, cx + 86f, cy, barPaint)
        canvas.restore()

        textPaint.color = barPaint.color
        val label = String.format("%+.1f\u00B0", if (isLevel) 0f else rollDeg)
        canvas.drawText(label, cx, cy + 36f, textPaint)
    }
}

/**
 * Horizontal Stereo VU Meter (L/R) with Peak Hold.
 */
class HorizontalVuMeterView(context: Context) : View(context) {
    private var levelL = 0f
    private var levelR = 0f
    private var peakL = 0f
    private var peakR = 0f

    private val trackPaint = Paint().apply {
        color = Color.argb(160, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val peakPaint = Paint().apply {
        color = Color.WHITE
        strokeWidth = 3f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 180, 180, 190)
        textSize = 18f
        isFakeBoldText = true
    }

    fun updateLevels(l: Float, r: Float) {
        levelL = l.coerceIn(0f, 1f)
        levelR = r.coerceIn(0f, 1f)
        peakL = max(levelL, (peakL - 0.015f).coerceAtLeast(0f))
        peakR = max(levelR, (peakR - 0.015f).coerceAtLeast(0f))
        postInvalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        barPaint.shader = LinearGradient(
            24f, 0f, w.toFloat(), 0f,
            intArrayOf(
                Color.parseColor("#22C55E"),
                Color.parseColor("#22C55E"),
                Color.parseColor("#F59E0B"),
                Color.parseColor("#EF4444")
            ),
            floatArrayOf(0f, 0.65f, 0.84f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val barLeft = 22f
        val barW = (w - barLeft - 4f).coerceAtLeast(10f)

        drawChannel(canvas, "L", 10f, barLeft, barW, levelL, peakL)
        drawChannel(canvas, "R", 30f, barLeft, barW, levelR, peakR)
    }

    private fun drawChannel(canvas: Canvas, name: String, top: Float, left: Float, barW: Float, lvl: Float, peak: Float) {
        val barH = 12f
        canvas.drawText(name, 4f, top + 11f, labelPaint)
        canvas.drawRoundRect(RectF(left, top, left + barW, top + barH), 4f, 4f, trackPaint)
        if (lvl > 0.01f) {
            canvas.drawRoundRect(RectF(left, top, left + barW * lvl, top + barH), 4f, 4f, barPaint)
        }
        if (peak > 0.02f) {
            val px = left + barW * peak
            canvas.drawLine(px, top, px, top + barH, peakPaint)
        }
    }
}