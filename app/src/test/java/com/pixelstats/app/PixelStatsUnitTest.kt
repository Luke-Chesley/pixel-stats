package com.pixelstats.app

import com.pixelstats.app.data.collector.BatteryFlowCalculator
import com.pixelstats.app.data.collector.PowerMonitorAggregator
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.hardware.PixelHardwareCatalog
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.data.shizuku.CallerVerifier
import com.pixelstats.app.data.shizuku.DiagnosticCommand
import com.pixelstats.app.data.shizuku.DiagnosticOutputFilter
import com.pixelstats.app.data.DiagnosticDemandPlanner
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.domain.WidgetAggregation
import com.pixelstats.app.domain.WidgetChartType
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.widget.WidgetChartRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.sql.DriverManager

class PixelStatsUnitTest {

    @Test
    fun `parseThermalService handles real Pixel 11 Pro HAL output and filters virtual hints`() {
        val sampleDump = """
            Thermal Status: 0
            Cached temperatures:
            	Temperature{mValue=87.00001, mType=0, mName=BIG, mStatus=0}
            Current temperatures from HAL:
            	Temperature{mValue=0.0, mType=-1, mName=BG-TASKS-THROTTLING-HINT, mStatus=0}
            	Temperature{mValue=-2117.0, mType=-1, mName=USB-MINUS-CHARGING, mStatus=0}
            	Temperature{mValue=34.547478, mType=3, mName=VIRTUAL-SKIN, mStatus=0}
            	Temperature{mValue=35.0, mType=0, mName=BIG, mStatus=0}
            	Temperature{mValue=38.0, mType=0, mName=MID, mStatus=0}
            	Temperature{mValue=43.000004, mType=0, mName=MIDLL, mStatus=0}
            	Temperature{mValue=34.0, mType=1, mName=GPU, mStatus=0}
            	Temperature{mValue=36.123, mType=-1, mName=soc_therm, mStatus=1}
            	Temperature{mValue=32.800003, mType=2, mName=battery, mStatus=0}
            Current cooling devices from HAL:
            	CoolingDevice{mValue=3808000, mType=5, mName=tpu}
            	CoolingDevice{mValue=6048000, mType=2, mName=cpufreq-cpu6}
            	CoolingDevice{mValue=4614000, mType=3, mName=gpu}
            Temperature static thresholds from HAL:
            	TemperatureThreshold{mType=3, mName=VIRTUAL-SKIN, mHotThrottlingThresholds=[NaN, 39.0, 43.0, 45.0, 46.5, 52.0, 65.0], mColdThrottlingThresholds=[NaN, NaN, NaN, NaN, NaN, NaN, NaN]}
            	TemperatureThreshold{mType=-1, mName=soc_therm, mHotThrottlingThresholds=[NaN, 31.7, NaN, NaN, NaN, NaN, NaN], mColdThrottlingThresholds=[NaN, NaN, NaN, NaN, NaN, NaN, NaN]}
        """.trimIndent()

        val result = DumpsysParsers.parseThermalService(sampleDump)
        assertEquals(0, result.thermalStatus)
        assertFalse(result.sensors.any { it.rawName == "USB-MINUS-CHARGING" })
        assertFalse(result.sensors.any { it.rawName == "BG-TASKS-THROTTLING-HINT" })

        val skin = result.sensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }
        assertNotNull(skin)
        assertEquals(34.547478, skin!!.tempC, 0.001)
        assertEquals(39.0, skin.throttleStartC!!, 0.01)

        val big = result.sensors.firstOrNull { it.rawName == "BIG" }
        assertNotNull(big)
        assertEquals(35.0, big!!.tempC, 0.001)

        assertEquals(3, result.coolingDevices.size)
        assertEquals("CPU Big Freq Cap", result.coolingDevices.first().displayName)
    }

    @Test
    fun `parseBatteryStats parses Android 15 and Android 16 uppercase UID rows at header indent with continuations`() {
        // Android 16+ formats UID rows uppercase and at sectionHeaderIndent, with continuation details
        val dump = """
          Estimated power use (mAh):
            Capacity: 4970, Computed drain: 35.0, actual drain: 35.0
            Global
            screen: 5.84 apps: 5.84
            cpu: 5.99 apps: 5.99 duration: 9m 56s 935ms
            mobile_radio: 6.48 apps: 0
            wifi: 12.8 apps: 0.223
              (on battery, screen on)
              screen: 5.84 apps: 5.84
              cpu: 5.65 apps: 5.66 duration: 9m 27s 243ms
              (on battery, screen off/doze)
              cpu: 0.343 apps: 0.332 duration: 29s 692ms

          UID u0a250: 14.2 ( cpu=6.1 screen=5.8 )
            wifi=2.3 wake=0.15
          UID u0a331: 0.42 ( cpu=0.38 wake=0.04 )
          All wakeup reasons:
            Wakeup reason foo: 10ms
        """.trimIndent()

        val selfUid = 10_331
        val parsed = DumpsysParsers.parseBatteryStats(
            raw = dump,
            selfUid = selfUid,
            uidResolver = { uid ->
                if (uid == selfUid) "com.pixelstats.app" to "Pixel Stats"
                else "com.example.app" to "Example App"
            }
        )

        assertTrue(parsed.breakdown.hasPowerSection)
        assertFalse(parsed.breakdown.isTruncated)
        assertEquals(4970.0, parsed.breakdown.capacityMah, 0.01)
        assertEquals(35.0, parsed.breakdown.actualDrainMah, 0.01)
        assertEquals(12.8, parsed.breakdown.components["wifi"]!!, 0.01)
        assertEquals(5.65, parsed.breakdown.screenOnComponents["cpu"]!!, 0.01)
        assertEquals(0.343, parsed.breakdown.screenOffComponents["cpu"]!!, 0.001)

        assertEquals(2, parsed.appEntries.size)
        val top = parsed.appEntries.first()
        assertEquals(10_250, top.uid)
        assertEquals(6.1, top.cpuMah, 0.001)
        assertEquals(2.3, top.wifiMah, 0.001)
        assertEquals(0.15, top.wakelockMah, 0.001)

        val self = parsed.appEntries.firstOrNull { it.isSelf }
        assertNotNull(self)
        assertEquals("Pixel Stats", self!!.appLabel)
        assertEquals(0.42, self.totalMah, 0.001)
        assertEquals(0.38, self.cpuMah, 0.001)
        assertEquals(0.04, self.wakelockMah, 0.001)
    }

    @Test
    fun `parseBatteryStats validates Android UID bounds including app-zygote ai and isolated i ranges`() {
        val dump = """
          Estimated power use (mAh):
            Capacity: 4970, Computed drain: 40.0, actual drain: 40.0

            Global
            screen: 10.0 apps: 10.0

            Per-app
            Uid u0s1000: 8.0 ( cpu=5.0 )
            UID u0ai15: 1.5 ( cpu=1.5 )
            UID u0i12: 2.5 ( cpu=2.5 )
            Uid u10a250: 4.0 ( wifi=4.0 )

          All wakeup reasons:
            Wakeup reason foo: 10ms
        """.trimIndent()

        val parsed = DumpsysParsers.parseBatteryStats(dump)
        assertEquals(4, parsed.appEntries.size)
        assertEquals(1_000, DumpsysParsers.parseAndroidUid("u0s1000"))
        assertEquals(90_015, DumpsysParsers.parseAndroidUid("u0ai15"))
        assertEquals(99_012, DumpsysParsers.parseAndroidUid("u0i12"))
        assertEquals(1_010_250, DumpsysParsers.parseAndroidUid("u10a250"))
        assertEquals(20_005, DumpsysParsers.parseAndroidUid("u0sdk5"))
        // AOSP UserHandle.formatUid display forms for SDK sandbox and FIRST_ISOLATED_UID
        assertEquals(20_005, DumpsysParsers.parseAndroidUid("u0a10005"))
        assertEquals(99_000, DumpsysParsers.parseAndroidUid("u0ai9000"))
        // Invalid IDs crossing PER_USER_RANGE / bounds must still be rejected
        assertNull(DumpsysParsers.parseAndroidUid("u0i9001"))
        assertNull(DumpsysParsers.parseAndroidUid("u0ai9001"))
        assertNull(DumpsysParsers.parseAndroidUid("u0a20000"))
        assertTrue(parsed.appEntries.any { it.uid == 1_010_250 && it.wifiMah == 4.0 })
    }

    @Test
    fun `hardware catalog normalizes bracketed AOSP PowerMonitor names without double counting total bus`() {
        assertEquals("CPU", PixelHardwareCatalog.resolveRail("S2M_VDD_CPU2").subsystemGroup)
        assertEquals("GPU", PixelHardwareCatalog.resolveRail("S2S_VDD_GPU").subsystemGroup)
        assertEquals("TPU / AI", PixelHardwareCatalog.resolveRail("S7M_VDD_TPU").subsystemGroup)
        assertEquals("Display", PixelHardwareCatalog.resolveRail("VSYS_DISPLAY").subsystemGroup)
        assertEquals("Modem", PixelHardwareCatalog.resolveRail("VSYS_MODEM_G1").subsystemGroup)
        assertEquals("Wi-Fi & BT", PixelHardwareCatalog.resolveRail("VSYS_WLAN_BT_MMWAVE").subsystemGroup)
        assertTrue(PixelHardwareCatalog.resolveRail("VSYS_ALL").isTotalBus)
        assertTrue(PixelHardwareCatalog.resolveRail("[VSYS_ALL]:Battery").isTotalBus)
        assertTrue(PixelHardwareCatalog.resolveRail("[VSYS_ALL]:System").isTotalBus)
        assertEquals("CPU", PixelHardwareCatalog.resolveRail("[S13M_VDD_CPU0]:CPU(LITTLE)").subsystemGroup)
        assertEquals("CPU", PixelHardwareCatalog.resolveRail("[ODPM] S13M_VDD_CPU0 (CPU)").subsystemGroup)
    }

    @Test
    fun `power monitor aggregator handles warm-up, repeated timestamp, counter reset, and separate sources`() {
        val stateMap = mutableMapOf<String, PowerMonitorAggregator.RailState>()

        // 1) First reading: warm-up only (no boot-cumulative shares disguised as live mW)
        val r1 = PowerMonitorAggregator.aggregate(
            readings = listOf(
                PowerMonitorAggregator.RawMonitorReading("[S13M_VDD_CPU0]:CPU", false, 10_000_000L, 1_000L),
                PowerMonitorAggregator.RawMonitorReading("[VSYS_ALL]:System", false, 50_000_000L, 1_000L),
                PowerMonitorAggregator.RawMonitorReading("CPUCL0", true, 9_000_000L, 1_000L)
            ),
            prevStates = stateMap,
            nowElapsedMs = 1_000L
        )
        assertTrue(r1.isWarmingUp)
        assertTrue(r1.slices.isEmpty())

        // 2) Second reading after 10s: computes live mW and excludes VSYS_ALL + EnergyConsumer CPUCL0
        val r2 = PowerMonitorAggregator.aggregate(
            readings = listOf(
                PowerMonitorAggregator.RawMonitorReading("[S13M_VDD_CPU0]:CPU", false, 15_000_000L, 11_000L),
                PowerMonitorAggregator.RawMonitorReading("[S2S_VDD_GPU]:GPU", false, 0L, 1_000L),
                PowerMonitorAggregator.RawMonitorReading("[VSYS_ALL]:System", false, 70_000_000L, 11_000L),
                PowerMonitorAggregator.RawMonitorReading("CPUCL0", true, 18_000_000L, 11_000L)
            ),
            prevStates = stateMap,
            nowElapsedMs = 11_000L
        )
        assertFalse(r2.isWarmingUp)
        assertEquals(10.0, r2.intervalSec!!, 0.01)
        assertEquals(1, r2.slices.size)
        assertEquals("CPU", r2.slices.first().groupName)
        assertEquals(500.0, r2.slices.first().powerMw, 0.1)

        // 3) Repeated timestamp within stale window keeps previous live mW
        val r3 = PowerMonitorAggregator.aggregate(
            readings = listOf(
                PowerMonitorAggregator.RawMonitorReading("[S13M_VDD_CPU0]:CPU", false, 15_000_000L, 11_000L)
            ),
            prevStates = stateMap,
            nowElapsedMs = 20_000L
        )
        assertFalse(r3.isWarmingUp)
        assertEquals(500.0, r3.slices.first().powerMw, 0.1)

        // 4) Counter reset drops energy below baseline -> re-baselines cleanly to warm-up
        val r4 = PowerMonitorAggregator.aggregate(
            readings = listOf(
                PowerMonitorAggregator.RawMonitorReading("[S13M_VDD_CPU0]:CPU", false, 1_000_000L, 25_000L)
            ),
            prevStates = stateMap,
            nowElapsedMs = 25_000L
        )
        assertTrue(r4.isWarmingUp)
        assertTrue(r4.slices.isEmpty())
    }

    @Test
    fun `battery flow calculator preserves signed net current and unavailable sentinel`() {
        // Charging (+2A into battery -> negative net discharge convention)
        val charging = BatteryFlowCalculator.compute(rawCurrentUa = 2_000_000L, voltageMv = 4_200)
        assertTrue(charging.currentAvailable)
        assertEquals(-2_000_000L, charging.currentUa)
        assertEquals(-8_400.0, charging.powerMw, 0.1)

        // Discharging / plugged-in net drain (-500mA out of battery -> positive net discharge)
        val draining = BatteryFlowCalculator.compute(rawCurrentUa = -500_000L, voltageMv = 3_900)
        assertTrue(draining.currentAvailable)
        assertEquals(500_000L, draining.currentUa)
        assertEquals(1_950.0, draining.powerMw, 0.1)

        // Idle 0 uA stays available
        val idle = BatteryFlowCalculator.compute(rawCurrentUa = 0L, voltageMv = 4_000)
        assertTrue(idle.currentAvailable)
        assertEquals(0.0, idle.powerMw, 0.001)

        // Unsupported Long.MIN_VALUE reports unavailable
        val missing = BatteryFlowCalculator.compute(rawCurrentUa = Long.MIN_VALUE, voltageMv = 4_000)
        assertFalse(missing.currentAvailable)
        assertEquals(0.0, missing.powerMw, 0.001)
    }

    @Test
    fun `aggregation engine separates transition interval so screen-off rate matches 400 mW`() {
        val t0 = 1_700_000_000_000L
        val samples = listOf(
            TelemetrySampleEntity(1, t0, 80, 3900, 769_000, 3000.0, 34.0, false, true, 30.0, 6000, 12000, 1000, 500, 36.0, 42.0, 0),
            TelemetrySampleEntity(2, t0 + 15 * 60_000L, 78, 3880, 773_000, 3000.0, 35.0, false, true, 35.0, 6200, 12000, 2000, 500, 37.0, 44.0, 0),
            TelemetrySampleEntity(3, t0 + 30 * 60_000L, 75, 3860, 777_000, 3000.0, 36.0, false, true, 40.0, 6400, 12000, 1500, 500, 38.0, 45.0, 0),
            TelemetrySampleEntity(4, t0 + 60 * 60_000L, 74, 3850, 104_000, 400.0, 31.0, false, false, 5.0, 5800, 12000, 100, 50, 31.0, 33.0, 0)
        )

        val agg = AggregationEngine.compute(TimeWindow.ONE_HOUR, samples)
        assertEquals(4, agg.sampleCount)
        assertEquals(30.0, agg.transitionMinutes, 0.01)
        assertEquals(3000.0, agg.screenOnAvgPowerMw, 0.1)
        assertEquals(400.0, agg.screenOffAvgPowerMw, 0.1)
        // Steady 400 mW on 19.1345 Wh implies ~2.09%/h, NOT 8.88%/h
        assertEquals(2.09, agg.screenOffDrainPctPerHr, 0.05)
        assertTrue(agg.screenOnDrainPctPerHr > agg.screenOffDrainPctPerHr)

        // Adding a boundary sample at t0 + 30m yields exact 1,700 mWh piecewise energy
        val boundarySamples = listOf(
            samples[0], samples[1], samples[2],
            TelemetrySampleEntity(30, t0 + 30 * 60_000L, 75, 3860, 104_000, 400.0, 31.0, false, false, 5.0, 5800, 12000, 100, 50, 31.0, 33.0, 0),
            samples[3]
        )
        val exactAgg = AggregationEngine.compute(TimeWindow.ONE_HOUR, boundarySamples)
        assertEquals(0.0, exactAgg.transitionMinutes, 0.01)
        assertEquals(1700.0, exactAgg.totalEnergyMwh, 0.1)
    }

    @Test
    fun `aggregation engine handles 8h gap without clamping slope to 8pct per hr`() {
        val t0 = 1_700_000_000_000L
        val samples = listOf(
            TelemetrySampleEntity(1, t0, 90, 4000, 100_000, 400.0, 30.0, false, false, 2.0, 5000, 12000, 0, 0, 30.0, 32.0, 0),
            TelemetrySampleEntity(2, t0 + 8 * 60 * 60_000L, 82, 3920, 100_000, 400.0, 29.0, false, false, 2.0, 5000, 12000, 0, 0, 29.0, 31.0, 0)
        )
        val agg = AggregationEngine.compute(TimeWindow.TWENTY_FOUR_HOURS, samples)
        assertEquals(480.0, agg.gapMinutes, 0.1)
        assertEquals(1.0, agg.overallDrainPctPerHr, 0.01)
        // Per-state attribution across an unobserved 8h gap stays unknown (0.0)
        assertEquals(0.0, agg.screenOffDrainPctPerHr, 0.01)
    }

    @Test
    fun `aggregation engine computes time-weighted power mean and preserves raw peak CPU`() {
        val t0 = 1_700_000_000_000L
        val samples = mutableListOf<TelemetrySampleEntity>()
        var ts = t0
        var id = 1L
        // 80 high-power samples every 45s (3000 mW)
        repeat(80) { i ->
            samples += TelemetrySampleEntity(id++, ts, 90, 3900, 769_000, 3000.0, 34.0, false, true, if (i == 0) 100.0 else 0.0, 6000, 12000, 0, 0, 34.0, 36.0, 0, currentValid = true, cpuValid = true)
            ts += 45_000L
        }
        // 5 low-power samples every 15 min (400 mW)
        repeat(5) {
            samples += TelemetrySampleEntity(id++, ts, 85, 3880, 103_000, 400.0, 31.0, false, true, 0.0, 6000, 12000, 0, 0, 31.0, 33.0, 0, currentValid = true, cpuValid = true)
            ts += 15 * 60_000L
        }

        val agg = AggregationEngine.compute(TimeWindow.TWENTY_FOUR_HOURS, samples, maxChartPoints = 20)
        // Time-weighted mean is ~1.69 W (NOT arithmetic mean ~2.85 W)
        assertEquals(1693.0, agg.avgPowerMw, 120.0)
        assertTrue(agg.avgPowerMw < 2000.0)
        // Peak CPU preserved from raw observations (100%, NOT downsampled bucket average)
        assertEquals(100.0, agg.peakCpuPct, 0.01)
    }

    @Test
    fun `aggregation engine avoids false 30pct per hr spikes on short low-power tick`() {
        val t0 = 1_700_000_000_000L
        val samples = listOf(
            TelemetrySampleEntity(1, t0, 75, 3850, 104_000, 400.0, 31.0, false, false, 3.0, 5800, 12000, 0, 0, 31.0, 33.0, 0),
            TelemetrySampleEntity(2, t0 + 2 * 60_000L, 74, 3850, 104_000, 400.0, 31.0, false, false, 3.0, 5800, 12000, 0, 0, 31.0, 33.0, 0)
        )
        val agg = AggregationEngine.compute(TimeWindow.ONE_HOUR, samples)
        assertEquals(2.09, agg.screenOffDrainPctPerHr, 0.05)
        assertTrue(agg.isScreenOffRateEstimated)
    }

    @Test
    fun `parseBluetoothBattery rejects DISCONNECTED substring match and resets context at boundaries`() {
        val raw = """
          AdapterState:
            AA:BB:CC:DD:EE:01 name="Pixel Buds" state=DISCONNECTED batteryLevel=80
            11:22:33:44:55:66 name="Car Audio" state=STATE_CONNECTED
              mConnectionState=2
              batteryLevel=65
            DE:AD:BE:EF:00:01 name="Old Watch" state=CONNECTING
        UnrelatedSection:
              batteryLevel=12
        """.trimIndent()

        val devices = DumpsysParsers.parseBluetoothBattery(raw)
        val buds = devices.firstOrNull { it.address == "AA:BB:CC:DD:EE:01" }
        assertNotNull(buds)
        assertFalse(buds!!.connected)
        assertEquals(80, buds.batteryPct)

        val car = devices.firstOrNull { it.address == "11:22:33:44:55:66" }
        assertNotNull(car)
        assertTrue(car!!.connected)
        assertEquals(65, car.batteryPct)

        // Old Watch must not inherit batteryLevel=12 after UnrelatedSection boundary
        assertNull(devices.firstOrNull { it.address == "DE:AD:BE:EF:00:01" })
    }

    @Test
    fun `parseCpuInfo and parseMemInfoProcesses parse shell summaries`() {
        val cpuRaw = """
            Load: 2.15 / 1.80 / 1.50
            CPU usage from 5000ms to 0ms ago:
              18% 2145/com.android.systemui: 12% user + 6% kernel
              9.5% 4012/com.google.android.youtube: 7% user + 2.5% kernel
            34% TOTAL: 22% user + 10% kernel + 2% iowait
        """.trimIndent()
        val cpu = DumpsysParsers.parseCpuInfo(cpuRaw)
        assertEquals(34.0, cpu.totalCpuPct!!, 0.01)
        assertEquals(2, cpu.topProcesses.size)
        assertEquals("com.android.systemui", cpu.topProcesses.first().name)

        val memRaw = """
            Total PSS by process:
                345,600K: com.android.systemui (pid 2145 / activities)
                204,800K: com.pixelstats.app (pid 9102 / activities)
            Total PSS by OOM adjustment:
        """.trimIndent()
        val mem = DumpsysParsers.parseMemInfoProcesses(memRaw)
        assertEquals(2, mem.size)
        assertEquals(337.5, mem.first().memoryMb, 0.1)
    }

    @Test
    fun `parsePsMemoryProcesses parses Toybox ps RSS and excludes kernel threads`() {
        val psRaw = """
              PID   RSS ARGS
                2     0 [kthreadd]
               45     0 [kworker/u16:1]
             2145 348160 com.android.systemui
             9102 102400 com.pixelstats.app --flag
        """.trimIndent()

        val procs = DumpsysParsers.parsePsMemoryProcesses(psRaw)
        assertEquals(2, procs.size)
        assertEquals("com.android.systemui", procs.first().name)
        assertEquals(340.0, procs.first().memoryMb, 0.1)
        assertEquals("com.pixelstats.app", procs.last().name)
        assertEquals(100.0, procs.last().memoryMb, 0.1)
    }

    @Test
    fun `DiagnosticCommand allowlist never invokes a shell interpreter`() {
        val cmds = DiagnosticCommand.entries
        assertTrue(cmds.isNotEmpty())
        cmds.forEach { cmd ->
            assertEquals(cmd, DiagnosticCommand.fromId(cmd.id))
            assertFalse(cmd.argv.first().endsWith("/sh"))
            assertFalse(cmd.argv.contains("-c"))
        }
    }

    @Test
    fun `room migration 1 to 2 drops only power_rail_samples and preserves retained history`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """CREATE TABLE telemetry_samples (
                        id INTEGER PRIMARY KEY AUTOINCREMENT, timestampMs INTEGER NOT NULL,
                        batteryLevelPct INTEGER NOT NULL, voltageMv INTEGER NOT NULL,
                        currentUa INTEGER NOT NULL, powerMw REAL NOT NULL, batteryTempC REAL NOT NULL,
                        isCharging INTEGER NOT NULL, isScreenOn INTEGER NOT NULL, cpuLoadPct REAL NOT NULL,
                        ramUsedMb INTEGER NOT NULL, ramTotalMb INTEGER NOT NULL, rxBytesPerSec INTEGER NOT NULL,
                        txBytesPerSec INTEGER NOT NULL, skinTempC REAL NOT NULL, socTempC REAL NOT NULL,
                        thermalStatus INTEGER NOT NULL
                    )"""
                )
                stmt.execute(
                    """CREATE TABLE self_metric_samples (
                        id INTEGER PRIMARY KEY AUTOINCREMENT, timestampMs INTEGER NOT NULL,
                        sampleDurationMs INTEGER NOT NULL, elapsedCpuMs INTEGER NOT NULL,
                        shizukuCommandsTotal INTEGER NOT NULL, selfBatteryMah REAL
                    )"""
                )
                stmt.execute(
                    "CREATE TABLE power_rail_samples (id INTEGER PRIMARY KEY AUTOINCREMENT, rawName TEXT NOT NULL)"
                )
                stmt.execute(
                    "INSERT INTO telemetry_samples (timestampMs,batteryLevelPct,voltageMv,currentUa,powerMw,batteryTempC,isCharging,isScreenOn,cpuLoadPct,ramUsedMb,ramTotalMb,rxBytesPerSec,txBytesPerSec,skinTempC,socTempC,thermalStatus) VALUES (1000,85,3900,250000,975.0,32.0,0,1,12.0,4000,12000,100,50,33.0,35.0,0)"
                )
                stmt.execute(
                    "INSERT INTO self_metric_samples (timestampMs,sampleDurationMs,elapsedCpuMs,shizukuCommandsTotal,selfBatteryMah) VALUES (1000,45,120,2,0.5)"
                )
                stmt.execute("INSERT INTO power_rail_samples (rawName) VALUES ('VSYS_DISPLAY')")

                PixelStatsDatabase.migrate1To2 { sql -> stmt.execute(sql) }

                val tables = mutableSetOf<String>()
                stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs ->
                    while (rs.next()) tables += rs.getString(1)
                }
                assertFalse(tables.contains("power_rail_samples"))
                assertTrue(tables.contains("telemetry_samples"))
                assertTrue(tables.contains("self_metric_samples"))

                // Existing rows intact
                stmt.executeQuery("SELECT COUNT(*) FROM telemetry_samples").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
                stmt.executeQuery("SELECT COUNT(*) FROM self_metric_samples").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }

                // Post-upgrade writes succeed
                stmt.execute(
                    "INSERT INTO telemetry_samples (timestampMs,batteryLevelPct,voltageMv,currentUa,powerMw,batteryTempC,isCharging,isScreenOn,cpuLoadPct,ramUsedMb,ramTotalMb,rxBytesPerSec,txBytesPerSec,skinTempC,socTempC,thermalStatus) VALUES (2000,84,3890,260000,1011.4,32.5,0,1,15.0,4100,12000,120,60,33.2,35.4,0)"
                )
                stmt.executeQuery("SELECT COUNT(*) FROM telemetry_samples").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(2, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `caller verifier authorizes matching package UID and fails closed otherwise`() {
        val ctxVerifier = CallerVerifier(
            expectedPackage = "com.pixelstats.app",
            packagesForUidLookup = { uid ->
                when (uid) {
                    10_331 -> arrayOf("com.pixelstats.app")
                    10_400 -> arrayOf("com.other.app")
                    else -> emptyArray()
                }
            }
        )
        ctxVerifier.enforce(10_331)
        assertThrowsSecurity { ctxVerifier.enforce(10_400) }
        assertThrowsSecurity { ctxVerifier.enforce(1_010_331) }

        // Legacy no-context path: authorizes ONLY when fallback lookup proves exact UID match
        val noCtxAllowed = CallerVerifier(
            expectedPackage = "com.pixelstats.app",
            packagesForUidLookup = null,
            fallbackPackageUidLookup = { pkg, userId ->
                if (pkg == "com.pixelstats.app" && userId == 0) 10_331 else null
            }
        )
        assertThrowsSecurity { noCtxAllowed.enforce(10_400) }
        noCtxAllowed.enforce(10_331)

        // Legacy no-context path with unresolvable identity MUST fail closed
        val noCtxFailClosed = CallerVerifier(
            expectedPackage = "com.pixelstats.app",
            packagesForUidLookup = null,
            fallbackPackageUidLookup = { _, _ -> null }
        )
        assertThrowsSecurity { noCtxFailClosed.enforce(10_331) }
    }

    @Test
    fun `diagnostic output filter trims batterystats preamble, strips ps args, and marks truncation`() {
        val hugeBatteryStats = buildString {
            repeat(500) { appendLine("Historical stats line $it: some verbose preamble data") }
            appendLine("  Estimated power use (mAh):")
            appendLine("    Capacity: 4970, Computed drain: 10.0, actual drain: 10.0")
            appendLine("  UID u0a331: 1.0 ( cpu=1.0 )")
            appendLine("  All wakeup reasons:")
            appendLine("    Wakeup reason ignore: 100ms")
        }
        val filteredBs = DiagnosticOutputFilter.readFiltered(
            DiagnosticCommand.BATTERYSTATS_CHARGED,
            ByteArrayInputStream(hugeBatteryStats.toByteArray(Charsets.UTF_8)),
            maxOutputBytes = 4096
        )
        assertFalse(filteredBs.contains("Historical stats line"))
        assertTrue(filteredBs.contains("Estimated power use (mAh):"))
        assertTrue(filteredBs.contains("UID u0a331: 1.0"))
        assertFalse(filteredBs.contains("All wakeup reasons:"))

        val psInput = """
              PID   RSS ARGS
                2     0 [kthreadd]
             2145 348160 com.android.systemui --secret-token=xyz
        """.trimIndent()
        val filteredPs = DiagnosticOutputFilter.readFiltered(
            DiagnosticCommand.PS_MEMORY,
            ByteArrayInputStream(psInput.toByteArray(Charsets.UTF_8)),
            maxOutputBytes = 4096
        )
        assertFalse(filteredPs.contains("kthreadd"))
        assertFalse(filteredPs.contains("secret-token"))
        assertEquals("2145 348160 com.android.systemui", filteredPs)

        val longThermal = (1..200).joinToString("\n") { "Temperature{mValue=35.0, mType=0, mName=Z$it, mStatus=0}" }
        val truncated = DiagnosticOutputFilter.readFiltered(
            DiagnosticCommand.THERMAL_SERVICE,
            ByteArrayInputStream(longThermal.toByteArray(Charsets.UTF_8)),
            maxOutputBytes = 512
        )
        assertTrue(truncated.endsWith("<<TRUNCATED>>"))
    }

    @Test
    fun `diagnostic demand planner minimizes commands by tab, widget modules, profile, and screen state`() {
        // Overview never runs PS_MEMORY
        val overviewCmds = DiagnosticDemandPlanner.planCommands(
            isBackground = false,
            activeTab = 0,
            placedWidgetModules = emptySet(),
            profile = PollingProfile.BALANCED,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 10_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertFalse(DiagnosticCommand.PS_MEMORY in overviewCmds)
        assertTrue(DiagnosticCommand.THERMAL_SERVICE in overviewCmds)

        // System tab requests PS_MEMORY but not BATTERYSTATS_CHARGED
        val systemCmds = DiagnosticDemandPlanner.planCommands(
            isBackground = false,
            activeTab = 2,
            placedWidgetModules = emptySet(),
            profile = PollingProfile.BALANCED,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 10_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertTrue(DiagnosticCommand.PS_MEMORY in systemCmds)
        assertFalse(DiagnosticCommand.BATTERYSTATS_CHARGED in systemCmds)

        // Background battery-only widget runs zero Shizuku commands
        val bgBatteryOnly = DiagnosticDemandPlanner.planCommands(
            isBackground = true,
            activeTab = 0,
            placedWidgetModules = setOf(TelemetryModule.BATTERY),
            profile = PollingProfile.BALANCED,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 100_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertTrue(bgBatteryOnly.isEmpty())

        // Background Bluetooth widget runs ONLY BLUETOOTH_MANAGER when screen on, nothing when screen off
        val bgBtOn = DiagnosticDemandPlanner.planCommands(
            isBackground = true,
            activeTab = 0,
            placedWidgetModules = setOf(TelemetryModule.BLUETOOTH),
            profile = PollingProfile.BALANCED,
            isScreenOn = true,
            forceDeep = false,
            nowElapsedMs = 100_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertEquals(setOf(DiagnosticCommand.BLUETOOTH_MANAGER), bgBtOn)

        val bgBtOff = DiagnosticDemandPlanner.planCommands(
            isBackground = true,
            activeTab = 0,
            placedWidgetModules = setOf(TelemetryModule.BLUETOOTH),
            profile = PollingProfile.BALANCED,
            isScreenOn = false,
            forceDeep = false,
            nowElapsedMs = 100_000L,
            lastRunElapsedMs = emptyMap()
        )
        assertTrue(bgBtOff.isEmpty())
    }

    @Test
    fun `widget config sanitization, empty bar series, and tab navigation tracker survive rotation`() {
        val rawCfg = WidgetConfig(
            appWidgetId = 42,
            sizeClass = "compact",
            primaryModule = TelemetryModule.BLUETOOTH,
            chartType = WidgetChartType.SPARKLINE,
            aggregation = WidgetAggregation.TOTAL,
            showScreenSplit = true
        )
        val clean = WidgetConfig.sanitize(rawCfg)
        assertEquals(WidgetChartType.GAUGE, clean.chartType)
        assertEquals(WidgetAggregation.LIVE, clean.aggregation)
        assertFalse(clean.showScreenSplit)

        // Empty bar series must stay empty (no hardcoded demo bars)
        assertTrue(WidgetChartRenderer.prepareBarSeries(emptyList()).isEmpty())
        val resampled = WidgetChartRenderer.prepareBarSeries((1..28).map { it.toFloat() }, maxBars = 14)
        assertEquals(14, resampled.size)
        assertEquals(1.5f, resampled.first(), 0.01f)
        assertEquals(27.5f, resampled.last(), 0.01f)

        // Rotation preserves restored tab and ignores stale default seq
        val tracker = TabNavigationTracker(initialTab = 2, initialSeq = 1L)
        assertFalse(tracker.shouldApply(TabNavEvent(0, 0L), handledSeq = 1L))
        assertFalse(tracker.shouldApply(tracker.currentEvent, handledSeq = 1L))
        val repeatTap = tracker.onNewIntentTab(2)
        assertTrue(tracker.shouldApply(repeatTap, handledSeq = 1L))
        assertEquals(2, repeatTap.tab)
        assertEquals(2L, repeatTap.seq)
    }

    private fun assertThrowsSecurity(block: () -> Unit) {
        try {
            block()
            fail("Expected SecurityException")
        } catch (_: SecurityException) {
            // Expected
        }
    }
}
