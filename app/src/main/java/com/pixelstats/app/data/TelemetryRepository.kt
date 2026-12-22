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
import com.pixelstats.app.domain.ShizukuStatus
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.ThermalSensorReading
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.widget.PixelStatsCompactWidgetReceiver
import com.pixelstats.app.widget.PixelStatsLargeWidgetReceiver
import com.pixelstats.app.widget.PixelStatsMediumWidgetReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Computes the minimal set of privileged Shizuku commands required right now
 * based on active UI tab (foreground), placed widget modules (background),
 * polling profile cadence, and screen state.
 */
internal object DiagnosticDemandPlanner {
    private const val BG_FAST_INTERVAL_MS = 120_000L
    private const val BG_HEAVY_INTERVAL_MS = 15 * 60_000L

    fun planCommands(
        isBackground: Boolean,
        activeTab: Int,
        placedWidgetModules: Set<TelemetryModule>,
        profile: PollingProfile,
        isScreenOn: Boolean,
        forceDeep: Boolean,
        nowElapsedMs: Long,
        lastRunElapsedMs: Map<DiagnosticCommand, Long>
    ): Set<DiagnosticCommand> {
        fun isDue(cmd: DiagnosticCommand, intervalMs: Long): Boolean {
            if (forceDeep) return true
            val last = lastRunElapsedMs[cmd] ?: return true
            return (nowElapsedMs - last) >= intervalMs
        }

        val out = linkedSetOf<DiagnosticCommand>()
        if (isBackground) {
            if ((!isScreenOn && profile.pauseDeepPollsScreenOff) || placedWidgetModules.isEmpty()) {
                return emptySet()
            }
            if (TelemetryModule.THERMALS in placedWidgetModules && isDue(DiagnosticCommand.THERMAL_SERVICE, BG_FAST_INTERVAL_MS)) {
                out += DiagnosticCommand.THERMAL_SERVICE
            }
            if (TelemetryModule.CPU in placedWidgetModules && isDue(DiagnosticCommand.CPUINFO, BG_FAST_INTERVAL_MS)) {
                out += DiagnosticCommand.CPUINFO
            }
            if ((TelemetryModule.APP_DRAIN in placedWidgetModules || TelemetryModule.SELF_MONITOR in placedWidgetModules) &&
                isDue(DiagnosticCommand.BATTERYSTATS_CHARGED, BG_HEAVY_INTERVAL_MS)
            ) {
                out += DiagnosticCommand.BATTERYSTATS_CHARGED
            }
            if (TelemetryModule.BLUETOOTH in placedWidgetModules && isDue(DiagnosticCommand.BLUETOOTH_MANAGER, BG_HEAVY_INTERVAL_MS)) {
                out += DiagnosticCommand.BLUETOOTH_MANAGER
            }
            return out
        }

        val fastMs = profile.foregroundFastDiagMs
        val heavyMs = profile.foregroundHeavyDiagMs
        when (activeTab) {
            0 -> { // Overview
                if (isDue(DiagnosticCommand.THERMAL_SERVICE, fastMs)) out += DiagnosticCommand.THERMAL_SERVICE
                if (isDue(DiagnosticCommand.CPUINFO, fastMs)) out += DiagnosticCommand.CPUINFO
                if (isDue(DiagnosticCommand.BATTERYSTATS_CHARGED, heavyMs)) out += DiagnosticCommand.BATTERYSTATS_CHARGED
                if (isDue(DiagnosticCommand.BLUETOOTH_MANAGER, heavyMs)) out += DiagnosticCommand.BLUETOOTH_MANAGER
            }
            1 -> { // Power & Rails
                if (isDue(DiagnosticCommand.BATTERYSTATS_CHARGED, heavyMs)) out += DiagnosticCommand.BATTERYSTATS_CHARGED
            }
            2 -> { // System & Thermals
                if (isDue(DiagnosticCommand.THERMAL_SERVICE, fastMs)) out += DiagnosticCommand.THERMAL_SERVICE
                if (isDue(DiagnosticCommand.CPUINFO, fastMs)) out += DiagnosticCommand.CPUINFO
                if (isDue(DiagnosticCommand.PS_MEMORY, fastMs)) out += DiagnosticCommand.PS_MEMORY
                if (isDue(DiagnosticCommand.BLUETOOTH_MANAGER, heavyMs)) out += DiagnosticCommand.BLUETOOTH_MANAGER
            }
            else -> { // Self-Monitor & Widgets
                if (isDue(DiagnosticCommand.BATTERYSTATS_CHARGED, heavyMs)) out += DiagnosticCommand.BATTERYSTATS_CHARGED
            }
        }
        return out
    }
}

/**
 * Thread-safe central telemetry coordinator combining:
 * 1) Public Android 15/16/17 APIs (ODPM PowerMonitor, signed Battery, Headroom, RAM, Network, throttled Self HealthStats)
 * 2) Authoritative, decoupled, demand-driven Shizuku uid-2000 fixed-argv diagnostics
 * 3) Compact 7-day Room time-series history, transactional writes, and under-lock monotonic freshness guards.
 */
class TelemetryRepository(
    private val context: Context,
    val db: PixelStatsDatabase,
    val prefs: PreferencesRepository,
    val shizuku: ShizukuBridge
) {
    private data class CachedAgg(
        val cachedAtElapsedMs: Long,
        val dbVersion: Long,
        val stats: AggregatedStats
    )

    private val dao = db.telemetryDao()
    private val publicCollectors = PublicTelemetryCollectors(context)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val collectMutex = Mutex()
    private val shizukuDiagMutex = Mutex()
    private val aggFlightMutex = Mutex()
    private val stateLock = Any()

    private val _liveSnapshot = MutableStateFlow(LiveTelemetrySnapshot())
    val liveSnapshot: StateFlow<LiveTelemetrySnapshot> = _liveSnapshot.asStateFlow()

    // Observed preferences cached in memory; Shizuku defaults to false until DataStore emits
    private val prefsLoaded = CompletableDeferred<Unit>()
    @Volatile
    private var currentPollingProfile: PollingProfile = PollingProfile.BALANCED
    @Volatile
    private var isShizukuEnabled: Boolean = false
    private val activeTab = AtomicInteger(0)

    // Timestamps and cached metadata
    @Volatile
    private var lastSampleElapsedMs: Long = 0L
    private var lastPersistMs: Long = 0L
    private var lastPruneMs: Long = 0L
    private val dbWriteVersion = AtomicLong(0L)

    private var cachedTotalSamples: Long = -1L
    private var cachedAvgDurationMs: Double = 0.0
    private var cachedDbSizeKb: Long = 0L

    @Volatile
    private var cachedActiveWidgets: List<Pair<Int, String>> = emptyList()
    @Volatile
    private var cachedWidgetModules: Set<TelemetryModule> = emptySet()
    @Volatile
    private var lastWidgetsCheckMs: Long = 0L

    private val aggregatedCache = ConcurrentHashMap<Pair<TimeWindow, Int>, CachedAgg>()
    private val inFlightAggs = ConcurrentHashMap<Pair<TimeWindow, Int>, Deferred<AggregatedStats>>()

    // Shizuku-derived caches (guarded by stateLock; purged immediately when disabled or permission lost)
    private val lastCommandElapsedMs = ConcurrentHashMap<DiagnosticCommand, Long>()
    private var cachedBreakdown = GlobalPowerBreakdown()
    private var cachedAppDrain: List<AppDrainEntry> = emptyList()
    private var cachedThermalSensors: List<ThermalSensorReading> = emptyList()
    private var cachedCooling: List<CoolingDeviceReading> = emptyList()
    private var cachedCpuPct: Double? = null
    private var cachedCpuElapsedMs: Long = 0L
    private var cachedCpuProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedMemProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedBluetooth: List<BluetoothDeviceBattery> = emptyList()
    private var cachedThermalStatus: Int? = null
    private var cachedThermalElapsedMs: Long = 0L

    private val uidLabelCache = ConcurrentHashMap<Int, Pair<String, String>>()

    init {
        repoScope.launch {
            val profile = runCatching { prefs.pollingProfile.first() }.getOrDefault(PollingProfile.BALANCED)
            val enabled = runCatching { prefs.shizukuEnabled.first() }.getOrDefault(true)
            currentPollingProfile = profile
            applyShizukuEnabled(enabled)
            prefsLoaded.complete(Unit)

            launch {
                prefs.pollingProfile.collect { currentPollingProfile = it }
            }
            launch {
                prefs.shizukuEnabled.collect { applyShizukuEnabled(it) }
            }
        }
        repoScope.launch {
            shizuku.status.collect { st ->
                if (st == ShizukuStatus.PERMISSION_REQUIRED || st == ShizukuStatus.DISABLED) {
                    clearShizukuDerivedCaches()
                    emitSnapshotWithCurrentShizukuCaches(st)
                }
            }
        }
    }

    fun setActiveTab(tab: Int) {
        activeTab.set(tab.coerceIn(0, 3))
    }

    private fun applyShizukuEnabled(enabled: Boolean) {
        val changed = (isShizukuEnabled != enabled)
        isShizukuEnabled = enabled
        shizuku.setPolicyEnabled(enabled)
        if (!enabled) {
            clearShizukuDerivedCaches()
            emitSnapshotWithCurrentShizukuCaches(ShizukuStatus.DISABLED)
        } else if (changed) {
            emitSnapshotWithCurrentShizukuCaches(shizuku.status.value)
        }
    }

    private fun clearShizukuDerivedCaches() {
        synchronized(stateLock) {
            lastCommandElapsedMs.clear()
            cachedBreakdown = GlobalPowerBreakdown()
            cachedAppDrain = emptyList()
            cachedThermalSensors = emptyList()
            cachedCooling = emptyList()
            cachedCpuPct = null
            cachedCpuElapsedMs = 0L
            cachedCpuProcs = emptyList()
            cachedMemProcs = emptyList()
            cachedBluetooth = emptyList()
            cachedThermalStatus = null
            cachedThermalElapsedMs = 0L
        }
    }

    private fun emitSnapshotWithCurrentShizukuCaches(statusOverride: ShizukuStatus? = null) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val base = _liveSnapshot.value
        val updated = applyShizukuCachesToSnapshot(
            base = base,
            publicThermalStatus = base.thermalStatus.takeIf { statusOverride == ShizukuStatus.CONNECTED } ?: 0,
            nowElapsed = nowElapsed,
            statusOverride = statusOverride
        )
        _liveSnapshot.value = updated
    }

    private fun applyShizukuCachesToSnapshot(
        base: LiveTelemetrySnapshot,
        publicThermalStatus: Int,
        nowElapsed: Long,
        statusOverride: ShizukuStatus? = null
    ): LiveTelemetrySnapshot = synchronized(stateLock) {
        val freshThermal = cachedThermalStatus?.takeIf {
            cachedThermalElapsedMs > 0L && (nowElapsed - cachedThermalElapsedMs) <= STALE_SHIZUKU_CACHE_MS
        }
        val freshCpu = cachedCpuPct?.takeIf {
            cachedCpuElapsedMs > 0L && (nowElapsed - cachedCpuElapsedMs) <= STALE_SHIZUKU_CACHE_MS
        }
        val effectiveThermal = if (freshThermal != null) maxOf(publicThermalStatus, freshThermal) else publicThermalStatus
        val selfUid = Process.myUid()
        val selfAppEntry = cachedAppDrain.firstOrNull { it.isSelf || it.uid == selfUid }
        val designCap = cachedBreakdown.capacityMah.takeIf { it > 1000.0 } ?: base.battery.designCapacityMah

        base.copy(
            shizukuStatus = statusOverride ?: shizuku.status.value,
            battery = base.battery.copy(designCapacityMah = designCap),
            globalBreakdown = cachedBreakdown,
            topAppDrain = cachedAppDrain,
            cpuLoadPct = freshCpu ?: 0.0,
            measuredCpuLoadPct = freshCpu,
            topCpuProcesses = cachedCpuProcs,
            topMemoryProcesses = cachedMemProcs,
            thermalStatus = effectiveThermal,
            thermalSensors = cachedThermalSensors,
            coolingDevices = cachedCooling,
            bluetoothDevices = cachedBluetooth,
            selfMonitor = base.selfMonitor.copy(
                selfBatteryMah = selfAppEntry?.totalMah,
                selfBatterySharePct = selfAppEntry?.sharePct,
                shizukuCommandsRun = shizuku.commandsRun
            )
        )
    }

    /**
     * Returns the latest cached snapshot immediately if it is younger than maxAgeMs,
     * checking monotonic age strictly inside collectMutex so concurrent widget updates
     * share a single fresh sample.
     */
    suspend fun collectSampleIfStale(
        maxAgeMs: Long = 20_000L,
        isBackground: Boolean = true
    ): LiveTelemetrySnapshot = withContext(Dispatchers.IO) {
        withTimeoutOrNull(750L) { prefsLoaded.await() }
        collectMutex.withLock {
            val nowElapsed = SystemClock.elapsedRealtime()
            val age = nowElapsed - lastSampleElapsedMs
            if (lastSampleElapsedMs > 0L && age in 0..maxAgeMs) {
                return@withContext _liveSnapshot.value
            }
            collectSampleLocked(
                forceDeepShizuku = false,
                persistToDb = false,
                isBackground = isBackground,
                startElapsed = nowElapsed
            )
        }
    }

    suspend fun collectSample(
        forceDeepShizuku: Boolean = false,
        persistToDb: Boolean = true,
        isBackground: Boolean = false
    ): LiveTelemetrySnapshot = withContext(Dispatchers.IO) {
        withTimeoutOrNull(750L) { prefsLoaded.await() }
        val snap = collectMutex.withLock {
            collectSampleLocked(
                forceDeepShizuku = forceDeepShizuku,
                persistToDb = persistToDb,
                isBackground = isBackground,
                startElapsed = SystemClock.elapsedRealtime()
            )
        }
        snap
    }

    private suspend fun collectSampleLocked(
        forceDeepShizuku: Boolean,
        persistToDb: Boolean,
        isBackground: Boolean,
        startElapsed: Long
    ): LiveTelemetrySnapshot {
        val nowWall = System.currentTimeMillis()
        val battery = publicCollectors.readBattery()
        val railResult = publicCollectors.readPowerMonitors(forceRefresh = forceDeepShizuku)
        val (publicThermalStatus, thermalHeadroom) = publicCollectors.readThermalHeadroom()
        val (cpuHeadroom, gpuHeadroom) = publicCollectors.readHeadroomUtilization()
        val memory = publicCollectors.readMemory()
        val storage = publicCollectors.readStorage()
        val network = publicCollectors.readNetwork()

        val activeWidgets = getAllActiveWidgetIds(forceRefresh = false)
        val widgetModules = refreshWidgetModulesIfNeeded(activeWidgets)
        val (selfCpuMs, selfWakeMs) = publicCollectors.readSelfHealthStats(forceRefresh = forceDeepShizuku)

        val selfSnapshotBase = SelfMonitorSnapshot(
            elapsedCpuMs = Process.getElapsedCpuTime(),
            healthSnapshotCpuMs = selfCpuMs,
            healthSnapshotWakelockMs = selfWakeMs,
            totalSamplesLogged = cachedTotalSamples.coerceAtLeast(0L),
            avgSampleDurationMs = cachedAvgDurationMs,
            shizukuCommandsRun = shizuku.commandsRun,
            dbSizeKb = cachedDbSizeKb,
            activeWidgetCount = activeWidgets.size
        )

        val baseSnapshot = LiveTelemetrySnapshot(
            timestampMs = nowWall,
            shizukuStatus = shizuku.status.value,
            battery = battery,
            rails = railResult.rails,
            subsystemSlices = railResult.slices,
            cpuHeadroomPct = cpuHeadroom,
            gpuHeadroomPct = gpuHeadroom,
            memory = memory,
            storage = storage,
            network = network,
            thermalStatus = publicThermalStatus,
            thermalHeadroom = thermalHeadroom,
            selfMonitor = selfSnapshotBase,
            railsWarmingUp = railResult.isWarmingUp,
            railsIntervalSec = railResult.intervalSec
        )

        // Dispatch Shizuku deep diagnostics separately so public readings never stall on IPC
        if (isShizukuEnabled) {
            val planned = DiagnosticDemandPlanner.planCommands(
                isBackground = isBackground,
                activeTab = activeTab.get(),
                placedWidgetModules = widgetModules,
                profile = currentPollingProfile,
                isScreenOn = battery.isScreenOn,
                forceDeep = forceDeepShizuku,
                nowElapsedMs = startElapsed,
                lastRunElapsedMs = lastCommandElapsedMs
            )
            if (planned.isNotEmpty()) {
                val batchGen = shizuku.currentGeneration
                if (forceDeepShizuku || isBackground) {
                    withTimeoutOrNull(DIAG_BATCH_TIMEOUT_MS) {
                        shizukuDiagMutex.withLock {
                            runShizukuCommands(planned, batchGen, startElapsed)
                        }
                    }
                } else if (shizukuDiagMutex.tryLock()) {
                    repoScope.launch {
                        try {
                            runShizukuCommands(planned, batchGen, SystemClock.elapsedRealtime())
                        } finally {
                            shizukuDiagMutex.unlock()
                        }
                    }
                }
            } else {
                shizuku.refreshStatus()
            }
        } else {
            shizuku.setPolicyEnabled(false)
        }

        val finalSnapshot = applyShizukuCachesToSnapshot(
            base = baseSnapshot,
            publicThermalStatus = publicThermalStatus,
            nowElapsed = SystemClock.elapsedRealtime()
        )

        // Publish sample immediately before optional Room write; time the full pass including DB write
        val shouldPersist = persistToDb && (isBackground || (nowWall - lastPersistMs) >= PERSIST_INTERVAL_MS)
        if (shouldPersist) {
            lastPersistMs = nowWall
            val skinTemp = finalSnapshot.thermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }?.tempC
                ?: battery.tempC
            val socTemp = finalSnapshot.thermalSensors.firstOrNull { it.rawName == "soc_therm" }?.tempC
                ?: finalSnapshot.thermalSensors.firstOrNull { it.rawName == "BIG" }?.tempC
                ?: battery.tempC

            val pruneCutoff = if (nowWall - lastPruneMs > PRUNE_INTERVAL_MS) {
                lastPruneMs = nowWall
                nowWall - RETENTION_MS
            } else {
                null
            }

            val durationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(1L)
            dao.recordSampleBundle(
                sample = TelemetrySampleEntity(
                    timestampMs = nowWall,
                    batteryLevelPct = finalSnapshot.battery.levelPct,
                    voltageMv = finalSnapshot.battery.voltageMv,
                    currentUa = finalSnapshot.battery.currentUa,
                    powerMw = finalSnapshot.battery.powerMw,
                    batteryTempC = finalSnapshot.battery.tempC,
                    isCharging = finalSnapshot.battery.isCharging,
                    isScreenOn = finalSnapshot.battery.isScreenOn,
                    cpuLoadPct = finalSnapshot.measuredCpuLoadPct ?: 0.0,
                    ramUsedMb = finalSnapshot.memory.usedMb,
                    ramTotalMb = finalSnapshot.memory.totalMb,
                    rxBytesPerSec = finalSnapshot.network.rxBytesPerSec,
                    txBytesPerSec = finalSnapshot.network.txBytesPerSec,
                    skinTempC = skinTemp,
                    socTempC = socTemp,
                    thermalStatus = finalSnapshot.thermalStatus
                ),
                selfMetric = SelfMetricEntity(
                    timestampMs = nowWall,
                    sampleDurationMs = durationMs,
                    elapsedCpuMs = selfCpuMs,
                    shizukuCommandsTotal = shizuku.commandsRun,
                    selfBatteryMah = finalSnapshot.selfMonitor.selfBatteryMah
                ),
                pruneCutoffMs = pruneCutoff
            )
            dbWriteVersion.incrementAndGet()
            aggregatedCache.clear()
        }

        if (shouldPersist || cachedTotalSamples < 0L) {
            cachedTotalSamples = dao.getTotalSampleCount()
            val totalDurationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(1L)
            cachedAvgDurationMs = dao.getAvgSampleDurationMs() ?: totalDurationMs.toDouble()
            val dbFile = context.getDatabasePath(PixelStatsDatabase.DB_NAME)
            cachedDbSizeKb = if (dbFile.exists()) dbFile.length() / 1024L else 0L
        }

        val published = finalSnapshot.copy(
            selfMonitor = finalSnapshot.selfMonitor.copy(
                totalSamplesLogged = cachedTotalSamples.coerceAtLeast(0L),
                avgSampleDurationMs = cachedAvgDurationMs,
                dbSizeKb = cachedDbSizeKb,
                shizukuCommandsRun = shizuku.commandsRun,
                activeWidgetCount = activeWidgets.size
            )
        )
        lastSampleElapsedMs = SystemClock.elapsedRealtime()
        _liveSnapshot.value = published
        return published
    }

    private suspend fun runShizukuCommands(
        commands: Set<DiagnosticCommand>,
        batchGen: Long,
        nowElapsed: Long
    ) {
        if (!isShizukuEnabled || shizuku.currentGeneration != batchGen) return
        if (!shizuku.ensureConnected()) return
        if (!isShizukuEnabled || shizuku.currentGeneration != batchGen) return

        var updatedAny = false
        for (cmd in commands) {
            if (!isShizukuEnabled || shizuku.currentGeneration != batchGen) return
            val maxBytes = when (cmd) {
                DiagnosticCommand.BATTERYSTATS_CHARGED -> 256 * 1024
                DiagnosticCommand.PS_MEMORY -> 64 * 1024
                DiagnosticCommand.CPUINFO -> 64 * 1024
                DiagnosticCommand.THERMAL_SERVICE -> 96 * 1024
                DiagnosticCommand.BLUETOOTH_MANAGER -> 96 * 1024
            }
            val raw = shizuku.exec(cmd, maxBytes, expectedGeneration = batchGen) ?: continue
            if (!isShizukuEnabled || shizuku.currentGeneration != batchGen) return
            val completedAt = SystemClock.elapsedRealtime()
            lastCommandElapsedMs[cmd] = completedAt

            when (cmd) {
                DiagnosticCommand.THERMAL_SERVICE -> {
                    val parsed = DumpsysParsers.parseThermalService(raw)
                    synchronized(stateLock) {
                        cachedThermalStatus = parsed.thermalStatus
                        cachedThermalElapsedMs = completedAt
                        cachedThermalSensors = parsed.sensors
                        cachedCooling = parsed.coolingDevices
                    }
                    updatedAny = true
                }
                DiagnosticCommand.CPUINFO -> {
                    val parsed = DumpsysParsers.parseCpuInfo(raw)
                    synchronized(stateLock) {
                        cachedCpuPct = parsed.totalCpuPct
                        cachedCpuElapsedMs = completedAt
                        cachedCpuProcs = parsed.topProcesses
                    }
                    updatedAny = true
                }
                DiagnosticCommand.PS_MEMORY -> {
                    val parsed = DumpsysParsers.parsePsMemoryProcesses(raw)
                    synchronized(stateLock) {
                        cachedMemProcs = parsed
                    }
                    updatedAny = true
                }
                DiagnosticCommand.BATTERYSTATS_CHARGED -> {
                    val selfUid = Process.myUid()
                    val parsed = DumpsysParsers.parseBatteryStats(
                        raw = raw,
                        selfUid = selfUid,
                        uidResolver = { uid -> resolveUidLabel(uid) }
                    )
                    synchronized(stateLock) {
                        cachedBreakdown = parsed.breakdown
                        cachedAppDrain = parsed.appEntries
                    }
                    updatedAny = true
                }
                DiagnosticCommand.BLUETOOTH_MANAGER -> {
                    val parsed = DumpsysParsers.parseBluetoothBattery(raw)
                    synchronized(stateLock) {
                        cachedBluetooth = parsed
                    }
                    updatedAny = true
                }
            }
        }

        if (updatedAny && isShizukuEnabled && shizuku.currentGeneration == batchGen) {
            val base = _liveSnapshot.value
            _liveSnapshot.value = applyShizukuCachesToSnapshot(
                base = base,
                publicThermalStatus = base.thermalStatus,
                nowElapsed = maxOf(nowElapsed, SystemClock.elapsedRealtime())
            )
        }
    }

    suspend fun getAggregatedStats(window: TimeWindow, maxPoints: Int = 36): AggregatedStats =
        withContext(Dispatchers.IO) {
            val cacheKey = window to maxPoints
            val nowElapsed = SystemClock.elapsedRealtime()
            val curVersion = dbWriteVersion.get()
            aggregatedCache[cacheKey]?.let { entry ->
                if (entry.dbVersion == curVersion &&
                    (nowElapsed - entry.cachedAtElapsedMs) in 0..AGGREGATION_CACHE_MS
                ) {
                    return@withContext entry.stats
                }
            }

            val deferred = aggFlightMutex.withLock {
                inFlightAggs[cacheKey]?.takeIf { it.isActive } ?: repoScope.async {
                    val nowWall = System.currentTimeMillis()
                    var isFallbackSinceCharge = false
                    val sinceMs = when (window) {
                        TimeWindow.SINCE_CHARGE -> {
                            val lastChargeTs = dao.getLastChargingTimestamp()
                            if (lastChargeTs != null) {
                                lastChargeTs
                            } else {
                                isFallbackSinceCharge = true
                                nowWall - 24 * 60 * 60_000L
                            }
                        }
                        else -> nowWall - (window.durationMs ?: 60 * 60_000L)
                    }
                    val samples = dao.getSamplesSince(sinceMs)
                    val selfMetrics = dao.getSelfMetricsSince(sinceMs)
                    val capacity = _liveSnapshot.value.battery.designCapacityMah
                    val computed = AggregationEngine.compute(
                        window = window,
                        samples = samples,
                        selfMetrics = selfMetrics,
                        designCapacityMah = capacity,
                        maxChartPoints = maxPoints,
                        isFallbackSinceCharge = isFallbackSinceCharge
                    )
                    aggregatedCache[cacheKey] = CachedAgg(
                        cachedAtElapsedMs = SystemClock.elapsedRealtime(),
                        dbVersion = dbWriteVersion.get(),
                        stats = computed
                    )
                    computed
                }.also { created ->
                    inFlightAggs[cacheKey] = created
                    created.invokeOnCompletion { inFlightAggs.remove(cacheKey, created) }
                }
            }
            deferred.await()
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
        if (forceRefresh) {
            cachedWidgetModules = emptySet()
        }
        return result
    }

    private suspend fun refreshWidgetModulesIfNeeded(activeWidgets: List<Pair<Int, String>>): Set<TelemetryModule> {
        if (activeWidgets.isEmpty()) {
            cachedWidgetModules = emptySet()
            return emptySet()
        }
        val existing = cachedWidgetModules
        if (existing.isNotEmpty() && (SystemClock.elapsedRealtime() - lastWidgetsCheckMs) < WIDGETS_CACHE_MS) {
            return existing
        }
        val mods = linkedSetOf<TelemetryModule>()
        for ((id, sizeClass) in activeWidgets) {
            val cfg = runCatching { prefs.getWidgetConfig(id, sizeClass) }.getOrNull() ?: continue
            mods += cfg.primaryModule
            mods += cfg.secondaryModules
        }
        cachedWidgetModules = mods
        return mods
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
        private const val PERSIST_INTERVAL_MS = 45_000L
        private const val PRUNE_INTERVAL_MS = 6 * 60 * 60_000L
        private const val RETENTION_MS = 7L * 24 * 60 * 60_000L
        private const val AGGREGATION_CACHE_MS = 60_000L
        private const val WIDGETS_CACHE_MS = 15_000L
        private const val STALE_SHIZUKU_CACHE_MS = 120_000L
        private const val DIAG_BATCH_TIMEOUT_MS = 6_000L
    }
}
