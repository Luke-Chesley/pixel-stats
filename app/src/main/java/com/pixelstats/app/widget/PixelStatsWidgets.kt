package com.pixelstats.app.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.pixelstats.app.MainActivity
import com.pixelstats.app.PixelStatsApp
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.WidgetChartType
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.domain.WidgetSurfaceStyle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

abstract class BasePixelStatsWidget(private val defaultSizeClass: String) : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext as PixelStatsApp
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val initialFeatures = app.preferences.featureControls.first()
        val initialConfig = app.preferences.getWidgetConfig(appWidgetId, defaultSizeClass)
        val widgetsActiveInitially = initialFeatures.isEffectivelyWidgetsActive
        val initialSnapshot = if (widgetsActiveInitially) {
            app.repository.collectSampleIfStale(
                maxAgeMs = 20_000L,
                isBackground = true
            )
        } else {
            app.repository.widgetSnapshot.value
        }
        val initialAgg = if (widgetsActiveInitially && initialConfig.needsAggregatedStats()) {
            app.repository.getAggregatedStats(initialConfig.timeWindow, maxPoints = 20)
        } else {
            AggregationEngine.compute(initialConfig.timeWindow, emptyList())
        }
        val configFlow = app.preferences.observeWidgetConfig(appWidgetId, defaultSizeClass)

        val isDark = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val accentColor = resolveDynamicAccent(context, isDark)
        val trackColor = if (isDark) Color.argb(65, 255, 255, 255) else Color.argb(40, 0, 0, 0)

        provideContent {
            // Use runtime collectAsState (not collectAsStateWithLifecycle) since Glance has no LifecycleOwner
            val features by app.preferences.featureControls.collectAsState(initial = initialFeatures)
            val config by configFlow.collectAsState(initial = initialConfig)
            val snapshot by app.repository.widgetSnapshot.collectAsState(initial = initialSnapshot)
            var agg by remember { mutableStateOf(initialAgg) }
            var lastQueriedKey by remember {
                mutableStateOf(
                    if (widgetsActiveInitially && initialConfig.needsAggregatedStats()) {
                        initialConfig.timeWindow to initialSnapshot.timestampMs
                    } else {
                        null
                    }
                )
            }

            // Distinct data URI per widget/tab prevents PendingIntent filterEquals collisions
            val openAppIntent = remember(appWidgetId, config.primaryModule.targetTab) {
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    data = "pixelstats://widget/$appWidgetId/tab/${config.primaryModule.targetTab}".toUri()
                    putExtra(MainActivity.EXTRA_TARGET_TAB, config.primaryModule.targetTab)
                }
            }

            if (!features.isEffectivelyWidgetsActive) {
                GlanceTheme {
                    PausedWidgetContent(
                        style = config.surfaceStyle,
                        title = if (!features.masterEnabled) "Pixel Stats • Off" else "Widgets Paused",
                        subtitle = if (!features.masterEnabled) "Tap to turn monitoring back on" else "Tap to resume widget updates",
                        openIntent = openAppIntent
                    )
                }
                return@provideContent
            }

            val needsAgg = config.needsAggregatedStats()
            LaunchedEffect(config.timeWindow, snapshot.timestampMs, needsAgg, features.masterEnabled, features.widgetUpdatesEnabled) {
                if (!needsAgg) return@LaunchedEffect
                val queryKey = config.timeWindow to snapshot.timestampMs
                if (queryKey == lastQueriedKey) return@LaunchedEffect
                agg = runCatching {
                    app.repository.getAggregatedStats(config.timeWindow, maxPoints = 20)
                }.getOrDefault(agg)
                lastQueriedKey = queryKey
            }

            val bound = remember(config, snapshot, agg) {
                WidgetDataBinder.bind(config, snapshot, agg)
            }

            val mainChartBitmap: Bitmap? = remember(
                defaultSizeClass,
                config.chartType,
                bound.series,
                bound.gaugeProgress,
                snapshot.subsystemSlices,
                accentColor,
                trackColor
            ) {
                when (defaultSizeClass) {
                    "medium" -> when (config.chartType) {
                        WidgetChartType.BAR -> WidgetChartRenderer.renderBars(bound.series, 300, 80, accentColor, trackColor)
                        WidgetChartType.RAIL_STACK -> WidgetChartRenderer.renderStackedRails(snapshot.subsystemSlices, 300, 28, trackColor)
                        WidgetChartType.STAT_GRID -> null
                        else -> WidgetChartRenderer.renderSparkline(bound.series, 300, 80, accentColor, trackColor)
                    }
                    "large" -> when (config.chartType) {
                        WidgetChartType.BAR -> WidgetChartRenderer.renderBars(bound.series, 420, 120, accentColor, trackColor)
                        WidgetChartType.STAT_GRID, WidgetChartType.RAIL_STACK -> null
                        else -> WidgetChartRenderer.renderSparkline(bound.series, 420, 120, accentColor, trackColor)
                    }
                    else -> when (config.chartType) {
                        WidgetChartType.GAUGE -> WidgetChartRenderer.renderGauge(bound.gaugeProgress, 180, accentColor, trackColor)
                        WidgetChartType.BAR -> WidgetChartRenderer.renderBars(bound.series, 260, 88, accentColor, trackColor)
                        WidgetChartType.RAIL_STACK -> WidgetChartRenderer.renderStackedRails(snapshot.subsystemSlices, 260, 32, trackColor)
                        WidgetChartType.STAT_GRID -> null
                        WidgetChartType.SPARKLINE -> WidgetChartRenderer.renderSparkline(bound.series, 260, 88, accentColor, trackColor)
                    }
                }
            }

            val railsBitmap: Bitmap? = remember(defaultSizeClass, snapshot.subsystemSlices, trackColor) {
                if (defaultSizeClass == "large" && snapshot.subsystemSlices.isNotEmpty()) {
                    WidgetChartRenderer.renderStackedRails(snapshot.subsystemSlices, 420, 26, trackColor)
                } else {
                    null
                }
            }

            GlanceTheme {
                when (defaultSizeClass) {
                    "medium" -> MediumWidgetContent(
                        config = config,
                        bound = bound,
                        mainChartBitmap = mainChartBitmap,
                        openIntent = openAppIntent
                    )
                    "large" -> LargeWidgetContent(
                        config = config,
                        bound = bound,
                        mainChartBitmap = mainChartBitmap,
                        railsBitmap = railsBitmap,
                        openIntent = openAppIntent
                    )
                    else -> CompactWidgetContent(
                        config = config,
                        bound = bound,
                        mainChartBitmap = mainChartBitmap,
                        openIntent = openAppIntent
                    )
                }
            }
        }
    }

    private fun resolveDynamicAccent(context: Context, isDark: Boolean): Int {
        return try {
            val resId = if (isDark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600
            context.getColor(resId)
        } catch (_: Throwable) {
            if (isDark) "#9CD6B2".toColorInt() else "#2A6A4A".toColorInt()
        }
    }
}

class PixelStatsCompactWidget : BasePixelStatsWidget("compact")
class PixelStatsMediumWidget : BasePixelStatsWidget("medium")
class PixelStatsLargeWidget : BasePixelStatsWidget("large")

class PixelStatsCompactWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PixelStatsCompactWidget()
    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        cleanupDeletedConfigs(this, context, appWidgetIds)
    }
}

class PixelStatsMediumWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PixelStatsMediumWidget()
    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        cleanupDeletedConfigs(this, context, appWidgetIds)
    }
}

class PixelStatsLargeWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PixelStatsLargeWidget()
    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        cleanupDeletedConfigs(this, context, appWidgetIds)
    }
}

private fun cleanupDeletedConfigs(receiver: GlanceAppWidgetReceiver, context: Context, appWidgetIds: IntArray) {
    val app = context.applicationContext as? PixelStatsApp ?: return
    val pendingResult = receiver.goAsync()
    app.appScope.launch {
        try {
            withTimeoutOrNull(4_000L) {
                app.preferences.removeWidgetConfigs(appWidgetIds)
                app.repository.invalidateWidgetCaches()
                app.repository.getAllActiveWidgetIds(forceRefresh = true)
            }
        } finally {
            pendingResult.finish()
        }
    }
}

@Composable
private fun PausedWidgetContent(
    style: WidgetSurfaceStyle,
    title: String,
    subtitle: String,
    openIntent: Intent
) {
    val (primaryText, secondaryText) = resolveWidgetTextColors(style)
    Column(
        modifier = widgetSurfaceModifier(style, openIntent),
        verticalAlignment = Alignment.Vertical.CenterVertically,
        horizontalAlignment = Alignment.Horizontal.CenterHorizontally
    ) {
        Text(
            text = title,
            style = TextStyle(color = primaryText, fontSize = 14.sp, fontWeight = FontWeight.Bold),
            maxLines = 1
        )
        Spacer(GlanceModifier.height(4.dp))
        Text(
            text = subtitle,
            style = TextStyle(color = secondaryText, fontSize = 10.sp),
            maxLines = 2
        )
    }
}

@Composable
private fun resolveWidgetTextColors(style: WidgetSurfaceStyle): Pair<ColorProvider, ColorProvider> =
    when (style) {
        WidgetSurfaceStyle.HIGH_CONTRAST ->
            GlanceTheme.colors.onPrimaryContainer to GlanceTheme.colors.onPrimaryContainer
        WidgetSurfaceStyle.TINTED ->
            GlanceTheme.colors.onSecondaryContainer to GlanceTheme.colors.onSecondaryContainer
        WidgetSurfaceStyle.DYNAMIC ->
            GlanceTheme.colors.onSurface to GlanceTheme.colors.onSurfaceVariant
    }

@Composable
private fun widgetSurfaceModifier(style: WidgetSurfaceStyle, openIntent: Intent): GlanceModifier {
    val bgColor = when (style) {
        WidgetSurfaceStyle.DYNAMIC -> GlanceTheme.colors.widgetBackground
        WidgetSurfaceStyle.TINTED -> GlanceTheme.colors.secondaryContainer
        WidgetSurfaceStyle.HIGH_CONTRAST -> GlanceTheme.colors.primaryContainer
    }
    return GlanceModifier
        .fillMaxSize()
        .cornerRadius(24.dp)
        .background(bgColor)
        .clickable(actionStartActivity(openIntent))
        .padding(14.dp)
}

@Composable
private fun CompactWidgetContent(
    config: WidgetConfig,
    bound: BoundWidgetModel,
    mainChartBitmap: Bitmap?,
    openIntent: Intent
) {
    val (primaryText, secondaryText) = resolveWidgetTextColors(config.surfaceStyle)

    Column(
        modifier = widgetSurfaceModifier(config.surfaceStyle, openIntent),
        verticalAlignment = Alignment.Vertical.Top
    ) {
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.Vertical.CenterVertically
        ) {
            Text(
                text = bound.title,
                style = TextStyle(
                    color = secondaryText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 1,
                modifier = GlanceModifier.defaultWeight()
            )
            Text(
                text = bound.windowLabel,
                style = TextStyle(
                    color = if (config.surfaceStyle == WidgetSurfaceStyle.DYNAMIC) {
                        GlanceTheme.colors.primary
                    } else {
                        primaryText
                    },
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
        }

        Spacer(GlanceModifier.height(4.dp))

        if (config.chartType == WidgetChartType.GAUGE && mainChartBitmap != null) {
            Box(
                modifier = GlanceModifier.fillMaxWidth().defaultWeight(),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    provider = ImageProvider(mainChartBitmap),
                    contentDescription = bound.title,
                    modifier = GlanceModifier.size(84.dp)
                )
                Text(
                    text = bound.headlineValue,
                    style = TextStyle(
                        color = primaryText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
            }
        } else {
            Text(
                text = bound.headlineValue,
                style = TextStyle(
                    color = primaryText,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
            Spacer(GlanceModifier.height(6.dp))
            Box(
                modifier = GlanceModifier.fillMaxWidth().defaultWeight(),
                contentAlignment = Alignment.Center
            ) {
                when (config.chartType) {
                    WidgetChartType.BAR -> if (mainChartBitmap != null) {
                        Image(
                            provider = ImageProvider(mainChartBitmap),
                            contentDescription = "Bar chart",
                            contentScale = ContentScale.FillBounds,
                            modifier = GlanceModifier.fillMaxWidth().height(42.dp)
                        )
                    }
                    WidgetChartType.RAIL_STACK -> if (mainChartBitmap != null) {
                        Image(
                            provider = ImageProvider(mainChartBitmap),
                            contentDescription = "ODPM rails",
                            contentScale = ContentScale.FillBounds,
                            modifier = GlanceModifier.fillMaxWidth().height(16.dp)
                        )
                    }
                    WidgetChartType.STAT_GRID -> {
                        Row(modifier = GlanceModifier.fillMaxWidth()) {
                            bound.secondaryStats.take(2).forEach { (k, v) ->
                                Column(modifier = GlanceModifier.defaultWeight()) {
                                    Text(
                                        text = k,
                                        style = TextStyle(color = secondaryText, fontSize = 10.sp),
                                        maxLines = 1
                                    )
                                    Text(
                                        text = v,
                                        style = TextStyle(
                                            color = primaryText,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        ),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                    else -> if (mainChartBitmap != null) {
                        Image(
                            provider = ImageProvider(mainChartBitmap),
                            contentDescription = "Sparkline",
                            contentScale = ContentScale.FillBounds,
                            modifier = GlanceModifier.fillMaxWidth().height(42.dp)
                        )
                    }
                }
            }
        }

        Spacer(GlanceModifier.height(4.dp))
        Text(
            text = bound.subValue,
            style = TextStyle(color = secondaryText, fontSize = 10.sp),
            maxLines = 1
        )
    }
}

@Composable
private fun MediumWidgetContent(
    config: WidgetConfig,
    bound: BoundWidgetModel,
    mainChartBitmap: Bitmap?,
    openIntent: Intent
) {
    val (primaryText, secondaryText) = resolveWidgetTextColors(config.surfaceStyle)
    val chipPrimaryText = GlanceTheme.colors.onSurface
    val chipSecondaryText = GlanceTheme.colors.onSurfaceVariant

    Row(
        modifier = widgetSurfaceModifier(config.surfaceStyle, openIntent),
        verticalAlignment = Alignment.Vertical.CenterVertically
    ) {
        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = "${bound.title} • ${bound.windowLabel}",
                style = TextStyle(color = secondaryText, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                maxLines = 1
            )
            Text(
                text = bound.headlineValue,
                style = TextStyle(color = primaryText, fontSize = 24.sp, fontWeight = FontWeight.Bold),
                maxLines = 1
            )
            Spacer(GlanceModifier.height(6.dp))
            if (mainChartBitmap != null) {
                Image(
                    provider = ImageProvider(mainChartBitmap),
                    contentDescription = "Chart",
                    contentScale = ContentScale.FillBounds,
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(if (config.chartType == WidgetChartType.RAIL_STACK) 16.dp else 40.dp)
                )
            }
            Spacer(GlanceModifier.height(4.dp))
            Text(
                text = if (config.showScreenSplit) bound.screenSplitSummary else bound.subValue,
                style = TextStyle(color = secondaryText, fontSize = 10.sp),
                maxLines = 1
            )
        }

        Spacer(GlanceModifier.width(12.dp))

        Column(
            modifier = GlanceModifier.width(108.dp),
            verticalAlignment = Alignment.Vertical.CenterVertically
        ) {
            bound.secondaryStats.take(3).forEachIndexed { idx, (label, value) ->
                if (idx > 0) Spacer(GlanceModifier.height(6.dp))
                Column(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .cornerRadius(12.dp)
                        .background(GlanceTheme.colors.surfaceVariant)
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = label,
                        style = TextStyle(color = chipSecondaryText, fontSize = 9.sp),
                        maxLines = 1
                    )
                    Text(
                        text = value,
                        style = TextStyle(color = chipPrimaryText, fontSize = 12.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun LargeWidgetContent(
    config: WidgetConfig,
    bound: BoundWidgetModel,
    mainChartBitmap: Bitmap?,
    railsBitmap: Bitmap?,
    openIntent: Intent
) {
    val (primaryText, secondaryText) = resolveWidgetTextColors(config.surfaceStyle)
    val chipPrimaryText = GlanceTheme.colors.onSurface
    val chipSecondaryText = GlanceTheme.colors.onSurfaceVariant

    Column(modifier = widgetSurfaceModifier(config.surfaceStyle, openIntent)) {
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.Vertical.CenterVertically
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = "PIXEL STATS • ${bound.title.uppercase()}",
                    style = TextStyle(color = secondaryText, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    maxLines = 1
                )
                Text(
                    text = bound.headlineValue,
                    style = TextStyle(color = primaryText, fontSize = 28.sp, fontWeight = FontWeight.Bold),
                    maxLines = 1
                )
            }
            Text(
                text = bound.badge,
                style = TextStyle(
                    color = if (config.surfaceStyle == WidgetSurfaceStyle.DYNAMIC) {
                        GlanceTheme.colors.primary
                    } else {
                        primaryText
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
        }

        Spacer(GlanceModifier.height(10.dp))

        if (mainChartBitmap != null) {
            Image(
                provider = ImageProvider(mainChartBitmap),
                contentDescription = "Main trend",
                contentScale = ContentScale.FillBounds,
                modifier = GlanceModifier.fillMaxWidth().height(64.dp)
            )
        }

        Spacer(GlanceModifier.height(10.dp))

        if (railsBitmap != null) {
            Text(
                text = "Hardware Power Rails (ODPM)",
                style = TextStyle(color = secondaryText, fontSize = 10.sp, fontWeight = FontWeight.Medium),
                maxLines = 1
            )
            Spacer(GlanceModifier.height(4.dp))
            Image(
                provider = ImageProvider(railsBitmap),
                contentDescription = "ODPM rails",
                contentScale = ContentScale.FillBounds,
                modifier = GlanceModifier.fillMaxWidth().height(14.dp)
            )
            Spacer(GlanceModifier.height(10.dp))
        }

        Row(modifier = GlanceModifier.fillMaxWidth()) {
            bound.secondaryStats.take(3).forEachIndexed { idx, (label, value) ->
                if (idx > 0) Spacer(GlanceModifier.width(6.dp))
                Column(
                    modifier = GlanceModifier
                        .defaultWeight()
                        .cornerRadius(14.dp)
                        .background(GlanceTheme.colors.surfaceVariant)
                        .padding(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = label,
                        style = TextStyle(color = chipSecondaryText, fontSize = 10.sp),
                        maxLines = 1
                    )
                    Text(
                        text = value,
                        style = TextStyle(color = chipPrimaryText, fontSize = 13.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1
                    )
                }
            }
        }

        Spacer(GlanceModifier.height(8.dp))
        Text(
            text = if (config.showScreenSplit) {
                "${bound.subValue}  •  ${bound.screenSplitSummary}"
            } else {
                bound.subValue
            },
            style = TextStyle(color = secondaryText, fontSize = 10.sp),
            maxLines = 1
        )
    }
}
