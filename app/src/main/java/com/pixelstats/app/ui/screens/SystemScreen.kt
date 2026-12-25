package com.pixelstats.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.ui.components.MetricPill
import com.pixelstats.app.ui.components.PixelCard
import com.pixelstats.app.ui.components.RadialGauge
import com.pixelstats.app.ui.components.SectionHeader
import com.pixelstats.app.ui.components.SparklineChart
import com.pixelstats.app.ui.components.TelemetryFormatters
import java.util.Locale

@Composable
fun SystemScreen(
    snapshot: LiveTelemetrySnapshot,
    liveNetRing: List<Float>
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // CPU & Headroom
        item(key = "cpu_card") {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "CPU & GPU Headroom",
                        subtitle = "Live system load & Android headroom telemetry"
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadialGauge(
                            progress = ((snapshot.measuredCpuLoadPct ?: 0.0) / 100.0).toFloat(),
                            centerLabel = snapshot.measuredCpuLoadPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                            subLabel = "CPU Load"
                        )
                        RadialGauge(
                            progress = ((snapshot.cpuHeadroomPct ?: 0.0) / 100.0).toFloat(),
                            centerLabel = snapshot.cpuHeadroomPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                            subLabel = "CPU Headroom",
                            arcColor = MaterialTheme.colorScheme.secondary
                        )
                        RadialGauge(
                            progress = ((snapshot.gpuHeadroomPct ?: 0.0) / 100.0).toFloat(),
                            centerLabel = snapshot.gpuHeadroomPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                            subLabel = "GPU Headroom",
                            arcColor = MaterialTheme.colorScheme.tertiary
                        )
                    }

                    if (snapshot.topCpuProcesses.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = "Top CPU Processes",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            snapshot.topCpuProcesses.take(6).forEach { proc ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = proc.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = String.format(Locale.US, "%.1f%%", proc.cpuPct),
                                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Memory (RAM & Swap/ZRAM)
        item(key = "memory_card") {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "Memory (RAM & ZRAM)",
                        subtitle = if (snapshot.memory.lowMemory) "Memory pressure: High" else "Memory pressure: Normal"
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        RadialGauge(
                            progress = (snapshot.memory.pressurePct / 100.0).toFloat(),
                            centerLabel = String.format(Locale.US, "%.0f%%", snapshot.memory.pressurePct),
                            subLabel = "RAM Used"
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MetricPill(
                                label = "Used / Total",
                                value = String.format(
                                    Locale.US,
                                    "%.1f / %.1f GB",
                                    snapshot.memory.usedMb / 1024.0,
                                    snapshot.memory.totalMb / 1024.0
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                            MetricPill(
                                label = "Swap / ZRAM",
                                value = String.format(
                                    Locale.US,
                                    "%.1f / %.1f GB",
                                    snapshot.memory.swapUsedMb / 1024.0,
                                    snapshot.memory.swapTotalMb / 1024.0
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    if (snapshot.topMemoryProcesses.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = "Top Memory Apps (RSS)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            snapshot.topMemoryProcesses.take(6).forEach { proc ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = proc.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = String.format(Locale.US, "%.0f MB", proc.memoryMb),
                                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Pixel Thermal HAL & Cooling Devices
        item(key = "thermal_card") {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "Thermal Sensors & Throttling",
                        subtitle = buildString {
                            append("Thermal status: ${thermalStatusName(snapshot.thermalStatus)}")
                            snapshot.thermalHeadroom?.let {
                                append(String.format(Locale.US, " • Headroom %.2f", it))
                            }
                        }
                    )
                    Spacer(Modifier.height(12.dp))
                    if (snapshot.thermalSensors.isEmpty()) {
                        MetricPill(
                            label = "Battery Sensor",
                            value = TelemetryFormatters.formatTemp(snapshot.battery.tempC),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            snapshot.thermalSensors.take(12).forEach { sensor ->
                                val maxRef = sensor.throttleStartC?.takeIf { it > 20.0 } ?: 85.0
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "${sensor.displayName} (${sensor.category})",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = buildString {
                                                append(TelemetryFormatters.formatTemp(sensor.tempC))
                                                sensor.throttleStartC?.let {
                                                    append(String.format(Locale.US, " / %.0f°", it))
                                                }
                                            },
                                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (sensor.status > 0) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.primary
                                            }
                                        )
                                    }
                                    Spacer(Modifier.height(3.dp))
                                    LinearProgressIndicator(
                                        progress = { (sensor.tempC / maxRef).toFloat().coerceIn(0f, 1f) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(5.dp)
                                            .clip(RoundedCornerShape(3.dp)),
                                        color = if (sensor.status > 0) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        }
                                    )
                                }
                            }
                        }
                    }

                    val activeCaps = remember(snapshot.coolingDevices) {
                        snapshot.coolingDevices.filter { it.value > 0L }
                    }
                    if (activeCaps.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = if (snapshot.thermalStatus > 0) {
                                "Active Cooling / Frequency Caps"
                            } else {
                                "Thermal Cooling States"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            activeCaps.take(6).forEach { dev ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(dev.displayName, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        text = formatCoolingValue(dev.value),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Network Throughput
        item(key = "network_card") {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "Network",
                        subtitle = buildString {
                            append(snapshot.network.transport)
                            snapshot.network.linkSpeedMbps?.let { append(" • $it Mbps") }
                            snapshot.network.signalDbm?.let { append(" • $it dBm") }
                            snapshot.network.localIp?.let { append(" • $it") }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    SparklineChart(
                        values = liveNetRing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        lineColor = MaterialTheme.colorScheme.tertiary
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = "Download",
                            value = TelemetryFormatters.formatSpeed(snapshot.network.rxBytesPerSec),
                            modifier = Modifier.weight(1f)
                        )
                        MetricPill(
                            label = "Upload",
                            value = TelemetryFormatters.formatSpeed(snapshot.network.txBytesPerSec),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Storage & Bluetooth
        item(key = "storage_bt_row") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PixelCard(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SectionHeader(title = "Storage")
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = String.format(Locale.US, "%.0f / %.0f GB", snapshot.storage.usedGb, snapshot.storage.totalGb),
                            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { (snapshot.storage.usedPct / 100.0).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = String.format(Locale.US, "%.1f GB free", snapshot.storage.freeGb),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                PixelCard(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SectionHeader(title = "Bluetooth")
                        Spacer(Modifier.height(8.dp))
                        if (snapshot.bluetoothDevices.isEmpty()) {
                            Text(
                                text = "No devices reported",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            snapshot.bluetoothDevices.take(3).forEach { dev ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = dev.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = dev.batteryPct?.let { "$it%" } ?: "On",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

private fun thermalStatusName(status: Int): String = when (status) {
    0 -> "Nominal"
    1 -> "Light"
    2 -> "Moderate"
    3 -> "Severe"
    4 -> "Critical"
    5 -> "Emergency"
    6 -> "Shutdown"
    else -> "Level $status"
}

private fun formatCoolingValue(value: Long): String = when {
    value >= 1_000_000L -> String.format(Locale.US, "%.2f GHz / mW", value / 1_000_000.0)
    value >= 1_000L -> String.format(Locale.US, "%.0f K", value / 1_000.0)
    else -> value.toString()
}
