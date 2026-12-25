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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.FeatureControlState
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.ShizukuStatus
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.ui.components.MetricPill
import com.pixelstats.app.ui.components.PixelCard
import com.pixelstats.app.ui.components.SectionHeader
import com.pixelstats.app.ui.components.SparklineChart
import com.pixelstats.app.ui.components.TelemetryFormatters
import java.util.Locale

@Composable
fun SelfAndSettingsScreen(
    snapshot: LiveTelemetrySnapshot,
    aggregated: AggregatedStats,
    pollingProfile: PollingProfile,
    featureControls: FeatureControlState,
    placedWidgets: List<WidgetConfig>,
    onSelectPollingProfile: (PollingProfile) -> Unit,
    onToggleMaster: (Boolean) -> Unit,
    onToggleBackgroundSync: (Boolean) -> Unit,
    onToggleHistoryLogging: (Boolean) -> Unit,
    onToggleOdpmRails: (Boolean) -> Unit,
    onToggleShizuku: (Boolean) -> Unit,
    onToggleWidgetUpdates: (Boolean) -> Unit,
    onSetAllOptionalFeatures: (Boolean) -> Unit,
    onRequestShizuku: () -> Unit,
    onTestShizuku: () -> Unit,
    onEditWidget: (Int) -> Unit
) {
    val self = snapshot.selfMonitor
    val shizukuEnabled = featureControls.shizukuEnabled

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Master Power & Individual Feature Controls
        item {
            PixelCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = if (featureControls.masterEnabled) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                }
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SectionHeader(
                            title = "Pixel Stats Active",
                            subtitle = if (featureControls.masterEnabled) {
                                "Master power on — toggle individual subsystems below or shut everything off instantly"
                            } else {
                                "Completely off — zero polling, no WorkManager jobs, Shizuku unbound, DB & widgets paused"
                            },
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = featureControls.masterEnabled,
                            onCheckedChange = onToggleMaster
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onToggleMaster(!featureControls.masterEnabled) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (featureControls.masterEnabled) "Turn Completely Off" else "Turn On")
                        }
                        OutlinedButton(
                            onClick = { onSetAllOptionalFeatures(true) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Enable All")
                        }
                    }

                    OutlinedButton(
                        onClick = { onSetAllOptionalFeatures(false) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = featureControls.masterEnabled
                    ) {
                        Text("Minimal Mode (Live Battery Only)")
                    }

                    HorizontalDivider()

                    SettingsFeatureRow(
                        title = "Background Sampling",
                        subtitle = "WorkManager periodic updates while app is closed",
                        checked = featureControls.backgroundSyncEnabled,
                        enabled = featureControls.masterEnabled,
                        onCheckedChange = onToggleBackgroundSync
                    )
                    SettingsFeatureRow(
                        title = "7-Day History Database",
                        subtitle = "Store numeric samples in Room SQLite for charts & slopes",
                        checked = featureControls.historyLoggingEnabled,
                        enabled = featureControls.masterEnabled,
                        onCheckedChange = onToggleHistoryLogging
                    )
                    SettingsFeatureRow(
                        title = "ODPM Hardware Power Rails",
                        subtitle = "Read SystemHealthManager subsystem power meters",
                        checked = featureControls.odpmRailsEnabled,
                        enabled = featureControls.masterEnabled,
                        onCheckedChange = onToggleOdpmRails
                    )
                    SettingsFeatureRow(
                        title = "Home-Screen Widget Updates",
                        subtitle = "Refresh placed 2×2, 4×2, and 4×4 widgets",
                        checked = featureControls.widgetUpdatesEnabled,
                        enabled = featureControls.masterEnabled,
                        onCheckedChange = onToggleWidgetUpdates
                    )
                }
            }
        }

        // Dedicated Self-Monitor Card (tracks Pixel Stats' own battery & CPU overhead)
        item {
            PixelCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "Pixel Stats Self-Monitor",
                        subtitle = "App UID overhead only — Shizuku (uid 2000) and system services are billed separately by Android"
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val drainLabel = if (self.selfDeviceDrainSharePct != null) {
                            "Own Drain (% of device)"
                        } else {
                            "Own Drain (% of apps)"
                        }
                        val drainPct = self.selfDeviceDrainSharePct ?: self.selfAppDrainSharePct
                        MetricPill(
                            label = drainLabel,
                            value = self.selfBatteryMah?.let {
                                "${TelemetryFormatters.formatMah(it)} (${
                                    String.format(Locale.US, "%.2f%%", drainPct ?: 0.0)
                                })"
                            } ?: "Needs Shizuku",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "UID CPU / Process CPU",
                            value = "${self.uidCpuMs?.let { TelemetryFormatters.formatDurationMs(it) } ?: "—"} / ${
                                TelemetryFormatters.formatDurationMs(self.processCpuMs)
                            }",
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
                            label = "Wakelock Held",
                            value = self.uidWakelockMs?.let { TelemetryFormatters.formatDurationMs(it) } ?: "—",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "Avg Poll Cost (incl. DB)",
                            value = String.format(Locale.US, "%.0f ms", self.avgSampleDurationMs),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Last timings: acquire ${self.lastAcquireMs}ms • db ${self.lastPersistMs}ms • diag ${self.lastDiagMs}ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricPill(
                            label = "Samples Logged",
                            value = self.totalSamplesLogged.toString(),
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "Shizuku (b/f)",
                            value = "${self.shizukuCommandsRun} (${self.shizukuBinds}/${self.shizukuFailures})",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                        MetricPill(
                            label = "DB Size",
                            value = "${self.dbSizeKb} KB",
                            modifier = Modifier.weight(1f),
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        )
                    }

                    if (aggregated.selfOverheadSeriesMs.size >= 2) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "Poll Duration History (ms)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(Modifier.height(4.dp))
                        SparklineChart(
                            values = aggregated.selfOverheadSeriesMs,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            lineColor = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Battery-Friendly Polling Profile
        item {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(
                        title = "Battery-Friendly Polling",
                        subtitle = "No persistent wakelocks • 7-day rolling Room history"
                    )
                    Spacer(Modifier.height(10.dp))
                    PollingProfile.entries.forEach { profile ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = pollingProfile == profile,
                                enabled = featureControls.masterEnabled,
                                onClick = { onSelectPollingProfile(profile) }
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = profile.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = profile.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // Shizuku Bridge Settings
        item {
            PixelCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SectionHeader(
                            title = "Shizuku Deep Telemetry",
                            subtitle = "Status: ${snapshot.shizukuStatus.name.replace('_', ' ')}",
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = shizukuEnabled,
                            enabled = featureControls.masterEnabled,
                            onCheckedChange = onToggleShizuku
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Pixel Stats declares zero INTERNET permission and runs fixed read-only diagnostics with stream filtering. Turning this off unbinds Shizuku immediately and clears live and cached privileged readings (local numeric time-series history follows 7-day retention).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (featureControls.isEffectivelyShizukuActive && snapshot.shizukuStatus == ShizukuStatus.PERMISSION_REQUIRED) {
                            Button(onClick = onRequestShizuku) {
                                Text("Authorize Shizuku")
                            }
                        }
                        OutlinedButton(
                            onClick = onTestShizuku,
                            enabled = featureControls.isEffectivelyShizukuActive
                        ) {
                            Text("Test Connection")
                        }
                    }
                }
            }
        }

        // Active Home-Screen Widgets Manager
        item {
            SectionHeader(
                title = "Home-Screen Widgets (${placedWidgets.size})",
                subtitle = "Add a 2×2, 4×2, or 4×4 Pixel Stats widget from your Pixel launcher, or tap any placed widget below to customize it."
            )
        }

        if (placedWidgets.isEmpty()) {
            item {
                PixelCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "No Pixel Stats widgets placed yet. Long-press your Pixel home screen → Widgets → Pixel Stats (2×2, 4×2, or 4×4). Dropping a widget opens its live customizer automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(placedWidgets, key = { it.appWidgetId }) { cfg ->
                PixelCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onEditWidget(cfg.appWidgetId) }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${cfg.primaryModule.title} (${cfg.sizeClass.uppercase()})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${cfg.chartType.label} • ${cfg.timeWindow.label} • ${cfg.aggregation.label}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(onClick = { onEditWidget(cfg.appWidgetId) }) {
                            Text("Customize")
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SettingsFeatureRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}
