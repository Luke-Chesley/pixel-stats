package com.pixelstats.app.data

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import androidx.room.withTransaction
import com.pixelstats.app.data.collector.PowerMonitorAggregator
import com.pixelstats.app.data.collector.PublicTelemetryCollectors
import com.pixelstats.app.data.collector.SelfHealthReading
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.db.WindowHistorySnapshot
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.prefs.TelemetryPreferences
import com.pixelstats.app.data.shizuku.DiagnosticCommand
import com.pixelstats.app.data.shizuku.ShizukuBridge
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.AppDrainEntry
import com.pixelstats.app.domain.BatterySnapshot
import com.pixelstats.app.domain.BluetoothDeviceBattery
import com.pixelstats.app.domain.CoolingDeviceReading
import com.pixelstats.app.domain.FeatureControlState
import com.pixelstats.app.domain.GlobalPowerBreakdown
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.MemorySnapshot
import com.pixelstats.app.domain.NetworkSnapshot
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.ProcessUsageEntry
import com.pixelstats.app.domain.SelfMonitorSnapshot
import com.pixelstats.app.domain.ShizukuStatus
import com.pixelstats.app.domain.StorageSnapshot
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.ThermalSensorReading
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.widget.PixelStatsCompactWidget
import com.pixelstats.app.widget.PixelStatsCompactWidgetReceiver
import com.pixelstats.app.widget.PixelStatsLargeWidget
import com.pixelstats.app.widget.PixelStatsLargeWidgetReceiver
import com.pixelstats.app.widget.PixelStatsMediumWidget
import com.pixelstats.app.widget.PixelStatsMediumWidgetReceiver
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Computes the minimal set of privileged Shizuku commands required right now
 * based on active UI tab (foreground), visibly displayed widget modules (background),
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
            if (profile == PollingProfile.FOREGROUND_ONLY || profile.backgroundIntervalMinutes <= 0L) {
                return emptySet()
            }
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

internal interface PublicTelemetrySource {
    fun readBattery(): BatterySnapshot
    suspend fun readPowerMonitors(forceRefresh: Boolean): PowerMonitorAggregator.AggregateResult
    fun readThermalHeadroom(): Pair<Int, Float?>
    fun readHeadroomUtilization(): Pair<Double?, Double?>
    fun readMemory(): MemorySnapshot
    fun readStorage(): StorageSnapshot
    fun readNetwork(): NetworkSnapshot
    fun readSelfHealthStats(forceRefresh: Boolean): SelfHealthReading
    fun resetStatefulCaches() {}
}

internal data class PersistedSampleIds(val sampleId: Long, val selfMetricId: Long)

internal interface TelemetryHistoryStore {
    suspend fun recordSampleAndSelfMetric(
        sample: TelemetrySampleEntity,
        pruneCutoffMs: Long?,
        buildSelfMetric: () -> SelfMetricEntity
    ): PersistedSampleIds
    suspend fun enrichPersistedSample(
        ids: PersistedSampleIds,
        cpuLoadPct: Double,
        cpuValid: Boolean,
        skinTempC: Double,
        socTempC: Double,
        thermalStatus: Int,
        selfBatteryMah: Double?
    ) {}
    suspend fun getWindowHistorySnapshot(window: TimeWindow, nowWallMs: Long): WindowHistorySnapshot
    suspend fun getTotalSampleCount(): Long
    suspend fun getAvgSampleDurationMs(): Double?
    fun getDatabaseSizeKb(): Long
}

private class RealPublicTelemetrySource(
    private val collectors: PublicTelemetryCollectors
) : PublicTelemetrySource {
    override fun readBattery() = collectors.readBattery()
    override suspend fun readPowerMonitors(forceRefresh: Boolean) = collectors.readPowerMonitors(forceRefresh)
    override fun readThermalHeadroom() = collectors.readThermalHeadroom()
    override fun readHeadroomUtilization() = collectors.readHeadroomUtilization()
    override fun readMemory() = collectors.readMemory()
    override fun readStorage() = collectors.readStorage()
    override fun readNetwork() = collectors.readNetwork()
    override fun readSelfHealthStats(forceRefresh: Boolean) = collectors.readSelfHealthStats(forceRefresh)
    override fun resetStatefulCaches() = collectors.resetStatefulCaches()
}

private class RoomTelemetryHistoryStore(
    private val context: Context,
    private val db: PixelStatsDatabase
) : TelemetryHistoryStore {
    private val dao = db.telemetryDao()

    override suspend fun recordSampleAndSelfMetric(
        sample: TelemetrySampleEntity,
        pruneCutoffMs: Long?,
        buildSelfMetric: () -> SelfMetricEntity
    ): PersistedSampleIds = db.withTransaction {
        val sampleId = dao.insertSample(sample)
        if (pruneCutoffMs != null) {
            dao.pruneSamplesBefore(pruneCutoffMs)
            dao.pruneSelfMetricsBefore(pruneCutoffMs)
        }
        val selfId = dao.insertSelfMetric(buildSelfMetric())
        PersistedSampleIds(sampleId = sampleId, selfMetricId = selfId)
    }

    override suspend fun enrichPersistedSample(
        ids: PersistedSampleIds,
        cpuLoadPct: Double,
        cpuValid: Boolean,
        skinTempC: Double,
        socTempC: Double,
        thermalStatus: Int,
        selfBatteryMah: Double?
    ) {
        db.withTransaction {
            if (ids.sampleId > 0L) {
                dao.updateSamplePrivilegedFields(
                    sampleId = ids.sampleId,
                    cpuLoadPct = cpuLoadPct,
                    cpuValid = cpuValid,
                    skinTempC = skinTempC,
                    socTempC = socTempC,
                    thermalStatus = thermalStatus
                )
            }
            if (ids.selfMetricId > 0L && selfBatteryMah != null) {
                dao.updateSelfMetricBattery(
                    selfMetricId = ids.selfMetricId,
                    selfBatteryMah = selfBatteryMah
                )
            }
        }
    }

    override suspend fun getWindowHistorySnapshot(window: TimeWindow, nowWallMs: Long): WindowHistorySnapshot {
        val isSinceCharge = window == TimeWindow.SINCE_CHARGE
        val fixedDurationMs = window.durationMs ?: (60 * 60_000L)
        return dao.getWindowHistorySnapshot(
            isSinceCharge = isSinceCharge,
            fixedDurationMs = fixedDurationMs,
            nowWallMs = nowWallMs
        )
    }

    override suspend fun getTotalSampleCount(): Long = dao.getTotalSampleCount()
    override suspend fun getAvgSampleDurationMs(): Double? = dao.getAvgSampleDurationMs()
    override fun getDatabaseSizeKb(): Long {
        val dbFile = context.getDatabasePath(PixelStatsDatabase.DB_NAME)
        val walFile = File(dbFile.path + "-wal")
        val shmFile = File(dbFile.path + "-shm")
        val totalBytes = (if (dbFile.exists()) dbFile.length() else 0L) +
            (if (walFile.exists()) walFile.length() else 0L) +
            (if (shmFile.exists()) shmFile.length() else 0L)
        return totalBytes / 1024L
    }
}

/**
 * Thread-safe central telemetry coordinator combining:
 * 1) Public Android 15/16/17 APIs published immediately without stalling on Shizuku IPC
 * 2) Serialized, fail-closed, generation-guarded, demand-driven Shizuku diagnostics
 * 3) Transactional 7-day Room time-series history with per-metric validity and version-keyed caching.
 */
class TelemetryRepository internal constructor(
    val prefs: TelemetryPreferences,
    val shizuku: ShizukuBridge,
    private val publicSource: PublicTelemetrySource,
    private val historyStore: TelemetryHistoryStore,
    private val activeWidgetsProvider: () -> List<Pair<Int, String>>,
    private val uidLabelResolver: (Int) -> Pair<String, String>,
    private val onRefreshWidgets: suspend () -> Unit,
    private val myUidProvider: () -> Int,
    private val clockElapsedMs: () -> Long,
    private val clockWallMs: () -> Long,
    private val repoScope: CoroutineScope
) {
    constructor(
        context: Context,
        db: PixelStatsDatabase,
        prefs: PreferencesRepository,
        shizuku: ShizukuBridge
    ) : this(
        prefs = prefs,
        shizuku = shizuku,
        publicSource = RealPublicTelemetrySource(PublicTelemetryCollectors(context)),
        historyStore = RoomTelemetryHistoryStore(context, db),
        activeWidgetsProvider = { queryActiveWidgetIds(context) },
        uidLabelResolver = { uid -> resolveAndroidUidLabel(context, uid) },
        onRefreshWidgets = { refreshAllWidgets(context) },
        myUidProvider = { Process.myUid() },
        clockElapsedMs = { SystemClock.elapsedRealtime() },
        clockWallMs = { System.currentTimeMillis() },
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    private data class CachedAgg(
        val cachedAtElapsedMs: Long,
        val dbVersion: Long,
        val stats: AggregatedStats
    )

    private val collectMutex = Mutex()
    private val diagDispatchLock = Any()
    private val aggFlightMutex = Mutex()
    private val stateLock = Any()

    private val _liveSnapshot = MutableStateFlow(LiveTelemetrySnapshot())
    val liveSnapshot: StateFlow<LiveTelemetrySnapshot> = _liveSnapshot.asStateFlow()

    private val _widgetSnapshot = MutableStateFlow(LiveTelemetrySnapshot())
    val widgetSnapshot: StateFlow<LiveTelemetrySnapshot> = _widgetSnapshot.asStateFlow()
    private var lastWidgetFlowEmitElapsedMs: Long = 0L

    // Initial preference read gate; Shizuku remains disabled (fail-closed) on timeout or IO error
    private val prefsInitAttemptDone = CompletableDeferred<Unit>()
    @Volatile
    private var currentPollingProfile: PollingProfile = PollingProfile.BALANCED
    @Volatile
    private var currentFeatures: FeatureControlState = FeatureControlState(shizukuEnabled = false)
    @Volatile
    private var featuresInitialized: Boolean = false
    private val effectiveShizukuEnabled: Boolean
        get() = currentFeatures.isEffectivelyShizukuActive
    private val activeTab = AtomicInteger(0)

    // Single-flight diagnostic execution state
    private var activeDiagJob: Job? = null
    private val pendingForceDiag = AtomicBoolean(false)
    private var pendingFollowUpDiag = false
    private var pendingDiagBackground = false

    // Timestamps and cached metadata
    @Volatile
    private var lastSampleElapsedMs: Long = 0L
    private var lastPersistWallMs: Long = 0L
    private var lastPruneWallMs: Long = 0L
    private val dbWriteVersion = AtomicLong(0L)
    private var lastPersistedIds: PersistedSampleIds? = null
    private var lastPersistedElapsedMs: Long = 0L

    private var cachedTotalSamples: Long = -1L
    private var cachedAvgDurationMs: Double = 0.0
    private var cachedDbSizeKb: Long = 0L
    @Volatile
    private var lastAcquireMs: Long = 0L
    @Volatile
    private var lastPersistDurationMs: Long = 0L
    @Volatile
    private var lastDiagDurationMs: Long = 0L

    @Volatile
    private var cachedActiveWidgets: List<Pair<Int, String>> = emptyList()
    @Volatile
    private var cachedWidgetModules: Set<TelemetryModule> = emptySet()
    @Volatile
    private var lastWidgetIdsCheckMs: Long = 0L
    @Volatile
    private var lastWidgetModulesCheckMs: Long = 0L

    private val aggregatedCache = ConcurrentHashMap<Pair<TimeWindow, Int>, CachedAgg>()
    private val inFlightAggs = ConcurrentHashMap<Triple<TimeWindow, Int, Long>, Deferred<AggregatedStats>>()

    // Latest public baseline (guarded by stateLock) so policy transitions never clobber public thermals
    private var latestPublicBase: LiveTelemetrySnapshot = LiveTelemetrySnapshot()
    private var latestPublicThermalStatus: Int = 0

    // Shizuku-derived caches with per-source timestamps (guarded strictly by stateLock)
    private val lastCommandElapsedMs = ConcurrentHashMap<DiagnosticCommand, Long>()
    private var cachedBreakdown = GlobalPowerBreakdown()
    private var cachedBreakdownElapsedMs: Long = 0L
    private var cachedAppDrain: List<AppDrainEntry> = emptyList()
    private var cachedAppDrainElapsedMs: Long = 0L
    private var cachedThermalSensors: List<ThermalSensorReading> = emptyList()
    private var cachedCooling: List<CoolingDeviceReading> = emptyList()
    private var cachedThermalStatus: Int? = null
    private var cachedThermalElapsedMs: Long = 0L
    private var cachedCpuPct: Double? = null
    private var cachedCpuProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedCpuElapsedMs: Long = 0L
    private var cachedMemProcs: List<ProcessUsageEntry> = emptyList()
    private var cachedMemProcsElapsedMs: Long = 0L
    private var cachedBluetooth: List<BluetoothDeviceBattery> = emptyList()
    private var cachedBluetoothElapsedMs: Long = 0L

    private val uidLabelCache = HashMap<Int, Pair<String, String>>()

    init {
        repoScope.launch {
            prefs.pollingProfile
                .retryWhen { cause, attempt ->
                    if (cause is CancellationException) throw cause
                    delay(minOf(15_000L, 250L * (1L shl minOf(attempt.toInt(), 5))))
                    true
                }
                .collect { currentPollingProfile = it }
        }
        repoScope.launch {
            prefs.featureControls
                .retryWhen { cause, attempt ->
                    if (cause is CancellationException) throw cause
                    applyFeatureControls(currentFeatures.copy(shizukuEnabled = false))
                    prefsInitAttemptDone.complete(Unit)
                    delay(minOf(15_000L, 250L * (1L shl minOf(attempt.toInt(), 5))))
                    true
                }
                .collect { features ->
                    applyFeatureControls(features)
                    prefsInitAttemptDone.complete(Unit)
                }
        }
        repoScope.launch {
            var prevStatus = shizuku.status.value
            shizuku.status.collect { st ->
                val wasPermOrStopped = prevStatus == ShizukuStatus.PERMISSION_REQUIRED ||
                    prevStatus == ShizukuStatus.NOT_RUNNING
                prevStatus = st
                if (st == ShizukuStatus.PERMISSION_REQUIRED || st == ShizukuStatus.DISABLED) {
                    val shouldRefreshWidgets: Boolean
                    synchronized(stateLock) {
                        shouldRefreshWidgets = hasCachedPrivilegedDataLocked()
                        clearShizukuDerivedCachesLocked()
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = clockElapsedMs(),
                            statusOverride = st
                        )
                        publishSnapshotsLocked(
                            snap = merged,
                            forceWidgetPush = shouldRefreshWidgets,
                            nowElapsed = clockElapsedMs()
                        )
                    }
                    if (shouldRefreshWidgets) {
                        repoScope.launch { runCatching { onRefreshWidgets() } }
                    }
                } else {
                    val nowElapsed = clockElapsedMs()
                    val statusChanged = synchronized(stateLock) {
                        val changed = _liveSnapshot.value.shizukuStatus != st
                        if (changed) {
                            val merged = mergePublicAndShizukuLocked(
                                base = latestPublicBase,
                                publicThermalStatus = latestPublicThermalStatus,
                                nowElapsed = nowElapsed,
                                statusOverride = st
                            )
                            publishSnapshotsLocked(
                                snap = merged,
                                forceWidgetPush = false,
                                nowElapsed = nowElapsed
                            )
                        }
                        changed
                    }
                    if (statusChanged &&
                        st == ShizukuStatus.CONNECTING &&
                        wasPermOrStopped &&
                        effectiveShizukuEnabled &&
                        shizuku.foregroundActive
                    ) {
                        dispatchDiagnosticsSingleFlight(
                            isBackground = false,
                            forceDeep = true,
                            isScreenOn = synchronized(stateLock) { latestPublicBase.battery.isScreenOn },
                            widgetModules = cachedWidgetModules
                        )
                    }
                }
            }
        }
    }

    fun setActiveTab(tab: Int) {
        activeTab.set(tab.coerceIn(0, 3))
    }

    suspend fun setMasterEnabledPreference(enabled: Boolean) {
        val next = synchronized(stateLock) { currentFeatures.copy(masterEnabled = enabled) }
        applyFeatureControls(next)
        prefs.setMasterEnabled(enabled)
    }

    suspend fun setBackgroundSyncEnabledPreference(enabled: Boolean) {
        val next = synchronized(stateLock) { currentFeatures.copy(backgroundSyncEnabled = enabled) }
        applyFeatureControls(next)
        prefs.setBackgroundSyncEnabled(enabled)
    }

    suspend fun setHistoryLoggingEnabledPreference(enabled: Boolean) {
        val next = synchronized(stateLock) { currentFeatures.copy(historyLoggingEnabled = enabled) }
        applyFeatureControls(next)
        prefs.setHistoryLoggingEnabled(enabled)
    }

    suspend fun setOdpmRailsEnabledPreference(enabled: Boolean) {
        val next = synchronized(stateLock) { currentFeatures.copy(odpmRailsEnabled = enabled) }
        applyFeatureControls(next)
        prefs.setOdpmRailsEnabled(enabled)
    }

    suspend fun setShizukuEnabledPreference(enabled: Boolean) {
        val next = synchronized(stateLock) { currentFeatures.copy(shizukuEnabled = enabled) }
        applyFeatureControls(next)
        prefs.setShizukuEnabled(enabled)
    }

    suspend fun setWidgetUpdatesEnabledPreference(enabled: Boolean) {
        val next = synchronized(stateLock) { currentFeatures.copy(widgetUpdatesEnabled = enabled) }
        applyFeatureControls(next)
        prefs.setWidgetUpdatesEnabled(enabled)
    }

    suspend fun setAllOptionalFeaturesPreference(enabled: Boolean) {
        val next = synchronized(stateLock) {
            currentFeatures.copy(
                masterEnabled = if (enabled) true else currentFeatures.masterEnabled,
                backgroundSyncEnabled = enabled,
                historyLoggingEnabled = enabled,
                odpmRailsEnabled = enabled,
                shizukuEnabled = enabled,
                widgetUpdatesEnabled = enabled
            )
        }
        applyFeatureControls(next)
        prefs.setAllOptionalFeatures(enabled)
    }

    private fun applyFeatureControls(next: FeatureControlState) {
        val shouldResetCollectors: Boolean
        val shizukuAllowed: Boolean
        val shouldRefreshWidgets: Boolean
        synchronized(stateLock) {
            val prev = currentFeatures
            val wasInitialized = featuresInitialized
            val prevShizukuActive = prev.isEffectivelyShizukuActive
            val nextShizukuActive = next.isEffectivelyShizukuActive
            val hadPrivData = hasCachedPrivilegedDataLocked()
            val odpmTurnedOff = prev.isEffectivelyOdpmActive && !next.isEffectivelyOdpmActive
            val shizukuTurnedOff = prevShizukuActive && !nextShizukuActive

            currentFeatures = next
            featuresInitialized = true
            shizukuAllowed = nextShizukuActive
            shouldResetCollectors = !next.masterEnabled || odpmTurnedOff

            if (!nextShizukuActive) {
                clearShizukuDerivedCachesLocked()
            }
            if (!next.isEffectivelyHistoryActive || !nextShizukuActive) {
                lastPersistedIds = null
                lastPersistedElapsedMs = 0L
            }
            if (!next.masterEnabled) {
                lastSampleElapsedMs = 0L
                latestPublicBase = latestPublicBase.copy(
                    monitoringEnabled = false,
                    rails = emptyList(),
                    subsystemSlices = emptyList(),
                    railsWarmingUp = false,
                    railsIntervalSec = null,
                    railsAreConsumerEstimates = false,
                    cpuHeadroomPct = null,
                    gpuHeadroomPct = null,
                    thermalHeadroom = null,
                    network = latestPublicBase.network.copy(rxBytesPerSec = 0L, txBytesPerSec = 0L)
                )
            } else {
                var base = latestPublicBase.copy(monitoringEnabled = true)
                if (!next.odpmRailsEnabled) {
                    base = base.copy(
                        rails = emptyList(),
                        subsystemSlices = emptyList(),
                        railsWarmingUp = false,
                        railsIntervalSec = null,
                        railsAreConsumerEstimates = false
                    )
                }
                latestPublicBase = base
            }

            shouldRefreshWidgets = (wasInitialized && (
                prev.masterEnabled != next.masterEnabled ||
                    prev.widgetUpdatesEnabled != next.widgetUpdatesEnabled ||
                    prev.odpmRailsEnabled != next.odpmRailsEnabled ||
                    (shizukuTurnedOff && hadPrivData)
                )) || (!next.masterEnabled && hadPrivData) || (shizukuTurnedOff && hadPrivData)
        }

        if (shouldResetCollectors) {
            publicSource.resetStatefulCaches()
        }
        shizuku.setPolicyEnabled(shizukuAllowed)

        val nowElapsed = clockElapsedMs()
        synchronized(stateLock) {
            val merged = mergePublicAndShizukuLocked(
                base = latestPublicBase,
                publicThermalStatus = latestPublicThermalStatus,
                nowElapsed = nowElapsed,
                statusOverride = if (!shizukuAllowed) ShizukuStatus.DISABLED else shizuku.status.value
            )
            publishSnapshotsLocked(
                snap = merged,
                forceWidgetPush = true,
                nowElapsed = nowElapsed
            )
        }
        if (shouldRefreshWidgets) {
            repoScope.launch { runCatching { onRefreshWidgets() } }
        }
    }

    private fun publishSnapshotsLocked(
        snap: LiveTelemetrySnapshot,
        forceWidgetPush: Boolean,
        nowElapsed: Long
    ) {
        _liveSnapshot.value = snap
        if (forceWidgetPush ||
            lastWidgetFlowEmitElapsedMs == 0L ||
            (nowElapsed - lastWidgetFlowEmitElapsedMs) >= WIDGET_FLOW_MIN_INTERVAL_MS
        ) {
            lastWidgetFlowEmitElapsedMs = nowElapsed
            _widgetSnapshot.value = snap
        }
    }

    private fun hasCachedPrivilegedDataLocked(): Boolean =
        cachedAppDrain.isNotEmpty() ||
            cachedBreakdown.hasPowerSection ||
            cachedThermalSensors.isNotEmpty() ||
            cachedCooling.isNotEmpty() ||
            cachedCpuPct != null ||
            cachedCpuProcs.isNotEmpty() ||
            cachedMemProcs.isNotEmpty() ||
            cachedBluetooth.isNotEmpty() ||
            cachedThermalStatus != null

    private fun clearShizukuDerivedCachesLocked() {
        lastCommandElapsedMs.clear()
        uidLabelCache.clear()
        cachedBreakdown = GlobalPowerBreakdown()
        cachedBreakdownElapsedMs = 0L
        cachedAppDrain = emptyList()
        cachedAppDrainElapsedMs = 0L
        cachedThermalSensors = emptyList()
        cachedCooling = emptyList()
        cachedThermalStatus = null
        cachedThermalElapsedMs = 0L
        cachedCpuPct = null
        cachedCpuProcs = emptyList()
        cachedCpuElapsedMs = 0L
        cachedMemProcs = emptyList()
        cachedMemProcsElapsedMs = 0L
        cachedBluetooth = emptyList()
        cachedBluetoothElapsedMs = 0L
    }

    private fun isFresh(tsMs: Long, nowElapsed: Long, ttlMs: Long): Boolean =
        tsMs > 0L && (nowElapsed - tsMs) in 0..ttlMs

    private fun mergePublicAndShizukuLocked(
        base: LiveTelemetrySnapshot,
        publicThermalStatus: Int,
        nowElapsed: Long,
        statusOverride: ShizukuStatus? = null
    ): LiveTelemetrySnapshot {
        val features = currentFeatures
        val masterOn = features.masterEnabled
        val sanitizedBase = if (!masterOn) {
            base.copy(
                monitoringEnabled = false,
                rails = emptyList(),
                subsystemSlices = emptyList(),
                railsWarmingUp = false,
                railsIntervalSec = null,
                railsAreConsumerEstimates = false,
                cpuHeadroomPct = null,
                gpuHeadroomPct = null,
                thermalHeadroom = null
            )
        } else if (!features.odpmRailsEnabled) {
            base.copy(
                monitoringEnabled = true,
                rails = emptyList(),
                subsystemSlices = emptyList(),
                railsWarmingUp = false,
                railsIntervalSec = null,
                railsAreConsumerEstimates = false
            )
        } else {
            base.copy(monitoringEnabled = true)
        }

        val st = if (!masterOn) ShizukuStatus.DISABLED else (statusOverride ?: shizuku.status.value)
        val allowPrivileged = features.isEffectivelyShizukuActive &&
            shizuku.isPolicyEnabled &&
            st != ShizukuStatus.DISABLED &&
            st != ShizukuStatus.PERMISSION_REQUIRED &&
            shizuku.isUsablePermission()

        if (!allowPrivileged) {
            return sanitizedBase.copy(
                shizukuStatus = st,
                globalBreakdown = GlobalPowerBreakdown(),
                topAppDrain = emptyList(),
                cpuLoadPct = 0.0,
                measuredCpuLoadPct = null,
                topCpuProcesses = emptyList(),
                topMemoryProcesses = emptyList(),
                thermalStatus = publicThermalStatus,
                thermalSensors = emptyList(),
                coolingDevices = emptyList(),
                bluetoothDevices = emptyList(),
                selfMonitor = sanitizedBase.selfMonitor.copy(
                    selfBatteryMah = null,
                    selfAppDrainSharePct = null,
                    selfDeviceDrainSharePct = null,
                    shizukuCommandsRun = shizuku.commandsRun,
                    shizukuBinds = shizuku.bindsCount,
                    shizukuUnbinds = shizuku.unbindsCount,
                    shizukuFailures = shizuku.failuresCount,
                    lastAcquireMs = lastAcquireMs,
                    lastPersistMs = lastPersistDurationMs,
                    lastDiagMs = lastDiagDurationMs
                )
            )
        }

        val thermalFresh = isFresh(cachedThermalElapsedMs, nowElapsed, STALE_FAST_DIAG_MS)
        val cpuFresh = isFresh(cachedCpuElapsedMs, nowElapsed, STALE_FAST_DIAG_MS)
        val memFresh = isFresh(cachedMemProcsElapsedMs, nowElapsed, STALE_FAST_DIAG_MS)
        val breakdownFresh = isFresh(cachedBreakdownElapsedMs, nowElapsed, STALE_HEAVY_DIAG_MS)
        val appsFresh = isFresh(cachedAppDrainElapsedMs, nowElapsed, STALE_HEAVY_DIAG_MS)
        val btFresh = isFresh(cachedBluetoothElapsedMs, nowElapsed, STALE_HEAVY_DIAG_MS)

        val effectiveBreakdown = if (breakdownFresh) cachedBreakdown else GlobalPowerBreakdown()
        val effectiveApps = if (appsFresh) cachedAppDrain else emptyList()
        val freshCpu = if (cpuFresh) cachedCpuPct else null
        val freshThermal = if (thermalFresh) cachedThermalStatus else null
        val effectiveThermal = if (freshThermal != null) maxOf(publicThermalStatus, freshThermal) else publicThermalStatus

        val selfUid = myUidProvider()
        val selfAppEntry = effectiveApps.firstOrNull { it.isSelf || it.uid == selfUid }
        val designCap = effectiveBreakdown.capacityMah.takeIf { it > 1000.0 } ?: sanitizedBase.battery.designCapacityMah

        return sanitizedBase.copy(
            shizukuStatus = st,
            battery = sanitizedBase.battery.copy(designCapacityMah = designCap),
            globalBreakdown = effectiveBreakdown,
            topAppDrain = effectiveApps,
            cpuLoadPct = freshCpu ?: 0.0,
            measuredCpuLoadPct = freshCpu,
            topCpuProcesses = if (cpuFresh) cachedCpuProcs else emptyList(),
            topMemoryProcesses = if (memFresh) cachedMemProcs else emptyList(),
            thermalStatus = effectiveThermal,
            thermalSensors = if (thermalFresh) cachedThermalSensors else emptyList(),
            coolingDevices = if (thermalFresh) cachedCooling else emptyList(),
            bluetoothDevices = if (btFresh) cachedBluetooth else emptyList(),
            selfMonitor = sanitizedBase.selfMonitor.copy(
                selfBatteryMah = selfAppEntry?.totalMah,
                selfAppDrainSharePct = selfAppEntry?.sharePct,
                selfDeviceDrainSharePct = selfAppEntry?.deviceSharePct,
                shizukuCommandsRun = shizuku.commandsRun,
                shizukuBinds = shizuku.bindsCount,
                shizukuUnbinds = shizuku.unbindsCount,
                shizukuFailures = shizuku.failuresCount,
                lastAcquireMs = lastAcquireMs,
                lastPersistMs = lastPersistDurationMs,
                lastDiagMs = lastDiagDurationMs
            )
        )
    }

    /**
     * Returns the latest cached snapshot immediately if it is younger than maxAgeMs or if
     * FOREGROUND_ONLY policy forbids background widget refreshes.
     */
    suspend fun collectSampleIfStale(
        maxAgeMs: Long = 20_000L,
        isBackground: Boolean = true
    ): LiveTelemetrySnapshot = withContext(Dispatchers.IO) {
        withTimeoutOrNull(100L) { prefsInitAttemptDone.await() }
        collectMutex.withLock {
            if (!currentFeatures.masterEnabled) {
                return@withContext _liveSnapshot.value
            }
            if (isBackground && currentPollingProfile == PollingProfile.FOREGROUND_ONLY && lastSampleElapsedMs > 0L) {
                return@withContext _liveSnapshot.value
            }
            val nowElapsed = clockElapsedMs()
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
        withTimeoutOrNull(100L) { prefsInitAttemptDone.await() }
        collectMutex.withLock {
            if (!currentFeatures.masterEnabled) {
                return@withContext _liveSnapshot.value
            }
            collectSampleLocked(
                forceDeepShizuku = forceDeepShizuku,
                persistToDb = persistToDb,
                isBackground = isBackground,
                startElapsed = clockElapsedMs()
            )
        }
    }

    suspend fun awaitActiveDiagnostics(timeoutMs: Long = DIAG_BATCH_TIMEOUT_MS) {
        val job = synchronized(diagDispatchLock) { activeDiagJob } ?: return
        withTimeoutOrNull(timeoutMs) { job.join() }
    }

    private suspend fun collectSampleLocked(
        forceDeepShizuku: Boolean,
        persistToDb: Boolean,
        isBackground: Boolean,
        startElapsed: Long
    ): LiveTelemetrySnapshot {
        val features = currentFeatures
        if (!features.masterEnabled) {
            return _liveSnapshot.value
        }

        val nowWall = clockWallMs()
        val battery = publicSource.readBattery()
        val railResult = if (features.isEffectivelyOdpmActive) {
            publicSource.readPowerMonitors(forceRefresh = forceDeepShizuku)
        } else {
            PowerMonitorAggregator.EMPTY
        }
        val (publicThermalStatus, thermalHeadroom) = publicSource.readThermalHeadroom()
        val (cpuHeadroom, gpuHeadroom) = publicSource.readHeadroomUtilization()
        val memory = publicSource.readMemory()
        val storage = publicSource.readStorage()
        val network = publicSource.readNetwork()

        val activeWidgets = getAllActiveWidgetIds(forceRefresh = false)
        val widgetModules = if (features.isEffectivelyWidgetsActive) {
            refreshWidgetModulesIfNeeded(activeWidgets)
        } else {
            emptySet()
        }
        val selfHealth = publicSource.readSelfHealthStats(forceRefresh = forceDeepShizuku)
        lastAcquireMs = (clockElapsedMs() - startElapsed).coerceAtLeast(0L)

        val selfSnapshotBase = SelfMonitorSnapshot(
            processCpuMs = selfHealth.processCpuMs,
            uidCpuMs = selfHealth.uidCpuMs,
            uidWakelockMs = selfHealth.uidWakelockMs,
            totalSamplesLogged = cachedTotalSamples.coerceAtLeast(0L),
            avgSampleDurationMs = cachedAvgDurationMs,
            lastAcquireMs = lastAcquireMs,
            lastPersistMs = lastPersistDurationMs,
            lastDiagMs = lastDiagDurationMs,
            shizukuCommandsRun = shizuku.commandsRun,
            shizukuBinds = shizuku.bindsCount,
            shizukuUnbinds = shizuku.unbindsCount,
            shizukuFailures = shizuku.failuresCount,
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
            railsIntervalSec = railResult.intervalSec,
            railsAreConsumerEstimates = railResult.usingConsumerFallback,
            monitoringEnabled = true
        )

        val forceWidgetPush = isBackground || forceDeepShizuku || lastSampleElapsedMs == 0L

        // Publish public fields immediately BEFORE any Shizuku diagnostic or Room write
        val immediateSnapshot = synchronized(stateLock) {
            latestPublicBase = baseSnapshot
            latestPublicThermalStatus = publicThermalStatus
            val nowElapsed = clockElapsedMs()
            mergePublicAndShizukuLocked(
                base = baseSnapshot,
                publicThermalStatus = publicThermalStatus,
                nowElapsed = nowElapsed
            ).also {
                lastSampleElapsedMs = nowElapsed
                publishSnapshotsLocked(it, forceWidgetPush = forceWidgetPush, nowElapsed = nowElapsed)
            }
        }

        // Record sample first when due so post-diagnostic enrichment can update the exact inserted row ID
        val shouldPersist = persistToDb &&
            currentFeatures.isEffectivelyHistoryActive &&
            (isBackground || (nowWall - lastPersistWallMs) >= PERSIST_INTERVAL_MS)
        if (shouldPersist) {
            lastPersistWallMs = nowWall
            val skinTemp = immediateSnapshot.thermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }?.tempC
                ?: battery.tempC
            val socTemp = immediateSnapshot.thermalSensors.firstOrNull { it.rawName == "soc_therm" }?.tempC
                ?: immediateSnapshot.thermalSensors.firstOrNull { it.rawName == "BIG" }?.tempC
                ?: battery.tempC

            val pruneCutoff = if (nowWall - lastPruneWallMs > PRUNE_INTERVAL_MS) {
                lastPruneWallMs = nowWall
                nowWall - RETENTION_MS
            } else {
                null
            }

            val persistStartElapsed = clockElapsedMs()
            val insertedIds = historyStore.recordSampleAndSelfMetric(
                sample = TelemetrySampleEntity(
                    timestampMs = nowWall,
                    batteryLevelPct = immediateSnapshot.battery.levelPct,
                    voltageMv = immediateSnapshot.battery.voltageMv,
                    currentUa = immediateSnapshot.battery.currentUa,
                    powerMw = immediateSnapshot.battery.powerMw,
                    batteryTempC = immediateSnapshot.battery.tempC,
                    isCharging = immediateSnapshot.battery.isCharging,
                    isScreenOn = immediateSnapshot.battery.isScreenOn,
                    cpuLoadPct = immediateSnapshot.measuredCpuLoadPct ?: 0.0,
                    ramUsedMb = immediateSnapshot.memory.usedMb,
                    ramTotalMb = immediateSnapshot.memory.totalMb,
                    rxBytesPerSec = immediateSnapshot.network.rxBytesPerSec,
                    txBytesPerSec = immediateSnapshot.network.txBytesPerSec,
                    skinTempC = skinTemp,
                    socTempC = socTemp,
                    thermalStatus = immediateSnapshot.thermalStatus,
                    currentValid = immediateSnapshot.battery.currentAvailable,
                    cpuValid = immediateSnapshot.measuredCpuLoadPct != null
                ),
                pruneCutoffMs = pruneCutoff,
                buildSelfMetric = {
                    val totalWithDbMs = (clockElapsedMs() - startElapsed).coerceAtLeast(1L)
                    SelfMetricEntity(
                        timestampMs = nowWall,
                        sampleDurationMs = totalWithDbMs,
                        elapsedCpuMs = selfHealth.processCpuMs,
                        shizukuCommandsTotal = shizuku.commandsRun,
                        selfBatteryMah = immediateSnapshot.selfMonitor.selfBatteryMah
                    )
                }
            )
            val persistedAt = clockElapsedMs()
            synchronized(stateLock) {
                if (currentFeatures.isEffectivelyHistoryActive && currentFeatures.isEffectivelyShizukuActive) {
                    lastPersistedIds = insertedIds
                    lastPersistedElapsedMs = persistedAt
                } else {
                    lastPersistedIds = null
                    lastPersistedElapsedMs = 0L
                }
            }
            lastPersistDurationMs = (persistedAt - persistStartElapsed).coerceAtLeast(0L)
            dbWriteVersion.incrementAndGet()
            aggregatedCache.clear()
        }

        // Dispatch single-flight Shizuku diagnostics completely outside collectMutex
        if (effectiveShizukuEnabled) {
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
                dispatchDiagnosticsSingleFlight(
                    isBackground = isBackground,
                    forceDeep = forceDeepShizuku,
                    isScreenOn = battery.isScreenOn,
                    widgetModules = widgetModules
                )
            } else {
                shizuku.refreshStatus()
            }
        }

        if (shouldPersist || cachedTotalSamples < 0L) {
            cachedTotalSamples = historyStore.getTotalSampleCount()
            val totalDurationMs = (clockElapsedMs() - startElapsed).coerceAtLeast(1L)
            cachedAvgDurationMs = historyStore.getAvgSampleDurationMs() ?: totalDurationMs.toDouble()
            cachedDbSizeKb = historyStore.getDatabaseSizeKb()
        }

        // Re-merge under stateLock after Room suspension so a disable/revoke is NEVER overwritten
        return synchronized(stateLock) {
            latestPublicBase = latestPublicBase.copy(
                selfMonitor = latestPublicBase.selfMonitor.copy(
                    totalSamplesLogged = cachedTotalSamples.coerceAtLeast(0L),
                    avgSampleDurationMs = cachedAvgDurationMs,
                    dbSizeKb = cachedDbSizeKb,
                    activeWidgetCount = activeWidgets.size,
                    lastAcquireMs = lastAcquireMs,
                    lastPersistMs = lastPersistDurationMs,
                    lastDiagMs = lastDiagDurationMs
                )
            )
            val nowElapsed = clockElapsedMs()
            mergePublicAndShizukuLocked(
                base = latestPublicBase,
                publicThermalStatus = latestPublicThermalStatus,
                nowElapsed = nowElapsed
            ).also {
                lastSampleElapsedMs = nowElapsed
                publishSnapshotsLocked(it, forceWidgetPush = forceWidgetPush, nowElapsed = nowElapsed)
            }
        }
    }

    private fun dispatchDiagnosticsSingleFlight(
        isBackground: Boolean,
        forceDeep: Boolean,
        isScreenOn: Boolean,
        widgetModules: Set<TelemetryModule>
    ) {
        synchronized(diagDispatchLock) {
            if (activeDiagJob?.isActive == true) {
                pendingFollowUpDiag = true
                if (forceDeep) {
                    pendingForceDiag.set(true)
                }
                pendingDiagBackground = pendingDiagBackground && isBackground
                return
            }
            activeDiagJob = repoScope.launch {
                try {
                    var runBg = isBackground
                    var runForce = forceDeep
                    var isFirstIteration = true
                    while (true) {
                        val batchStart = clockElapsedMs()
                        val batchGen = shizuku.currentGeneration
                        val freshScreenOn = synchronized(stateLock) { latestPublicBase.battery.isScreenOn }
                        val freshMods = if (currentFeatures.isEffectivelyWidgetsActive) {
                            cachedWidgetModules
                        } else {
                            emptySet()
                        }
                        val commands = DiagnosticDemandPlanner.planCommands(
                            isBackground = runBg,
                            activeTab = activeTab.get(),
                            placedWidgetModules = if (isFirstIteration) widgetModules else freshMods,
                            profile = currentPollingProfile,
                            isScreenOn = if (runForce) isScreenOn else freshScreenOn,
                            forceDeep = runForce,
                            nowElapsedMs = batchStart,
                            lastRunElapsedMs = lastCommandElapsedMs
                        )
                        isFirstIteration = false
                        if (commands.isNotEmpty() && effectiveShizukuEnabled) {
                            withTimeoutOrNull(DIAG_BATCH_TIMEOUT_MS) {
                                runShizukuCommands(commands, batchGen)
                            }
                            lastDiagDurationMs = (clockElapsedMs() - batchStart).coerceAtLeast(0L)
                        }
                        val hasForced = pendingForceDiag.compareAndSet(true, false)
                        val (hasFollowUp, nextBg) = synchronized(diagDispatchLock) {
                            val f = pendingFollowUpDiag
                            val bg = pendingDiagBackground
                            pendingFollowUpDiag = false
                            pendingDiagBackground = true
                            f to bg
                        }
                        if ((hasForced || hasFollowUp) && effectiveShizukuEnabled) {
                            runForce = hasForced
                            runBg = nextBg
                        } else {
                            break
                        }
                    }
                } finally {
                    synchronized(diagDispatchLock) {
                        pendingFollowUpDiag = false
                        activeDiagJob = null
                    }
                }
            }
        }
    }

    private suspend fun runShizukuCommands(
        commands: Set<DiagnosticCommand>,
        batchGen: Long
    ) {
        if (!effectiveShizukuEnabled || shizuku.currentGeneration != batchGen) return
        if (!shizuku.ensureConnected()) return
        if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return

        var anyEnrichableUpdated = false

        for (cmd in commands) {
            if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return
            val maxBytes = when (cmd) {
                DiagnosticCommand.BATTERYSTATS_CHARGED -> 256 * 1024
                DiagnosticCommand.PS_MEMORY -> 64 * 1024
                DiagnosticCommand.CPUINFO -> 64 * 1024
                DiagnosticCommand.THERMAL_SERVICE -> 96 * 1024
                DiagnosticCommand.BLUETOOTH_MANAGER -> 96 * 1024
            }
            val raw = shizuku.exec(cmd, maxBytes, expectedGeneration = batchGen) ?: continue
            if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return

            when (cmd) {
                DiagnosticCommand.THERMAL_SERVICE -> {
                    val parsed = DumpsysParsers.parseThermalService(raw)
                    if (parsed.quality == DumpsysParsers.ParseQuality.FAILED ||
                        parsed.quality == DumpsysParsers.ParseQuality.UNAVAILABLE
                    ) continue
                    val completedAt = clockElapsedMs()
                    synchronized(stateLock) {
                        if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return
                        lastCommandElapsedMs[cmd] = completedAt
                        cachedThermalStatus = parsed.thermalStatus
                        cachedThermalSensors = parsed.sensors
                        cachedCooling = parsed.coolingDevices
                        cachedThermalElapsedMs = completedAt
                        anyEnrichableUpdated = true
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = completedAt
                        )
                        publishSnapshotsLocked(merged, forceWidgetPush = false, nowElapsed = completedAt)
                    }
                }

                DiagnosticCommand.CPUINFO -> {
                    val parsed = DumpsysParsers.parseCpuInfo(raw)
                    if (parsed.quality == DumpsysParsers.ParseQuality.FAILED ||
                        parsed.quality == DumpsysParsers.ParseQuality.UNAVAILABLE
                    ) continue
                    val completedAt = clockElapsedMs()
                    synchronized(stateLock) {
                        if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return
                        lastCommandElapsedMs[cmd] = completedAt
                        cachedCpuPct = parsed.totalCpuPct
                        cachedCpuProcs = parsed.topProcesses
                        cachedCpuElapsedMs = completedAt
                        anyEnrichableUpdated = true
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = completedAt
                        )
                        publishSnapshotsLocked(merged, forceWidgetPush = false, nowElapsed = completedAt)
                    }
                }

                DiagnosticCommand.PS_MEMORY -> {
                    val parsed = DumpsysParsers.parsePsMemoryProcesses(raw)
                    if (parsed.isEmpty()) continue
                    val completedAt = clockElapsedMs()
                    synchronized(stateLock) {
                        if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return
                        lastCommandElapsedMs[cmd] = completedAt
                        cachedMemProcs = parsed
                        cachedMemProcsElapsedMs = completedAt
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = completedAt
                        )
                        publishSnapshotsLocked(merged, forceWidgetPush = false, nowElapsed = completedAt)
                    }
                }

                DiagnosticCommand.BATTERYSTATS_CHARGED -> {
                    val selfUid = myUidProvider()
                    val resolvedLabels = HashMap<Int, Pair<String, String>>()
                    val parsed = DumpsysParsers.parseBatteryStats(
                        raw = raw,
                        selfUid = selfUid,
                        uidResolver = { uid ->
                            resolvedLabels[uid] ?: synchronized(stateLock) { uidLabelCache[uid] }
                                ?: uidLabelResolver(uid).also { resolvedLabels[uid] = it }
                        }
                    )
                    if (parsed.quality == DumpsysParsers.ParseQuality.FAILED ||
                        parsed.quality == DumpsysParsers.ParseQuality.UNAVAILABLE
                    ) continue
                    val completedAt = clockElapsedMs()
                    synchronized(stateLock) {
                        if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return
                        if (uidLabelCache.size + resolvedLabels.size > 512) {
                            uidLabelCache.clear()
                        }
                        uidLabelCache.putAll(resolvedLabels)
                        lastCommandElapsedMs[cmd] = completedAt
                        cachedBreakdown = parsed.breakdown
                        cachedBreakdownElapsedMs = completedAt
                        cachedAppDrain = parsed.appEntries
                        cachedAppDrainElapsedMs = completedAt
                        anyEnrichableUpdated = true
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = completedAt
                        )
                        publishSnapshotsLocked(merged, forceWidgetPush = false, nowElapsed = completedAt)
                    }
                }

                DiagnosticCommand.BLUETOOTH_MANAGER -> {
                    val parsed = DumpsysParsers.parseBluetoothBattery(raw)
                    val completedAt = clockElapsedMs()
                    synchronized(stateLock) {
                        if (!effectiveShizukuEnabled || !shizuku.canPublishForGeneration(batchGen)) return
                        lastCommandElapsedMs[cmd] = completedAt
                        cachedBluetooth = parsed
                        cachedBluetoothElapsedMs = completedAt
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = completedAt
                        )
                        publishSnapshotsLocked(merged, forceWidgetPush = false, nowElapsed = completedAt)
                    }
                }
            }
        }

        if (anyEnrichableUpdated &&
            currentFeatures.isEffectivelyHistoryActive &&
            effectiveShizukuEnabled &&
            shizuku.canPublishForGeneration(batchGen)
        ) {
            data class EnrichPayload(
                val ids: PersistedSampleIds,
                val cpuLoadPct: Double,
                val cpuValid: Boolean,
                val skinTempC: Double,
                val socTempC: Double,
                val thermalStatus: Int,
                val selfBatteryMah: Double?
            )
            val payload = synchronized(stateLock) {
                if (!currentFeatures.isEffectivelyHistoryActive ||
                    !effectiveShizukuEnabled ||
                    !shizuku.canPublishForGeneration(batchGen)
                ) {
                    null
                } else {
                    val ids = lastPersistedIds
                    val nowElapsed = clockElapsedMs()
                    if (ids != null && (nowElapsed - lastPersistedElapsedMs) in 0..ENRICH_WINDOW_MS) {
                        val merged = mergePublicAndShizukuLocked(
                            base = latestPublicBase,
                            publicThermalStatus = latestPublicThermalStatus,
                            nowElapsed = nowElapsed
                        )
                        val battTemp = merged.battery.tempC
                        val skinTemp = merged.thermalSensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }?.tempC
                            ?: battTemp
                        val socTemp = merged.thermalSensors.firstOrNull { it.rawName == "soc_therm" }?.tempC
                            ?: merged.thermalSensors.firstOrNull { it.rawName == "BIG" }?.tempC
                            ?: battTemp
                        EnrichPayload(
                            ids = ids,
                            cpuLoadPct = merged.measuredCpuLoadPct ?: 0.0,
                            cpuValid = merged.measuredCpuLoadPct != null,
                            skinTempC = skinTemp,
                            socTempC = socTemp,
                            thermalStatus = merged.thermalStatus,
                            selfBatteryMah = merged.selfMonitor.selfBatteryMah
                        )
                    } else {
                        null
                    }
                }
            }
            if (payload != null) {
                runCatching {
                    historyStore.enrichPersistedSample(
                        ids = payload.ids,
                        cpuLoadPct = payload.cpuLoadPct,
                        cpuValid = payload.cpuValid,
                        skinTempC = payload.skinTempC,
                        socTempC = payload.socTempC,
                        thermalStatus = payload.thermalStatus,
                        selfBatteryMah = payload.selfBatteryMah
                    )
                    dbWriteVersion.incrementAndGet()
                    aggregatedCache.clear()
                }
            }
        }
    }

    suspend fun getAggregatedStats(window: TimeWindow, maxPoints: Int = 36): AggregatedStats =
        withContext(Dispatchers.IO) {
            val cacheKey = window to maxPoints
            val nowElapsed = clockElapsedMs()
            val startVersion = dbWriteVersion.get()
            aggregatedCache[cacheKey]?.let { entry ->
                if (entry.dbVersion == startVersion &&
                    (nowElapsed - entry.cachedAtElapsedMs) in 0..AGGREGATION_CACHE_MS
                ) {
                    return@withContext entry.stats
                }
            }

            val flightKey = Triple(window, maxPoints, startVersion)
            val deferred = aggFlightMutex.withLock {
                inFlightAggs[flightKey]?.takeIf { it.isActive } ?: repoScope.async {
                    val nowWall = clockWallMs()
                    val history = historyStore.getWindowHistorySnapshot(window, nowWall)
                    val capacity = _liveSnapshot.value.battery.designCapacityMah
                    val computed = AggregationEngine.compute(
                        window = window,
                        samples = history.samples,
                        selfMetrics = history.selfMetrics,
                        designCapacityMah = capacity,
                        maxChartPoints = maxPoints,
                        isFallbackSinceCharge = history.isFallbackSinceCharge
                    )
                    // Only populate cache if no newer DB write superseded startVersion
                    if (dbWriteVersion.get() == startVersion) {
                        aggregatedCache[cacheKey] = CachedAgg(
                            cachedAtElapsedMs = clockElapsedMs(),
                            dbVersion = startVersion,
                            stats = computed
                        )
                    }
                    computed
                }.also { created ->
                    inFlightAggs[flightKey] = created
                    created.invokeOnCompletion { inFlightAggs.remove(flightKey, created) }
                }
            }
            deferred.await()
        }

    fun invalidateWidgetCaches() {
        lastWidgetIdsCheckMs = 0L
        lastWidgetModulesCheckMs = 0L
        cachedWidgetModules = emptySet()
    }

    fun getAllActiveWidgetIds(forceRefresh: Boolean = false): List<Pair<Int, String>> {
        val nowMs = clockElapsedMs()
        if (!forceRefresh && lastWidgetIdsCheckMs > 0L && (nowMs - lastWidgetIdsCheckMs) < WIDGETS_CACHE_MS) {
            return cachedActiveWidgets
        }
        val result = activeWidgetsProvider()
        cachedActiveWidgets = result
        lastWidgetIdsCheckMs = nowMs
        if (forceRefresh) {
            lastWidgetModulesCheckMs = 0L
            cachedWidgetModules = emptySet()
        }
        return result
    }

    private suspend fun refreshWidgetModulesIfNeeded(activeWidgets: List<Pair<Int, String>>): Set<TelemetryModule> {
        if (activeWidgets.isEmpty()) {
            cachedWidgetModules = emptySet()
            lastWidgetModulesCheckMs = clockElapsedMs()
            return emptySet()
        }
        val nowMs = clockElapsedMs()
        if (lastWidgetModulesCheckMs > 0L && (nowMs - lastWidgetModulesCheckMs) < WIDGETS_CACHE_MS) {
            return cachedWidgetModules
        }
        val mods = linkedSetOf<TelemetryModule>()
        for ((id, sizeClass) in activeWidgets) {
            val cfg = try {
                prefs.getWidgetConfig(id, sizeClass)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: continue
            // Plan strictly for modules that are visibly rendered on the widget
            mods += cfg.displayedModules()
        }
        cachedWidgetModules = mods
        lastWidgetModulesCheckMs = nowMs
        return mods
    }

    companion object {
        private const val PERSIST_INTERVAL_MS = 45_000L
        private const val PRUNE_INTERVAL_MS = 6 * 60 * 60_000L
        private const val RETENTION_MS = 7L * 24 * 60 * 60_000L
        private const val AGGREGATION_CACHE_MS = 60_000L
        private const val WIDGETS_CACHE_MS = 15_000L
        private const val WIDGET_FLOW_MIN_INTERVAL_MS = 15_000L
        private const val ENRICH_WINDOW_MS = 10_000L
        private const val STALE_FAST_DIAG_MS = 180_000L
        private const val STALE_HEAVY_DIAG_MS = 20 * 60_000L
        private const val DIAG_BATCH_TIMEOUT_MS = 6_000L

        private suspend fun refreshAllWidgets(context: Context) {
            for (action in listOf<suspend () -> Unit>(
                { PixelStatsCompactWidget().updateAll(context) },
                { PixelStatsMediumWidget().updateAll(context) },
                { PixelStatsLargeWidget().updateAll(context) }
            )) {
                try {
                    action()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort refresh isolated per size class
                }
            }
        }

        private fun queryActiveWidgetIds(context: Context): List<Pair<Int, String>> {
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

        private fun resolveAndroidUidLabel(context: Context, uid: Int): Pair<String, String> = when (uid) {
            0 -> "android.root" to "Android OS (Root)"
            1000 -> "android.system" to "Android System"
            1001 -> "com.android.phone" to "Phone / Radio"
            1002 -> "com.android.bluetooth" to "Bluetooth"
            1010 -> "android.wifi" to "Wi-Fi Subsystem"
            2000 -> "com.android.shell" to "ADB Shell / Shizuku"
            else -> {
                val pm = context.packageManager
                val pkgs = try {
                    pm.getPackagesForUid(uid)
                } catch (_: Throwable) {
                    null
                }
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
    }
}
