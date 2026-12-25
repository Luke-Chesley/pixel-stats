package com.pixelstats.app.domain

import com.pixelstats.app.data.db.SelfMetricEntity
import com.pixelstats.app.data.db.TelemetrySampleEntity
import kotlin.math.abs

/**
 * Pure Kotlin aggregation and elapsed-time bucket downsampling engine for Live, 1h, 24h, 7d,
 * and Since-Charge windows — preserving validity flags so missing readings never become zeroes,
 * separating charging from discharge, computing signed net discharge slopes per uninterrupted
 * segment, and inserting Float.NaN breaks across unobserved long gaps.
 */
object AggregationEngine {

    const val MAX_OBSERVED_GAP_MS = 35 * 60_000L
    private const val MIN_OVERALL_SLOPE_MS = 15 * 60_000L
    private const val SPARSE_STATE_MIN_MS = 5 * 60_000L

    data class TimedPoint(val timestampMs: Long, val value: Float)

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

        var validDischargeCount = 0
        var dischargePowerSum = 0.0
        var peakPower = 0.0
        var minPower = Double.POSITIVE_INFINITY
        var validChargingCount = 0
        var chargePowerSum = 0.0
        var peakChargePowerMw = 0.0
        var tempSum = 0.0
        var peakTemp = Double.NEGATIVE_INFINITY
        var validCpuCount = 0
        var cpuSum = 0.0
        var peakCpu = 0.0
        var ramSum = 0.0
        var peakRam = 0.0

        val powerPoints = ArrayList<TimedPoint>(sorted.size)
        val batteryPoints = ArrayList<TimedPoint>(sorted.size)
        val tempPoints = ArrayList<TimedPoint>(sorted.size)
        val cpuPoints = ArrayList<TimedPoint>(sorted.size)
        val ramPoints = ArrayList<TimedPoint>(sorted.size)
        val netPoints = ArrayList<TimedPoint>(sorted.size)

        var totalEnergyMwh = 0.0
        var totalDrainMah = 0.0
        var coveredDischargingMs = 0L
        var missingPowerMs = 0L
        var transitionMs = 0L
        var gapMs = 0L

        var screenOnMs = 0L
        var screenOffMs = 0L
        var screenOnPowerSum = 0.0
        var screenOnCount = 0
        var screenOffPowerSum = 0.0
        var screenOffCount = 0
        var screenOnEnergyMwh = 0.0
        var screenOffEnergyMwh = 0.0

        // Track contiguous uninterrupted discharge segments for signed net slope (handles ±1% bounce)
        var unpluggedSpanMs = 0L
        var unpluggedNetDropPct = 0.0
        var segStart: TelemetrySampleEntity? = null
        var segLast: TelemetrySampleEntity? = null

        // Track contiguous same-screen-state discharge runs (no long gap) for signed net slope
        var screenOnNetDropPct = 0.0
        var screenOffNetDropPct = 0.0
        var stateRunStart: TelemetrySampleEntity? = null
        var stateRunLast: TelemetrySampleEntity? = null

        fun flushUnpluggedSegment() {
            val start = segStart
            val last = segLast
            if (start != null && last != null && last.timestampMs > start.timestampMs) {
                unpluggedSpanMs += (last.timestampMs - start.timestampMs)
                unpluggedNetDropPct += (start.batteryLevelPct - last.batteryLevelPct).toDouble()
            }
            segStart = null
            segLast = null
        }

        fun flushStateRun() {
            val start = stateRunStart
            val last = stateRunLast
            if (start != null && last != null && last.timestampMs > start.timestampMs) {
                val netDrop = (start.batteryLevelPct - last.batteryLevelPct).toDouble()
                if (start.isScreenOn) screenOnNetDropPct += netDrop else screenOffNetDropPct += netDrop
            }
            stateRunStart = null
            stateRunLast = null
        }

        for (i in sorted.indices) {
            val curr = sorted[i]
            val currValidDischarge = !curr.isCharging && curr.currentValid && curr.powerMw >= 0.0
            if (currValidDischarge) {
                validDischargeCount++
                dischargePowerSum += curr.powerMw
                if (curr.powerMw > peakPower) peakPower = curr.powerMw
                if (curr.powerMw < minPower) minPower = curr.powerMw
                if (curr.isScreenOn) {
                    screenOnPowerSum += curr.powerMw
                    screenOnCount++
                } else {
                    screenOffPowerSum += curr.powerMw
                    screenOffCount++
                }
            }
            if (curr.currentValid && (curr.isCharging || curr.powerMw < 0.0)) {
                val mag = abs(curr.powerMw)
                validChargingCount++
                chargePowerSum += mag
                if (mag > peakChargePowerMw) peakChargePowerMw = mag
            }
            if (curr.currentValid) {
                powerPoints.add(TimedPoint(curr.timestampMs, abs(curr.powerMw).toFloat()))
            }

            batteryPoints.add(TimedPoint(curr.timestampMs, curr.batteryLevelPct.toFloat()))

            val effTemp = if (curr.skinTempC > 0.0) curr.skinTempC else curr.batteryTempC
            tempSum += effTemp
            if (effTemp > peakTemp) peakTemp = effTemp
            tempPoints.add(TimedPoint(curr.timestampMs, effTemp.toFloat()))

            if (curr.cpuValid) {
                validCpuCount++
                cpuSum += curr.cpuLoadPct
                if (curr.cpuLoadPct > peakCpu) peakCpu = curr.cpuLoadPct
                cpuPoints.add(TimedPoint(curr.timestampMs, curr.cpuLoadPct.toFloat()))
            }

            val ramPct = if (curr.ramTotalMb > 0) (curr.ramUsedMb.toDouble() / curr.ramTotalMb * 100.0) else 0.0
            ramSum += ramPct
            if (ramPct > peakRam) peakRam = ramPct
            ramPoints.add(TimedPoint(curr.timestampMs, ramPct.toFloat()))

            netPoints.add(TimedPoint(curr.timestampMs, (curr.rxBytesPerSec + curr.txBytesPerSec) / 1024f))

            if (!curr.isCharging) {
                val prevSeg = segLast
                if (segStart == null || prevSeg == null) {
                    segStart = curr
                    segLast = curr
                } else if (curr.batteryLevelPct - prevSeg.batteryLevelPct >= 2) {
                    // Jump of >= 2% indicates an unlogged charge session; start a new segment
                    flushUnpluggedSegment()
                    segStart = curr
                    segLast = curr
                } else {
                    segLast = curr
                }
            } else {
                flushUnpluggedSegment()
            }

            if (i > 0) {
                val prev = sorted[i - 1]
                val rawDtMs = curr.timestampMs - prev.timestampMs
                if (rawDtMs <= 0L) continue

                if (rawDtMs > MAX_OBSERVED_GAP_MS) {
                    gapMs += rawDtMs
                    flushStateRun()
                    if (!curr.isCharging) {
                        stateRunStart = curr
                        stateRunLast = curr
                    }
                    continue
                }

                if (!prev.isCharging && !curr.isCharging) {
                    if (prev.isScreenOn == curr.isScreenOn && curr.batteryLevelPct - prev.batteryLevelPct < 2) {
                        if (stateRunStart == null || stateRunLast?.timestampMs != prev.timestampMs || stateRunStart?.isScreenOn != prev.isScreenOn) {
                            flushStateRun()
                            stateRunStart = prev
                        }
                        stateRunLast = curr
                    } else {
                        flushStateRun()
                        stateRunStart = curr
                        stateRunLast = curr
                    }

                    val bothPowerValid = prev.currentValid && curr.currentValid &&
                        prev.powerMw >= 0.0 && curr.powerMw >= 0.0
                    if (!bothPowerValid) {
                        missingPowerMs += rawDtMs
                        continue
                    }

                    val dtHours = rawDtMs / 3_600_000.0
                    val midMw = (prev.powerMw + curr.powerMw) / 2.0
                    val midVoltageV = ((prev.voltageMv + curr.voltageMv) / 2000.0).coerceAtLeast(3.4)
                    val intervalMwh = midMw * dtHours

                    coveredDischargingMs += rawDtMs
                    totalEnergyMwh += intervalMwh
                    totalDrainMah += (midMw / midVoltageV) * dtHours

                    if (prev.isScreenOn == curr.isScreenOn) {
                        if (curr.isScreenOn) {
                            screenOnMs += rawDtMs
                            screenOnEnergyMwh += intervalMwh
                        } else {
                            screenOffMs += rawDtMs
                            screenOffEnergyMwh += intervalMwh
                        }
                    } else {
                        // Mixed screen-on/off pair without a boundary sample: count toward total energy
                        // only so neither pure screen-on nor pure screen-off drain is distorted.
                        transitionMs += rawDtMs
                    }
                } else {
                    flushStateRun()
                }
            } else if (!curr.isCharging) {
                stateRunStart = curr
                stateRunLast = curr
            }
        }
        flushUnpluggedSegment()
        flushStateRun()

        val hasDischargePower = validDischargeCount > 0
        val isChargingOnly = !hasDischargePower && validChargingCount > 0
        val effectivePeakPower = if (hasDischargePower) peakPower else 0.0
        val effectiveMinPower = if (hasDischargePower && minPower.isFinite()) minPower else 0.0
        val avgChargePowerMw = if (validChargingCount > 0) chargePowerSum / validChargingCount else 0.0

        val coveredHours = coveredDischargingMs / 3_600_000.0
        val avgPower: Double
        val isPowerEstimated: Boolean
        when {
            coveredHours > 0.0 -> {
                avgPower = totalEnergyMwh / coveredHours
                isPowerEstimated = missingPowerMs > 0L
            }
            validDischargeCount > 0 -> {
                avgPower = dischargePowerSum / validDischargeCount
                isPowerEstimated = true
            }
            else -> {
                avgPower = 0.0
                isPowerEstimated = false
            }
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

        // Require >= 1h and >= 3% net drop in pure same-state intervals before using integer % slope;
        // otherwise derive consistently from that state's time-weighted mW on nominal Wh.
        val screenOnDrainRate = when {
            screenOnHours >= 1.0 && screenOnNetDropPct >= 3.0 -> screenOnNetDropPct / screenOnHours
            screenOnAvgMw > 0.0 && nominalWh > 0.0 -> (screenOnAvgMw / 1000.0) / nominalWh * 100.0
            else -> 0.0
        }
        val screenOffDrainRate = when {
            screenOffHours >= 1.0 && screenOffNetDropPct >= 3.0 -> screenOffNetDropPct / screenOffHours
            screenOffAvgMw > 0.0 && nominalWh > 0.0 -> (screenOffAvgMw / 1000.0) / nominalWh * 100.0
            else -> 0.0
        }
        val isScreenOnRateEstimated = screenOnDrainRate > 0.0 && screenOnMs < SPARSE_STATE_MIN_MS
        val isScreenOffRateEstimated = screenOffDrainRate > 0.0 && screenOffMs < SPARSE_STATE_MIN_MS

        // Signed net endpoint slope across uninterrupted discharge segments
        val overallDrainPctPerHr = if (unpluggedSpanMs >= MIN_OVERALL_SLOPE_MS) {
            (unpluggedNetDropPct / (unpluggedSpanMs / 3_600_000.0)).coerceAtLeast(0.0)
        } else {
            0.0
        }

        val avgTemp = tempSum / sorted.size
        val effectivePeakTemp = if (peakTemp.isFinite()) peakTemp else 0.0

        val hasCpuHistory = validCpuCount > 0
        val avgCpu = if (hasCpuHistory) cpuSum / validCpuCount else 0.0

        val avgRam = ramSum / sorted.size
        val sortedSelf = ensureSelfSortedByTimestamp(selfMetrics)

        return AggregatedStats(
            window = window,
            sampleCount = sorted.size,
            avgPowerMw = avgPower,
            peakPowerMw = effectivePeakPower,
            minPowerMw = effectiveMinPower,
            totalEnergyMwh = totalEnergyMwh,
            totalDrainMah = totalDrainMah,
            screenOnAvgPowerMw = screenOnAvgMw,
            screenOffAvgPowerMw = screenOffAvgMw,
            screenOnMinutes = screenOnMs / 60_000.0,
            screenOffMinutes = screenOffMs / 60_000.0,
            screenOnDrainPctPerHr = screenOnDrainRate,
            screenOffDrainPctPerHr = screenOffDrainRate,
            avgTempC = avgTemp,
            peakTempC = effectivePeakTemp,
            avgCpuPct = avgCpu,
            avgRamPct = avgRam,
            powerSeriesMw = downsampleByTime(powerPoints, maxChartPoints),
            batterySeriesPct = downsampleByTime(batteryPoints, maxChartPoints),
            tempSeriesC = downsampleByTime(tempPoints, maxChartPoints),
            cpuSeriesPct = downsampleByTime(cpuPoints, maxChartPoints),
            ramSeriesPct = downsampleByTime(ramPoints, maxChartPoints),
            netSeriesKbps = downsampleByTime(netPoints, maxChartPoints),
            selfOverheadSeriesMs = downsampleByTime(
                sortedSelf.map { TimedPoint(it.timestampMs, it.sampleDurationMs.toFloat()) },
                maxChartPoints
            ),
            peakCpuPct = peakCpu,
            peakRamPct = peakRam,
            coveredMinutes = coveredDischargingMs / 60_000.0,
            transitionMinutes = transitionMs / 60_000.0,
            gapMinutes = gapMs / 60_000.0,
            overallDrainPctPerHr = overallDrainPctPerHr,
            isFallbackSinceCharge = isFallbackSinceCharge,
            hasDischargePower = hasDischargePower,
            isChargingOnly = isChargingOnly,
            avgChargePowerMw = avgChargePowerMw,
            peakChargePowerMw = peakChargePowerMw,
            isPowerEstimated = isPowerEstimated,
            isScreenOnRateEstimated = isScreenOnRateEstimated,
            isScreenOffRateEstimated = isScreenOffRateEstimated,
            missingPowerMinutes = missingPowerMs / 60_000.0,
            hasCpuHistory = hasCpuHistory,
            validCpuSampleCount = validCpuCount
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

    /**
     * Downsamples irregular time-series into equal elapsed-time buckets so bursty foreground
     * sampling does not crowd out sparse background intervals. Inserts Float.NaN for buckets
     * spanning gaps longer than maxGapMs.
     */
    fun downsampleByTime(
        points: List<TimedPoint>,
        maxPoints: Int,
        maxGapMs: Long = MAX_OBSERVED_GAP_MS
    ): List<Float> {
        if (points.isEmpty() || maxPoints <= 0) return emptyList()
        if (points.size == 1) return listOf(points[0].value)
        var needsSort = false
        for (i in 1 until points.size) {
            if (points[i].timestampMs < points[i - 1].timestampMs) {
                needsSort = true
                break
            }
        }
        val sorted = if (needsSort) points.sortedBy { it.timestampMs } else points
        val tMin = sorted.first().timestampMs
        val tMax = sorted.last().timestampMs
        val spanMs = tMax - tMin
        if (spanMs <= 0L) {
            return listOf(sorted.map { it.value }.average().toFloat())
        }
        if (sorted.size == 2 && spanMs <= maxGapMs) {
            return listOf(sorted[0].value, sorted[1].value)
        }

        val bucketCount = maxPoints.coerceAtLeast(2)
        val sliceMs = spanMs.toDouble() / bucketCount
        val sums = DoubleArray(bucketCount)
        val counts = IntArray(bucketCount)

        for (p in sorted) {
            val idx = (((p.timestampMs - tMin) / sliceMs).toInt()).coerceIn(0, bucketCount - 1)
            sums[idx] += p.value.toDouble()
            counts[idx]++
        }

        val out = MutableList(bucketCount) { Float.NaN }
        var searchIdx = 0
        for (b in 0 until bucketCount) {
            if (counts[b] > 0) {
                out[b] = (sums[b] / counts[b]).toFloat()
            } else {
                val tMid = tMin + (b + 0.5) * sliceMs
                while (searchIdx + 1 < sorted.size && sorted[searchIdx + 1].timestampMs <= tMid) {
                    searchIdx++
                }
                val prev = sorted[searchIdx].takeIf { it.timestampMs <= tMid }
                val next = sorted.getOrNull(if (prev == null) searchIdx else searchIdx + 1)
                    ?.takeIf { it.timestampMs >= tMid }
                out[b] = when {
                    prev == null && next != null -> next.value
                    next == null && prev != null -> prev.value
                    prev != null && next != null -> {
                        val gap = next.timestampMs - prev.timestampMs
                        if (gap > maxGapMs) {
                            Float.NaN
                        } else if (gap <= 0L) {
                            prev.value
                        } else {
                            val ratio = (tMid - prev.timestampMs) / gap.toDouble()
                            (prev.value + (next.value - prev.value) * ratio).toFloat()
                        }
                    }
                    else -> Float.NaN
                }
            }
        }
        return out
    }

    /**
     * Index-based bar resampling that preserves Float.NaN gap buckets cleanly.
     */
    fun downsample(values: List<Float>, maxPoints: Int): List<Float> {
        if (values.size <= maxPoints || maxPoints <= 0) return values
        val bucketSize = values.size.toDouble() / maxPoints
        return List(maxPoints) { idx ->
            val start = (idx * bucketSize).toInt().coerceIn(0, values.lastIndex)
            val end = (((idx + 1) * bucketSize).toInt()).coerceIn(start + 1, values.size)
            var sum = 0f
            var finiteCount = 0
            for (i in start until end) {
                val v = values[i]
                if (v.isFinite()) {
                    sum += v
                    finiteCount++
                }
            }
            if (finiteCount > 0) sum / finiteCount else Float.NaN
        }
    }
}
