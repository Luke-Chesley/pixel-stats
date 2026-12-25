package com.pixelstats.app

import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.datastore.preferences.core.preferencesOf
import com.pixelstats.app.data.DiagnosticDemandPlanner
import com.pixelstats.app.data.PublicTelemetrySource
import com.pixelstats.app.data.TelemetryHistoryStore
import com.pixelstats.app.data.TelemetryRepository
import com.pixelstats.app.data.collector.PowerMonitorAggregator
import com.pixelstats.app.data.collector.RailPollCoordinator
import com.pixelstats.app.data.collector.SelfHealthReading
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.db.WindowHistorySnapshot
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.prefs.TelemetryPreferences
import com.pixelstats.app.data.shizuku.CallerVerifier
import com.pixelstats.app.data.shizuku.DiagnosticCommand
import com.pixelstats.app.data.shizuku.DiagnosticOutputFilter
import com.pixelstats.app.data.shizuku.ShizukuBridge
import com.pixelstats.app.data.shizuku.ShizukuRuntime
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.BatterySnapshot
import com.pixelstats.app.domain.MemorySnapshot
import com.pixelstats.app.domain.NetworkSnapshot
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.ShizukuStatus
import com.pixelstats.app.domain.StorageSnapshot
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.domain.WidgetAggregation
import com.pixelstats.app.domain.WidgetChartType
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.widget.WidgetDataBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PixelStatsRecheckRegressionTest {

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
                "toString" -> "FakeIBinder"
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
        var onBind: (ServiceConnection) -> Unit = {},
        var onUnbind: (ServiceConnection) -> Unit = {}
    ) : ShizukuRuntime {
        val bindCalls = AtomicInteger(0)
        val unbindCalls = AtomicInteger(0)
        var onDeadListener: (() -> Unit)? = null
        var onPermissionListener: ((Int, Int) -> Unit)? = null
        val services = mutableMapOf<IBinder?, IShellService>()

        override fun addListeners(
            onBinderReceived: () -> Unit,
            onBinderDead: () -> Unit,
            onPermissionResult: (Int, Int) -> Unit
        ) {
            onDeadListener = onBinderDead
            onPermissionListener = onPermissionResult
        }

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
            onUnbind(connection)
        }

        override fun toShellService(binder: IBinder?): IShellService? = services[binder]
        override fun isServiceAlive(service: IShellService): Boolean = binderAlive
        override fun isAnyShizukuInstalled(): Boolean = true
    }

    private class FakePublicSource(
        var thermalStatus: Int = 2,
        var battery: BatterySnapshot = BatterySnapshot(
            levelPct = 80,
            voltageMv = 3900,
            currentUa = 500_000L,
            powerMw = 1950.0,
            tempC = 32.0,
            isCharging = false,
            isScreenOn = true,
            currentAvailable = true
        )
    ) : PublicTelemetrySource {
        override fun readBattery(): BatterySnapshot = battery
        override suspend fun readPowerMonitors(forceRefresh: Boolean) = PowerMonitorAggregator.EMPTY
        override fun readThermalHeadroom(): Pair<Int, Float?> = thermalStatus to 0.5f
        override fun readHeadroomUtilization(): Pair<Double?, Double?> = 40.0 to 50.0
        override fun readMemory() = MemorySnapshot(totalMb = 12000, usedMb = 6000, availableMb = 6000, pressurePct = 50.0)
        override fun readStorage() = StorageSnapshot(totalGb = 256.0, usedGb = 100.0, freeGb = 156.0, usedPct = 39.0)
        override fun readNetwork() = NetworkSnapshot(transport = "Wi-Fi", rxBytesPerSec = 1024L, txBytesPerSec = 512L)
        override fun readSelfHealthStats(forceRefresh: Boolean) = SelfHealthReading(processCpuMs = 150L, uidCpuMs = null, uidWakelockMs = null)
    }

    private class FakeHistoryStore(
        private val onRecord: suspend () -> Unit = {}
    ) : TelemetryHistoryStore {
        val recordedSamples = mutableListOf<TelemetrySampleEntity>()
        val recordedSelf = mutableListOf<SelfMetricEntity>()

        override suspend fun recordSampleAndSelfMetric(
            sample: TelemetrySampleEntity,
            pruneCutoffMs: Long?,
            buildSelfMetric: () -> SelfMetricEntity
        ): com.pixelstats.app.data.PersistedSampleIds {
            onRecord()
            recordedSamples += sample
            recordedSelf += buildSelfMetric()
            return com.pixelstats.app.data.PersistedSampleIds(
                sampleId = recordedSamples.size.toLong(),
                selfMetricId = recordedSelf.size.toLong()
            )
        }

        override suspend fun getWindowHistorySnapshot(window: TimeWindow, nowWallMs: Long) =
            WindowHistorySnapshot(recordedSamples.toList(), recordedSelf.toList(), isFallbackSinceCharge = false)

        override suspend fun getTotalSampleCount(): Long = recordedSamples.size.toLong()
        override suspend fun getAvgSampleDurationMs(): Double? = recordedSelf.map { it.sampleDurationMs }.takeIf { it.isNotEmpty() }?.average()
        override fun getDatabaseSizeKb(): Long = 24L
    }

    private class FakePreferences(
        override val pollingProfile: Flow<PollingProfile>,
        override val shizukuEnabled: Flow<Boolean>,
        var widgetConfigs: Map<Int, WidgetConfig> = emptyMap()
    ) : TelemetryPreferences {
        override suspend fun setPollingProfile(profile: PollingProfile) = Unit
        override suspend fun setShizukuEnabled(enabled: Boolean) {
            if (shizukuEnabled is MutableStateFlow<Boolean>) {
                shizukuEnabled.value = enabled
            }
        }
        override suspend fun getWidgetConfig(appWidgetId: Int, defaultSizeClass: String): WidgetConfig =
            widgetConfigs[appWidgetId] ?: WidgetConfig(appWidgetId = appWidgetId, sizeClass = defaultSizeClass)
    }

    @Test
    fun `item 1 failed initial DataStore read keeps Shizuku disabled and unchanged true keeps backoff`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(1_000L)
            val runtime = FakeShizukuRuntime(binderAlive = true, permissionGranted = true)
            val bridge = ShizukuBridge(runtime = runtime, clockElapsedMs = { clock.get() }, bridgeScope = scope, bindTimeoutMs = 200L, execTimeoutMs = 200L)
            val releaseInitialRead = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)
            val shizukuFlow = flow {
                val n = attempts.incrementAndGet()
                if (n == 1) {
                    releaseInitialRead.await()
                    throw IOException("simulated DataStore corruption")
                }
                emit(false)
            }
            val repo = TelemetryRepository(
                prefs = FakePreferences(MutableStateFlow(PollingProfile.BALANCED), shizukuFlow),
                shizuku = bridge,
                publicSource = FakePublicSource(),
                historyStore = FakeHistoryStore(),
                activeWidgetsProvider = { emptyList() },
                uidLabelResolver = { uid -> "uid.$uid" to "UID $uid" },
                onRefreshWidgets = {},
                myUidProvider = { 10_331 },
                clockElapsedMs = { clock.get() },
                clockWallMs = { 1_700_000_000_000L },
                repoScope = scope
            )

            // Collect while initial read is delayed -> public sample succeeds, 0 binds/commands
            val snap1 = repo.collectSample(forceDeepShizuku = true, persistToDb = false, isBackground = false)
            assertEquals(80, snap1.battery.levelPct)
            assertEquals(0, runtime.bindCalls.get())
            assertEquals(0L, bridge.commandsRun)

            // Release IOException -> retry emits false -> still 0 binds/commands
            releaseInitialRead.complete(Unit)
            Thread.sleep(450L)
            val snap2 = repo.collectSample(forceDeepShizuku = true, persistToDb = false, isBackground = false)
            assertEquals(ShizukuStatus.DISABLED, snap2.shizukuStatus)
            assertEquals(0, runtime.bindCalls.get())
            assertEquals(0L, bridge.commandsRun)

            // Duplicate true -> true during backoff leaves generation and backoff deadline unchanged
            val genOn = bridge.setPolicyEnabled(true)
            assertFalse(bridge.ensureConnected()) // times out after 200ms and arms 15s backoff
            val genAfterTimeout = bridge.currentGeneration
            val backoffDeadline = bridge.backoffUntilMs
            assertTrue(backoffDeadline > clock.get())
            val genDuplicate = bridge.setPolicyEnabled(true)
            assertEquals(genAfterTimeout, genDuplicate)
            assertEquals(backoffDeadline, bridge.backoffUntilMs)
            assertTrue(genOn < genAfterTimeout)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `item 2 disable during UID resolve, DAO write, and late bind callback cannot restore privileged data`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(10_000L)
            val shizukuPref = MutableStateFlow(true)
            val resolverEntered = CompletableDeferred<Unit>()
            val resolverRelease = CompletableDeferred<Unit>()
            val daoEntered = CompletableDeferred<Unit>()
            val daoRelease = CompletableDeferred<Unit>()
            val bindConnections = mutableListOf<ServiceConnection>()
            var blockDao = false

            val runtime = FakeShizukuRuntime(
                binderAlive = true,
                permissionGranted = true,
                onBind = { conn ->
                    synchronized(bindConnections) { bindConnections += conn }
                }
            )
            val service = FakeShellService { id, _ ->
                when (DiagnosticCommand.fromId(id)) {
                    DiagnosticCommand.BATTERYSTATS_CHARGED -> """
                      Estimated power use (mAh):
                        Capacity: 4970, Computed drain: 35.0, actual drain: 33.0-37.0
                        Global
                        screen: 5.0 apps: 5.0
                      UID u0a250: 14.2 ( cpu=6.1 )
                    """.trimIndent()
                    DiagnosticCommand.THERMAL_SERVICE -> """
                      Thermal Status: 3
                      Current temperatures from HAL:
                        Temperature{mValue=41.0, mType=3, mName=VIRTUAL-SKIN, mStatus=2}
                    """.trimIndent()
                    else -> ""
                }
            }
            val fakeBinder = service.asBinder()
            runtime.services[fakeBinder] = service
            runtime.onBind = { conn ->
                synchronized(bindConnections) { bindConnections += conn }
                if (bindConnections.size == 1) {
                    // First bind connects immediately
                    conn.onServiceConnected(null, fakeBinder)
                }
                // Second bind stays pending so we can test late callback after off -> on
            }

            val repo = TelemetryRepository(
                prefs = FakePreferences(MutableStateFlow(PollingProfile.BALANCED), shizukuPref),
                shizuku = ShizukuBridge(runtime, { clock.get() }, scope, bindTimeoutMs = 2_000L, execTimeoutMs = 2_000L),
                publicSource = FakePublicSource(thermalStatus = 1),
                historyStore = FakeHistoryStore(onRecord = {
                    if (blockDao) {
                        daoEntered.complete(Unit)
                        daoRelease.await()
                    }
                }),
                activeWidgetsProvider = { emptyList() },
                uidLabelResolver = { uid ->
                    resolverEntered.complete(Unit)
                    runBlocking { resolverRelease.await() }
                    "com.example.$uid" to "App $uid"
                },
                onRefreshWidgets = {},
                myUidProvider = { 10_331 },
                clockElapsedMs = { clock.get() },
                clockWallMs = { 1_700_000_000_000L },
                repoScope = scope
            )

            // 1) Wait until UID resolver is mid-flight, then disable Shizuku and release resolver
            repo.setActiveTab(1)
            repo.collectSample(forceDeepShizuku = true, persistToDb = false, isBackground = false)
            withTimeout(2_000L) { resolverEntered.await() }
            repo.setShizukuEnabledPreference(false)
            resolverRelease.complete(Unit)
            repo.awaitActiveDiagnostics(2_000L)

            val afterDisable1 = repo.collectSample(forceDeepShizuku = false, persistToDb = false, isBackground = false)
            assertTrue(afterDisable1.topAppDrain.isEmpty())
            assertTrue(afterDisable1.thermalSensors.isEmpty())
            assertEquals(1, afterDisable1.thermalStatus) // public thermal status preserved!
            val widgetBound = WidgetDataBinder.bind(
                WidgetConfig(1, "compact", TelemetryModule.APP_DRAIN),
                afterDisable1,
                AggregationEngine.compute(TimeWindow.ONE_HOUR, emptyList())
            )
            assertEquals("—", widgetBound.headlineValue)

            // 2) Disable during suspended Room DAO write must not restore previous thermalStatus=3
            blockDao = true
            val writeJob = async {
                repo.collectSample(forceDeepShizuku = false, persistToDb = true, isBackground = true)
            }
            withTimeout(2_000L) { daoEntered.await() }
            repo.setShizukuEnabledPreference(false)
            daoRelease.complete(Unit)
            val afterDao = writeJob.await()
            assertEquals(1, afterDao.thermalStatus)
            assertTrue(afterDao.topAppDrain.isEmpty())
            assertEquals(ShizukuStatus.DISABLED, afterDao.shizukuStatus)

            // 3) Late bind callback from an old attempt after off -> on is rejected and unbound
            val bridge2 = ShizukuBridge(runtime, { clock.get() }, scope, bindTimeoutMs = 1_500L, execTimeoutMs = 1_500L)
            bridge2.setPolicyEnabled(true)
            val pendingBindCountBefore = bindConnections.size
            val bindAttempt = async { bridge2.ensureConnected() }
            withTimeout(2_000L) {
                while (synchronized(bindConnections) { bindConnections.size <= pendingBindCountBefore }) {
                    kotlinx.coroutines.delay(5L)
                }
            }
            val staleConn = synchronized(bindConnections) { bindConnections.last() }
            val unbindsBefore = runtime.unbindCalls.get()
            bridge2.setPolicyEnabled(false)
            assertFalse(bindAttempt.await())
            bridge2.setPolicyEnabled(true)
            // Fire stale callback from earlier disabled session
            staleConn.onServiceConnected(null, fakeBinder)
            Thread.sleep(50L)
            assertTrue(runtime.unbindCalls.get() > unbindsBefore)
            assertFalse(bridge2.status.value == ShizukuStatus.CONNECTED)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `item 4 compact battery sparkline hides secondary modules and FOREGROUND_ONLY plans zero bg diagnostics`() {
        val prefs = preferencesOf(
            PreferencesRepository.widgetKey(7, "size") to "compact",
            PreferencesRepository.widgetKey(7, "primary") to TelemetryModule.BATTERY.id,
            PreferencesRepository.widgetKey(7, "chart") to WidgetChartType.SPARKLINE.id
        )
        val decoded = PreferencesRepository.decodeWidgetConfigFromPreferences(prefs, 7, "compact")
        assertEquals(setOf(TelemetryModule.BATTERY), decoded.displayedModules())
        val planned = DiagnosticDemandPlanner.planCommands(
            isBackground = true,
            activeTab = 0,
            placedWidgetModules = decoded.displayedModules(),
            profile = PollingProfile.BALANCED,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 200_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertTrue(planned.isEmpty())

        // Compact STAT_GRID displays only 2 secondary slots, never the 3rd saved module
        val gridPrefs = preferencesOf(
            PreferencesRepository.widgetKey(8, "size") to "compact",
            PreferencesRepository.widgetKey(8, "primary") to TelemetryModule.BATTERY.id,
            PreferencesRepository.widgetKey(8, "chart") to WidgetChartType.STAT_GRID.id,
            PreferencesRepository.widgetKey(8, "secondary") to "thermals,cpu,bluetooth"
        )
        val gridCfg = PreferencesRepository.decodeWidgetConfigFromPreferences(gridPrefs, 8, "compact")
        assertEquals(setOf(TelemetryModule.BATTERY, TelemetryModule.THERMALS, TelemetryModule.CPU), gridCfg.displayedModules())
        val gridPlanned = DiagnosticDemandPlanner.planCommands(
            isBackground = true,
            activeTab = 0,
            placedWidgetModules = gridCfg.displayedModules(),
            profile = PollingProfile.BALANCED,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 200_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertEquals(setOf(DiagnosticCommand.THERMAL_SERVICE, DiagnosticCommand.CPUINFO), gridPlanned)

        // FOREGROUND_ONLY plans zero background diagnostics even for a thermal widget
        val fgOnlyPlanned = DiagnosticDemandPlanner.planCommands(
            isBackground = true,
            activeTab = 0,
            placedWidgetModules = setOf(TelemetryModule.THERMALS, TelemetryModule.CPU, TelemetryModule.BLUETOOTH),
            profile = PollingProfile.FOREGROUND_ONLY,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 200_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertTrue(fgOnlyPlanned.isEmpty())
    }

    @Test
    fun `item 5 slow IPC does not block public collection and cancellation cleans up pending bind and idle timer`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(1_000L)
            val blockRelease = CompletableDeferred<Unit>()
            val service = FakeShellService { _, _ ->
                runBlocking { blockRelease.await() }
                "Thermal Status: 0"
            }
            val fakeBinder = service.asBinder()
            val runtime = FakeShizukuRuntime(binderAlive = true, permissionGranted = true)
            runtime.services[fakeBinder] = service
            runtime.onBind = { conn -> conn.onServiceConnected(null, fakeBinder) }

            val bridge = ShizukuBridge(runtime, { clock.get() }, scope, bindTimeoutMs = 5_000L, execTimeoutMs = 5_000L)
            val repo = TelemetryRepository(
                prefs = FakePreferences(MutableStateFlow(PollingProfile.BALANCED), MutableStateFlow(true)),
                shizuku = bridge,
                publicSource = FakePublicSource(),
                historyStore = FakeHistoryStore(),
                activeWidgetsProvider = { emptyList() },
                uidLabelResolver = { uid -> "uid.$uid" to "UID $uid" },
                onRefreshWidgets = {},
                myUidProvider = { 10_331 },
                clockElapsedMs = { clock.get() },
                clockWallMs = { 1_700_000_000_000L },
                repoScope = scope
            )
            // Ensure policy collected
            Thread.sleep(50L)

            val t0 = System.nanoTime()
            val first = repo.collectSample(forceDeepShizuku = true, persistToDb = false, isBackground = false)
            val second = repo.collectSample(forceDeepShizuku = false, persistToDb = false, isBackground = false)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals(80, first.battery.levelPct)
            assertEquals(80, second.battery.levelPct)
            assertTrue("Expected non-blocking public reads, took ${elapsedMs}ms", elapsedMs < 1_000L)
            blockRelease.complete(Unit)

            // Cancelling exec mid-flight must re-arm idle unbind timer
            val execStarted = CompletableDeferred<Unit>()
            val slowExecRelease = CompletableDeferred<Unit>()
            val slowService = FakeShellService { _, _ ->
                execStarted.complete(Unit)
                runBlocking { slowExecRelease.await() }
                "Thermal Status: 0"
            }
            val slowBinder = slowService.asBinder()
            val rt2 = FakeShizukuRuntime(binderAlive = true, permissionGranted = true)
            rt2.services[slowBinder] = slowService
            rt2.onBind = { conn -> conn.onServiceConnected(null, slowBinder) }
            val bridge2 = ShizukuBridge(rt2, { clock.get() }, scope, bindTimeoutMs = 2_000L, execTimeoutMs = 5_000L)
            bridge2.setPolicyEnabled(true)
            val execJob = async { bridge2.exec(DiagnosticCommand.THERMAL_SERVICE, 4096) }
            withTimeout(2_000L) { execStarted.await() }
            execJob.cancel()
            slowExecRelease.complete(Unit)
            Thread.sleep(50L)
            assertTrue("Idle unbind timer must be re-armed after cancellation", bridge2.hasPendingIdleUnbind)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `item 6 migration 2 to 3 and aggregation validity rules match all audit scenarios`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """CREATE TABLE telemetry_samples (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, timestampMs INTEGER NOT NULL,
                        batteryLevelPct INTEGER NOT NULL, voltageMv INTEGER NOT NULL,
                        currentUa INTEGER NOT NULL, powerMw REAL NOT NULL, batteryTempC REAL NOT NULL,
                        isCharging INTEGER NOT NULL, isScreenOn INTEGER NOT NULL, cpuLoadPct REAL NOT NULL,
                        ramUsedMb INTEGER NOT NULL, ramTotalMb INTEGER NOT NULL, rxBytesPerSec INTEGER NOT NULL,
                        txBytesPerSec INTEGER NOT NULL, skinTempC REAL NOT NULL, socTempC REAL NOT NULL,
                        thermalStatus INTEGER NOT NULL
                    )"""
                )
                stmt.execute(
                    "INSERT INTO telemetry_samples (timestampMs,batteryLevelPct,voltageMv,currentUa,powerMw,batteryTempC,isCharging,isScreenOn,cpuLoadPct,ramUsedMb,ramTotalMb,rxBytesPerSec,txBytesPerSec,skinTempC,socTempC,thermalStatus) VALUES (1000,80,3900,250000,975.0,32.0,0,1,15.0,4000,12000,100,50,33.0,35.0,0)"
                )
                stmt.execute(
                    "INSERT INTO telemetry_samples (timestampMs,batteryLevelPct,voltageMv,currentUa,powerMw,batteryTempC,isCharging,isScreenOn,cpuLoadPct,ramUsedMb,ramTotalMb,rxBytesPerSec,txBytesPerSec,skinTempC,socTempC,thermalStatus) VALUES (2000,79,3890,0,0.0,32.0,0,1,0.0,4000,12000,100,50,33.0,35.0,0)"
                )
                PixelStatsDatabase.migrate2To3 { sql -> stmt.execute(sql) }

                stmt.executeQuery("SELECT currentValid, cpuValid FROM telemetry_samples ORDER BY timestampMs ASC").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                    assertEquals(1, rs.getInt(2))
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                    assertEquals(0, rs.getInt(2))
                }
            }
        }

        val t0 = 1_700_000_000_000L
        // 1) 1,000 mW, unavailable, 1,000 mW at 15-minute intervals
        val missingMid = listOf(
            TelemetrySampleEntity(1, t0, 80, 3900, 256_000, 1000.0, 32.0, false, true, 60.0, 6000, 12000, 0, 0, 32.0, 34.0, 0, currentValid = true, cpuValid = true),
            TelemetrySampleEntity(2, t0 + 15 * 60_000L, 79, 3900, 0, 0.0, 32.0, false, true, 0.0, 6000, 12000, 0, 0, 32.0, 34.0, 0, currentValid = false, cpuValid = false),
            TelemetrySampleEntity(3, t0 + 30 * 60_000L, 78, 3900, 256_000, 1000.0, 32.0, false, true, 60.0, 6000, 12000, 0, 0, 32.0, 34.0, 0, currentValid = true, cpuValid = true)
        )
        val missingAgg = AggregationEngine.compute(TimeWindow.ONE_HOUR, missingMid)
        assertEquals(0.0, missingAgg.coveredMinutes, 0.01)
        assertEquals(30.0, missingAgg.missingPowerMinutes, 0.01)
        assertEquals(0.0, missingAgg.totalEnergyMwh, 0.01)
        assertEquals(1000.0, missingAgg.avgPowerMw, 0.1)
        assertTrue(missingAgg.isPowerEstimated)
        // 2) CPU 60%, unavailable, 60% -> 60% over 2 valid observations
        assertEquals(60.0, missingAgg.avgCpuPct, 0.01)
        assertEquals(2, missingAgg.validCpuSampleCount)

        // 3) 80 -> 79 -> 80 -> 79 -> 80 over 1 hour -> net endpoint slope is 0.0%/h
        val levels = listOf(80, 79, 80, 79, 80)
        val bounceSamples = levels.mapIndexed { idx, pct ->
            TelemetrySampleEntity(idx.toLong(), t0 + idx * 15 * 60_000L, pct, 3900, 100_000, 400.0, 30.0, false, false, 5.0, 6000, 12000, 0, 0, 30.0, 32.0, 0, currentValid = true, cpuValid = true)
        }
        val bounceAgg = AggregationEngine.compute(TimeWindow.ONE_HOUR, bounceSamples)
        assertEquals(0.0, bounceAgg.overallDrainPctPerHr, 0.001)

        // 4) Charging-only observations at -2 W
        val chargingOnly = listOf(
            TelemetrySampleEntity(1, t0, 50, 4100, -500_000, -2000.0, 33.0, true, true, 10.0, 6000, 12000, 0, 0, 33.0, 35.0, 0, currentValid = true, cpuValid = true),
            TelemetrySampleEntity(2, t0 + 15 * 60_000L, 55, 4150, -482_000, -2000.0, 34.0, true, true, 12.0, 6000, 12000, 0, 0, 34.0, 36.0, 0, currentValid = true, cpuValid = true)
        )
        val chgAgg = AggregationEngine.compute(TimeWindow.ONE_HOUR, chargingOnly)
        assertTrue(chgAgg.isChargingOnly)
        assertFalse(chgAgg.hasDischargePower)
        assertEquals(0.0, chgAgg.avgPowerMw, 0.001)
        assertEquals(0.0, chgAgg.totalEnergyMwh, 0.001)
        assertEquals(2000.0, chgAgg.avgChargePowerMw, 0.1)
        assertEquals(2000.0, chgAgg.peakChargePowerMw, 0.1)
    }

    @Test
    fun `item 7 and 8 range drain, UID subrows, denominators, mid-section truncation, BT filter, and nullable CPU TOTAL`() {
        val dump = """
          Estimated power use (mAh):
            Capacity: 4970, Computed drain: 35.0, actual drain: 33.0-37.0
            Global
            screen: 5.0 apps: 5.0
            (charging, screen on)
            screen: 99.0 apps: 99.0
          UID u0a250: 14.2 ( cpu=2.0 )
            (screen on) cpu=1.5
            (screen off/doze) cpu=0.5
          UID u0a331: 0.42 ( cpu=0.38 wake=0.04 )
        """.trimIndent()
        val parsed = DumpsysParsers.parseBatteryStats(dump, selfUid = 10_331)
        assertEquals("33.0–37.0 mAh", parsed.breakdown.formatActualDrain())
        assertEquals(5.0, parsed.breakdown.components["screen"]!!, 0.01) // unknown (charging) section ignored
        val app = parsed.appEntries.first { it.uid == 10_250 }
        assertEquals(2.0, app.cpuMah, 0.001) // subrows not double-counted!
        val self = parsed.appEntries.first { it.isSelf }
        assertEquals(2.87, self.sharePct, 0.05) // 0.42 / 14.62 listed UID drain
        assertEquals(1.20, self.deviceSharePct!!, 0.05) // 0.42 / 35.0 computed device drain

        // CallerVerifier still strictly rejects 20_005 and 99_000 even though telemetry parser accepts display forms
        val verifier = CallerVerifier("com.pixelstats.app", { null }, { _, _ -> 10_331 })
        try { verifier.enforce(20_005); fail("Expected SecurityException") } catch (_: SecurityException) {}
        try { verifier.enforce(99_000); fail("Expected SecurityException") } catch (_: SecurityException) {}

        // Mid-section raw scan limit in batterystats marks <<TRUNCATED>>
        val midCapBs = buildString {
            appendLine("Estimated power use (mAh):")
            appendLine("  Capacity: 4970, Computed drain: 10.0, actual drain: 10.0")
            repeat(50) { appendLine("UID u0a${100 + it}: 1.0 ( cpu=1.0 )") }
        }
        val truncMid = DiagnosticOutputFilter.readFiltered(
            DiagnosticCommand.BATTERYSTATS_CHARGED,
            ByteArrayInputStream(midCapBs.toByteArray(Charsets.UTF_8)),
            maxOutputBytes = 8192,
            maxRawScanBytes = 256
        )
        assertTrue(truncMid.endsWith("<<TRUNCATED>>"))

        // Bluetooth filter drops unrelated sections while preserving device blocks
        val btDump = """
          AdapterProperties:
            UnrelatedSecretPair: key=123456
            AA:BB:CC:DD:EE:01 name="Pixel Buds" state=STATE_CONNECTED
              batteryLevel=85
          SnoopLog:
            01 02 03 04
        """.trimIndent()
        val filteredBt = DiagnosticOutputFilter.readFiltered(
            DiagnosticCommand.BLUETOOTH_MANAGER,
            ByteArrayInputStream(btDump.toByteArray(Charsets.UTF_8)),
            maxOutputBytes = 4096
        )
        assertFalse(filteredBt.contains("UnrelatedSecretPair"))
        assertFalse(filteredBt.contains("01 02 03 04"))
        val btDevices = DumpsysParsers.parseBluetoothBattery(filteredBt)
        assertEquals(1, btDevices.size)
        assertEquals(85, btDevices.first().batteryPct)

        // parseCpuInfo without TOTAL returns null totalCpuPct (never faked 0.0)
        val partialCpu = DumpsysParsers.parseCpuInfo("  15% 1234/com.android.systemui: 10% user + 5% kernel")
        assertNull(partialCpu.totalCpuPct)
        assertEquals(DumpsysParsers.ParseQuality.PARTIAL, partialCpu.quality)
    }

    @Test
    fun `item 9 and 10 rail error backoff, consumer fallback, time-bucket downsampling, and widget labels`() = runBlocking {
        // 1) RailPollCoordinator backs off failures and expires cached watts after 120s
        val coord = RailPollCoordinator<String>(normalIntervalMs = 15_000L, emptyDiscoveryCacheMs = 60_000L, maxStaleMs = 120_000L)
        var readAttempts = 0
        var shouldFail = false
        val discover: suspend () -> List<String> = { listOf("CPUCL0") }
        val read: suspend (List<String>) -> List<PowerMonitorAggregator.RawMonitorReading>? = {
            readAttempts++
            if (shouldFail) null
            else listOf(PowerMonitorAggregator.RawMonitorReading("CPUCL0", true, readAttempts * 10_000_000L, readAttempts * 15_000L))
        }
        val r1 = coord.poll(15_000L, false, discover, read)
        assertTrue(r1.isWarmingUp)
        assertTrue(r1.usingConsumerFallback)
        val r2 = coord.poll(30_000L, false, discover, read)
        assertFalse(r2.isWarmingUp)
        assertEquals(15.0, r2.intervalSec!!, 0.01)

        shouldFail = true
        coord.poll(45_000L, false, discover, read) // failure #1 -> backoff 30s
        assertEquals(3, readAttempts)
        coord.poll(47_500L, false, discover, read) // skipped due to backoff
        assertEquals(3, readAttempts)
        val expired = coord.poll(160_000L, false, discover, read) // >120s since lastValid (30_000)
        assertTrue(expired.slices.isEmpty())

        // 2) downsampleByTime allocates equal width to 1h dense vs 1h sparse and inserts NaN for 4h gap
        val t0 = 1_700_000_000_000L
        val pts = mutableListOf<AggregationEngine.TimedPoint>()
        var ts = t0
        repeat(80) {
            pts += AggregationEngine.TimedPoint(ts, 100f)
            ts += 45_000L
        }
        ts = t0 + 5 * 60 * 60_000L // 4h gap!
        repeat(4) {
            pts += AggregationEngine.TimedPoint(ts, 10f)
            ts += 15 * 60_000L
        }
        val down = AggregationEngine.downsampleByTime(pts, maxPoints = 24)
        assertEquals(24, down.size)
        assertTrue("Expected Float.NaN gap markers", down.any { it.isNaN() })
        val finite = down.filter { it.isFinite() }
        assertTrue(finite.first() > 90f)
        assertTrue(finite.last() < 20f)

        // 3) WidgetDataBinder window labels
        val snap = FakePublicSource().readBattery().let {
            com.pixelstats.app.domain.LiveTelemetrySnapshot(battery = it)
        }
        val fallbackAgg = AggregationEngine.compute(TimeWindow.SINCE_CHARGE, emptyList(), isFallbackSinceCharge = true)
        val boundFallback = WidgetDataBinder.bind(
            WidgetConfig(1, "compact", TelemetryModule.POWER, timeWindow = TimeWindow.SINCE_CHARGE),
            snap,
            fallbackAgg
        )
        assertEquals("24h*", boundFallback.windowLabel)

        val boundApps = WidgetDataBinder.bind(
            WidgetConfig(2, "medium", TelemetryModule.APP_DRAIN, timeWindow = TimeWindow.ONE_HOUR),
            snap,
            fallbackAgg
        )
        assertEquals("Since charge", boundApps.windowLabel)
        assertEquals("Since charge", boundApps.badge)
    }
}
