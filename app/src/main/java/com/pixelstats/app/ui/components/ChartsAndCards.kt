package com.pixelstats.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pixelstats.app.domain.SubsystemPowerSlice
import java.util.Locale
import kotlin.math.abs

object TelemetryFormatters {
    fun formatWatts(mw: Double, showSign: Boolean = false): String {
        val w = mw / 1000.0
        val sign = when {
            !showSign -> ""
            w > 0.01 -> "-"
            w < -0.01 -> "+"
            else -> ""
        }
        val mag = abs(w)
        return if (mag >= 1.0) {
            String.format(Locale.US, "%s%.2f W", sign, mag)
        } else {
            String.format(Locale.US, "%s%.0f mW", sign, abs(mw))
        }
    }

    fun formatMw(mw: Double): String =
        if (abs(mw) >= 1000.0) String.format(Locale.US, "%.2f W", mw / 1000.0)
        else String.format(Locale.US, "%.0f mW", mw)

    fun formatTemp(c: Double): String = String.format(Locale.US, "%.1f°C", c)

    fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        bytesPerSec >= 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        else -> "$bytesPerSec B/s"
    }

    fun formatMah(mah: Double): String = when {
        mah >= 100.0 -> String.format(Locale.US, "%.0f mAh", mah)
        mah >= 1.0 -> String.format(Locale.US, "%.1f mAh", mah)
        else -> String.format(Locale.US, "%.2f mAh", mah)
    }

    fun formatDurationMs(ms: Long): String {
        val sec = ms / 1000L
        return when {
            sec >= 3600 -> "${sec / 3600}h ${(sec % 3600) / 60}m"
            sec >= 60 -> "${sec / 60}m ${sec % 60}s"
            ms >= 1000 -> String.format(Locale.US, "%.1fs", ms / 1000.0)
            else -> "${ms}ms"
        }
    }
}

val SubsystemPalette = listOf(
    Color(0xFF4285F4), // CPU
    Color(0xFF34A853), // Display
    Color(0xFFFBBC04), // Modem
    Color(0xFFEA4335), // GPU
    Color(0xFFA142F4), // TPU / AI
    Color(0xFF00ACC1), // Wi-Fi & BT
    Color(0xFFFF7043), // Memory
    Color(0xFF8D6E63), // Camera / Media
    Color(0xFF78909C)  // SoC & Infra
)

private val SubsystemPaletteArgb = intArrayOf(
    0xFF4285F4.toInt(), // CPU
    0xFF34A853.toInt(), // Display
    0xFFFBBC04.toInt(), // Modem
    0xFFEA4335.toInt(), // GPU
    0xFFA142F4.toInt(), // TPU / AI
    0xFF00ACC1.toInt(), // Wi-Fi & BT
    0xFFFF7043.toInt(), // Memory
    0xFF8D6E63.toInt(), // Camera / Media
    0xFF78909C.toInt()  // SoC & Infra
)

fun subsystemColor(name: String, index: Int): Color = when (name) {
    "CPU" -> SubsystemPalette[0]
    "Display" -> SubsystemPalette[1]
    "Modem" -> SubsystemPalette[2]
    "GPU" -> SubsystemPalette[3]
    "TPU / AI" -> SubsystemPalette[4]
    "Wi-Fi & BT" -> SubsystemPalette[5]
    "Memory" -> SubsystemPalette[6]
    "Camera", "Media" -> SubsystemPalette[7]
    else -> SubsystemPalette[index % SubsystemPalette.size]
}

fun subsystemColorArgb(name: String, index: Int): Int = when (name) {
    "CPU" -> SubsystemPaletteArgb[0]
    "Display" -> SubsystemPaletteArgb[1]
    "Modem" -> SubsystemPaletteArgb[2]
    "GPU" -> SubsystemPaletteArgb[3]
    "TPU / AI" -> SubsystemPaletteArgb[4]
    "Wi-Fi & BT" -> SubsystemPaletteArgb[5]
    "Memory" -> SubsystemPaletteArgb[6]
    "Camera", "Media" -> SubsystemPaletteArgb[7]
    else -> SubsystemPaletteArgb[index % SubsystemPaletteArgb.size]
}

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun PixelCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable () -> Unit
) {
    val cardModifier = if (onClick != null) {
        modifier.clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick)
    } else {
        modifier
    }
    Card(
        modifier = cardModifier,
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Box(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
fun SparklineChart(
    values: List<Float>,
    modifier: Modifier = Modifier,
    lineColor: Color = MaterialTheme.colorScheme.primary,
    fillAlpha: Float = 0.22f,
    strokeWidthDp: Dp = 2.5.dp
) {
    val emptyColor = MaterialTheme.colorScheme.outlineVariant
    val linePath = remember { Path() }
    val fillPath = remember { Path() }
    val fillBrush = remember(lineColor, fillAlpha) {
        Brush.verticalGradient(
            colors = listOf(lineColor.copy(alpha = fillAlpha), Color.Transparent)
        )
    }
    val stats = remember(values) {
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
        Triple(finiteCount, minVal, maxVal)
    }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val (finiteCount, minVal, maxVal) = stats
        if (finiteCount < 2 || w <= 4f || h <= 4f) {
            drawLine(
                color = emptyColor,
                start = Offset(0f, h * 0.65f),
                end = Offset(w, h * 0.65f),
                strokeWidth = 2f
            )
            return@Canvas
        }

        val span = (maxVal - minVal).takeIf { it > 0.001f } ?: 1f
        val padY = h * 0.12f
        val usableH = (h - padY * 2f).coerceAtLeast(1f)
        val stepX = w / (values.size - 1).coerceAtLeast(1)
        val strokeStyle = Stroke(
            width = strokeWidthDp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )

        var inSeg = false
        var segCount = 0
        var segStartX = 0f
        var segLastX = 0f
        var lastFiniteX = 0f
        var lastFiniteY = h - padY

        fun flushSegment() {
            if (!inSeg) return
            if (segCount >= 2) {
                fillPath.lineTo(segLastX, h)
                fillPath.close()
                drawPath(path = fillPath, brush = fillBrush)
                drawPath(path = linePath, color = lineColor, style = strokeStyle)
            } else {
                drawCircle(color = lineColor, radius = strokeWidthDp.toPx(), center = Offset(segStartX, lastFiniteY))
            }
            linePath.rewind()
            fillPath.rewind()
            inSeg = false
            segCount = 0
        }

        linePath.rewind()
        fillPath.rewind()

        values.forEachIndexed { i, v ->
            if (!v.isFinite()) {
                flushSegment()
                return@forEachIndexed
            }
            val x = i * stepX
            val norm = ((v - minVal) / span).coerceIn(0f, 1f)
            val y = h - padY - norm * usableH
            if (!inSeg) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
                segStartX = x
                inSeg = true
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            segLastX = x
            segCount++
            lastFiniteX = x
            lastFiniteY = y
        }
        flushSegment()

        // End dot highlight
        drawCircle(color = lineColor, radius = strokeWidthDp.toPx() * 1.4f, center = Offset(lastFiniteX, lastFiniteY))
    }
}

@Composable
fun MiniBarChart(
    values: List<Float>,
    modifier: Modifier = Modifier,
    barColor: Color = MaterialTheme.colorScheme.primary
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val prepared = remember(values) {
        val resampled = com.pixelstats.app.domain.AggregationEngine.downsample(values, 24)
        var maxVal = 0f
        var hasFinite = false
        for (v in resampled) {
            if (v.isFinite()) {
                hasFinite = true
                if (v > maxVal) maxVal = v
            }
        }
        Triple(resampled, hasFinite, maxVal.coerceAtLeast(0.001f))
    }
    Canvas(modifier = modifier) {
        val (resampled, hasFinite, maxVal) = prepared
        if (resampled.isEmpty() || !hasFinite) return@Canvas
        val count = resampled.size
        val gap = 4.dp.toPx()
        val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(3f)

        resampled.forEachIndexed { idx, v ->
            val x = idx * (barW + gap)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(x, 0f),
                size = Size(barW, size.height),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f)
            )
            if (v.isFinite()) {
                val ratio = (v / maxVal).coerceIn(0.06f, 1f)
                val barH = size.height * ratio
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(x, size.height - barH),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(barW / 2f, barW / 2f)
                )
            }
        }
    }
}

@Composable
fun RadialGauge(
    progress: Float,
    centerLabel: String,
    subLabel: String,
    modifier: Modifier = Modifier,
    arcColor: Color = MaterialTheme.colorScheme.primary
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(96.dp)) {
            val stroke = 10.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(
                color = trackColor,
                startAngle = 140f,
                sweepAngle = 260f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
            drawArc(
                color = arcColor,
                startAngle = 140f,
                sweepAngle = 260f * progress.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = centerLabel,
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun StackedSubsystemBar(
    slices: List<SubsystemPowerSlice>,
    modifier: Modifier = Modifier
) {
    val topSlices = remember(slices) { slices.filter { it.sharePct >= 0.5 }.take(6) }
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            topSlices.forEachIndexed { idx, slice ->
                Box(
                    modifier = Modifier
                        .weight(slice.sharePct.toFloat().coerceAtLeast(1f))
                        .height(14.dp)
                        .background(subsystemColor(slice.groupName, idx))
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            topSlices.withIndex().chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    pair.forEach { (idx, slice) ->
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(subsystemColor(slice.groupName, idx))
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = slice.groupName,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (slice.powerMw > 0.5) {
                                    TelemetryFormatters.formatMw(slice.powerMw)
                                } else {
                                    String.format(Locale.US, "%.0f%%", slice.sharePct)
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
fun MetricPill(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = containerColor
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
