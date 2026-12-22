package com.pixelstats.app.data

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import com.pixelstats.app.data.collector.PublicTelemetryCollectors
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.db.PowerRailSampleEntity
import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.shizuku.ShizukuBridge
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.AppDrainEntry
import com.pixelstats.app.domain.BluetoothDeviceBattery
import com.pixelstats.app.domain.CoolingDeviceReading
import com.pixelstats.app.domain.GlobalPowerBreakdown
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.ProcessUsageEntry
import com.pixelstats.app.domain.SelfMonitorSnapshot
import com.pixelstats.app.domain.ThermalSensorReading
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.widget.PixelStatsCompactWidgetReceiver
import com.pixelstats.app.widget.PixelStatsLargeWidgetReceiver
import com.pixelstats.app.widget.PixelStatsMediumWidgetReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Central telemetry coordinator combining:
 * 1) Public Android 15/16/17 APIs (ODPM PowerMonitor, Battery, Headroom, RAM, Network, Self HealthStats)
 * 2) Shizuku uid-2000 deep telemetry (Per-app batterystats, full thermalservice HAL, CPU/RAM processes, BT battery)
 * 3) Compact 7-day Room time-series history & battery-friendly persistence throttling.
 */
class TelemetryRepository(
    private val context: Context,
    val db: PixelStatsDatabase,
    val prefs: PreferencesRepository,
    val shizuku: ShizukuBridge
) {
    private val dao = db.telemetryDao()
    private val publicCollectors = PublicTelemetryCollectors(context)

    private val _liveSnapshot = MutableStateFlow(LiveTelemetrySnapshot())
    val liveSnapshot: StateFlow<LiveTelemetrySnapshot> = _liveSnapshot.asStateFlow()

    // Cached Shizuku deep-dump state (refreshed less frequently to keep overhead tiny)
    private var lastDeepPollMs: Long = 0L
    private var lastPersistMs: Long = 0L
    private var lastPruneMs: Long = 0L

    private var cachedBreakdown = GlobalPowerBreakdown()
    private var cachedAppDrain: List<AppDrainEntry> = emptyList()
    private var cachedThermalSensors: List<ThermalSensorReading> = emptyList()
    private var cachedCooling: List<CoolingDeviceReading> = emptyList()
    private var cachedCpuPct: Double = 0.0
    private var cachedCpuProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedMemProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedBluetooth: List<BluetoothDeviceBattery> = emptyList()
    private var cachedThermalStatus: Int = 0

    private val uidLabelCache = mutableMapOf<Int, Pair<String, String>>()

    suspend fun collectSample(
        forceDeepShizuku: Boolean = false,
        persistToDb: Boolean = true,
        isBackground: Boolean = false
    ): LiveTelemetrySnapshot = withContext(Dispatchers.IO) {
        val startElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()

        val battery = publicCollectors.readBattery()
        val (rails, slices) = publicCollectors.readPowerMonitors()
        val (publicThermalStatus, thermalHeadroom) = publicCollectors.readThermalHeadroom()
        val (cpuHeadroom, gpuHeadroom) = publicCollectors.readHeadroomUtilization()
        val memory = publicCollectors.readMemory()
        val storage = publicCollectors.readStorage()
        val network = publicCollectors.readNetwork()

        val profile = prefs.pollingProfile.first()
        val shizukuWanted = prefs.shizukuEnabled.first()
        val skipDeepForScreenOff = isBackground && !battery.isScreenOn && profile.pauseDeepPollsScreenOff

        val deepIntervalMs = if (isBackground) 120_000L else 12_000L
        val shouldRunDeep = shizukuWanted &&
            !skipDeepForScreenOff &&
            (forceDeepShizuku || (startElapsed - lastDeepPollMs) >= deepIntervalMs)

        if (shouldRunDeep && shizuku.ensureConnected()) {
            lastDeepPollMs = startElapsed
            collectShizukuDeepTelemetry()
        } else {
            shizuku.refreshStatus()
        }

        val effectiveThermalStatus = maxOf(publicThermalStatus, cachedThermalStatus)
        val effectiveCpuLoad = when {
            cachedCpuPct > 0.0 -> cachedCpuPct
            cpuHeadroom != null -> (100.0 - cpuHeadroom).coerceIn(0.0, 100.0)
            else -> 0.0
        }

        val selfUid = Process.myUid()
        val selfAppEntry = cachedAppDrain.firstOrNull { it.isSelf || it.uid == selfUid }
        val (selfCpuMs, selfWakeMs) = publicCollectors.readSelfHealthStats()
        val durationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(1L)

        val shouldPersist = persistToDb && (isBackground || (nowWall - lastPersistMs) >= 45_000L)
        if (shouldPersist) {
            lastPersistMs = nowWall
            val skinTemp = cachedThermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }?.tempC
                ?: battery.tempC
            val socTemp = cachedThermalSensors.firstOrNull { it.rawName == "soc_therm" }?.tempC
                ?: cachedThermalSensors.firstOrNull { it.rawName == "BIG" }?.tempC
                ?: battery.tempC

            dao.insertSample(
                TelemetrySampleEntity(
                    timestampMs = nowWall,
                    batteryLevelPct = battery.levelPct,
                    voltageMv = battery.voltageMv,
                    currentUa = battery.currentUa,
                    powerMw = battery.powerMw,
                    batteryTempC = battery.tempC,
                    isCharging = battery.isCharging,
                    isScreenOn = battery.isScreenOn,
                    cpuLoadPct = effectiveCpuLoad,
                    ramUsedMb = memory.usedMb,
                    ramTotalMb = memory.totalMb,
                    rxBytesPerSec = network.rxBytesPerSec,
                    txBytesPerSec = network.txBytesPerSec,
                    skinTempC = skinTemp,
                    socTempC = socTemp,
                    thermalStatus = effectiveThermalStatus
                )
            )

            if (rails.isNotEmpty()) {
                val topRails = rails.filter { it.powerMw > 0.0 || it.energyUws > 0L }.take(24)
                dao.insertRailSamples(
                    topRails.map { r ->
                        PowerRailSampleEntity(
                            timestampMs = nowWall,
                            rawName = r.rawName,
                            subsystemGroup = r.subsystemGroup,
                            powerMw = r.powerMw,
                            energyUws = r.energyUws,
                            isScreenOn = battery.isScreenOn
                        )
                    }
                )
            }

            dao.insertSelfMetric(
                SelfMetricEntity(
                    timestampMs = nowWall,
                    sampleDurationMs = durationMs,
                    elapsedCpuMs = selfCpuMs,
                    shizukuCommandsTotal = shizuku.commandsRun,
                    selfBatteryMah = selfAppEntry?.totalMah
                )
            )

            // Prune data older than 7 days at most once every 6 hours
            if (nowWall - lastPruneMs > 6 * 60 * 60_000L) {
                lastPruneMs = nowWall
                val cutoff = nowWall - 7L * 24 * 60 * 60_000L
                dao.pruneSamplesBefore(cutoff)
                dao.pruneRailSamplesBefore(cutoff)
                dao.pruneSelfMetricsBefore(cutoff)
            }
        }

        val totalSamples = dao.getTotalSampleCount()
        val avgDuration = dao.getAvgSampleDurationMs() ?: durationMs.toDouble()
        val dbFile = context.getDatabasePath(PixelStatsDatabase.DB_NAME)
        val dbSizeKb = if (dbFile.exists()) dbFile.length() / 1024L else 0L

        val selfSnapshot = SelfMonitorSnapshot(
            selfBatteryMah = selfAppEntry?.totalMah,
            selfBatterySharePct = selfAppEntry?.sharePct,
            elapsedCpuMs = Process.getElapsedCpuTime(),
            healthSnapshotCpuMs = selfCpuMs,
            healthSnapshotWakelockMs = selfWakeMs,
            totalSamplesLogged = totalSamples,
            avgSampleDurationMs = avgDuration,
            shizukuCommandsRun = shizuku.commandsRun,
            dbSizeKb = dbSizeKb,
            activeWidgetCount = countActiveWidgets()
        )

        val enrichedBattery = battery.copy(
            designCapacityMah = cachedBreakdown.capacityMah.takeIf { it > 1000.0 } ?: 4970.0
        )

        val snapshot = LiveTelemetrySnapshot(
            timestampMs = nowWall,
            shizukuStatus = shizuku.status.value,
            battery = enrichedBattery,
            rails = rails,
            subsystemSlices = slices,
            globalBreakdown = cachedBreakdown,
            topAppDrain = cachedAppDrain,
            cpuLoadPct = effectiveCpuLoad,
            cpuHeadroomPct = cpuHeadroom,
            gpuHeadroomPct = gpuHeadroom,
            topCpuProcesses = cachedCpuProcs,
            topMemoryProcesses = cachedMemProcs,
            memory = memory,
            storage = storage,
            network = network,
            thermalStatus = effectiveThermalStatus,
            thermalHeadroom = thermalHeadroom,
            thermalSensors = cachedThermalSensors,
            coolingDevices = cachedCooling,
            bluetoothDevices = cachedBluetooth,
            selfMonitor = selfSnapshot
        )
        _liveSnapshot.value = snapshot
        snapshot
    }

    private suspend fun collectShizukuDeepTelemetry() {
        // 1. Pixel Thermal HAL + Cooling devices
        shizuku.exec("dumpsys thermalservice", 96 * 1024)?.let { raw ->
            val parsed = DumpsysParsers.parseThermalService(raw)
            cachedThermalStatus = parsed.thermalStatus
            cachedThermalSensors = parsed.sensors
            cachedCooling = parsed.coolingDevices
        }

        // 2. Per-app and global estimated battery breakdown
        shizuku.exec("dumpsys batterystats --charged", 384 * 1024)?.let { raw ->
            val selfUid = Process.myUid()
            val parsed = DumpsysParsers.parseBatteryStats(
                raw = raw,
                selfUid = selfUid,
                uidResolver = { uid -> resolveUidLabel(uid) }
            )
            cachedBreakdown = parsed.breakdown
            cachedAppDrain = parsed.appEntries
        }

        // 3. Live CPU usage & top CPU processes
        shizuku.exec("dumpsys cpuinfo", 64 * 1024)?.let { raw ->
            val parsed = DumpsysParsers.parseCpuInfo(raw)
            cachedCpuPct = parsed.totalCpuPct
            cachedCpuProcs = parsed.topProcesses
        }

        // 4. Top memory-consuming processes
        shizuku.exec("dumpsys meminfo", 128 * 1024)?.let { raw ->
            cachedMemProcs = DumpsysParsers.parseMemInfoProcesses(raw)
        }

        // 5. Connected Bluetooth device batteries
        shizuku.exec("dumpsys bluetooth_manager", 96 * 1024)?.let { raw ->
            cachedBluetooth = DumpsysParsers.parseBluetoothBattery(raw)
        }
    }

    suspend fun getAggregatedStats(window: TimeWindow, maxPoints: Int = 36): AggregatedStats =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val sinceMs = when (window) {
                TimeWindow.SINCE_CHARGE -> {
                    dao.getLastChargingTimestamp() ?: (now - 24 * 60 * 60_000L)
                }
                else -> now - (window.durationMs ?: 60 * 60_000L)
            }
            val samples = dao.getSamplesSince(sinceMs)
            val selfMetrics = dao.getSelfMetricsSince(sinceMs)
            val capacity = _liveSnapshot.value.battery.designCapacityMah
            AggregationEngine.compute(
                window = window,
                samples = samples,
                selfMetrics = selfMetrics,
                designCapacityMah = capacity,
                maxChartPoints = maxPoints
            )
        }

    fun getAllActiveWidgetIds(): List<Pair<Int, String>> {
        val mgr = AppWidgetManager.getInstance(context)
        val result = mutableListOf<Pair<Int, String>>()
        mgr.getAppWidgetIds(ComponentName(context, PixelStatsCompactWidgetReceiver::class.java))
            .forEach { result += it to "compact" }
        mgr.getAppWidgetIds(ComponentName(context, PixelStatsMediumWidgetReceiver::class.java))
            .forEach { result += it to "medium" }
        mgr.getAppWidgetIds(ComponentName(context, PixelStatsLargeWidgetReceiver::class.java))
            .forEach { result += it to "large" }
        return result
    }

    private fun countActiveWidgets(): Int = getAllActiveWidgetIds().size

    private fun resolveUidLabel(uid: Int): Pair<String, String> {
        uidLabelCache[uid]?.let { return it }
        val resolved = when (uid) {
            0 -> "android.root" to "Android OS (Root)"
            1000 -> "android.system" to "Android System"
            1001 -> "com.android.phone" to "Phone / Radio"
            1002 -> "com.android.bluetooth" to "Bluetooth"
            1010 -> "android.wifi" to "Wi-Fi Subsystem"
            2000 -> "com.android.shell" to "ADB Shell / Shizuku"
            else -> {
                val pm = context.packageManager
                val pkgs = pm.getPackagesForUid(uid)
                val firstPkg = pkgs?.firstOrNull()
                if (firstPkg != null) {
                    val label = try {
                        val appInfo = pm.getApplicationInfo(firstPkg, PackageManager.ApplicationInfoFlags.of(0))
                        pm.getApplicationLabel(appInfo).toString()
                    } catch (_: Throwable) {
                        firstPkg.substringAfterLast('.')
                    }
                    firstPkg to label
                } else {
                    "uid.$uid" to "UID $uid"
                }
            }
        }
        uidLabelCache[uid] = resolved
        return resolved
    }
}
