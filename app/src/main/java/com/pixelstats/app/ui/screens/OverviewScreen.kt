package com.pixelstats.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.ShizukuStatus
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.ui.components.MetricPill
import com.pixelstats.app.ui.components.MiniBarChart
import com.pixelstats.app.ui.components.PixelCard
import com.pixelstats.app.ui.components.PixelIcons
import com.pixelstats.app.ui.components.SectionHeader
import com.pixelstats.app.ui.components.SparklineChart
import com.pixelstats.app.ui.components.StackedSubsystemBar
import com.pixelstats.app.ui.components.TelemetryFormatters
import java.util.Locale

@Composable
fun OverviewScreen(
    snapshot: LiveTelemetrySnapshot,
    aggregated: AggregatedStats,
    selectedWindow: TimeWindow,
    livePowerRing: List<Float>,
    onSelectWindow: (TimeWindow) -> Unit,
    onNavigateTab: (Int) -> Unit,
    onRequestShizuku: () -> Unit,
    onTestShizuku: () -> Unit
) {
    val chartData = if (selectedWindow == TimeWindow.LIVE && livePowerRing.size >= 2) {
        livePowerRing
    } else if (aggregated.powerSeriesMw.size >= 2) {
        aggregated.powerSeriesMw
    } else {
        livePowerRing
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Time Window Filter Strip
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(TimeWindow.entries) { window ->
                    FilterChip(
                        selected = window == selectedWindow,
                        onClick = { onSelectWindow(window) },
                        label = { Text(window.label) }
                    )
                }
            }
        }

        // Quiet Shizuku banner when enabled and not connected
        if (snapshot.shizukuStatus != ShizukuStatus.CONNECTED &&
            snapshot.shizukuStatus != ShizukuStatus.DISABLED
        ) {
            item {
                ShizukuQuietBanner(
                    status = snapshot.shizukuStatus,
                    onRequest = onRequestShizuku,
                    onRetry = onTestShizuku
                )
            }
        }

        // Hero Power & Battery Card
        item {
            PixelCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                onClick = { onNavigateTab(1) }
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = when {
                                    snapshot.battery.isCharging && snapshot.battery.powerMw > 50.0 -> "Plugged In (Net Drain)"
                                    snapshot.battery.isCharging -> "Charging Power"
                                    else -> "Live Power Draw"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = if (snapshot.battery.currentAvailable) {
                                    TelemetryFormatters.formatWatts(snapshot.battery.powerMw, showSign = true)
                                } else {
                                    "—"
                                },
                                style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (snapshot.battery.isCharging) {
                                        PixelIcons.BatteryChargingFull
                                    } else {
                                        PixelIcons.BatteryStd
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = "${snapshot.battery.levelPct}%",
                                    style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Text(
                                text = "${snapshot.battery.chargeSource} • ${TelemetryFormatters.formatTemp(snapshot.battery.tempC)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    if (selectedWindow == TimeWindow.SEVEN_DAYS && chartData.size >= 3) {
                        MiniBarChart(
                            values = chartData,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(72.dp),
                            barColor = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        SparklineChart(
                            values = chartData,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(72.dp),
                            lineColor = MaterialTheme.colorScheme.primary
                        )
                    }

                    if (aggregated.isFallbackSinceCharge) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Last 24h (no charge session logged yet)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f)
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    val windowPrefix = if (aggregated.isFallbackSinceCharge) "24h*" else selectedWindow.shortLabel
                    val avgLabel = if (aggregated.isChargingOnly) "$windowPrefix Chg Avg" else "$windowPrefix Avg"
                    val peakLabel = if (aggregated.isChargingOnly) "$windowPrefix Chg Peak" else "$windowPrefix Peak"
                    val avgValue = when {
                        aggregated.hasDischargePower ->
                            (if (aggregated.isPowerEstimated) "~" else "") + TelemetryFormatters.formatMw(aggregated.avgPowerMw)
                        aggregated.isChargingOnly ->
                            TelemetryFormatters.formatMw(aggregated.avgChargePowerMw)
                        aggregated.sampleCount > 0 -> "—"
                        snapshot.battery.currentAvailable ->
                            TelemetryFormatters.formatMw(kotlin.math.abs(snapshot.battery.powerMw))
                        else -> "—"
                    }
                    val peakValue = when {
                        aggregated.hasDischargePower ->
                            TelemetryFormatters.formatMw(aggregated.peakPowerMw)
                        aggregated.isChargingOnly ->
                            TelemetryFormatters.formatMw(aggregated.peakChargePowerMw)
                        aggregated.sampleCount > 0 -> "—"
                        snapshot.battery.currentAvailable ->
                            TelemetryFormatters.formatMw(kotlin.math.abs(snapshot.battery.powerMw))
                        else -> "—"
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = avgLabel,
                            value = avgValue,
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = peakLabel,
                            value = peakValue,
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "Energy",
                            value = if (aggregated.hasDischargePower) {
                                String.format(Locale.US, "%.0f mWh", aggregated.totalEnergyMwh)
                            } else "—",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val onPrefix = if (aggregated.isScreenOnRateEstimated) "~" else ""
                        val offPrefix = if (aggregated.isScreenOffRateEstimated) "~" else ""
                        MetricPill(
                            label = "Screen-On Drain",
                            value = if (aggregated.screenOnAvgPowerMw > 0.0 || aggregated.screenOnDrainPctPerHr > 0.0) {
                                String.format(
                                    Locale.US,
                                    "%s%.1f%%/h • %s",
                                    onPrefix,
                                    aggregated.screenOnDrainPctPerHr,
                                    TelemetryFormatters.formatMw(aggregated.screenOnAvgPowerMw)
                                )
                            } else "—",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                        )
                        MetricPill(
                            label = "Screen-Off Drain",
                            value = if (aggregated.screenOffAvgPowerMw > 0.0 || aggregated.screenOffDrainPctPerHr > 0.0) {
                                String.format(
                                    Locale.US,
                                    "%s%.1f%%/h • %s",
                                    offPrefix,
                                    aggregated.screenOffDrainPctPerHr,
                                    TelemetryFormatters.formatMw(aggregated.screenOffAvgPowerMw)
                                )
                            } else "—",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                        )
                    }
                    if (aggregated.transitionMinutes > 0.5 || aggregated.gapMinutes > 0.5 || aggregated.missingPowerMinutes > 0.5) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = buildString {
                                append(String.format(Locale.US, "Observed: %.0fm", aggregated.coveredMinutes))
                                if (aggregated.missingPowerMinutes > 0.5) {
                                    append(String.format(Locale.US, " • Missing %.0fm", aggregated.missingPowerMinutes))
                                }
                                if (aggregated.transitionMinutes > 0.5) {
                                    append(String.format(Locale.US, " • Mixed %.0fm", aggregated.transitionMinutes))
                                }
                                if (aggregated.gapMinutes > 0.5) {
                                    append(String.format(Locale.US, " • Gap %.0fm", aggregated.gapMinutes))
                                }
                                if (aggregated.overallDrainPctPerHr > 0.0) {
                                    append(String.format(Locale.US, " • Slope %.1f%%/h", aggregated.overallDrainPctPerHr))
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f)
                        )
                    }
                }
            }
        }

        // Pixel ODPM Hardware Rails Preview
        if (snapshot.subsystemSlices.isNotEmpty() || snapshot.railsWarmingUp) {
            item {
                PixelCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onNavigateTab(1) }
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SectionHeader(
                            title = if (snapshot.railsAreConsumerEstimates) {
                                "Subsystem Energy Consumers (Estimated)"
                            } else {
                                "Hardware Power Rails (ODPM)"
                            },
                            subtitle = if (snapshot.railsWarmingUp) {
                                "Warming up — collecting second timestamp for live mW deltas"
                            } else {
                                buildString {
                                    append("${snapshot.rails.size} sensors via SystemHealthManager")
                                    snapshot.railsIntervalSec?.let {
                                        append(String.format(Locale.US, " • %.0fs delta", it))
                                    }
                                }
                            }
                        )
                        if (snapshot.subsystemSlices.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            StackedSubsystemBar(slices = snapshot.subsystemSlices)
                        }
                    }
                }
            }
        }

        // Bento Grid of All Modules
        item {
            SectionHeader(
                title = "System Modules",
                subtitle = "${snapshot.deviceModel} • Android ${snapshot.androidRelease} (API ${snapshot.sdkInt})"
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BentoModuleTile(
                    icon = PixelIcons.Speed,
                    title = "CPU",
                    primaryValue = snapshot.measuredCpuLoadPct?.let {
                        String.format(Locale.US, "%.0f%%", it)
                    } ?: "—",
                    secondaryValue = snapshot.cpuHeadroomPct?.let {
                        String.format(Locale.US, "Headroom %.0f%%", it)
                    } ?: "${snapshot.topCpuProcesses.size} active procs",
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
                BentoModuleTile(
                    icon = PixelIcons.Memory,
                    title = "Memory",
                    primaryValue = String.format(Locale.US, "%.0f%%", snapshot.memory.pressurePct),
                    secondaryValue = String.format(
                        Locale.US,
                        "%.1f / %.1f GB",
                        snapshot.memory.usedMb / 1024.0,
                        snapshot.memory.totalMb / 1024.0
                    ),
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        item {
            val skinSensor = snapshot.thermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }
            val skinTemp = skinSensor?.tempC ?: snapshot.battery.tempC
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BentoModuleTile(
                    icon = PixelIcons.DeviceThermostat,
                    title = "Thermals",
                    primaryValue = TelemetryFormatters.formatTemp(skinTemp),
                    secondaryValue = if (snapshot.thermalSensors.isNotEmpty()) {
                        "${snapshot.thermalSensors.size} HAL zones"
                    } else {
                        "Status ${snapshot.thermalStatus}"
                    },
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
                BentoModuleTile(
                    icon = PixelIcons.NetworkCheck,
                    title = "Network",
                    primaryValue = TelemetryFormatters.formatSpeed(
                        snapshot.network.rxBytesPerSec + snapshot.network.txBytesPerSec
                    ),
                    secondaryValue = "${snapshot.network.transport}${
                        snapshot.network.linkSpeedMbps?.let { " • ${it} Mbps" } ?: ""
                    }",
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        item {
            val connectedBt = snapshot.bluetoothDevices.filter { it.connected }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BentoModuleTile(
                    icon = PixelIcons.Storage,
                    title = "Storage",
                    primaryValue = String.format(Locale.US, "%.0f%%", snapshot.storage.usedPct),
                    secondaryValue = String.format(Locale.US, "%.0f GB free", snapshot.storage.freeGb),
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
                BentoModuleTile(
                    icon = PixelIcons.Bluetooth,
                    title = "Bluetooth",
                    primaryValue = "${connectedBt.size} linked",
                    secondaryValue = connectedBt.firstOrNull()?.let {
                        "${it.name}${it.batteryPct?.let { b -> " ($b%)" } ?: ""}"
                    } ?: "No active device",
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Dedicated Pixel Stats Self-Impact Card
        item {
            val self = snapshot.selfMonitor
            PixelCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                onClick = { onNavigateTab(3) }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = PixelIcons.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Pixel Stats Self-Monitor",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = "CPU ${
                                    self.uidCpuMs?.let { TelemetryFormatters.formatDurationMs(it) }
                                        ?: TelemetryFormatters.formatDurationMs(self.processCpuMs)
                                } • Avg poll ${
                                    String.format(Locale.US, "%.0fms", self.avgSampleDurationMs)
                                } • ${self.dbSizeKb} KB DB",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                    Text(
                        text = self.selfBatteryMah?.let { TelemetryFormatters.formatMah(it) } ?: "—",
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun BentoModuleTile(
    icon: ImageVector,
    title: String,
    primaryValue: String,
    secondaryValue: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    PixelCard(modifier = modifier, onClick = onClick) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = primaryValue,
                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = secondaryValue,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun ShizukuQuietBanner(
    status: ShizukuStatus,
    onRequest: () -> Unit,
    onRetry: () -> Unit
) {
    val spec = when (status) {
        ShizukuStatus.NOT_INSTALLED -> ShizukuBannerSpec(
            title = "Shizuku optional for deep telemetry",
            body = "Live battery, ODPM rails, RAM, storage & network work now. Install a Shizuku manager for per-app drain, top processes & all 30+ thermal zones.",
            actionLabel = "Re-check",
            onAction = onRetry
        )
        ShizukuStatus.NOT_RUNNING -> ShizukuBannerSpec(
            title = "Shizuku service is paused",
            body = "Start Shizuku via Wireless Debugging to unlock per-app battery drain, top CPU/RAM apps, and full Pixel thermal HAL sensors.",
            actionLabel = "Reconnect",
            onAction = onRetry
        )
        ShizukuStatus.PERMISSION_REQUIRED -> ShizukuBannerSpec(
            title = "Authorize Shizuku access",
            body = "Grant Pixel Stats read-only shell diagnostics permission in Shizuku.",
            actionLabel = "Authorize",
            onAction = onRequest
        )
        ShizukuStatus.BIND_TIMEOUT -> ShizukuBannerSpec(
            title = "Shizuku service bind timed out",
            body = "Could not bind the Shizuku UserService before the deadline. Ensure your Shizuku manager is running and compatible with this Android version, then tap Retry.",
            actionLabel = "Retry",
            onAction = onRetry
        )
        else -> ShizukuBannerSpec(
            title = "Connecting to Shizuku…",
            body = "Public ODPM rails and system counters are already live.",
            actionLabel = "Retry",
            onAction = onRetry
        )
    }

    PixelCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = PixelIcons.Bolt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = spec.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = spec.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                )
            }
            AssistChip(onClick = spec.onAction, label = { Text(spec.actionLabel) })
        }
    }
}

private data class ShizukuBannerSpec(
    val title: String,
    val body: String,
    val actionLabel: String,
    val onAction: () -> Unit
)
