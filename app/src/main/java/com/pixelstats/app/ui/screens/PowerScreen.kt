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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pixelstats.app.domain.AppDrainEntry
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.ui.components.MetricPill
import com.pixelstats.app.ui.components.PixelCard
import com.pixelstats.app.ui.components.SectionHeader
import com.pixelstats.app.ui.components.StackedSubsystemBar
import com.pixelstats.app.ui.components.TelemetryFormatters
import java.util.Locale

@Composable
fun PowerScreen(snapshot: LiveTelemetrySnapshot) {
    var showAllRails by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Battery Electrical Details
        item {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "Battery & Electrical",
                        subtitle = "${snapshot.battery.chargeSource} • Health: ${snapshot.battery.healthLabel}"
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = "Power",
                            value = if (snapshot.battery.currentAvailable) {
                                TelemetryFormatters.formatWatts(snapshot.battery.powerMw, showSign = true)
                            } else "—",
                            modifier = Modifier.weight(1f)
                        )
                        MetricPill(
                            label = "Voltage",
                            value = String.format(Locale.US, "%.3f V", snapshot.battery.voltageMv / 1000.0),
                            modifier = Modifier.weight(1f)
                        )
                        MetricPill(
                            label = "Current",
                            value = if (snapshot.battery.currentAvailable) {
                                String.format(Locale.US, "%.0f mA", snapshot.battery.currentUa / 1000.0)
                            } else "—",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = "Charge Left",
                            value = String.format(Locale.US, "%.0f mAh", snapshot.battery.chargeCounterUah / 1000.0),
                            modifier = Modifier.weight(1f)
                        )
                        MetricPill(
                            label = "Design Cap",
                            value = String.format(Locale.US, "%.0f mAh", snapshot.battery.designCapacityMah),
                            modifier = Modifier.weight(1f)
                        )
                        MetricPill(
                            label = "Cycles",
                            value = snapshot.battery.cycleCount?.toString() ?: "—",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Pixel ODPM Hardware Power Rails
        item {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SectionHeader(
                            title = if (snapshot.railsAreConsumerEstimates) {
                                "Subsystem Energy Consumers (Estimated)"
                            } else {
                                "ODPM Hardware Power Rails"
                            },
                            subtitle = when {
                                snapshot.railsWarmingUp ->
                                    "${snapshot.rails.size} sensors • warming up (waiting for second timestamp)"
                                snapshot.rails.isNotEmpty() -> buildString {
                                    append("${snapshot.rails.size} sensors")
                                    if (snapshot.railsAreConsumerEstimates) append(" (estimated)")
                                    snapshot.railsIntervalSec?.let {
                                        append(String.format(Locale.US, " • %.0fs measured delta", it))
                                    } ?: append(" • hardware updates ~20-30s")
                                }
                                else -> "Waiting for PowerMonitor readings…"
                            },
                            modifier = Modifier.weight(1f)
                        )
                        if (snapshot.rails.size > 8) {
                            TextButton(onClick = { showAllRails = !showAllRails }) {
                                Text(if (showAllRails) "Top 8" else "All ${snapshot.rails.size}")
                            }
                        }
                    }

                    if (snapshot.subsystemSlices.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        StackedSubsystemBar(slices = snapshot.subsystemSlices)
                    }

                    val railsToShow = remember(snapshot.rails, showAllRails) {
                        if (showAllRails) snapshot.rails else snapshot.rails.take(8)
                    }
                    if (railsToShow.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        val maxRailPower = remember(railsToShow) {
                            railsToShow.filter { it.subsystemGroup != "Total Bus" }
                                .maxOfOrNull { it.powerMw }
                                ?.coerceAtLeast(1.0)
                                ?: railsToShow.maxOf { it.powerMw }.coerceAtLeast(1.0)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            railsToShow.forEach { rail ->
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = rail.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = if (rail.hasLiveDelta) {
                                                TelemetryFormatters.formatMw(rail.powerMw)
                                            } else {
                                                String.format(Locale.US, "%.1f mWh", rail.energyUws / 3_600_000.0)
                                            },
                                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Spacer(Modifier.height(3.dp))
                                    LinearProgressIndicator(
                                        progress = {
                                            if (rail.hasLiveDelta) {
                                                (rail.powerMw / maxRailPower).toFloat().coerceIn(0f, 1f)
                                            } else {
                                                0.05f
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(5.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // System Screen-On vs Screen-Off Component Breakdown (Shizuku batterystats)
        if (snapshot.globalBreakdown.components.isNotEmpty()) {
            item {
                val gb = snapshot.globalBreakdown
                PixelCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SectionHeader(
                            title = "System Power Breakdown",
                            subtitle = buildString {
                                append("Since full charge: ${gb.formatActualDrain()} actual ")
                                append(String.format(Locale.US, "(%.1f mAh computed)", gb.computedDrainMah))
                                if (gb.isTruncated) {
                                    append(" • Partial dump")
                                }
                            }
                        )
                        Spacer(Modifier.height(10.dp))
                        val sortedComps = remember(gb.components) {
                            gb.components.entries
                                .filter { it.value >= 0.05 }
                                .sortedByDescending { it.value }
                                .take(10)
                        }
                        val maxComp = remember(sortedComps) {
                            sortedComps.maxOfOrNull { it.value }?.coerceAtLeast(0.1) ?: 1.0
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            sortedComps.forEach { (comp, totalMah) ->
                                val onMah = gb.screenOnComponents[comp] ?: 0.0
                                val offMah = gb.screenOffComponents[comp] ?: 0.0
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = comp.replace('_', ' ').replaceFirstChar { it.uppercase() },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = "${TelemetryFormatters.formatMah(totalMah)}  (On ${
                                                TelemetryFormatters.formatMah(onMah)
                                            } / Off ${TelemetryFormatters.formatMah(offMah)})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Spacer(Modifier.height(3.dp))
                                    LinearProgressIndicator(
                                        progress = { (totalMah / maxComp).toFloat().coerceIn(0f, 1f) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(5.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Per-App Battery Drain (Shizuku)
        item {
            SectionHeader(
                title = "Per-App Battery Usage",
                subtitle = when {
                    snapshot.topAppDrain.isNotEmpty() && snapshot.globalBreakdown.isTruncated ->
                        "${snapshot.topAppDrain.size} apps shown • Partial list (batterystats hit size limit)"
                    snapshot.topAppDrain.isNotEmpty() ->
                        "${snapshot.topAppDrain.size} apps tracked since last charge (% of listed app drain)"
                    else ->
                        "Connect Shizuku to inspect per-app mAh and wakelock attribution"
                }
            )
        }

        if (snapshot.globalBreakdown.isTruncated && snapshot.topAppDrain.isNotEmpty()) {
            item {
                PixelCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                ) {
                    Text(
                        text = "Warning: batterystats output was truncated before the end of the UID list. Totals and percentages reflect only the captured subset.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }

        if (snapshot.topAppDrain.isEmpty()) {
            item {
                PixelCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Per-app batterystats attribution requires Shizuku shell access. Once Shizuku is running, every app (including Pixel Stats itself) will appear here with CPU, Radio, Wi-Fi, Screen, and Wakelock mAh.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(snapshot.topAppDrain.take(25), key = { it.uid }) { entry ->
                AppDrainRowCard(entry = entry)
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun AppDrainRowCard(entry: AppDrainEntry) {
    PixelCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = if (entry.isSelf) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = entry.appLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (entry.isSelf) {
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary
                            ) {
                                Text(
                                    text = "THIS APP",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = entry.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = TelemetryFormatters.formatMah(entry.totalMah),
                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = entry.deviceSharePct?.let {
                            String.format(Locale.US, "%.1f%% apps • %.1f%% dev", entry.sharePct, it)
                        } ?: String.format(Locale.US, "%.1f%% apps", entry.sharePct),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val breakdownParts = buildList {
                if (entry.cpuMah >= 0.05) add("CPU ${TelemetryFormatters.formatMah(entry.cpuMah)}")
                if (entry.screenMah >= 0.05) add("Screen ${TelemetryFormatters.formatMah(entry.screenMah)}")
                if (entry.wifiMah >= 0.05) add("Wi-Fi ${TelemetryFormatters.formatMah(entry.wifiMah)}")
                if (entry.radioMah >= 0.05) add("Cell ${TelemetryFormatters.formatMah(entry.radioMah)}")
                if (entry.wakelockMah >= 0.05) add("Wake ${TelemetryFormatters.formatMah(entry.wakelockMah)}")
            }
            if (breakdownParts.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = breakdownParts.joinToString(" • "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
