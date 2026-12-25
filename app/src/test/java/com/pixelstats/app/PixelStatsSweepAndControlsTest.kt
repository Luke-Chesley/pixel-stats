package com.pixelstats.app

import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.pixelstats.app.data.PersistedSampleIds
import com.pixelstats.app.data.PublicTelemetrySource
import com.pixelstats.app.data.TelemetryHistoryStore
import com.pixelstats.app.data.TelemetryRepository
import com.pixelstats.app.data.collector.PowerMonitorAggregator
import com.pixelstats.app.data.collector.RailPollCoordinator
import com.pixelstats.app.data.collector.SelfHealthReading
import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.db.WindowHistorySnapshot
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.data.prefs.TelemetryPreferences
import com.pixelstats.app.data.shizuku.DiagnosticCommand
import com.pixelstats.app.data.shizuku.ShizukuBridge
import com.pixelstats.app.data.shizuku.ShizukuRuntime
import com.pixelstats.app.domain.BatterySnapshot
import com.pixelstats.app.domain.FeatureControlState
import com.pixelstats.app.domain.MemorySnapshot
import com.pixelstats.app.domain.NetworkSnapshot
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.PowerRailReading
import com.pixelstats.app.domain.ShizukuStatus
import com.pixelstats.app.domain.StorageSnapshot
import com.pixelstats.app.domain.SubsystemPowerSlice
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.domain.WidgetAggregation
import com.pixelstats.app.domain.WidgetChartType
import com.pixelstats.app.domain.WidgetConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PixelStatsSweepAndControlsTest {

    private class FakeShellService(
        private val onCommand: (Int, Int) -> String
    ) : IShellService {
        private val proxyBinder: IBinder = java.lang.reflect.Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "pingBinder", "isBinderAlive" -> true
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                "toString" -> "FakeSweepIBinder"
                else -> null
            }
        } as IBinder

        override fun runDiagnostic(diagnosticId: Int, maxBytes: Int): String = onCommand(diagnosticId, maxBytes)
        override fun getUid(): Int = 2000
        override fun destroy() = Unit
        override fun asBinder(): IBinder = proxyBinder
    }

    private class FakeShizukuRuntime(
        @Volatile var binderAlive: Boolean = true,
        @Volatile var permissionGranted: Boolean = true,
        var onBind: (ServiceConnection) -> Unit = {}
    ) : ShizukuRuntime {
        val bindCalls = AtomicInteger(0)
        val unbindCalls = AtomicInteger(0)
        val services = mutableMapOf<IBinder?, IShellService>()

        override fun addListeners(
            onBinderReceived: () -> Unit,
            onBinderDead: () -> Unit,
            onPermissionResult: (Int, Int) -> Unit
        ) = Unit

        override fun pingBinder(): Boolean = binderAlive
        override fun isPreV11(): Boolean = false
        override fun checkSelfPermission(): Int =
            if (permissionGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        override fun requestPermission(requestCode: Int) = Unit
        override fun bindUserService(connection: ServiceConnection) {
            bindCalls.incrementAndGet()
            onBind(connection)
        }
        override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {
            unbindCalls.incrementAndGet()
        }
        override fun toShellService(binder: IBinder?): IShellService? = services[binder]
        override fun isServiceAlive(service: IShellService): Boolean = binderAlive
        override fun isAnyShizukuInstalled(): Boolean = true
    }

    private class CountingPublicSource : PublicTelemetrySource {
        val batteryCalls = AtomicInteger(0)
        val railCalls = AtomicInteger(0)
        val resetCalls = AtomicInteger(0)

        override fun readBattery(): BatterySnapshot {
            batteryCalls.incrementAndGet()
            return BatterySnapshot(
                levelPct = 76,
                voltageMv = 3950,
                currentUa = 400_000L,
                powerMw = 1580.0,
                tempC = 31.0,
                isCharging = false,
                isScreenOn = true,
                currentAvailable = true
            )
        }

        override suspend fun readPowerMonitors(forceRefresh: Boolean): PowerMonitorAggregator.AggregateResult {
            railCalls.incrementAndGet()
            return PowerMonitorAggregator.AggregateResult(
                rails = listOf(PowerRailReading("S13M_VDD_CPU0", "CPU Little (CL0)", "CPU", 10_000L, 420.0, hasLiveDelta = true)),
                slices = listOf(SubsystemPowerSlice("CPU", 420.0, 100.0, 1)),
                isWarmingUp = false,
                intervalSec = 15.0
            )
        }

        override fun readThermalHeadroom(): Pair<Int, Float?> = 1 to 0.42f
        override fun readHeadroomUtilization(): Pair<Double?, Double?> = 65.0 to 70.0
        override fun readMemory() = MemorySnapshot(totalMb = 12000, usedMb = 6200, availableMb = 5800, pressurePct = 51.6)
        override fun readStorage() = StorageSnapshot(totalGb = 256.0, usedGb = 96.0, freeGb = 160.0, usedPct = 37.5)
        override fun readNetwork() = NetworkSnapshot(transport = "Wi-Fi", rxBytesPerSec = 4096L, txBytesPerSec = 1024L)
        override fun readSelfHealthStats(forceRefresh: Boolean) = SelfHealthReading(processCpuMs = 200L, uidCpuMs = 250L, uidWakelockMs = 10L)
        override fun resetStatefulCaches() {
            resetCalls.incrementAndGet()
        }
    }

    private class EnrichableHistoryStore : TelemetryHistoryStore {
        val samples = CopyOnWriteArrayList<TelemetrySampleEntity>()
        val selfMetrics = CopyOnWriteArrayList<SelfMetricEntity>()
        val nextSampleId = AtomicLong(1L)
        val nextSelfId = AtomicLong(1L)

        override suspend fun recordSampleAndSelfMetric(
            sample: TelemetrySampleEntity,
            pruneCutoffMs: Long?,
            buildSelfMetric: () -> SelfMetricEntity
        ): PersistedSampleIds {
            val sId = nextSampleId.getAndIncrement()
            val mId = nextSelfId.getAndIncrement()
            samples += sample.copy(id = sId)
            selfMetrics += buildSelfMetric().copy(id = mId)
            return PersistedSampleIds(sampleId = sId, selfMetricId = mId)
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
            val sIdx = samples.indexOfFirst { it.id == ids.sampleId }
            if (sIdx >= 0) {
                samples[sIdx] = samples[sIdx].copy(
                    cpuLoadPct = cpuLoadPct,
                    cpuValid = cpuValid,
                    skinTempC = skinTempC,
                    socTempC = socTempC,
                    thermalStatus = thermalStatus
                )
            }
            val mIdx = selfMetrics.indexOfFirst { it.id == ids.selfMetricId }
            if (mIdx >= 0 && selfBatteryMah != null) {
                selfMetrics[mIdx] = selfMetrics[mIdx].copy(selfBatteryMah = selfBatteryMah)
            }
        }

        override suspend fun getWindowHistorySnapshot(window: TimeWindow, nowWallMs: Long) =
            WindowHistorySnapshot(samples.toList(), selfMetrics.toList(), isFallbackSinceCharge = false)

        override suspend fun getTotalSampleCount(): Long = samples.size.toLong()
        override suspend fun getAvgSampleDurationMs(): Double? = selfMetrics.map { it.sampleDurationMs }.takeIf { it.isNotEmpty() }?.average()
        override fun getDatabaseSizeKb(): Long = 16L
    }

    private class FakeFeaturePreferences(
        initialFeatures: FeatureControlState = FeatureControlState(),
        initialProfile: PollingProfile = PollingProfile.BALANCED,
        var widgetConfigs: Map<Int, WidgetConfig> = emptyMap()
    ) : TelemetryPreferences {
        private val featuresFlow = MutableStateFlow(initialFeatures)
        override val pollingProfile: Flow<PollingProfile> = MutableStateFlow(initialProfile)
        override val featureControls: Flow<FeatureControlState> = featuresFlow
        override val shizukuEnabled: Flow<Boolean> = featuresFlow.map { it.shizukuEnabled }

        override suspend fun setPollingProfile(profile: PollingProfile) = Unit
        override suspend fun setMasterEnabled(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(masterEnabled = enabled)
        }
        override suspend fun setBackgroundSyncEnabled(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(backgroundSyncEnabled = enabled)
        }
        override suspend fun setHistoryLoggingEnabled(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(historyLoggingEnabled = enabled)
        }
        override suspend fun setOdpmRailsEnabled(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(odpmRailsEnabled = enabled)
        }
        override suspend fun setShizukuEnabled(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(shizukuEnabled = enabled)
        }
        override suspend fun setWidgetUpdatesEnabled(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(widgetUpdatesEnabled = enabled)
        }
        override suspend fun setAllOptionalFeatures(enabled: Boolean) {
            featuresFlow.value = featuresFlow.value.copy(
                masterEnabled = if (enabled) true else featuresFlow.value.masterEnabled,
                backgroundSyncEnabled = enabled,
                historyLoggingEnabled = enabled,
                odpmRailsEnabled = enabled,
                shizukuEnabled = enabled,
                widgetUpdatesEnabled = enabled
            )
        }
        override suspend fun getWidgetConfig(appWidgetId: Int, defaultSizeClass: String): WidgetConfig =
            widgetConfigs[appWidgetId] ?: WidgetConfig(appWidgetId = appWidgetId, sizeClass = defaultSizeClass)
    }

    @Test
    fun `master switch completely stops collectors, Shizuku binds, DB writes, and clears live caches`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(50_000L)
            val prefs = FakeFeaturePreferences(FeatureControlState())
            val source = CountingPublicSource()
            val history = EnrichableHistoryStore()
            val runtime = FakeShizukuRuntime()
            val service = FakeShellService { id, _ ->
                when (DiagnosticCommand.fromId(id)) {
                    DiagnosticCommand.THERMAL_SERVICE -> "Thermal Status: 2\nCurrent temperatures from HAL:\nTemperature{mValue=38.5, mType=3, mName=VIRTUAL-SKIN, mStatus=1}"
                    else -> ""
                }
            }
            val binder = service.asBinder()
            runtime.services[binder] = service
            runtime.onBind = { conn -> conn.onServiceConnected(null, binder) }

            val bridge = ShizukuBridge(runtime, { clock.get() }, scope, bindTimeoutMs = 1_500L, execTimeoutMs = 1_500L)
            val repo = TelemetryRepository(
                prefs = prefs,
                shizuku = bridge,
                publicSource = source,
                historyStore = history,
                activeWidgetsProvider = { emptyList() },
                uidLabelResolver = { uid -> "uid.$uid" to "UID $uid" },
                onRefreshWidgets = {},
                myUidProvider = { 10_331 },
                clockElapsedMs = { clock.get() },
                clockWallMs = { 1_700_000_000_000L },
                repoScope = scope
            )

            // Warm up with master enabled
            val live = repo.collectSample(forceDeepShizuku = true, persistToDb = true, isBackground = false)
            repo.awaitActiveDiagnostics(2_000L)
            assertTrue(live.monitoringEnabled)
            assertTrue(source.batteryCalls.get() > 0)
            assertTrue(source.railCalls.get() > 0)
            assertEquals(1, history.samples.size)

            // Turn Master Completely Off
            repo.setMasterEnabledPreference(false)
            val batteryBeforeOff = source.batteryCalls.get()
            val railsBeforeOff = source.railCalls.get()
            val bindsBeforeOff = runtime.bindCalls.get()
            val samplesBeforeOff = history.samples.size
            val resetsBeforeOff = source.resetCalls.get()

            assertTrue(resetsBeforeOff >= 1)
            val offSnap1 = repo.collectSample(forceDeepShizuku = true, persistToDb = true, isBackground = false)
            val offSnap2 = repo.collectSampleIfStale(maxAgeMs = 0L, isBackground = true)

            assertFalse(offSnap1.monitoringEnabled)
            assertFalse(offSnap2.monitoringEnabled)
            assertEquals(ShizukuStatus.DISABLED, offSnap1.shizukuStatus)
            assertTrue(offSnap1.rails.isEmpty())
            assertTrue(offSnap1.thermalSensors.isEmpty())
            assertEquals(null, offSnap1.cpuHeadroomPct)
            assertEquals(batteryBeforeOff, source.batteryCalls.get())
            assertEquals(railsBeforeOff, source.railCalls.get())
            assertEquals(bindsBeforeOff, runtime.bindCalls.get())
            assertEquals(samplesBeforeOff, history.samples.size)

            // Re-enable Master and confirm telemetry resumes cleanly
            repo.setMasterEnabledPreference(true)
            val resumed = repo.collectSample(forceDeepShizuku = false, persistToDb = false, isBackground = false)
            assertTrue(resumed.monitoringEnabled)
            assertTrue(source.batteryCalls.get() > batteryBeforeOff)
            assertTrue(source.railCalls.get() > railsBeforeOff)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `individual feature toggles gate ODPM, DB writes, and background widget Shizuku demand`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(200_000L)
            val prefs = FakeFeaturePreferences(
                initialFeatures = FeatureControlState(
                    masterEnabled = true,
                    backgroundSyncEnabled = true,
                    historyLoggingEnabled = false,
                    odpmRailsEnabled = false,
                    shizukuEnabled = true,
                    widgetUpdatesEnabled = false
                ),
                widgetConfigs = mapOf(
                    42 to WidgetConfig(42, "compact", TelemetryModule.THERMALS, chartType = WidgetChartType.SPARKLINE)
                )
            )
            val source = CountingPublicSource()
            val history = EnrichableHistoryStore()
            val runtime = FakeShizukuRuntime()
            val bridge = ShizukuBridge(runtime, { clock.get() }, scope, bindTimeoutMs = 1_000L, execTimeoutMs = 1_000L)

            val repo = TelemetryRepository(
                prefs = prefs,
                shizuku = bridge,
                publicSource = source,
                historyStore = history,
                activeWidgetsProvider = { listOf(42 to "compact") },
                uidLabelResolver = { uid -> "uid.$uid" to "UID $uid" },
                onRefreshWidgets = {},
                myUidProvider = { 10_331 },
                clockElapsedMs = { clock.get() },
                clockWallMs = { 1_700_000_000_000L },
                repoScope = scope
            )

            // Background poll with ODPM off, History off, Widgets off
            val snap = repo.collectSample(forceDeepShizuku = false, persistToDb = true, isBackground = true)
            repo.awaitActiveDiagnostics(1_000L)

            assertTrue(snap.monitoringEnabled)
            assertEquals(1, source.batteryCalls.get())
            assertEquals(0, source.railCalls.get())
            assertTrue(snap.rails.isEmpty())
            assertEquals(0, history.samples.size)
            assertEquals(0, runtime.bindCalls.get())

            // Turning all optional features off preserves masterEnabled while shutting optional subsystems
            repo.setAllOptionalFeaturesPreference(false)
            val minimal = repo.collectSample(forceDeepShizuku = false, persistToDb = true, isBackground = false)
            assertTrue(minimal.monitoringEnabled)
            assertEquals(ShizukuStatus.DISABLED, minimal.shizukuStatus)
            assertEquals(0, source.railCalls.get())
            assertEquals(0, history.samples.size)

            // Turning all optional features on re-enables ODPM & DB logging
            repo.setAllOptionalFeaturesPreference(true)
            val full = repo.collectSample(forceDeepShizuku = false, persistToDb = true, isBackground = true)
            assertTrue(full.rails.isNotEmpty())
            assertEquals(1, history.samples.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `background diagnostics enrich recently persisted sample and mid-flight tab switch triggers follow-up`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(100_000L)
            val prefs = FakeFeaturePreferences(
                initialFeatures = FeatureControlState(),
                widgetConfigs = mapOf(
                    1 to WidgetConfig(1, "compact", TelemetryModule.CPU, chartType = WidgetChartType.SPARKLINE),
                    2 to WidgetConfig(2, "compact", TelemetryModule.THERMALS, chartType = WidgetChartType.SPARKLINE)
                )
            )
            val source = CountingPublicSource()
            val history = EnrichableHistoryStore()
            val executedCmds = CopyOnWriteArrayList<DiagnosticCommand>()
            val firstCmdStarted = CompletableDeferred<Unit>()
            val releaseFirstCmd = CompletableDeferred<Unit>()
            val runtime = FakeShizukuRuntime()
            val service = FakeShellService { id, _ ->
                val cmd = DiagnosticCommand.fromId(id)!!
                executedCmds += cmd
                if (cmd == DiagnosticCommand.THERMAL_SERVICE && executedCmds.size == 1) {
                    firstCmdStarted.complete(Unit)
                    runBlocking { releaseFirstCmd.await() }
                }
                when (cmd) {
                    DiagnosticCommand.THERMAL_SERVICE -> """
                        Thermal Status: 2
                        Current temperatures from HAL:
                          Temperature{mValue=39.2, mType=3, mName=VIRTUAL-SKIN, mStatus=1}
                          Temperature{mValue=44.5, mType=-1, mName=soc_therm, mStatus=1}
                    """.trimIndent()
                    DiagnosticCommand.CPUINFO -> """
                        CPU usage from 5000ms to 0ms ago:
                          +24.5% 18421/com.example.newproc: 20% user + 4.5% kernel
                        29% TOTAL: 22% user + 7% kernel
                    """.trimIndent()
                    DiagnosticCommand.PS_MEMORY -> """
                          PID   RSS ARGS
                         2145 348160 com.android.systemui
                    """.trimIndent()
                    else -> ""
                }
            }
            val binder = service.asBinder()
            runtime.services[binder] = service
            runtime.onBind = { conn -> conn.onServiceConnected(null, binder) }

            val bridge = ShizukuBridge(runtime, { clock.get() }, scope, bindTimeoutMs = 2_000L, execTimeoutMs = 2_000L)
            val repo = TelemetryRepository(
                prefs = prefs,
                shizuku = bridge,
                publicSource = source,
                historyStore = history,
                activeWidgetsProvider = { listOf(1 to "compact", 2 to "compact") },
                uidLabelResolver = { uid -> "uid.$uid" to "UID $uid" },
                onRefreshWidgets = {},
                myUidProvider = { 10_331 },
                clockElapsedMs = { clock.get() },
                clockWallMs = { 1_700_000_000_000L },
                repoScope = scope
            )

            // Tab 0 starts foreground diagnostic batch; while paused inside THERMAL_SERVICE, switch to Tab 2
            repo.setActiveTab(0)
            repo.collectSample(forceDeepShizuku = false, persistToDb = true, isBackground = false)
            withTimeout(2_000L) { firstCmdStarted.await() }

            repo.setActiveTab(2)
            repo.collectSample(forceDeepShizuku = false, persistToDb = false, isBackground = false)
            releaseFirstCmd.complete(Unit)
            repo.awaitActiveDiagnostics(3_000L)

            // Tab 2's PS_MEMORY must have run via the follow-up iteration without forceDeep
            assertTrue("Expected PS_MEMORY follow-up after tab switch, got $executedCmds", DiagnosticCommand.PS_MEMORY in executedCmds)

            // Recently persisted sample must be enriched with valid CPU & VIRTUAL-SKIN temperature
            assertEquals(1, history.samples.size)
            val enriched = history.samples.first()
            assertTrue("Expected enriched cpuValid=true", enriched.cpuValid)
            assertEquals(29.0, enriched.cpuLoadPct, 0.01)
            assertEquals(39.2, enriched.skinTempC, 0.01)
            assertEquals(44.5, enriched.socTempC, 0.01)
            assertEquals(2, enriched.thermalStatus)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `WidgetConfig needsAggregatedStats, +CPU parser, proc meminfo scanner, and RailPollCoordinator reset`() = runBlocking {
        // Non-history widgets skip Room queries
        assertFalse(WidgetConfig(1, "compact", TelemetryModule.BATTERY, chartType = WidgetChartType.GAUGE, aggregation = WidgetAggregation.LIVE).needsAggregatedStats())
        assertFalse(WidgetConfig(2, "compact", TelemetryModule.STORAGE, chartType = WidgetChartType.STAT_GRID).needsAggregatedStats())
        assertFalse(WidgetConfig(3, "compact", TelemetryModule.BLUETOOTH, chartType = WidgetChartType.GAUGE).needsAggregatedStats())
        assertFalse(WidgetConfig(4, "compact", TelemetryModule.POWER_RAILS, chartType = WidgetChartType.RAIL_STACK).needsAggregatedStats())
        assertFalse(WidgetConfig(5, "compact", TelemetryModule.APP_DRAIN, chartType = WidgetChartType.BAR).needsAggregatedStats())

        // History-dependent widgets require aggregated stats
        assertTrue(WidgetConfig(6, "compact", TelemetryModule.BATTERY, chartType = WidgetChartType.SPARKLINE).needsAggregatedStats())
        assertTrue(WidgetConfig(7, "compact", TelemetryModule.BATTERY, chartType = WidgetChartType.GAUGE, aggregation = WidgetAggregation.TOTAL).needsAggregatedStats())
        assertTrue(WidgetConfig(8, "compact", TelemetryModule.POWER, chartType = WidgetChartType.GAUGE).needsAggregatedStats())
        assertTrue(WidgetConfig(9, "medium", TelemetryModule.STORAGE, chartType = WidgetChartType.STAT_GRID, showScreenSplit = true).needsAggregatedStats())

        // +CPU% newly spawned process row is captured
        val cpu = DumpsysParsers.parseCpuInfo(
            """
              +24.5% 18421/com.pixelstats.worker: 18% user + 6.5% kernel
              -5.0% 9999/dead.proc: 3% user + 2% kernel
            31% TOTAL: 23% user + 8% kernel
            """.trimIndent()
        )
        assertEquals(31.0, cpu.totalCpuPct!!, 0.01)
        assertEquals(1, cpu.topProcesses.size)
        assertEquals("com.pixelstats.worker", cpu.topProcesses.first().name)
        assertEquals(24.5, cpu.topProcesses.first().cpuPct, 0.01)

        // Fast zero-regex /proc/meminfo parser
        val mem = DumpsysParsers.parseProcMemInfo(
            """
            MemTotal:       16384000 kB
            MemFree:         2048000 kB
            MemAvailable:    8192000 kB
            SwapTotal:       4096000 kB
            SwapFree:        3072000 kB
            Dirty:               120 kB
            """.trimIndent()
        )
        assertEquals(16_000L, mem.totalMb)
        assertEquals(8_000L, mem.availableMb)
        assertEquals(4_000L, mem.swapTotalMb)
        assertEquals(1_000L, mem.swapUsedMb)

        // RailPollCoordinator.reset() drops cached live watts immediately
        val coord = RailPollCoordinator<String>()
        val discover: suspend () -> List<String> = { listOf("S13M_VDD_CPU0") }
        var step = 0
        val read: suspend (List<String>) -> List<PowerMonitorAggregator.RawMonitorReading> = {
            step++
            listOf(PowerMonitorAggregator.RawMonitorReading("S13M_VDD_CPU0", false, step * 10_000_000L, step * 15_000L))
        }
        coord.poll(15_000L, false, discover, read)
        val live = coord.poll(30_000L, false, discover, read)
        assertFalse(live.isWarmingUp)
        assertTrue(live.slices.isNotEmpty())

        coord.reset()
        val afterReset = coord.poll(31_000L, false, discover, read)
        assertTrue(afterReset.isWarmingUp)
        assertTrue(afterReset.slices.isEmpty())
        assertNotNull(afterReset.rails)
    }
}
