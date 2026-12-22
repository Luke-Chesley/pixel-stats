package com.pixelstats.app.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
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
        val bmp = Bitmap.createBitmap(widthPx.coerceAtLeast(64), heightPx.coerceAtLeast(32), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()

        if (values.size < 2) {
            drawNoHistory(canvas, w, h, trackColor)
            return bmp
        }

        val minVal = values.minOrNull() ?: 0f
        val maxVal = values.maxOrNull() ?: 1f
        val span = (maxVal - minVal).takeIf { it > 0.001f } ?: 1f
        val padX = 10f
        val padY = h * 0.14f
        val usableW = (w - padX * 2f).coerceAtLeast(1f)
        val usableH = (h - padY * 2f).coerceAtLeast(1f)
        val stepX = usableW / (values.size - 1).coerceAtLeast(1)

        val linePath = Path()
        val fillPath = Path()
        var lastX = padX
        var lastY = h - padY

        values.forEachIndexed { idx, v ->
            val x = padX + idx * stepX
            val norm = ((v - minVal) / span).coerceIn(0f, 1f)
            val y = h - padY - norm * usableH
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, h)
        fillPath.close()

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
        canvas.drawPath(fillPath, fillPaint)

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(linePath, strokePaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(lastX, lastY, 7f, dotPaint)

        return bmp
    }

    fun renderBars(
        values: List<Float>,
        widthPx: Int,
        heightPx: Int,
        barColor: Int,
        trackColor: Int
    ): Bitmap {
        val bmp = Bitmap.createBitmap(widthPx.coerceAtLeast(64), heightPx.coerceAtLeast(32), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()

        val series = prepareBarSeries(values, maxBars = 14)
        if (series.isEmpty()) {
            drawNoHistory(canvas, w, h, trackColor)
            return bmp
        }
        val maxVal = (series.maxOrNull() ?: 1f).coerceAtLeast(0.001f)
        val gap = 8f
        val barW = ((w - gap * (series.size - 1)) / series.size).coerceAtLeast(6f)
        val radius = barW / 2f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
        val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = barColor }

        series.forEachIndexed { idx, v ->
            val left = idx * (barW + gap)
            val right = left + barW
            val ratio = (v / maxVal).coerceIn(0.08f, 1f)
            val top = h * (1f - ratio)
            canvas.drawRoundRect(RectF(left, 0f, right, h), radius, radius, bgPaint)
            canvas.drawRoundRect(RectF(left, top, right, h), radius, radius, fgPaint)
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
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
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
        val bmp = Bitmap.createBitmap(widthPx.coerceAtLeast(80), heightPx.coerceAtLeast(20), Bitmap.Config.ARGB_8888)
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
        canvas.save()
        canvas.clipPath(clipPath)

        val totalShare = visible.sumOf { it.sharePct }.coerceAtLeast(1.0)
        var cursorX = 0f
        val gap = 4f

        visible.forEachIndexed { idx, slice ->
            val segW = (slice.sharePct / totalShare).toFloat() * w
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = subsystemColorArgb(slice.groupName, idx)
            }
            val right = (cursorX + segW - gap).coerceAtLeast(cursorX + 4f)
            canvas.drawRect(cursorX, 0f, right.coerceAtMost(w), h, paint)
            cursorX += segW
        }
        canvas.restore()
        return bmp
    }
}
