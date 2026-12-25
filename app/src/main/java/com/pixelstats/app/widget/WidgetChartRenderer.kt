package com.pixelstats.app.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.SubsystemPowerSlice
import com.pixelstats.app.ui.components.subsystemColorArgb

/**
 * Renders crisp anti-aliased charts into Bitmaps for Jetpack Glance home-screen widgets
 * (Sparkline, Rounded Bars, Radial Gauge, and Stacked ODPM Rail Breakdown).
 */
object WidgetChartRenderer {

    internal fun prepareBarSeries(values: List<Float>, maxBars: Int = 14): List<Float> {
        if (values.isEmpty()) return emptyList()
        return AggregationEngine.downsample(values, maxBars)
    }

    private fun drawNoHistory(canvas: Canvas, w: Float, h: Float, trackColor: Int) {
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = trackColor
            strokeWidth = 3f
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawLine(10f, h * 0.72f, w - 10f, h * 0.72f, basePaint)
        val textColor = Color.argb(
            maxOf(Color.alpha(trackColor), 160),
            Color.red(trackColor),
            Color.green(trackColor),
            Color.blue(trackColor)
        )
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = (h * 0.24f).coerceIn(14f, 22f)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("No history", w / 2f, h * 0.56f, textPaint)
    }

    fun renderSparkline(
        values: List<Float>,
        widthPx: Int,
        heightPx: Int,
        lineColor: Int,
        trackColor: Int
    ): Bitmap {
        val bmp = createBitmap(widthPx.coerceAtLeast(64), heightPx.coerceAtLeast(32))
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()

        var finiteCount = 0
        var minVal = Float.POSITIVE_INFINITY
        var maxVal = Float.NEGATIVE_INFINITY
        for (v in values) {
            if (v.isFinite()) {
                finiteCount++
                if (v < minVal) minVal = v
                if (v > maxVal) maxVal = v
            }
        }
        if (finiteCount < 2) {
            drawNoHistory(canvas, w, h, trackColor)
            return bmp
        }

        val span = (maxVal - minVal).takeIf { it > 0.001f } ?: 1f
        val padX = 10f
        val padY = h * 0.14f
        val usableW = (w - padX * 2f).coerceAtLeast(1f)
        val usableH = (h - padY * 2f).coerceAtLeast(1f)
        val stepX = usableW / (values.size - 1).coerceAtLeast(1)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                0f,
                padY,
                0f,
                h,
                Color.argb(72, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor)),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            style = Paint.Style.FILL
        }

        var linePath: Path? = null
        var fillPath: Path? = null
        var segStartX = padX
        var segLastX = padX
        var segCount = 0
        var lastFiniteX = padX
        var lastFiniteY = h - padY

        fun flushSegment() {
            val lp = linePath
            val fp = fillPath
            if (lp != null && fp != null) {
                if (segCount >= 2) {
                    fp.lineTo(segLastX, h)
                    fp.close()
                    canvas.drawPath(fp, fillPaint)
                    canvas.drawPath(lp, strokePaint)
                } else {
                    canvas.drawCircle(segStartX, lastFiniteY, 4.5f, dotPaint)
                }
            }
            linePath = null
            fillPath = null
            segCount = 0
        }

        values.forEachIndexed { idx, v ->
            if (!v.isFinite()) {
                flushSegment()
                return@forEachIndexed
            }
            val x = padX + idx * stepX
            val norm = ((v - minVal) / span).coerceIn(0f, 1f)
            val y = h - padY - norm * usableH
            if (linePath == null) {
                linePath = Path().apply { moveTo(x, y) }
                fillPath = Path().apply {
                    moveTo(x, h)
                    lineTo(x, y)
                }
                segStartX = x
            } else {
                linePath!!.lineTo(x, y)
                fillPath!!.lineTo(x, y)
            }
            segLastX = x
            segCount++
            lastFiniteX = x
            lastFiniteY = y
        }
        flushSegment()
        canvas.drawCircle(lastFiniteX, lastFiniteY, 7f, dotPaint)

        return bmp
    }

    fun renderBars(
        values: List<Float>,
        widthPx: Int,
        heightPx: Int,
        barColor: Int,
        trackColor: Int
    ): Bitmap {
        val bmp = createBitmap(widthPx.coerceAtLeast(64), heightPx.coerceAtLeast(32))
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()

        val series = prepareBarSeries(values, maxBars = 14)
        var maxVal = 0f
        var hasFinite = false
        for (v in series) {
            if (v.isFinite()) {
                hasFinite = true
                if (v > maxVal) maxVal = v
            }
        }
        if (!hasFinite) {
            drawNoHistory(canvas, w, h, trackColor)
            return bmp
        }
        val safeMax = maxVal.coerceAtLeast(0.001f)
        val gap = 8f
        val barW = ((w - gap * (series.size - 1)) / series.size).coerceAtLeast(6f)
        val radius = barW / 2f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
        val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = barColor }
        val rect = RectF()

        series.forEachIndexed { idx, v ->
            val left = idx * (barW + gap)
            val right = left + barW
            rect.set(left, 0f, right, h)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            if (v.isFinite()) {
                val ratio = (v / safeMax).coerceIn(0.08f, 1f)
                rect.set(left, h * (1f - ratio), right, h)
                canvas.drawRoundRect(rect, radius, radius, fgPaint)
            }
        }
        return bmp
    }

    fun renderGauge(
        progress: Float,
        sizePx: Int,
        arcColor: Int,
        trackColor: Int
    ): Bitmap {
        val sz = sizePx.coerceAtLeast(64)
        val bmp = createBitmap(sz, sz)
        val canvas = Canvas(bmp)
        val stroke = (sz * 0.12f).coerceAtLeast(10f)
        val inset = stroke / 2f + 4f
        val rect = RectF(inset, inset, sz - inset, sz - inset)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = trackColor
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }
        val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = arcColor
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }

        canvas.drawArc(rect, 140f, 260f, false, trackPaint)
        canvas.drawArc(rect, 140f, 260f * progress.coerceIn(0f, 1f), false, arcPaint)
        return bmp
    }

    fun renderStackedRails(
        slices: List<SubsystemPowerSlice>,
        widthPx: Int,
        heightPx: Int,
        trackColor: Int
    ): Bitmap {
        val bmp = createBitmap(widthPx.coerceAtLeast(80), heightPx.coerceAtLeast(20))
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val radius = h / 2f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
        canvas.drawRoundRect(RectF(0f, 0f, w, h), radius, radius, bgPaint)

        val visible = slices.filter { it.sharePct >= 1.0 }.take(6)
        if (visible.isEmpty()) return bmp

        val clipPath = Path().apply {
            addRoundRect(RectF(0f, 0f, w, h), radius, radius, Path.Direction.CW)
        }
        canvas.withClip(clipPath) {
            val totalShare = visible.sumOf { it.sharePct }.coerceAtLeast(1.0)
            var cursorX = 0f
            val gap = 4f
            val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)

            visible.forEachIndexed { idx, slice ->
                val segW = (slice.sharePct / totalShare).toFloat() * w
                segPaint.color = subsystemColorArgb(slice.groupName, idx)
                val right = (cursorX + segW - gap).coerceAtLeast(cursorX + 4f)
                drawRect(cursorX, 0f, right.coerceAtMost(w), h, segPaint)
                cursorX += segW
            }
        }
        return bmp
    }
}
