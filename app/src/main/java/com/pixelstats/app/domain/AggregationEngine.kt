package com.pixelstats.app.domain

import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import kotlin.math.abs

/**
 * Pure Kotlin aggregation and downsampling engine for Live, 1h, 24h, 7d, and Since-Charge
 * windows — computing avg, peak, min, total energy (mWh/mAh), and screen-on vs screen-off drain.
 */
object AggregationEngine {

    fun compute(
        window: TimeWindow,
        samples: List<TelemetrySampleEntity>,
        selfMetrics: List<SelfMetricEntity> = emptyList(),
        designCapacityMah: Double = 4970.0,
        maxChartPoints: Int = 36
    ): AggregatedStats {
        if (samples.isEmpty()) {
            return AggregatedStats(
                window = window,
                sampleCount = 0,
                avgPowerMw = 0.0,
                peakPowerMw = 0.0,
                minPowerMw = 0.0,
                totalEnergyMwh = 0.0,
                totalDrainMah = 0.0,
                screenOnAvgPowerMw = 0.0,
                screenOffAvgPowerMw = 0.0,
                screenOnMinutes = 0.0,
                screenOffMinutes = 0.0,
                screenOnDrainPctPerHr = 0.0,
                screenOffDrainPctPerHr = 0.0,
                avgTempC = 0.0,
                peakTempC = 0.0,
                avgCpuPct = 0.0,
                avgRamPct = 0.0,
                powerSeriesMw = emptyList(),
                batterySeriesPct = emptyList(),
                tempSeriesC = emptyList(),
                cpuSeriesPct = emptyList(),
                ramSeriesPct = emptyList(),
                netSeriesKbps = emptyList(),
                selfOverheadSeriesMs = emptyList()
            )
        }

        val sorted = samples.sortedBy { it.timestampMs }
        val discharging = sorted.filter { !it.isCharging && it.powerMw >= 0.0 }
        val powerPool = if (discharging.isNotEmpty()) discharging else sorted

        val avgPower = powerPool.map { abs(it.powerMw) }.average()
        val peakPower = powerPool.maxOf { abs(it.powerMw) }
        val minPower = powerPool.minOf { abs(it.powerMw) }

        var totalEnergyMwh = 0.0
        var totalDrainMah = 0.0
        var screenOnMs = 0L
        var screenOffMs = 0L
        var screenOnPowerSum = 0.0
        var screenOnCount = 0
        var screenOffPowerSum = 0.0
        var screenOffCount = 0
        var screenOnDropPct = 0.0
        var screenOffDropPct = 0.0
        var screenOnEnergyMwh = 0.0
        var screenOffEnergyMwh = 0.0

        for (i in sorted.indices) {
            val curr = sorted[i]
            if (!curr.isCharging) {
                if (curr.isScreenOn) {
                    screenOnPowerSum += abs(curr.powerMw)
                    screenOnCount++
                } else {
                    screenOffPowerSum += abs(curr.powerMw)
                    screenOffCount++
                }
            }
            if (i > 0) {
                val prev = sorted[i - 1]
                val dtMs = (curr.timestampMs - prev.timestampMs).coerceIn(0L, 60 * 60_000L)
                val dtHours = dtMs / 3_600_000.0
                if (!curr.isCharging && !prev.isCharging) {
                    val midMw = (abs(prev.powerMw) + abs(curr.powerMw)) / 2.0
                    val midVoltageV = ((prev.voltageMv + curr.voltageMv) / 2000.0).coerceAtLeast(3.4)
                    val intervalMwh = midMw * dtHours
                    totalEnergyMwh += intervalMwh
                    totalDrainMah += (midMw / midVoltageV) * dtHours

                    val pctDrop = (prev.batteryLevelPct - curr.batteryLevelPct).coerceAtLeast(0)
                    if (curr.isScreenOn) {
                        screenOnMs += dtMs
                        screenOnDropPct += pctDrop
                        screenOnEnergyMwh += intervalMwh
                    } else {
                        screenOffMs += dtMs
                        screenOffDropPct += pctDrop
                        screenOffEnergyMwh += intervalMwh
                    }
                }
            }
        }

        val screenOnHours = screenOnMs / 3_600_000.0
        val screenOffHours = screenOffMs / 3_600_000.0
        val screenOnAvgMw = if (screenOnCount > 0) screenOnPowerSum / screenOnCount else 0.0
        val screenOffAvgMw = if (screenOffCount > 0) screenOffPowerSum / screenOffCount else 0.0

        // Require >= 1h and >= 3% drop before using integer battery % slope; otherwise derive from integrated energy/mW
        val nominalWh = (designCapacityMah * 3.85) / 1000.0
        val screenOnDrainRate = when {
            screenOnHours >= 1.0 && screenOnDropPct >= 3.0 -> screenOnDropPct / screenOnHours
            screenOnHours > 0.01 && nominalWh > 0.0 -> ((screenOnEnergyMwh / screenOnHours) / 1000.0) / nominalWh * 100.0
            screenOnAvgMw > 0.0 && nominalWh > 0.0 -> (screenOnAvgMw / 1000.0) / nominalWh * 100.0
            else -> 0.0
        }
        val screenOffDrainRate = when {
            screenOffHours >= 1.0 && screenOffDropPct >= 3.0 -> screenOffDropPct / screenOffHours
            screenOffHours > 0.01 && nominalWh > 0.0 -> ((screenOffEnergyMwh / screenOffHours) / 1000.0) / nominalWh * 100.0
            screenOffAvgMw > 0.0 && nominalWh > 0.0 -> (screenOffAvgMw / 1000.0) / nominalWh * 100.0
            else -> 0.0
        }

        val avgTemp = sorted.map { if (it.skinTempC > 0.0) it.skinTempC else it.batteryTempC }.average()
        val peakTemp = sorted.maxOf { if (it.skinTempC > 0.0) it.skinTempC else it.batteryTempC }
        val avgCpu = sorted.map { it.cpuLoadPct }.average()
        val avgRam = sorted.map {
            if (it.ramTotalMb > 0) (it.ramUsedMb.toDouble() / it.ramTotalMb * 100.0) else 0.0
        }.average()

        return AggregatedStats(
            window = window,
            sampleCount = sorted.size,
            avgPowerMw = avgPower,
            peakPowerMw = peakPower,
            minPowerMw = minPower,
            totalEnergyMwh = totalEnergyMwh,
            totalDrainMah = totalDrainMah,
            screenOnAvgPowerMw = screenOnAvgMw,
            screenOffAvgPowerMw = screenOffAvgMw,
            screenOnMinutes = screenOnMs / 60_000.0,
            screenOffMinutes = screenOffMs / 60_000.0,
            screenOnDrainPctPerHr = screenOnDrainRate,
            screenOffDrainPctPerHr = screenOffDrainRate,
            avgTempC = avgTemp,
            peakTempC = peakTemp,
            avgCpuPct = avgCpu,
            avgRamPct = avgRam,
            powerSeriesMw = downsample(sorted.map { abs(it.powerMw).toFloat() }, maxChartPoints),
            batterySeriesPct = downsample(sorted.map { it.batteryLevelPct.toFloat() }, maxChartPoints),
            tempSeriesC = downsample(
                sorted.map { (if (it.skinTempC > 0.0) it.skinTempC else it.batteryTempC).toFloat() },
                maxChartPoints
            ),
            cpuSeriesPct = downsample(sorted.map { it.cpuLoadPct.toFloat() }, maxChartPoints),
            ramSeriesPct = downsample(
                sorted.map {
                    if (it.ramTotalMb > 0) (it.ramUsedMb.toFloat() / it.ramTotalMb * 100f) else 0f
                },
                maxChartPoints
            ),
            netSeriesKbps = downsample(
                sorted.map { ((it.rxBytesPerSec + it.txBytesPerSec) / 1024f) },
                maxChartPoints
            ),
            selfOverheadSeriesMs = downsample(
                selfMetrics.sortedBy { it.timestampMs }.map { it.sampleDurationMs.toFloat() },
                maxChartPoints
            )
        )
    }

    fun downsample(values: List<Float>, maxPoints: Int): List<Float> {
        if (values.size <= maxPoints || maxPoints <= 0) return values
        val bucketSize = values.size.toDouble() / maxPoints
        return List(maxPoints) { idx ->
            val start = (idx * bucketSize).toInt().coerceIn(0, values.lastIndex)
            val end = (((idx + 1) * bucketSize).toInt()).coerceIn(start + 1, values.size)
            var sum = 0f
            for (i in start until end) sum += values[i]
            sum / (end - start)
        }
    }
}
