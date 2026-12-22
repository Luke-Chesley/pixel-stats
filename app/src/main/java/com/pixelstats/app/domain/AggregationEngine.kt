package com.pixelstats.app.domain

import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import kotlin.math.abs

/**
 * Pure Kotlin aggregation and downsampling engine for Live, 1h, 24h, 7d, and Since-Charge
 * windows — using consistent time-weighted trapezoidal integration over well-observed
 * intervals and keeping mixed screen transitions and long gaps out of per-state rates.
 */
object AggregationEngine {

    const val MAX_OBSERVED_GAP_MS = 35 * 60_000L
    private const val MIN_OVERALL_SLOPE_MS = 15 * 60_000L

    fun compute(
        window: TimeWindow,
        samples: List<TelemetrySampleEntity>,
        selfMetrics: List<SelfMetricEntity> = emptyList(),
        designCapacityMah: Double = 4970.0,
        maxChartPoints: Int = 36,
        isFallbackSinceCharge: Boolean = false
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
                selfOverheadSeriesMs = emptyList(),
                isFallbackSinceCharge = isFallbackSinceCharge
            )
        }

        val sorted = ensureSortedByTimestamp(samples)
        val discharging = sorted.filter { !it.isCharging && it.powerMw >= 0.0 }
        val powerPool = if (discharging.isNotEmpty()) discharging else sorted

        val peakPower = powerPool.maxOf { abs(it.powerMw) }
        val minPower = powerPool.minOf { abs(it.powerMw) }

        var totalEnergyMwh = 0.0
        var totalDrainMah = 0.0
        var coveredDischargingMs = 0L
        var transitionMs = 0L
        var gapMs = 0L
        var unpluggedSpanMs = 0L
        var unpluggedDropPct = 0.0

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
            if (!curr.isCharging && curr.powerMw >= 0.0) {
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
                val rawDtMs = curr.timestampMs - prev.timestampMs
                if (rawDtMs <= 0L) continue

                val bothDischarging = !curr.isCharging && !prev.isCharging &&
                    prev.powerMw >= 0.0 && curr.powerMw >= 0.0
                if (bothDischarging) {
                    unpluggedSpanMs += rawDtMs
                    unpluggedDropPct += (prev.batteryLevelPct - curr.batteryLevelPct).coerceAtLeast(0)
                }

                if (rawDtMs > MAX_OBSERVED_GAP_MS) {
                    gapMs += rawDtMs
                    continue
                }

                if (bothDischarging) {
                    val dtHours = rawDtMs / 3_600_000.0
                    val midMw = (abs(prev.powerMw) + abs(curr.powerMw)) / 2.0
                    val midVoltageV = ((prev.voltageMv + curr.voltageMv) / 2000.0).coerceAtLeast(3.4)
                    val intervalMwh = midMw * dtHours

                    coveredDischargingMs += rawDtMs
                    totalEnergyMwh += intervalMwh
                    totalDrainMah += (midMw / midVoltageV) * dtHours

                    if (prev.isScreenOn == curr.isScreenOn) {
                        val pctDrop = (prev.batteryLevelPct - curr.batteryLevelPct).coerceAtLeast(0)
                        if (curr.isScreenOn) {
                            screenOnMs += rawDtMs
                            screenOnDropPct += pctDrop
                            screenOnEnergyMwh += intervalMwh
                        } else {
                            screenOffMs += rawDtMs
                            screenOffDropPct += pctDrop
                            screenOffEnergyMwh += intervalMwh
                        }
                    } else {
                        // Mixed screen-on/off pair without a boundary sample: count toward total energy
                        // only so neither pure screen-on nor pure screen-off drain is distorted.
                        transitionMs += rawDtMs
                    }
                }
            }
        }

        val coveredHours = coveredDischargingMs / 3_600_000.0
        val avgPower = if (coveredHours > 0.0) {
            totalEnergyMwh / coveredHours
        } else {
            powerPool.map { abs(it.powerMw) }.average()
        }

        val nominalWh = (designCapacityMah * 3.85) / 1000.0
        val screenOnHours = screenOnMs / 3_600_000.0
        val screenOffHours = screenOffMs / 3_600_000.0

        val screenOnAvgMw = when {
            screenOnHours > 0.0 -> screenOnEnergyMwh / screenOnHours
            gapMs == 0L && screenOnCount > 0 -> screenOnPowerSum / screenOnCount
            else -> 0.0
        }
        val screenOffAvgMw = when {
            screenOffHours > 0.0 -> screenOffEnergyMwh / screenOffHours
            gapMs == 0L && screenOffCount > 0 -> screenOffPowerSum / screenOffCount
            else -> 0.0
        }

        // Require >= 1h and >= 3% drop in pure same-state intervals before using integer % slope;
        // otherwise derive consistently from that state's time-weighted mW on nominal Wh.
        val screenOnDrainRate = when {
            screenOnHours >= 1.0 && screenOnDropPct >= 3.0 -> screenOnDropPct / screenOnHours
            screenOnAvgMw > 0.0 && nominalWh > 0.0 -> (screenOnAvgMw / 1000.0) / nominalWh * 100.0
            else -> 0.0
        }
        val screenOffDrainRate = when {
            screenOffHours >= 1.0 && screenOffDropPct >= 3.0 -> screenOffDropPct / screenOffHours
            screenOffAvgMw > 0.0 && nominalWh > 0.0 -> (screenOffAvgMw / 1000.0) / nominalWh * 100.0
            else -> 0.0
        }

        // Endpoint slope uses unclamped elapsed time so multi-hour gaps report true %/h
        val overallDrainPctPerHr = if (unpluggedSpanMs >= MIN_OVERALL_SLOPE_MS && unpluggedDropPct > 0.0) {
            unpluggedDropPct / (unpluggedSpanMs / 3_600_000.0)
        } else {
            0.0
        }

        val avgTemp = sorted.map { if (it.skinTempC > 0.0) it.skinTempC else it.batteryTempC }.average()
        val peakTemp = sorted.maxOf { if (it.skinTempC > 0.0) it.skinTempC else it.batteryTempC }
        val avgCpu = sorted.map { it.cpuLoadPct }.average()
        val peakCpu = sorted.maxOf { it.cpuLoadPct }
        val ramPcts = sorted.map {
            if (it.ramTotalMb > 0) (it.ramUsedMb.toDouble() / it.ramTotalMb * 100.0) else 0.0
        }
        val avgRam = ramPcts.average()
        val peakRam = ramPcts.maxOrNull() ?: 0.0

        val sortedSelf = ensureSelfSortedByTimestamp(selfMetrics)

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
            ramSeriesPct = downsample(ramPcts.map { it.toFloat() }, maxChartPoints),
            netSeriesKbps = downsample(
                sorted.map { ((it.rxBytesPerSec + it.txBytesPerSec) / 1024f) },
                maxChartPoints
            ),
            selfOverheadSeriesMs = downsample(
                sortedSelf.map { it.sampleDurationMs.toFloat() },
                maxChartPoints
            ),
            peakCpuPct = peakCpu,
            peakRamPct = peakRam,
            coveredMinutes = coveredDischargingMs / 60_000.0,
            transitionMinutes = transitionMs / 60_000.0,
            gapMinutes = gapMs / 60_000.0,
            overallDrainPctPerHr = overallDrainPctPerHr,
            isFallbackSinceCharge = isFallbackSinceCharge
        )
    }

    private fun ensureSortedByTimestamp(list: List<TelemetrySampleEntity>): List<TelemetrySampleEntity> {
        for (i in 1 until list.size) {
            if (list[i].timestampMs < list[i - 1].timestampMs) {
                return list.sortedBy { it.timestampMs }
            }
        }
        return list
    }

    private fun ensureSelfSortedByTimestamp(list: List<SelfMetricEntity>): List<SelfMetricEntity> {
        for (i in 1 until list.size) {
            if (list[i].timestampMs < list[i - 1].timestampMs) {
                return list.sortedBy { it.timestampMs }
            }
        }
        return list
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
