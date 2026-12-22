package com.pixelstats.app

import com.pixelstats.app.data.db.TelemetrySampleEntity
import com.pixelstats.app.data.hardware.PixelHardwareCatalog
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.TimeWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        // Must exclude BG-TASKS-THROTTLING-HINT and USB-MINUS-CHARGING
        assertFalse(result.sensors.any { it.rawName == "USB-MINUS-CHARGING" })
        assertFalse(result.sensors.any { it.rawName == "BG-TASKS-THROTTLING-HINT" })

        val skin = result.sensors.firstOrNull { it.rawName == "VIRTUAL-SKIN" }
        assertNotNull(skin)
        assertEquals(34.547478, skin!!.tempC, 0.001)
        assertEquals(39.0, skin.throttleStartC!!, 0.01)

        // Prefers live HAL (35.0) over stale cached (87.0)
        val big = result.sensors.firstOrNull { it.rawName == "BIG" }
        assertNotNull(big)
        assertEquals(35.0, big!!.tempC, 0.001)

        assertEquals(3, result.coolingDevices.size)
        assertEquals("CPU Big Freq Cap", result.coolingDevices.first().displayName)
    }

    @Test
    fun `parseBatteryStats parses Pixel 11 Pro Android 17 global, screen split, and self UID`() {
        val dump = """
          Estimated power use (mAh):
            Capacity: 4970, Computed drain: 35.0, actual drain: 35.0
            Global
            screen: 5.84 apps: 5.84
            cpu: 5.99 apps: 5.99 duration: 9m 56s 935ms
            mobile_radio: 6.48 apps: 0
            wifi: 12.8 apps: 0.223
            GPU: 0.426 apps: 0
            TPU: 0.420 apps: 0
              (on battery, screen on)
              screen: 5.84 apps: 5.84
              cpu: 5.65 apps: 5.66 duration: 9m 27s 243ms
              wifi: 12.4 apps: 0.211
              (on battery, screen off/doze)
              cpu: 0.343 apps: 0.332 duration: 29s 692ms
              wifi: 0.406 apps: 0.0122
            Per-app
            Uid u0a250: 14.2 ( cpu=6.1 screen=5.8 wifi=2.3 )
            Uid u0a331: 0.42 ( cpu=0.38 wake=0.04 )
        """.trimIndent()

        val selfUid = 10_331 // u0a331
        val parsed = DumpsysParsers.parseBatteryStats(
            raw = dump,
            selfUid = selfUid,
            uidResolver = { uid ->
                if (uid == selfUid) "com.pixelstats.app" to "Pixel Stats"
                else "com.example.app" to "Example App"
            }
        )

        assertEquals(4970.0, parsed.breakdown.capacityMah, 0.01)
        assertEquals(35.0, parsed.breakdown.actualDrainMah, 0.01)
        assertEquals(12.8, parsed.breakdown.components["wifi"]!!, 0.01)
        assertEquals(5.65, parsed.breakdown.screenOnComponents["cpu"]!!, 0.01)
        assertEquals(0.343, parsed.breakdown.screenOffComponents["cpu"]!!, 0.001)

        assertEquals(2, parsed.appEntries.size)
        val self = parsed.appEntries.firstOrNull { it.isSelf }
        assertNotNull(self)
        assertEquals("Pixel Stats", self!!.appLabel)
        assertEquals(0.42, self.totalMah, 0.001)
        assertEquals(0.38, self.cpuMah, 0.001)
        assertEquals(0.04, self.wakelockMah, 0.001)
    }

    @Test
    fun `hardware catalog maps Pixel 11 Pro ODPM rails cleanly`() {
        assertEquals("CPU", PixelHardwareCatalog.resolveRail("S2M_VDD_CPU2").subsystemGroup)
        assertEquals("GPU", PixelHardwareCatalog.resolveRail("S2S_VDD_GPU").subsystemGroup)
        assertEquals("TPU / AI", PixelHardwareCatalog.resolveRail("S7M_VDD_TPU").subsystemGroup)
        assertEquals("Display", PixelHardwareCatalog.resolveRail("VSYS_DISPLAY").subsystemGroup)
        assertEquals("Modem", PixelHardwareCatalog.resolveRail("VSYS_MODEM_G1").subsystemGroup)
        assertEquals("Wi-Fi & BT", PixelHardwareCatalog.resolveRail("VSYS_WLAN_BT_MMWAVE").subsystemGroup)
        assertTrue(PixelHardwareCatalog.resolveRail("VSYS_ALL").isTotalBus)
        // Auto-discovery fallback for prefixed PowerMonitor API names
        assertEquals("CPU", PixelHardwareCatalog.resolveRail("[ODPM] S13M_VDD_CPU0 (CPU)").subsystemGroup)
    }

    @Test
    fun `aggregation engine computes avg, peak, energy, and screen-on vs screen-off drain`() {
        val t0 = 1_700_000_000_000L
        val samples = listOf(
            // 30 minutes screen on at 3000 mW, battery drops 5%
            TelemetrySampleEntity(1, t0, 80, 3900, 769_000, 3000.0, 34.0, false, true, 30.0, 6000, 12000, 1000, 500, 36.0, 42.0, 0),
            TelemetrySampleEntity(2, t0 + 15 * 60_000L, 78, 3880, 773_000, 3000.0, 35.0, false, true, 35.0, 6200, 12000, 2000, 500, 37.0, 44.0, 0),
            TelemetrySampleEntity(3, t0 + 30 * 60_000L, 75, 3860, 777_000, 3000.0, 36.0, false, true, 40.0, 6400, 12000, 1500, 500, 38.0, 45.0, 0),
            // 30 minutes screen off at 400 mW, battery drops 1%
            TelemetrySampleEntity(4, t0 + 60 * 60_000L, 74, 3850, 104_000, 400.0, 31.0, false, false, 5.0, 5800, 12000, 100, 50, 31.0, 33.0, 0)
        )

        val agg = AggregationEngine.compute(TimeWindow.ONE_HOUR, samples)
        assertEquals(4, agg.sampleCount)
        assertEquals(3000.0, agg.peakPowerMw, 0.1)
        assertEquals(400.0, agg.minPowerMw, 0.1)
        assertTrue(agg.totalEnergyMwh > 1500.0)
        assertTrue(agg.screenOnDrainPctPerHr > agg.screenOffDrainPctPerHr)
        assertEquals(3000.0, agg.screenOnAvgPowerMw, 0.1)
        assertEquals(400.0, agg.screenOffAvgPowerMw, 0.1)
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
        assertEquals(34.0, cpu.totalCpuPct, 0.01)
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
    fun `parseBatteryStats survives blank lines and parses multi-profile UIDs`() {
        val dump = """
          Estimated power use (mAh):
            Capacity: 4970, Computed drain: 40.0, actual drain: 40.0

            Global
            screen: 10.0 apps: 10.0

            Per-app
            Uid u0s1000: 8.0 ( cpu=5.0 )
            Uid u0i9001: 2.5 ( cpu=2.5 )
            Uid u10a250: 4.0 ( wifi=4.0 )

          All wakeup reasons:
            Wakeup reason foo: 10ms
        """.trimIndent()

        val parsed = DumpsysParsers.parseBatteryStats(dump)
        assertEquals(3, parsed.appEntries.size)
        assertEquals(1000, DumpsysParsers.parseAndroidUid("u0s1000"))
        assertEquals(108_001, DumpsysParsers.parseAndroidUid("u0i9001"))
        assertEquals(1_010_250, DumpsysParsers.parseAndroidUid("u10a250"))
        assertEquals(20_005, DumpsysParsers.parseAndroidUid("u0sdk5"))
        assertTrue(parsed.appEntries.any { it.uid == 1_010_250 && it.wifiMah == 4.0 })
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
        val cmds = com.pixelstats.app.data.shizuku.DiagnosticCommand.entries
        assertTrue(cmds.isNotEmpty())
        cmds.forEach { cmd ->
            assertEquals(cmd, com.pixelstats.app.data.shizuku.DiagnosticCommand.fromId(cmd.id))
            assertFalse(cmd.argv.first().endsWith("/sh"))
            assertFalse(cmd.argv.contains("-c"))
        }
    }

    @Test
    fun `aggregation engine avoids false 30pct per hr spikes on short low-power tick`() {
        val t0 = 1_700_000_000_000L
        val samples = listOf(
            // 2-minute screen-off window at 400 mW where battery drops 1% due to integer rounding
            TelemetrySampleEntity(1, t0, 75, 3850, 104_000, 400.0, 31.0, false, false, 3.0, 5800, 12000, 0, 0, 31.0, 33.0, 0),
            TelemetrySampleEntity(2, t0 + 2 * 60_000L, 74, 3850, 104_000, 400.0, 31.0, false, false, 3.0, 5800, 12000, 0, 0, 31.0, 33.0, 0)
        )
        val agg = AggregationEngine.compute(TimeWindow.ONE_HOUR, samples)
        // ~400 mW on 19.13 Wh battery is ~2.1%/h, NOT 30%/h
        assertTrue("Expected realistic screen-off rate, got ${agg.screenOffDrainPctPerHr}", agg.screenOffDrainPctPerHr < 5.0)
        assertTrue(agg.screenOffDrainPctPerHr > 1.0)
    }
}
