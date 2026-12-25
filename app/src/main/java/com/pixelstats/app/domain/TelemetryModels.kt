package com.pixelstats.app.domain

enum class TimeWindow(val label: String, val shortLabel: String, val durationMs: Long?) {
    LIVE("Live", "Live", 5 * 60_000L),
    ONE_HOUR("1 Hour", "1h", 60 * 60_000L),
    TWENTY_FOUR_HOURS("24 Hours", "24h", 24 * 60 * 60_000L),
    SEVEN_DAYS("7 Days", "7d", 7 * 24 * 60 * 60_000L),
    SINCE_CHARGE("Since Charge", "Charge", null)
}

enum class TelemetryModule(
    val id: String,
    val title: String,
    val shortTitle: String,
    val targetTab: Int
) {
    POWER("power", "Power Draw", "Power", 1),
    BATTERY("battery", "Battery", "Batt", 1),
    POWER_RAILS("rails", "ODPM Rails", "Rails", 1),
    APP_DRAIN("apps", "Per-App Drain", "Apps", 1),
    CPU("cpu", "CPU & Load", "CPU", 2),
    RAM("ram", "Memory", "RAM", 2),
    THERMALS("thermals", "Thermals", "Temp", 2),
    NETWORK("network", "Network", "Net", 2),
    STORAGE("storage", "Storage", "Disk", 2),
    BLUETOOTH("bluetooth", "Bluetooth", "BT", 2),
    SELF_MONITOR("self", "Pixel Stats Usage", "Self", 3);

    companion object {
        fun fromId(id: String?): TelemetryModule =
            entries.firstOrNull { it.id == id } ?: POWER
    }
}

enum class WidgetChartType(val id: String, val label: String) {
    SPARKLINE("sparkline", "Sparkline"),
    BAR("bar", "Bar Chart"),
    GAUGE("gauge", "Radial Gauge"),
    RAIL_STACK("rail_stack", "Rail Breakdown"),
    STAT_GRID("stat_grid", "Stat Cards");

    companion object {
        fun fromId(id: String?): WidgetChartType =
            entries.firstOrNull { it.id == id } ?: SPARKLINE
    }
}

enum class WidgetAggregation(val id: String, val label: String) {
    LIVE("live", "Live"),
    AVG("avg", "Average"),
    PEAK("peak", "Peak"),
    TOTAL("total", "Total Energy");

    companion object {
        fun fromId(id: String?): WidgetAggregation =
            entries.firstOrNull { it.id == id } ?: LIVE
    }
}

enum class WidgetSurfaceStyle(val id: String, val label: String) {
    DYNAMIC("dynamic", "Material You"),
    TINTED("tinted", "Tinted Container"),
    HIGH_CONTRAST("contrast", "High Contrast");

    companion object {
        fun fromId(id: String?): WidgetSurfaceStyle =
            entries.firstOrNull { it.id == id } ?: DYNAMIC
    }
}

enum class PollingProfile(
    val id: String,
    val label: String,
    val description: String,
    val backgroundIntervalMinutes: Long,
    val pauseDeepPollsScreenOff: Boolean,
    val foregroundPollMs: Long,
    val foregroundFastDiagMs: Long,
    val foregroundHeavyDiagMs: Long
) {
    FOREGROUND_ONLY(
        id = "foreground_only",
        label = "Foreground Only",
        description = "Live polling only while app is open; zero background jobs",
        backgroundIntervalMinutes = 0L,
        pauseDeepPollsScreenOff = true,
        foregroundPollMs = 2_500L,
        foregroundFastDiagMs = 12_000L,
        foregroundHeavyDiagMs = 60_000L
    ),
    ULTRA_ECO(
        id = "ultra_eco",
        label = "Ultra Eco",
        description = "30 min background, pauses Shizuku dumps when screen is off",
        backgroundIntervalMinutes = 30L,
        pauseDeepPollsScreenOff = true,
        foregroundPollMs = 5_000L,
        foregroundFastDiagMs = 30_000L,
        foregroundHeavyDiagMs = 120_000L
    ),
    BALANCED(
        id = "balanced",
        label = "Balanced (Recommended)",
        description = "15 min periodic + screen-on refresh, skips heavy dumps in Doze",
        backgroundIntervalMinutes = 15L,
        pauseDeepPollsScreenOff = true,
        foregroundPollMs = 2_500L,
        foregroundFastDiagMs = 12_000L,
        foregroundHeavyDiagMs = 60_000L
    ),
    HIGH_RES(
        id = "high_res",
        label = "High Resolution",
        description = "15 min periodic + rapid live sampling while app is active",
        backgroundIntervalMinutes = 15L,
        pauseDeepPollsScreenOff = false,
        foregroundPollMs = 1_500L,
        foregroundFastDiagMs = 6_000L,
        foregroundHeavyDiagMs = 30_000L
    );

    companion object {
        fun fromId(id: String?): PollingProfile =
            entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

data class FeatureControlState(
    val masterEnabled: Boolean = true,
    val backgroundSyncEnabled: Boolean = true,
    val historyLoggingEnabled: Boolean = true,
    val odpmRailsEnabled: Boolean = true,
    val shizukuEnabled: Boolean = true,
    val widgetUpdatesEnabled: Boolean = true
) {
    val isEffectivelyBackgroundActive: Boolean
        get() = masterEnabled && backgroundSyncEnabled
    val isEffectivelyShizukuActive: Boolean
        get() = masterEnabled && shizukuEnabled
    val isEffectivelyHistoryActive: Boolean
        get() = masterEnabled && historyLoggingEnabled
    val isEffectivelyOdpmActive: Boolean
        get() = masterEnabled && odpmRailsEnabled
    val isEffectivelyWidgetsActive: Boolean
        get() = masterEnabled && widgetUpdatesEnabled
}

data class WidgetConfig(
    val appWidgetId: Int,
    val sizeClass: String = "compact",
    val primaryModule: TelemetryModule = TelemetryModule.POWER,
    val secondaryModules: List<TelemetryModule> = listOf(
        TelemetryModule.BATTERY,
        TelemetryModule.THERMALS,
        TelemetryModule.CPU
    ),
    val chartType: WidgetChartType = WidgetChartType.SPARKLINE,
    val timeWindow: TimeWindow = TimeWindow.ONE_HOUR,
    val aggregation: WidgetAggregation = WidgetAggregation.LIVE,
    val surfaceStyle: WidgetSurfaceStyle = WidgetSurfaceStyle.DYNAMIC,
    val showScreenSplit: Boolean = true
) {
    companion object {
        fun supportedChartTypes(sizeClass: String, module: TelemetryModule): List<WidgetChartType> =
            when (sizeClass) {
                "medium" -> when (module) {
                    TelemetryModule.STORAGE, TelemetryModule.BLUETOOTH -> listOf(WidgetChartType.STAT_GRID)
                    TelemetryModule.APP_DRAIN -> listOf(WidgetChartType.BAR)
                    TelemetryModule.POWER_RAILS -> listOf(WidgetChartType.RAIL_STACK)
                    TelemetryModule.POWER -> listOf(
                        WidgetChartType.SPARKLINE,
                        WidgetChartType.BAR,
                        WidgetChartType.RAIL_STACK
                    )
                    else -> listOf(WidgetChartType.SPARKLINE, WidgetChartType.BAR)
                }
                "large" -> when (module) {
                    TelemetryModule.STORAGE, TelemetryModule.BLUETOOTH -> listOf(WidgetChartType.STAT_GRID)
                    TelemetryModule.APP_DRAIN -> listOf(WidgetChartType.BAR)
                    TelemetryModule.POWER_RAILS -> listOf(WidgetChartType.RAIL_STACK)
                    else -> listOf(WidgetChartType.SPARKLINE, WidgetChartType.BAR)
                }
                else -> when (module) {
                    TelemetryModule.STORAGE, TelemetryModule.BLUETOOTH -> listOf(
                        WidgetChartType.GAUGE,
                        WidgetChartType.STAT_GRID
                    )
                    TelemetryModule.APP_DRAIN -> listOf(
                        WidgetChartType.BAR,
                        WidgetChartType.GAUGE,
                        WidgetChartType.STAT_GRID
                    )
                    TelemetryModule.POWER_RAILS -> listOf(
                        WidgetChartType.RAIL_STACK,
                        WidgetChartType.GAUGE,
                        WidgetChartType.STAT_GRID
                    )
                    TelemetryModule.POWER -> listOf(
                        WidgetChartType.SPARKLINE,
                        WidgetChartType.BAR,
                        WidgetChartType.GAUGE,
                        WidgetChartType.RAIL_STACK,
                        WidgetChartType.STAT_GRID
                    )
                    else -> listOf(
                        WidgetChartType.SPARKLINE,
                        WidgetChartType.BAR,
                        WidgetChartType.GAUGE,
                        WidgetChartType.STAT_GRID
                    )
                }
            }

        fun supportedAggregations(module: TelemetryModule): List<WidgetAggregation> = when (module) {
            TelemetryModule.POWER -> listOf(
                WidgetAggregation.LIVE,
                WidgetAggregation.AVG,
                WidgetAggregation.PEAK,
                WidgetAggregation.TOTAL
            )
            TelemetryModule.BATTERY -> listOf(WidgetAggregation.LIVE, WidgetAggregation.TOTAL)
            TelemetryModule.CPU, TelemetryModule.RAM, TelemetryModule.THERMALS -> listOf(
                WidgetAggregation.LIVE,
                WidgetAggregation.AVG,
                WidgetAggregation.PEAK
            )
            TelemetryModule.POWER_RAILS,
            TelemetryModule.APP_DRAIN,
            TelemetryModule.NETWORK,
            TelemetryModule.STORAGE,
            TelemetryModule.BLUETOOTH,
            TelemetryModule.SELF_MONITOR -> listOf(WidgetAggregation.LIVE)
        }

        fun supportsScreenSplit(sizeClass: String): Boolean =
            sizeClass == "medium" || sizeClass == "large"

        fun supportsTimeWindow(module: TelemetryModule): Boolean = when (module) {
            TelemetryModule.APP_DRAIN,
            TelemetryModule.POWER_RAILS,
            TelemetryModule.STORAGE,
            TelemetryModule.BLUETOOTH -> false
            else -> true
        }

        fun sanitize(config: WidgetConfig): WidgetConfig {
            val validCharts = supportedChartTypes(config.sizeClass, config.primaryModule)
            val validAggs = supportedAggregations(config.primaryModule)
            val chart = if (config.chartType in validCharts) config.chartType else validCharts.first()
            val agg = if (config.aggregation in validAggs) config.aggregation else validAggs.first()
            val split = if (supportsScreenSplit(config.sizeClass)) config.showScreenSplit else false
            return config.copy(chartType = chart, aggregation = agg, showScreenSplit = split)
        }
    }

    fun visibleSecondaryModules(): List<TelemetryModule> {
        val sanitized = sanitize(this)
        return when (sanitized.sizeClass) {
            "medium", "large" -> sanitized.secondaryModules.distinct().take(3)
            else -> if (sanitized.chartType == WidgetChartType.STAT_GRID) {
                sanitized.secondaryModules.distinct().take(2)
            } else {
                emptyList()
            }
        }
    }

    fun displayedModules(): Set<TelemetryModule> {
        val sanitized = sanitize(this)
        val out = linkedSetOf(sanitized.primaryModule)
        out += sanitized.visibleSecondaryModules()
        if (sanitized.chartType == WidgetChartType.RAIL_STACK || sanitized.sizeClass == "large") {
            out += TelemetryModule.POWER_RAILS
        }
        return out
    }

    fun needsAggregatedStats(): Boolean {
        val s = sanitize(this)
        if (s.showScreenSplit) return true
        if (s.primaryModule == TelemetryModule.POWER) return true
        if (s.aggregation != WidgetAggregation.LIVE) return true
        val chartUsesSeries = s.chartType == WidgetChartType.SPARKLINE || s.chartType == WidgetChartType.BAR
        val nonHistoryModules = setOf(
            TelemetryModule.APP_DRAIN,
            TelemetryModule.POWER_RAILS,
            TelemetryModule.STORAGE,
            TelemetryModule.BLUETOOTH
        )
        return chartUsesSeries && s.primaryModule !in nonHistoryModules
    }
}

enum class ShizukuStatus {
    DISABLED,
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    CONNECTING,
    CONNECTED,
    BIND_TIMEOUT,
    ERROR
}

data class BatterySnapshot(
    val levelPct: Int = 0,
    val voltageMv: Int = 0,
    val currentUa: Long = 0L, // positive = net discharge, negative = net charge
    val powerMw: Double = 0.0, // positive = net discharge, negative = net charge
    val tempC: Double = 0.0,
    val chargeCounterUah: Long = 0L,
    val designCapacityMah: Double = 4970.0,
    val isCharging: Boolean = false,
    val chargeSource: String = "Battery",
    val healthLabel: String = "Good",
    val cycleCount: Int? = null,
    val isScreenOn: Boolean = true,
    val currentAvailable: Boolean = true
)

data class PowerRailReading(
    val rawName: String,
    val displayName: String,
    val subsystemGroup: String,
    val energyUws: Long,
    val powerMw: Double,
    val isEstimatedConsumer: Boolean = false,
    val hasLiveDelta: Boolean = false
)

data class SubsystemPowerSlice(
    val groupName: String,
    val powerMw: Double,
    val sharePct: Double,
    val railCount: Int
)

data class AppDrainEntry(
    val uid: Int,
    val packageName: String,
    val appLabel: String,
    val totalMah: Double,
    val sharePct: Double, // % of listed UID app drain
    val cpuMah: Double = 0.0,
    val radioMah: Double = 0.0,
    val wifiMah: Double = 0.0,
    val screenMah: Double = 0.0,
    val wakelockMah: Double = 0.0,
    val isSelf: Boolean = false,
    val deviceSharePct: Double? = null // % of computed device drain when > 0
)

data class GlobalPowerBreakdown(
    val capacityMah: Double = 4970.0,
    val computedDrainMah: Double = 0.0,
    val actualDrainMah: Double = 0.0,
    val components: Map<String, Double> = emptyMap(),
    val screenOnComponents: Map<String, Double> = emptyMap(),
    val screenOffComponents: Map<String, Double> = emptyMap(),
    val hasPowerSection: Boolean = false,
    val isTruncated: Boolean = false,
    val actualDrainMinMah: Double? = null,
    val actualDrainMaxMah: Double? = null
) {
    fun formatActualDrain(): String {
        val lo = actualDrainMinMah
        val hi = actualDrainMaxMah
        return if (lo != null && hi != null && kotlin.math.abs(hi - lo) >= 0.05) {
            String.format(java.util.Locale.US, "%.1f–%.1f mAh", lo, hi)
        } else {
            String.format(java.util.Locale.US, "%.1f mAh", actualDrainMah)
        }
    }
}

data class ThermalSensorReading(
    val rawName: String,
    val displayName: String,
    val category: String,
    val tempC: Double,
    val status: Int,
    val throttleStartC: Double? = null
)

data class CoolingDeviceReading(
    val rawName: String,
    val displayName: String,
    val type: Int,
    val value: Long
)

data class ProcessUsageEntry(
    val pid: Int,
    val name: String,
    val cpuPct: Double = 0.0,
    val memoryMb: Double = 0.0
)

data class MemorySnapshot(
    val totalMb: Long = 0L,
    val usedMb: Long = 0L,
    val availableMb: Long = 0L,
    val swapTotalMb: Long = 0L,
    val swapUsedMb: Long = 0L,
    val pressurePct: Double = 0.0,
    val lowMemory: Boolean = false
)

data class StorageSnapshot(
    val totalGb: Double = 0.0,
    val usedGb: Double = 0.0,
    val freeGb: Double = 0.0,
    val usedPct: Double = 0.0
)

data class NetworkSnapshot(
    val transport: String = "Offline",
    val rxBytesPerSec: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val totalRxMbSinceBoot: Double = 0.0,
    val totalTxMbSinceBoot: Double = 0.0,
    val linkSpeedMbps: Int? = null,
    val signalDbm: Int? = null,
    val localIp: String? = null
)

data class BluetoothDeviceBattery(
    val name: String,
    val address: String,
    val batteryPct: Int?,
    val connected: Boolean
)

data class SelfMonitorSnapshot(
    val selfBatteryMah: Double? = null,
    val selfAppDrainSharePct: Double? = null,
    val selfDeviceDrainSharePct: Double? = null,
    val processCpuMs: Long = 0L,
    val uidCpuMs: Long? = null,
    val uidWakelockMs: Long? = null,
    val totalSamplesLogged: Long = 0L,
    val avgSampleDurationMs: Double = 0.0,
    val lastAcquireMs: Long = 0L,
    val lastPersistMs: Long = 0L,
    val lastDiagMs: Long = 0L,
    val shizukuCommandsRun: Long = 0L,
    val shizukuBinds: Long = 0L,
    val shizukuUnbinds: Long = 0L,
    val shizukuFailures: Long = 0L,
    val dbSizeKb: Long = 0L,
    val activeWidgetCount: Int = 0
)

data class AggregatedStats(
    val window: TimeWindow,
    val sampleCount: Int,
    val avgPowerMw: Double,
    val peakPowerMw: Double,
    val minPowerMw: Double,
    val totalEnergyMwh: Double,
    val totalDrainMah: Double,
    val screenOnAvgPowerMw: Double,
    val screenOffAvgPowerMw: Double,
    val screenOnMinutes: Double,
    val screenOffMinutes: Double,
    val screenOnDrainPctPerHr: Double,
    val screenOffDrainPctPerHr: Double,
    val avgTempC: Double,
    val peakTempC: Double,
    val avgCpuPct: Double,
    val avgRamPct: Double,
    val powerSeriesMw: List<Float>,
    val batterySeriesPct: List<Float>,
    val tempSeriesC: List<Float>,
    val cpuSeriesPct: List<Float>,
    val ramSeriesPct: List<Float>,
    val netSeriesKbps: List<Float>,
    val selfOverheadSeriesMs: List<Float>,
    val peakCpuPct: Double = 0.0,
    val peakRamPct: Double = 0.0,
    val coveredMinutes: Double = 0.0,
    val transitionMinutes: Double = 0.0,
    val gapMinutes: Double = 0.0,
    val overallDrainPctPerHr: Double = 0.0,
    val isFallbackSinceCharge: Boolean = false,
    val hasDischargePower: Boolean = false,
    val isChargingOnly: Boolean = false,
    val avgChargePowerMw: Double = 0.0,
    val peakChargePowerMw: Double = 0.0,
    val isPowerEstimated: Boolean = false,
    val isScreenOnRateEstimated: Boolean = false,
    val isScreenOffRateEstimated: Boolean = false,
    val missingPowerMinutes: Double = 0.0,
    val hasCpuHistory: Boolean = false,
    val validCpuSampleCount: Int = 0
)

data class LiveTelemetrySnapshot(
    val timestampMs: Long = System.currentTimeMillis(),
    val deviceModel: String = android.os.Build.MODEL ?: "Pixel",
    val androidRelease: String = android.os.Build.VERSION.RELEASE ?: "",
    val sdkInt: Int = android.os.Build.VERSION.SDK_INT,
    val shizukuStatus: ShizukuStatus = ShizukuStatus.DISABLED,
    val battery: BatterySnapshot = BatterySnapshot(),
    val rails: List<PowerRailReading> = emptyList(),
    val subsystemSlices: List<SubsystemPowerSlice> = emptyList(),
    val globalBreakdown: GlobalPowerBreakdown = GlobalPowerBreakdown(),
    val topAppDrain: List<AppDrainEntry> = emptyList(),
    val cpuLoadPct: Double = 0.0,
    val cpuHeadroomPct: Double? = null,
    val gpuHeadroomPct: Double? = null,
    val topCpuProcesses: List<ProcessUsageEntry> = emptyList(),
    val topMemoryProcesses: List<ProcessUsageEntry> = emptyList(),
    val memory: MemorySnapshot = MemorySnapshot(),
    val storage: StorageSnapshot = StorageSnapshot(),
    val network: NetworkSnapshot = NetworkSnapshot(),
    val thermalStatus: Int = 0,
    val thermalHeadroom: Float? = null,
    val thermalSensors: List<ThermalSensorReading> = emptyList(),
    val coolingDevices: List<CoolingDeviceReading> = emptyList(),
    val bluetoothDevices: List<BluetoothDeviceBattery> = emptyList(),
    val selfMonitor: SelfMonitorSnapshot = SelfMonitorSnapshot(),
    val railsWarmingUp: Boolean = false,
    val railsIntervalSec: Double? = null,
    val measuredCpuLoadPct: Double? = null,
    val railsAreConsumerEstimates: Boolean = false,
    val monitoringEnabled: Boolean = true
)
