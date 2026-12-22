package com.pixelstats.app.data

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import com.pixelstats.app.data.collector.PublicTelemetryCollectors
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.shizuku.DiagnosticCommand
import com.pixelstats.app.data.shizuku.ShizukuBridge
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.AppDrainEntry
import com.pixelstats.app.domain.BluetoothDeviceBattery
import com.pixelstats.app.domain.CoolingDeviceReading
import com.pixelstats.app.domain.GlobalPowerBreakdown
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.ProcessUsageEntry
import com.pixelstats.app.domain.SelfMonitorSnapshot
import com.pixelstats.app.domain.ThermalSensorReading
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.widget.PixelStatsCompactWidgetReceiver
import com.pixelstats.app.widget.PixelStatsLargeWidgetReceiver
import com.pixelstats.app.widget.PixelStatsMediumWidgetReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe central telemetry coordinator combining:
 * 1) Public Android 15/16/17 APIs (ODPM PowerMonitor, Battery, Headroom, RAM, Network, Self HealthStats)
 * 2) Tiered Shizuku uid-2000 fixed-argv diagnostics (lightweight ps instead of dumpsys meminfo)
 * 3) Compact 7-day Room time-series history, transactional writes, and stale-guarded widget reads.
 */
class TelemetryRepository(
    private val context: Context,
    val db: PixelStatsDatabase,
    val prefs: PreferencesRepository,
    val shizuku: ShizukuBridge
) {
    private val dao = db.telemetryDao()
    private val publicCollectors = PublicTelemetryCollectors(context)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val collectMutex = Mutex()

    private val _liveSnapshot = MutableStateFlow(LiveTelemetrySnapshot())
    val liveSnapshot: StateFlow<LiveTelemetrySnapshot> = _liveSnapshot.asStateFlow()

    // Observed preferences cached in memory to avoid DataStore disk reads every 2.5s
    @Volatile
    private var currentPollingProfile: PollingProfile = PollingProfile.BALANCED
    @Volatile
    private var isShizukuEnabled: Boolean = true

    // Timestamps and cached metadata (guarded by collectMutex where written)
    @Volatile
    private var lastSampleWallMs: Long = 0L
    private var lastFastShizukuMs: Long = 0L
    private var lastHeavyShizukuMs: Long = 0L
    private var lastPersistMs: Long = 0L
    private var lastPruneMs: Long = 0L

    private var cachedTotalSamples: Long = -1L
    private var cachedAvgDurationMs: Double = 0.0
    private var cachedDbSizeKb: Long = 0L

    @Volatile
    private var cachedActiveWidgets: List<Pair<Int, String>> = emptyList()
    @Volatile
    private var lastWidgetsCheckMs: Long = 0L

    private val aggregatedCache = ConcurrentHashMap<Pair<TimeWindow, Int>, Pair<Long, AggregatedStats>>()

    private var cachedBreakdown = GlobalPowerBreakdown()
    private var cachedAppDrain: List<AppDrainEntry> = emptyList()
    private var cachedThermalSensors: List<ThermalSensorReading> = emptyList()
    private var cachedCooling: List<CoolingDeviceReading> = emptyList()
    private var cachedCpuPct: Double = 0.0
    private var cachedCpuProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedMemProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedBluetooth: List<BluetoothDeviceBattery> = emptyList()
    private var cachedThermalStatus: Int = 0

    private val uidLabelCache = ConcurrentHashMap<Int, Pair<String, String>>()

    init {
        repoScope.launch {
            prefs.pollingProfile.collect { currentPollingProfile = it }
        }
        repoScope.launch {
            prefs.shizukuEnabled.collect { isShizukuEnabled = it }
        }
    }

    /**
     * Returns the latest cached snapshot immediately if it is younger than maxAgeMs,
     * preventing multiple widgets refreshing simultaneously from triggering redundant polls.
     */
    suspend fun collectSampleIfStale(
        maxAgeMs: Long = 20_000L,
        isBackground: Boolean = true
    ): LiveTelemetrySnapshot {
        val age = System.currentTimeMillis() - lastSampleWallMs
        if (lastSampleWallMs > 0L && age in 0..maxAgeMs) {
            return _liveSnapshot.value
        }
        return collectSample(
            forceDeepShizuku = false,
            persistToDb = false,
            isBackground = isBackground
        )
    }

    suspend fun collectSample(
        forceDeepShizuku: Boolean = false,
        persistToDb: Boolean = true,
        isBackground: Boolean = false
    ): LiveTelemetrySnapshot = withContext(Dispatchers.IO) {
        collectMutex.withLock {
            val startElapsed = SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()

            val battery = publicCollectors.readBattery()
            val (rails, slices) = publicCollectors.readPowerMonitors(forceRefresh = forceDeepShizuku)
            val (publicThermalStatus, thermalHeadroom) = publicCollectors.readThermalHeadroom()
            val (cpuHeadroom, gpuHeadroom) = publicCollectors.readHeadroomUtilization()
            val memory = publicCollectors.readMemory()
            val storage = publicCollectors.readStorage()
            val network = publicCollectors.readNetwork()

            val profile = currentPollingProfile
            val shizukuWanted = isShizukuEnabled
            val skipDeepForScreenOff =
                isBackground && !battery.isScreenOn && profile.pauseDeepPollsScreenOff

            val fastIntervalMs = if (isBackground) 120_000L else FOREGROUND_FAST_SHIZUKU_MS
            val heavyIntervalMs = if (isBackground) BACKGROUND_HEAVY_SHIZUKU_MS else FOREGROUND_HEAVY_SHIZUKU_MS
            val activeWidgets = getAllActiveWidgetIds(forceRefresh = false)

            val needFast = forceDeepShizuku || lastFastShizukuMs == 0L ||
                (startElapsed - lastFastShizukuMs) >= fastIntervalMs
            val needHeavy = forceDeepShizuku || lastHeavyShizukuMs == 0L ||
                (startElapsed - lastHeavyShizukuMs) >= heavyIntervalMs
            val allowHeavyInBg = !isBackground || activeWidgets.isNotEmpty()

            val shouldRunShizuku = shizukuWanted &&
                !skipDeepForScreenOff &&
                (needFast || (needHeavy && allowHeavyInBg))

            if (shouldRunShizuku && shizuku.ensureConnected()) {
                collectShizukuDeepTelemetry(
                    startElapsed = startElapsed,
                    runFast = needFast,
                    runHeavy = needHeavy && allowHeavyInBg,
                    isBackground = isBackground,
                    cpuHeadroomAvailable = (cpuHeadroom != null)
                )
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

            val shouldPersist = persistToDb && (isBackground || (nowWall - lastPersistMs) >= PERSIST_INTERVAL_MS)
            if (shouldPersist) {
                lastPersistMs = nowWall
                val skinTemp = cachedThermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }?.tempC
                    ?: battery.tempC
                val socTemp = cachedThermalSensors.firstOrNull { it.rawName == "soc_therm" }?.tempC
                    ?: cachedThermalSensors.firstOrNull { it.rawName == "BIG" }?.tempC
                    ?: battery.tempC

                val pruneCutoff = if (nowWall - lastPruneMs > PRUNE_INTERVAL_MS) {
                    lastPruneMs = nowWall
                    nowWall - RETENTION_MS
                } else {
                    null
                }

                dao.recordSampleBundle(
                    sample = TelemetrySampleEntity(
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
                    ),
                    selfMetric = SelfMetricEntity(
                        timestampMs = nowWall,
                        sampleDurationMs = durationMs,
                        elapsedCpuMs = selfCpuMs,
                        shizukuCommandsTotal = shizuku.commandsRun,
                        selfBatteryMah = selfAppEntry?.totalMah
                    ),
                    pruneCutoffMs = pruneCutoff
                )
                aggregatedCache.clear()
            }

            if (shouldPersist || cachedTotalSamples < 0L) {
                cachedTotalSamples = dao.getTotalSampleCount()
                cachedAvgDurationMs = dao.getAvgSampleDurationMs() ?: durationMs.toDouble()
                val dbFile = context.getDatabasePath(PixelStatsDatabase.DB_NAME)
                cachedDbSizeKb = if (dbFile.exists()) dbFile.length() / 1024L else 0L
            }

            val selfSnapshot = SelfMonitorSnapshot(
                selfBatteryMah = selfAppEntry?.totalMah,
                selfBatterySharePct = selfAppEntry?.sharePct,
                elapsedCpuMs = Process.getElapsedCpuTime(),
                healthSnapshotCpuMs = selfCpuMs,
                healthSnapshotWakelockMs = selfWakeMs,
                totalSamplesLogged = cachedTotalSamples.coerceAtLeast(0L),
                avgSampleDurationMs = cachedAvgDurationMs,
                shizukuCommandsRun = shizuku.commandsRun,
                dbSizeKb = cachedDbSizeKb,
                activeWidgetCount = activeWidgets.size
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
            lastSampleWallMs = nowWall
            _liveSnapshot.value = snapshot
            snapshot
        }
    }

    private suspend fun collectShizukuDeepTelemetry(
        startElapsed: Long,
        runFast: Boolean,
        runHeavy: Boolean,
        isBackground: Boolean,
        cpuHeadroomAvailable: Boolean
    ) {
        if (runFast) {
            lastFastShizukuMs = startElapsed
            // 1. Pixel Thermal HAL + Cooling devices
            shizuku.exec(DiagnosticCommand.THERMAL_SERVICE, 96 * 1024)?.let { raw ->
                val parsed = DumpsysParsers.parseThermalService(raw)
                cachedThermalStatus = parsed.thermalStatus
                cachedThermalSensors = parsed.sensors
                cachedCooling = parsed.coolingDevices
            }

            // 2. Live CPU usage & top CPU processes (skip in background if public CPU headroom works)
            if (!isBackground || !cpuHeadroomAvailable) {
                shizuku.exec(DiagnosticCommand.CPUINFO, 64 * 1024)?.let { raw ->
                    val parsed = DumpsysParsers.parseCpuInfo(raw)
                    cachedCpuPct = parsed.totalCpuPct
                    cachedCpuProcs = parsed.topProcesses
                }
            }

            // 3. Lightweight Toybox ps RSS listing (replaces heavy dumpsys meminfo); foreground only
            if (!isBackground) {
                shizuku.exec(DiagnosticCommand.PS_MEMORY, 128 * 1024)?.let { raw ->
                    cachedMemProcs = DumpsysParsers.parsePsMemoryProcesses(raw)
                }
            }
        }

        if (runHeavy) {
            lastHeavyShizukuMs = startElapsed
            // 4. Per-app and global estimated battery breakdown
            shizuku.exec(DiagnosticCommand.BATTERYSTATS_CHARGED, 384 * 1024)?.let { raw ->
                val selfUid = Process.myUid()
                val parsed = DumpsysParsers.parseBatteryStats(
                    raw = raw,
                    selfUid = selfUid,
                    uidResolver = { uid -> resolveUidLabel(uid) }
                )
                cachedBreakdown = parsed.breakdown
                cachedAppDrain = parsed.appEntries
            }

            // 5. Connected Bluetooth device batteries
            shizuku.exec(DiagnosticCommand.BLUETOOTH_MANAGER, 96 * 1024)?.let { raw ->
                cachedBluetooth = DumpsysParsers.parseBluetoothBattery(raw)
            }
        }
    }

    suspend fun getAggregatedStats(window: TimeWindow, maxPoints: Int = 36): AggregatedStats =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val cacheKey = window to maxPoints
            aggregatedCache[cacheKey]?.let { (cachedAt, stats) ->
                if ((now - cachedAt) in 0..AGGREGATION_CACHE_MS) {
                    return@withContext stats
                }
            }

            val sinceMs = when (window) {
                TimeWindow.SINCE_CHARGE -> {
                    dao.getLastChargingTimestamp() ?: (now - 24 * 60 * 60_000L)
                }
                else -> now - (window.durationMs ?: 60 * 60_000L)
            }
            val samples = dao.getSamplesSince(sinceMs)
            val selfMetrics = dao.getSelfMetricsSince(sinceMs)
            val capacity = _liveSnapshot.value.battery.designCapacityMah
            val computed = AggregationEngine.compute(
                window = window,
                samples = samples,
                selfMetrics = selfMetrics,
                designCapacityMah = capacity,
                maxChartPoints = maxPoints
            )
            aggregatedCache[cacheKey] = now to computed
            computed
        }

    fun getAllActiveWidgetIds(forceRefresh: Boolean = false): List<Pair<Int, String>> {
        val nowMs = SystemClock.elapsedRealtime()
        if (!forceRefresh && lastWidgetsCheckMs > 0L && (nowMs - lastWidgetsCheckMs) < WIDGETS_CACHE_MS) {
            return cachedActiveWidgets
        }
        val mgr = AppWidgetManager.getInstance(context)
        val result = mutableListOf<Pair<Int, String>>()
        mgr.getAppWidgetIds(ComponentName(context, PixelStatsCompactWidgetReceiver::class.java))
            .forEach { result += it to "compact" }
        mgr.getAppWidgetIds(ComponentName(context, PixelStatsMediumWidgetReceiver::class.java))
            .forEach { result += it to "medium" }
        mgr.getAppWidgetIds(ComponentName(context, PixelStatsLargeWidgetReceiver::class.java))
            .forEach { result += it to "large" }
        cachedActiveWidgets = result
        lastWidgetsCheckMs = nowMs
        return result
    }

    private fun resolveUidLabel(uid: Int): Pair<String, String> {
        uidLabelCache[uid]?.let { return it }
        if (uidLabelCache.size > 512) {
            uidLabelCache.clear()
        }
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

    companion object {
        private const val FOREGROUND_FAST_SHIZUKU_MS = 10_000L
        private const val FOREGROUND_HEAVY_SHIZUKU_MS = 60_000L
        private const val BACKGROUND_HEAVY_SHIZUKU_MS = 15 * 60_000L
        private const val PERSIST_INTERVAL_MS = 45_000L
        private const val PRUNE_INTERVAL_MS = 6 * 60 * 60_000L
        private const val RETENTION_MS = 7L * 24 * 60 * 60_000L
        private const val AGGREGATION_CACHE_MS = 15_000L
        private const val WIDGETS_CACHE_MS = 15_000L
    }
}
