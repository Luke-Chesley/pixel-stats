package com.pixelstats.app.widget

import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.WidgetAggregation
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.ui.components.TelemetryFormatters
import java.util.Locale
import kotlin.math.abs

data class BoundWidgetModel(
    val title: String,
    val badge: String,
    val headlineValue: String,
    val subValue: String,
    val gaugeProgress: Float,
    val series: List<Float>,
    val secondaryStats: List<Pair<String, String>>,
    val screenSplitSummary: String
)

object WidgetDataBinder {

    fun bind(
        config: WidgetConfig,
        snapshot: LiveTelemetrySnapshot,
        agg: AggregatedStats
    ): BoundWidgetModel {
        val primary = resolveModuleValue(config.primaryModule, config.aggregation, snapshot, agg)
        val secondaries = config.secondaryModules.take(3).map { mod ->
            val v = resolveModuleValue(mod, WidgetAggregation.LIVE, snapshot, agg)
            mod.shortTitle to v.headline
        }
        val screenSplit = String.format(
            Locale.US,
            "On %.1f%%/h • Off %.1f%%/h",
            agg.screenOnDrainPctPerHr,
            agg.screenOffDrainPctPerHr
        )

        return BoundWidgetModel(
            title = config.primaryModule.title,
            badge = "${config.timeWindow.shortLabel} • ${config.aggregation.label}",
            headlineValue = primary.headline,
            subValue = primary.subtitle,
            gaugeProgress = primary.gaugeProgress,
            series = primary.series,
            secondaryStats = secondaries,
            screenSplitSummary = screenSplit
        )
    }

    private data class ModulePresentation(
        val headline: String,
        val subtitle: String,
        val gaugeProgress: Float,
        val series: List<Float>
    )

    private fun resolveModuleValue(
        module: TelemetryModule,
        aggregation: WidgetAggregation,
        snapshot: LiveTelemetrySnapshot,
        agg: AggregatedStats
    ): ModulePresentation = when (module) {
        TelemetryModule.POWER -> {
            val headline = when (aggregation) {
                WidgetAggregation.LIVE -> TelemetryFormatters.formatWatts(snapshot.battery.powerMw, showSign = true)
                WidgetAggregation.AVG -> TelemetryFormatters.formatMw(
                    if (agg.sampleCount > 0) agg.avgPowerMw else abs(snapshot.battery.powerMw)
                )
                WidgetAggregation.PEAK -> TelemetryFormatters.formatMw(
                    if (agg.sampleCount > 0) agg.peakPowerMw else abs(snapshot.battery.powerMw)
                )
                WidgetAggregation.TOTAL -> String.format(Locale.US, "%.0f mWh", agg.totalEnergyMwh)
            }
            val sub = if (agg.sampleCount > 0) {
                "Avg ${TelemetryFormatters.formatMw(agg.avgPowerMw)} • Pk ${TelemetryFormatters.formatMw(agg.peakPowerMw)}"
            } else {
                "${snapshot.battery.levelPct}% • ${snapshot.battery.chargeSource}"
            }
            ModulePresentation(
                headline = headline,
                subtitle = sub,
                gaugeProgress = (abs(snapshot.battery.powerMw) / 8000.0).toFloat().coerceIn(0f, 1f),
                series = agg.powerSeriesMw
            )
        }

        TelemetryModule.BATTERY -> {
            val headline = when (aggregation) {
                WidgetAggregation.TOTAL -> TelemetryFormatters.formatMah(agg.totalDrainMah)
                else -> "${snapshot.battery.levelPct}%"
            }
            val sub = "${TelemetryFormatters.formatWatts(snapshot.battery.powerMw, true)} • ${
                TelemetryFormatters.formatTemp(snapshot.battery.tempC)
            }"
            ModulePresentation(
                headline = headline,
                subtitle = sub,
                gaugeProgress = (snapshot.battery.levelPct / 100f).coerceIn(0f, 1f),
                series = agg.batterySeriesPct
            )
        }

        TelemetryModule.POWER_RAILS -> {
            val top = snapshot.subsystemSlices.firstOrNull()
            val headline = top?.let {
                if (it.powerMw > 0.5) "${it.groupName} ${TelemetryFormatters.formatMw(it.powerMw)}"
                else "${it.groupName} ${String.format(Locale.US, "%.0f%%", it.sharePct)}"
            } ?: "${snapshot.rails.size} rails"
            val sub = snapshot.subsystemSlices.take(3).joinToString(" • ") {
                "${it.groupName} ${String.format(Locale.US, "%.0f%%", it.sharePct)}"
            }.ifBlank { "ODPM hardware meters" }
            ModulePresentation(
                headline = headline,
                subtitle = sub,
                gaugeProgress = ((top?.sharePct ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f),
                series = agg.powerSeriesMw
            )
        }

        TelemetryModule.APP_DRAIN -> {
            val top = snapshot.topAppDrain.firstOrNull()
            val headline = top?.let { TelemetryFormatters.formatMah(it.totalMah) } ?: "—"
            val sub = top?.let { "${it.appLabel} (${String.format(Locale.US, "%.0f%%", it.sharePct)})" }
                ?: "Authorize Shizuku"
            ModulePresentation(
                headline = headline,
                subtitle = sub,
                gaugeProgress = ((top?.sharePct ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f),
                series = agg.powerSeriesMw
            )
        }

        TelemetryModule.CPU -> {
            val value = when (aggregation) {
                WidgetAggregation.AVG -> if (agg.sampleCount > 0) agg.avgCpuPct else snapshot.cpuLoadPct
                WidgetAggregation.PEAK -> agg.cpuSeriesPct.maxOrNull()?.toDouble() ?: snapshot.cpuLoadPct
                else -> snapshot.cpuLoadPct
            }
            ModulePresentation(
                headline = String.format(Locale.US, "%.0f%%", value),
                subtitle = snapshot.cpuHeadroomPct?.let {
                    String.format(Locale.US, "Headroom %.0f%%", it)
                } ?: (snapshot.topCpuProcesses.firstOrNull()?.name ?: "System load"),
                gaugeProgress = (value / 100.0).toFloat().coerceIn(0f, 1f),
                series = agg.cpuSeriesPct
            )
        }

        TelemetryModule.RAM -> {
            val pct = when (aggregation) {
                WidgetAggregation.AVG -> if (agg.sampleCount > 0) agg.avgRamPct else snapshot.memory.pressurePct
                else -> snapshot.memory.pressurePct
            }
            ModulePresentation(
                headline = String.format(Locale.US, "%.0f%%", pct),
                subtitle = String.format(
                    Locale.US,
                    "%.1f / %.1f GB",
                    snapshot.memory.usedMb / 1024.0,
                    snapshot.memory.totalMb / 1024.0
                ),
                gaugeProgress = (pct / 100.0).toFloat().coerceIn(0f, 1f),
                series = agg.ramSeriesPct
            )
        }

        TelemetryModule.THERMALS -> {
            val skin = snapshot.thermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }?.tempC
                ?: snapshot.battery.tempC
            val displayTemp = when (aggregation) {
                WidgetAggregation.AVG -> if (agg.sampleCount > 0) agg.avgTempC else skin
                WidgetAggregation.PEAK -> if (agg.sampleCount > 0) agg.peakTempC else skin
                else -> skin
            }
            val cpuBig = snapshot.thermalSensors.firstOrNull { it.rawName == "BIG" }
            ModulePresentation(
                headline = TelemetryFormatters.formatTemp(displayTemp),
                subtitle = cpuBig?.let { "CPU Big ${TelemetryFormatters.formatTemp(it.tempC)}" }
                    ?: "Batt ${TelemetryFormatters.formatTemp(snapshot.battery.tempC)}",
                gaugeProgress = ((displayTemp - 20.0) / 35.0).toFloat().coerceIn(0f, 1f),
                series = agg.tempSeriesC
            )
        }

        TelemetryModule.NETWORK -> {
            val totalBps = snapshot.network.rxBytesPerSec + snapshot.network.txBytesPerSec
            ModulePresentation(
                headline = TelemetryFormatters.formatSpeed(totalBps),
                subtitle = "${snapshot.network.transport}${
                    snapshot.network.linkSpeedMbps?.let { " • ${it} Mbps" } ?: ""
                }",
                gaugeProgress = (totalBps / (10.0 * 1024.0 * 1024.0)).toFloat().coerceIn(0.05f, 1f),
                series = agg.netSeriesKbps
            )
        }

        TelemetryModule.STORAGE -> {
            ModulePresentation(
                headline = String.format(Locale.US, "%.0f%%", snapshot.storage.usedPct),
                subtitle = String.format(Locale.US, "%.0f GB free", snapshot.storage.freeGb),
                gaugeProgress = (snapshot.storage.usedPct / 100.0).toFloat().coerceIn(0f, 1f),
                series = listOf(snapshot.storage.usedPct.toFloat())
            )
        }

        TelemetryModule.BLUETOOTH -> {
            val first = snapshot.bluetoothDevices.firstOrNull()
            ModulePresentation(
                headline = first?.batteryPct?.let { "$it%" }
                    ?: "${snapshot.bluetoothDevices.count { it.connected }} linked",
                subtitle = first?.name ?: "No BT battery data",
                gaugeProgress = ((first?.batteryPct ?: 0) / 100f).coerceIn(0f, 1f),
                series = emptyList()
            )
        }

        TelemetryModule.SELF_MONITOR -> {
            val self = snapshot.selfMonitor
            ModulePresentation(
                headline = self.selfBatteryMah?.let { TelemetryFormatters.formatMah(it) }
                    ?: String.format(Locale.US, "%.0f ms", self.avgSampleDurationMs),
                subtitle = "CPU ${TelemetryFormatters.formatDurationMs(self.healthSnapshotCpuMs)} • ${self.dbSizeKb} KB",
                gaugeProgress = ((self.selfBatterySharePct ?: 0.5) / 10.0).toFloat().coerceIn(0.02f, 1f),
                series = agg.selfOverheadSeriesMs
            )
        }
    }
}
