package com.pixelstats.app.ui.widgetconfig

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.pixelstats.app.PixelStatsApp
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.domain.WidgetAggregation
import com.pixelstats.app.domain.WidgetChartType
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.domain.WidgetSurfaceStyle
import com.pixelstats.app.ui.components.MiniBarChart
import com.pixelstats.app.ui.components.PixelCard
import com.pixelstats.app.ui.components.RadialGauge
import com.pixelstats.app.ui.components.SectionHeader
import com.pixelstats.app.ui.components.SparklineChart
import com.pixelstats.app.ui.theme.PixelStatsTheme
import com.pixelstats.app.widget.PixelStatsCompactWidget
import com.pixelstats.app.widget.PixelStatsLargeWidget
import com.pixelstats.app.widget.PixelStatsMediumWidget
import kotlinx.coroutines.launch

/**
 * Interactive Material You customizer launched automatically when dropping or editing
 * any 2x2, 4x2, or 4x4 Pixel Stats home-screen widget.
 */
class WidgetConfigActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        // Default to CANCELED if the user backs out before saving
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))

        val providerInfo = AppWidgetManager.getInstance(this).getAppWidgetInfo(appWidgetId)
        if (providerInfo == null || providerInfo.provider.packageName != packageName) {
            finish()
            return
        }

        val app = application as PixelStatsApp
        val detectedSize = detectWidgetSizeClass(providerInfo.provider.className)

        setContent {
            PixelStatsTheme {
                WidgetConfigScreen(
                    app = app,
                    appWidgetId = appWidgetId,
                    detectedSizeClass = detectedSize,
                    onSaved = {
                        setResult(
                            RESULT_OK,
                            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        )
                        finish()
                    }
                )
            }
        }
    }

    private fun detectWidgetSizeClass(providerClassName: String): String {
        return when {
            providerClassName.contains("Medium") -> "medium"
            providerClassName.contains("Large") -> "large"
            else -> "compact"
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun WidgetConfigScreen(
    app: PixelStatsApp,
    appWidgetId: Int,
    detectedSizeClass: String,
    onSaved: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var config by remember {
        mutableStateOf(
            WidgetConfig.sanitize(WidgetConfig(appWidgetId = appWidgetId, sizeClass = detectedSizeClass))
        )
    }
    var loaded by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(appWidgetId) {
        config = WidgetConfig.sanitize(
            app.preferences.getWidgetConfig(appWidgetId, detectedSizeClass)
                .copy(sizeClass = detectedSizeClass)
        )
        loaded = true
    }

    val supportedCharts = remember(detectedSizeClass, config.primaryModule) {
        WidgetConfig.supportedChartTypes(detectedSizeClass, config.primaryModule)
    }
    val supportedAggs = remember(config.primaryModule) {
        WidgetConfig.supportedAggregations(config.primaryModule)
    }
    val supportsSplit = remember(detectedSizeClass) {
        WidgetConfig.supportsScreenSplit(detectedSizeClass)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val label = when (detectedSizeClass) {
                        "medium" -> "Customize 4×2 Widget"
                        "large" -> "Customize 4×4 Widget"
                        else -> "Customize 2×2 Widget"
                    }
                    Text(label, fontWeight = FontWeight.SemiBold)
                }
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                saveError?.let { msg ->
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                Button(
                    enabled = loaded,
                    onClick = {
                        saveError = null
                        scope.launch {
                            try {
                                val sanitized = WidgetConfig.sanitize(config)
                                app.preferences.saveWidgetConfig(sanitized)
                                app.repository.invalidateWidgetCaches()
                                val mgr = GlanceAppWidgetManager(app)
                                val glanceId = mgr.getGlanceIdBy(appWidgetId)
                                when (detectedSizeClass) {
                                    "medium" -> PixelStatsMediumWidget().update(app, glanceId)
                                    "large" -> PixelStatsLargeWidget().update(app, glanceId)
                                    else -> PixelStatsCompactWidget().update(app, glanceId)
                                }
                                onSaved()
                            } catch (t: Throwable) {
                                saveError = "Could not save widget: ${t.message ?: "unexpected error"}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Widget")
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Live Preview Card
            item {
                val previewContainer = when (config.surfaceStyle) {
                    WidgetSurfaceStyle.DYNAMIC -> MaterialTheme.colorScheme.surfaceContainer
                    WidgetSurfaceStyle.TINTED -> MaterialTheme.colorScheme.secondaryContainer
                    WidgetSurfaceStyle.HIGH_CONTRAST -> MaterialTheme.colorScheme.primaryContainer
                }
                val previewSeries = listOf(1.8f, 2.4f, 2.1f, 3.5f, 2.9f, 2.2f, 3.1f, 2.6f)
                val previewSlices = listOf(
                    com.pixelstats.app.domain.SubsystemPowerSlice("CPU", 800.0, 40.0, 3),
                    com.pixelstats.app.domain.SubsystemPowerSlice("Display", 550.0, 27.5, 1),
                    com.pixelstats.app.domain.SubsystemPowerSlice("Modem", 400.0, 20.0, 2),
                    com.pixelstats.app.domain.SubsystemPowerSlice("GPU", 250.0, 12.5, 1)
                )
                val previewBadge = when {
                    config.primaryModule == TelemetryModule.APP_DRAIN -> "Since charge"
                    !WidgetConfig.supportsTimeWindow(config.primaryModule) -> "Live • ${config.aggregation.label}"
                    else -> "${config.timeWindow.shortLabel} • ${config.aggregation.label}"
                }
                PixelCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = previewContainer
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = config.primaryModule.title,
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = previewBadge,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        when (config.chartType) {
                            WidgetChartType.GAUGE -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    RadialGauge(
                                        progress = 0.64f,
                                        centerLabel = "2.6 W",
                                        subLabel = config.primaryModule.shortTitle
                                    )
                                }
                            }
                            WidgetChartType.BAR -> {
                                Text("2.64 W", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(6.dp))
                                MiniBarChart(
                                    values = previewSeries,
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                )
                            }
                            WidgetChartType.RAIL_STACK -> {
                                Text("CPU 800 mW", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(6.dp))
                                com.pixelstats.app.ui.components.StackedSubsystemBar(slices = previewSlices)
                            }
                            WidgetChartType.STAT_GRID -> {
                                Text("2.64 W", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    config.visibleSecondaryModules().take(2).forEach { mod ->
                                        com.pixelstats.app.ui.components.MetricPill(
                                            label = mod.shortTitle,
                                            value = "Live",
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                            WidgetChartType.SPARKLINE -> {
                                Text("2.64 W", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(6.dp))
                                SparklineChart(
                                    values = previewSeries,
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Sample preview • Tap widget on home screen to open ${config.primaryModule.title}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Primary Metric Picker
            item {
                SectionHeader("Primary Stat / Module", subtitle = "Choose what this widget highlights")
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TelemetryModule.entries.forEach { mod ->
                        FilterChip(
                            selected = config.primaryModule == mod,
                            onClick = { config = WidgetConfig.sanitize(config.copy(primaryModule = mod)) },
                            label = { Text(mod.title) }
                        )
                    }
                }
            }

            // Chart Type Picker (filtered to supported choices for this widget size & module)
            item {
                SectionHeader("Chart & Visual Style")
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    supportedCharts.forEach { type ->
                        FilterChip(
                            selected = config.chartType == type,
                            onClick = { config = config.copy(chartType = type) },
                            label = { Text(type.label) }
                        )
                    }
                }
            }

            // Time Window Picker (hidden for modules fixed to Live or Since charge)
            if (WidgetConfig.supportsTimeWindow(config.primaryModule)) {
                item {
                    SectionHeader("History Window")
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TimeWindow.entries.forEach { w ->
                            FilterChip(
                                selected = config.timeWindow == w,
                                onClick = { config = config.copy(timeWindow = w) },
                                label = { Text(w.label) }
                            )
                        }
                    }
                }
            } else {
                item {
                    SectionHeader(
                        "History Window",
                        subtitle = if (config.primaryModule == TelemetryModule.APP_DRAIN) {
                            "Per-app batterystats data always covers the period since last full charge"
                        } else {
                            "This module always displays the latest live reading"
                        }
                    )
                }
            }

            // Aggregation Mode Picker (filtered to supported choices for this module)
            if (supportedAggs.size > 1) {
                item {
                    SectionHeader("Aggregation")
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        supportedAggs.forEach { agg ->
                            FilterChip(
                                selected = config.aggregation == agg,
                                onClick = { config = config.copy(aggregation = agg) },
                                label = { Text(agg.label) }
                            )
                        }
                    }
                }
            }

            // Surface Style Picker
            item {
                SectionHeader("Material You Surface")
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    WidgetSurfaceStyle.entries.forEach { style ->
                        FilterChip(
                            selected = config.surfaceStyle == style,
                            onClick = { config = config.copy(surfaceStyle = style) },
                            label = { Text(style.label) }
                        )
                    }
                }
            }

            // Secondary Modules (for Stat Grid, 4x2, 4x4)
            if (detectedSizeClass != "compact" || config.chartType == WidgetChartType.STAT_GRID) {
                item {
                    SectionHeader(
                        "Secondary Stats (up to 3)",
                        subtitle = "Shown in Stat Grid, 4×2, and 4×4 widget layouts"
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TelemetryModule.entries.forEach { mod ->
                            val selected = mod in config.secondaryModules
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    val next = if (selected) {
                                        (config.secondaryModules - mod).ifEmpty { listOf(mod) }
                                    } else {
                                        (config.secondaryModules + mod).takeLast(3)
                                    }
                                    config = config.copy(secondaryModules = next)
                                },
                                label = { Text(mod.shortTitle) }
                            )
                        }
                    }
                }
            }

            // Screen-On / Screen-Off Split Toggle (4x2 and 4x4 only)
            if (supportsSplit) {
                item {
                    PixelCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Show Screen-On / Off Drain Split",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Displays screen-on vs. screen-off %/h in widget footer",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = config.showScreenSplit,
                                onCheckedChange = { config = config.copy(showScreenSplit = it) }
                            )
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
