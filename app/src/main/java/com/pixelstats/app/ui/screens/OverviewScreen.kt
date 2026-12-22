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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DeviceThermostat
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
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

        // Quiet Shizuku banner when not connected
        if (snapshot.shizukuStatus != ShizukuStatus.CONNECTED) {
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
                                text = if (snapshot.battery.isCharging) "Charging Power" else "Live Power Draw",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = TelemetryFormatters.formatWatts(snapshot.battery.powerMw, showSign = true),
                                style = MaterialTheme.typography.displaySmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (snapshot.battery.isCharging) {
                                        Icons.Rounded.BatteryChargingFull
                                    } else {
                                        Icons.Rounded.BatteryStd
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = "${snapshot.battery.levelPct}%",
                                    style = MaterialTheme.typography.headlineSmall,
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

                    Spacer(Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = "${selectedWindow.shortLabel} Avg",
                            value = TelemetryFormatters.formatMw(
                                if (aggregated.sampleCount > 0) aggregated.avgPowerMw else kotlin.math.abs(snapshot.battery.powerMw)
                            ),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "${selectedWindow.shortLabel} Peak",
                            value = TelemetryFormatters.formatMw(
                                if (aggregated.sampleCount > 0) aggregated.peakPowerMw else kotlin.math.abs(snapshot.battery.powerMw)
                            ),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "Energy",
                            value = String.format(Locale.US, "%.0f mWh", aggregated.totalEnergyMwh),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = "Screen-On Drain",
                            value = String.format(
                                Locale.US,
                                "%.1f%%/h • %s",
                                aggregated.screenOnDrainPctPerHr,
                                TelemetryFormatters.formatMw(aggregated.screenOnAvgPowerMw)
                            ),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                        )
                        MetricPill(
                            label = "Screen-Off Drain",
                            value = String.format(
                                Locale.US,
                                "%.1f%%/h • %s",
                                aggregated.screenOffDrainPctPerHr,
                                TelemetryFormatters.formatMw(aggregated.screenOffAvgPowerMw)
                            ),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                        )
                    }
                }
            }
        }

        // Pixel ODPM Hardware Rails Preview
        if (snapshot.subsystemSlices.isNotEmpty()) {
            item {
                PixelCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onNavigateTab(1) }
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SectionHeader(
                            title = "Hardware Power Rails (ODPM)",
                            subtitle = "${snapshot.rails.size} live Pixel rails via SystemHealthManager"
                        )
                        Spacer(Modifier.height(12.dp))
                        StackedSubsystemBar(slices = snapshot.subsystemSlices)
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
                    icon = Icons.Rounded.Speed,
                    title = "CPU",
                    primaryValue = String.format(Locale.US, "%.0f%%", snapshot.cpuLoadPct),
                    secondaryValue = snapshot.cpuHeadroomPct?.let {
                        String.format(Locale.US, "Headroom %.0f%%", it)
                    } ?: "${snapshot.topCpuProcesses.size} active procs",
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
                BentoModuleTile(
                    icon = Icons.Rounded.Memory,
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
                    icon = Icons.Rounded.DeviceThermostat,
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
                    icon = Icons.Rounded.NetworkCheck,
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BentoModuleTile(
                    icon = Icons.Rounded.Storage,
                    title = "Storage",
                    primaryValue = String.format(Locale.US, "%.0f%%", snapshot.storage.usedPct),
                    secondaryValue = String.format(Locale.US, "%.0f GB free", snapshot.storage.freeGb),
                    onClick = { onNavigateTab(2) },
                    modifier = Modifier.weight(1f)
                )
                BentoModuleTile(
                    icon = Icons.Rounded.Bluetooth,
                    title = "Bluetooth",
                    primaryValue = "${snapshot.bluetoothDevices.count { it.connected }} linked",
                    secondaryValue = snapshot.bluetoothDevices.firstOrNull()?.let {
                        "${it.name}${it.batteryPct?.let { b -> " ($b%)" } ?: ""}"
                    } ?: "Tap for details",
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
                            imageVector = Icons.Rounded.Shield,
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
                                text = "CPU ${TelemetryFormatters.formatDurationMs(self.healthSnapshotCpuMs)} • Avg poll ${
                                    String.format(Locale.US, "%.0fms", self.avgSampleDurationMs)
                                } • ${self.dbSizeKb} KB DB",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                    Text(
                        text = self.selfBatteryMah?.let { TelemetryFormatters.formatMah(it) } ?: "Eco",
                        style = MaterialTheme.typography.titleMedium,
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
                style = MaterialTheme.typography.headlineSmall,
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
    val (title, body, buttonText, action) = when (status) {
        ShizukuStatus.NOT_INSTALLED -> Quad(
            "Shizuku optional for deep telemetry",
            "Live battery, ODPM rails, RAM, storage & network work now. Install a Shizuku manager for per-app drain, top processes & all 30+ thermal zones.",
            "Re-check",
            onRetry
        )
        ShizukuStatus.NOT_RUNNING -> Quad(
            "Shizuku service is paused",
            "Start Shizuku via Wireless Debugging to unlock per-app battery drain, top CPU/RAM apps, and full Pixel thermal HAL sensors.",
            "Reconnect",
            onRetry
        )
        ShizukuStatus.PERMISSION_REQUIRED -> Quad(
            "Authorize Shizuku access",
            "Grant Pixel Stats read-only shell diagnostics permission in Shizuku.",
            "Authorize",
            onRequest
        )
        ShizukuStatus.ANDROID17_BIND_TIMEOUT -> Quad(
            "Android 17 Shizuku bind timeout",
            "Official Shizuku 13.6.0 can hang on Android 17. Use an Android 17-compatible fork (e.g., thedjchi/Shizuku or Shizuku+) and tap Retry.",
            "Retry",
            onRetry
        )
        else -> Quad(
            "Connecting to Shizuku…",
            "Public ODPM rails and system counters are already live.",
            "Retry",
            onRetry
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
                imageVector = Icons.Rounded.Bolt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                )
            }
            AssistChip(onClick = action, label = { Text(buttonText) })
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
