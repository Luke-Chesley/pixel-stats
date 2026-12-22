package com.pixelstats.app.data.collector

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.PowerMonitor
import android.os.PowerMonitorReadings
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.health.HealthStats
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import com.pixelstats.app.data.hardware.PixelHardwareCatalog
import com.pixelstats.app.data.parser.DumpsysParsers
import com.pixelstats.app.domain.BatterySnapshot
import com.pixelstats.app.domain.MemorySnapshot
import com.pixelstats.app.domain.NetworkSnapshot
import com.pixelstats.app.domain.PowerRailReading
import com.pixelstats.app.domain.StorageSnapshot
import com.pixelstats.app.domain.SubsystemPowerSlice
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

internal object BatteryFlowCalculator {
    data class FlowResult(
        val currentUa: Long,
        val powerMw: Double,
        val currentAvailable: Boolean
    )

    /**
     * Converts Android BATTERY_PROPERTY_CURRENT_NOW (positive = into battery / charging,
     * negative = out of battery / discharging) to the app convention
     * (positive = net discharge, negative = net charge) without overwriting direction
     * using charger plugged status.
     */
    fun compute(rawCurrentUa: Long, voltageMv: Int): FlowResult {
        if (rawCurrentUa == Long.MIN_VALUE) {
            return FlowResult(currentUa = 0L, powerMw = 0.0, currentAvailable = false)
        }
        val netDischargeUa = if (rawCurrentUa == Long.MAX_VALUE) -Long.MAX_VALUE else -rawCurrentUa
        val powerMw = (voltageMv / 1000.0) * (netDischargeUa / 1000.0)
        return FlowResult(currentUa = netDischargeUa, powerMw = powerMw, currentAvailable = true)
    }
}

internal object PowerMonitorAggregator {
    const val STALE_RAIL_MS = 120_000L

    data class RailState(
        val energyUws: Long,
        val timestampMs: Long,
        val powerMw: Double,
        val hasLiveDelta: Boolean,
        val updatedElapsedMs: Long
    )

    data class RawMonitorReading(
        val rawName: String,
        val isConsumer: Boolean,
        val energyUws: Long,
        val timestampMs: Long
    )

    data class AggregateResult(
        val rails: List<PowerRailReading>,
        val slices: List<SubsystemPowerSlice>,
        val isWarmingUp: Boolean,
        val intervalSec: Double?
    )

    fun aggregate(
        readings: List<RawMonitorReading>,
        prevStates: MutableMap<String, RailState>,
        nowElapsedMs: Long
    ): AggregateResult {
        val result = mutableListOf<PowerRailReading>()
        var intervalSec: Double? = null

        for (r in readings) {
            if (r.energyUws < 0L) continue
            val meta = PixelHardwareCatalog.resolveRail(r.rawName)
            val prev = prevStates[r.rawName]
            val state: RailState = when {
                prev == null -> {
                    // First observation: record baseline only (do not show boot-cumulative as live mW)
                    RailState(
                        energyUws = r.energyUws,
                        timestampMs = r.timestampMs,
                        powerMw = 0.0,
                        hasLiveDelta = false,
                        updatedElapsedMs = nowElapsedMs
                    )
                }
                r.timestampMs > prev.timestampMs && r.energyUws < prev.energyUws -> {
                    // Hardware counter reset / wrap: re-baseline cleanly
                    RailState(
                        energyUws = r.energyUws,
                        timestampMs = r.timestampMs,
                        powerMw = 0.0,
                        hasLiveDelta = false,
                        updatedElapsedMs = nowElapsedMs
                    )
                }
                r.timestampMs > prev.timestampMs -> {
                    val deltaSec = (r.timestampMs - prev.timestampMs) / 1000.0
                    if (deltaSec >= 0.5) {
                        val deltaUws = r.energyUws - prev.energyUws
                        val mw = (deltaUws / 1000.0) / deltaSec
                        intervalSec = maxOf(intervalSec ?: 0.0, deltaSec)
                        RailState(
                            energyUws = r.energyUws,
                            timestampMs = r.timestampMs,
                            powerMw = mw,
                            hasLiveDelta = true,
                            updatedElapsedMs = nowElapsedMs
                        )
                    } else {
                        prev
                    }
                }
                (nowElapsedMs - prev.updatedElapsedMs) > STALE_RAIL_MS -> {
                    prev.copy(powerMw = 0.0, hasLiveDelta = false)
                }
                else -> prev
            }
            prevStates[r.rawName] = state

            result += PowerRailReading(
                rawName = r.rawName,
                displayName = meta.displayName,
                subsystemGroup = meta.subsystemGroup,
                energyUws = r.energyUws,
                powerMw = state.powerMw,
                isEstimatedConsumer = r.isConsumer,
                hasLiveDelta = state.hasLiveDelta
            )
        }

        val sortedRails = result.sortedWith(
            compareByDescending<PowerRailReading> { it.hasLiveDelta }
                .thenByDescending { it.powerMw }
                .thenByDescending { it.energyUws }
        )

        // Keep physical ODPM measurement rails strictly separate from modeled EnergyConsumers,
        // and exclude total-bus channels to avoid double counting.
        val nonTotalMeasurements = sortedRails.filter {
            !it.isEstimatedConsumer && it.subsystemGroup != "Total Bus"
        }
        val nonTotalConsumers = sortedRails.filter {
            it.isEstimatedConsumer && it.subsystemGroup != "Total Bus"
        }
        val sourceRails = if (nonTotalMeasurements.isNotEmpty()) nonTotalMeasurements else nonTotalConsumers
        val liveSource = sourceRails.filter { it.hasLiveDelta }

        if (liveSource.isEmpty()) {
            return AggregateResult(
                rails = sortedRails,
                slices = emptyList(),
                isWarmingUp = sortedRails.isNotEmpty(),
                intervalSec = null
            )
        }

        val byGroup = liveSource.groupBy { it.subsystemGroup }
        val totalPower = byGroup.values.sumOf { list -> list.sumOf { it.powerMw } }
        val slices = byGroup.map { (group, list) ->
            val groupMw = list.sumOf { it.powerMw }
            val share = if (totalPower > 0.01) (groupMw / totalPower * 100.0) else 0.0
            SubsystemPowerSlice(
                groupName = group,
                powerMw = groupMw,
                sharePct = share.coerceIn(0.0, 100.0),
                railCount = list.size
            )
        }.sortedByDescending { it.powerMw }

        return AggregateResult(
            rails = sortedRails,
            slices = slices,
            isWarmingUp = false,
            intervalSec = intervalSec
        )
    }
}

/**
 * Zero-privilege public Android 15/16/17 collectors.
 * Respects hardware refresh cadences (ODPM rails, thermal/CPU/GPU headroom),
 * applies callback deadlines, caches negative discovery and slow syscalls,
 * and preserves signed net battery current.
 */
class PublicTelemetryCollectors(private val context: Context) {

    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val systemHealthManager = context.getSystemService(Context.SYSTEM_HEALTH_SERVICE) as? SystemHealthManager

    // Network delta state guarded by @Synchronized
    private var prevRxBytes: Long = -1L
    private var prevTxBytes: Long = -1L
    private var prevNetTimeMs: Long = 0L
    private var lastRxPerSec: Long = 0L
    private var lastTxPerSec: Long = 0L
    private var cachedLocalIp: String? = null
    private var cachedLocalIpTimeMs: Long = 0L
    private var cachedActiveNetwork: Network? = null

    // ODPM PowerMonitor cache (hardware updates every ~20-30s)
    @Volatile
    private var cachedMonitors: List<PowerMonitor>? = null
    @Volatile
    private var lastMonitorDiscoveryMs: Long = 0L
    private val prevRailEnergy = ConcurrentHashMap<String, PowerMonitorAggregator.RailState>()
    @Volatile
    private var cachedRailResult = PowerMonitorAggregator.AggregateResult(
        rails = emptyList(),
        slices = emptyList(),
        isWarmingUp = false,
        intervalSec = null
    )
    @Volatile
    private var lastRailPollMs: Long = 0L

    // Thermal headroom cache (rate-limited by Android)
    @Volatile
    private var cachedThermalHeadroom: Float? = null
    @Volatile
    private var lastThermalHeadroomMs: Long = 0L

    // Android 16+ CPU/GPU headroom cache honoring minIntervalMillis
    @Volatile
    private var cachedCpuHeadroom: Double? = null
    @Volatile
    private var lastCpuHeadroomMs: Long = 0L
    @Volatile
    private var cachedGpuHeadroom: Double? = null
    @Volatile
    private var lastGpuHeadroomMs: Long = 0L

    // Storage cache (StatFs changes slowly)
    @Volatile
    private var cachedStorage: StorageSnapshot? = null
    @Volatile
    private var lastStorageMs: Long = 0L

    // Throttled self UID HealthStats snapshot (avoids Binder external stats refresh every 2.5s)
    @Volatile
    private var lastUidHealthMs: Long = 0L
    @Volatile
    private var cachedUidCpuMs: Long = 0L
    @Volatile
    private var cachedUidWakelockMs: Long = 0L

    fun readBattery(): BatterySnapshot {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val levelPct = if (level >= 0) (level * 100 / scale).coerceIn(0, 100) else {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        }

        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = tempTenths / 10.0

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val chargeSource = when {
            plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "AC Fast"
            plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "USB"
            plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "Wireless"
            plugged and BatteryManager.BATTERY_PLUGGED_DOCK != 0 -> "Dock"
            else -> "Battery"
        }

        val healthCode = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
            ?: BatteryManager.BATTERY_HEALTH_GOOD
        val healthLabel = when (healthCode) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Degraded"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> "Normal ($healthCode)"
        }

        val cycleCount = intent?.getIntExtra("android.os.extra.CYCLE_COUNT", -1)?.takeIf { it >= 0 }
        val rawCurrentUa = batteryManager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val flow = BatteryFlowCalculator.compute(rawCurrentUa, voltageMv)

        val chargeCounterUah = batteryManager
            .getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            .takeIf { it != Long.MIN_VALUE && it >= 0 } ?: 0L

        val isScreenOn = powerManager.isInteractive

        return BatterySnapshot(
            levelPct = levelPct,
            voltageMv = voltageMv,
            currentUa = flow.currentUa,
            powerMw = flow.powerMw,
            tempC = tempC,
            chargeCounterUah = chargeCounterUah,
            isCharging = isCharging,
            chargeSource = chargeSource,
            healthLabel = healthLabel,
            cycleCount = cycleCount,
            isScreenOn = isScreenOn,
            currentAvailable = flow.currentAvailable
        )
    }

    /**
     * Reads Pixel's hardware ODPM power rails and EnergyConsumers via Android 15+
     * public SystemHealthManager PowerMonitor API — throttled to 15s, callback-deadline guarded,
     * with homogeneous source separation and explicit first-sample warm-up state.
     */
    internal suspend fun readPowerMonitors(forceRefresh: Boolean = false): PowerMonitorAggregator.AggregateResult {
        val shm = systemHealthManager ?: return PowerMonitorAggregator.AggregateResult(
            rails = emptyList(),
            slices = emptyList(),
            isWarmingUp = false,
            intervalSec = null
        )
        val nowMs = SystemClock.elapsedRealtime()
        if (!forceRefresh && lastRailPollMs > 0L && (nowMs - lastRailPollMs) < POWER_MONITOR_CACHE_MS) {
            return cachedRailResult
        }

        val existingMonitors = cachedMonitors
        val monitors = if (existingMonitors != null && existingMonitors.isNotEmpty()) {
            existingMonitors
        } else if (!forceRefresh && lastMonitorDiscoveryMs > 0L && (nowMs - lastMonitorDiscoveryMs) < EMPTY_MONITORS_CACHE_MS) {
            return cachedRailResult
        } else {
            lastMonitorDiscoveryMs = nowMs
            val discovered = fetchSupportedPowerMonitors(shm)
            if (discovered.isNotEmpty()) cachedMonitors = discovered
            discovered
        }
        if (monitors.isEmpty()) return cachedRailResult

        val readings = fetchPowerMonitorReadings(shm, monitors) ?: return cachedRailResult
        lastRailPollMs = nowMs

        val rawReadings = monitors.mapNotNull { monitor ->
            val energyUws = readings.getConsumedEnergy(monitor)
            if (energyUws == PowerMonitorReadings.ENERGY_UNAVAILABLE.toLong() || energyUws < 0L) {
                return@mapNotNull null
            }
            val tsMs = readings.getTimestampMillis(monitor).takeIf { it > 0L } ?: nowMs
            PowerMonitorAggregator.RawMonitorReading(
                rawName = monitor.name,
                isConsumer = monitor.type == PowerMonitor.POWER_MONITOR_TYPE_CONSUMER,
                energyUws = energyUws,
                timestampMs = tsMs
            )
        }

        return PowerMonitorAggregator.aggregate(rawReadings, prevRailEnergy, nowMs).also {
            cachedRailResult = it
        }
    }

    private suspend fun fetchSupportedPowerMonitors(shm: SystemHealthManager): List<PowerMonitor> =
        withTimeoutOrNull(POWER_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                try {
                    shm.getSupportedPowerMonitors(Runnable::run) { list ->
                        if (cont.isActive) cont.resume(list ?: emptyList())
                    }
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        } ?: emptyList()

    private suspend fun fetchPowerMonitorReadings(
        shm: SystemHealthManager,
        monitors: List<PowerMonitor>
    ): PowerMonitorReadings? = withTimeoutOrNull(POWER_CALLBACK_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            try {
                shm.getPowerMonitorReadings(
                    monitors,
                    Runnable::run,
                    object : android.os.OutcomeReceiver<PowerMonitorReadings, RuntimeException> {
                        override fun onResult(result: PowerMonitorReadings) {
                            if (cont.isActive) cont.resume(result)
                        }

                        override fun onError(error: RuntimeException) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    fun readThermalHeadroom(): Pair<Int, Float?> {
        val status = powerManager.currentThermalStatus
        val nowMs = SystemClock.elapsedRealtime()
        if (lastThermalHeadroomMs == 0L || (nowMs - lastThermalHeadroomMs) >= THERMAL_HEADROOM_CACHE_MS) {
            lastThermalHeadroomMs = nowMs
            val fresh = try {
                powerManager.getThermalHeadroom(10).takeIf { !it.isNaN() && it >= 0f }
            } catch (_: Throwable) {
                null
            }
            if (fresh != null) {
                cachedThermalHeadroom = fresh
            }
        }
        return status to cachedThermalHeadroom
    }

    /**
     * Uses Android 16+ (API 36+) public SystemHealthManager CPU & GPU headroom APIs,
     * honoring each API's minIntervalMillis and retaining cached valid readings on NaN.
     */
    fun readHeadroomUtilization(): Pair<Double?, Double?> {
        if (Build.VERSION.SDK_INT < 36) return null to null
        val shm = systemHealthManager ?: return null to null
        val nowMs = SystemClock.elapsedRealtime()

        val cpuMinInterval = runCatching { maxOf(5_000L, shm.cpuHeadroomMinIntervalMillis) }
            .getOrDefault(10_000L)
        if (lastCpuHeadroomMs == 0L || (nowMs - lastCpuHeadroomMs) >= cpuMinInterval) {
            lastCpuHeadroomMs = nowMs
            val freshCpu = try {
                val h = shm.getCpuHeadroom(null)
                if (!h.isNaN() && h >= 0f) h.toDouble().coerceIn(0.0, 100.0) else null
            } catch (_: Throwable) {
                null
            }
            if (freshCpu != null) cachedCpuHeadroom = freshCpu
        }

        val gpuMinInterval = runCatching { maxOf(5_000L, shm.gpuHeadroomMinIntervalMillis) }
            .getOrDefault(10_000L)
        if (lastGpuHeadroomMs == 0L || (nowMs - lastGpuHeadroomMs) >= gpuMinInterval) {
            lastGpuHeadroomMs = nowMs
            val freshGpu = try {
                val h = shm.getGpuHeadroom(null)
                if (!h.isNaN() && h >= 0f) h.toDouble().coerceIn(0.0, 100.0) else null
            } catch (_: Throwable) {
                null
            }
            if (freshGpu != null) cachedGpuHeadroom = freshGpu
        }

        return cachedCpuHeadroom to cachedGpuHeadroom
    }

    fun readMemory(): MemorySnapshot {
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)

        val procMem = try {
            DumpsysParsers.parseProcMemInfo(File("/proc/meminfo").readText())
        } catch (_: Throwable) {
            null
        }

        val totalMb = procMem?.totalMb?.takeIf { it > 0 } ?: (info.totalMem / (1024L * 1024L))
        val availMb = procMem?.availableMb?.takeIf { it > 0 } ?: (info.availMem / (1024L * 1024L))
        val usedMb = (totalMb - availMb).coerceAtLeast(0L)
        val pressurePct = if (totalMb > 0) (usedMb.toDouble() / totalMb * 100.0).coerceIn(0.0, 100.0) else 0.0

        return MemorySnapshot(
            totalMb = totalMb,
            usedMb = usedMb,
            availableMb = availMb,
            swapTotalMb = procMem?.swapTotalMb ?: 0L,
            swapUsedMb = procMem?.swapUsedMb ?: 0L,
            pressurePct = pressurePct,
            lowMemory = info.lowMemory
        )
    }

    fun readStorage(): StorageSnapshot {
        val nowMs = SystemClock.elapsedRealtime()
        val existing = cachedStorage
        if (existing != null && (nowMs - lastStorageMs) < STORAGE_CACHE_MS) {
            return existing
        }
        val stat = StatFs(Environment.getDataDirectory().path)
        val totalBytes = stat.blockCountLong * stat.blockSizeLong
        val freeBytes = stat.availableBlocksLong * stat.blockSizeLong
        val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
        val gb = 1024.0 * 1024.0 * 1024.0
        val totalGb = totalBytes / gb
        val usedGb = usedBytes / gb
        val freeGb = freeBytes / gb
        val usedPct = if (totalBytes > 0) (usedBytes.toDouble() / totalBytes * 100.0) else 0.0
        return StorageSnapshot(
            totalGb = totalGb,
            usedGb = usedGb,
            freeGb = freeGb,
            usedPct = usedPct.coerceIn(0.0, 100.0)
        ).also {
            cachedStorage = it
            lastStorageMs = nowMs
        }
    }

    @Synchronized
    fun readNetwork(): NetworkSnapshot {
        val nowMs = SystemClock.elapsedRealtime()
        val totalRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        val totalTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)

        if (prevRxBytes < 0L) {
            prevRxBytes = totalRx
            prevTxBytes = totalTx
            prevNetTimeMs = nowMs
            lastRxPerSec = 0L
            lastTxPerSec = 0L
        } else if (nowMs > prevNetTimeMs) {
            val dtSec = (nowMs - prevNetTimeMs) / 1000.0
            if (dtSec >= 0.25) {
                lastRxPerSec = (((totalRx - prevRxBytes).coerceAtLeast(0L)) / dtSec).toLong()
                lastTxPerSec = (((totalTx - prevTxBytes).coerceAtLeast(0L)) / dtSec).toLong()
                prevRxBytes = totalRx
                prevTxBytes = totalTx
                prevNetTimeMs = nowMs
            }
        }

        val activeNet = connectivityManager.activeNetwork
        val caps = activeNet?.let { connectivityManager.getNetworkCapabilities(it) }
        val transport = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }

        val wifiInfo = caps?.transportInfo as? WifiInfo
        val linkSpeedMbps = wifiInfo?.linkSpeed?.takeIf { it > 0 }
        val signalDbm = wifiInfo?.rssi?.takeIf { it in -127..-1 }

        if (activeNet != cachedActiveNetwork || (nowMs - cachedLocalIpTimeMs) >= LOCAL_IP_CACHE_MS) {
            cachedActiveNetwork = activeNet
            cachedLocalIpTimeMs = nowMs
            cachedLocalIp = try {
                NetworkInterface.getNetworkInterfaces()?.toList()
                    ?.asSequence()
                    ?.filter { it.isUp && !it.isLoopback }
                    ?.flatMap { it.inetAddresses.toList().asSequence() }
                    ?.filterIsInstance<Inet4Address>()
                    ?.mapNotNull { it.hostAddress }
                    ?.firstOrNull()
            } catch (_: Throwable) {
                null
            }
        }

        return NetworkSnapshot(
            transport = transport,
            rxBytesPerSec = lastRxPerSec,
            txBytesPerSec = lastTxPerSec,
            totalRxMbSinceBoot = totalRx / (1024.0 * 1024.0),
            totalTxMbSinceBoot = totalTx / (1024.0 * 1024.0),
            linkSpeedMbps = linkSpeedMbps,
            signalDbm = signalDbm,
            localIp = cachedLocalIp
        )
    }

    /**
     * Reads Pixel Stats' own process CPU (always cheap) and throttled UID HealthStats
     * snapshot (every 30s) so foreground polling doesn't hammer BatteryStatsService.
     */
    fun readSelfHealthStats(forceRefresh: Boolean = false): Pair<Long, Long> {
        val elapsedCpuMs = Process.getElapsedCpuTime()
        val nowMs = SystemClock.elapsedRealtime()
        if (!forceRefresh && lastUidHealthMs > 0L && (nowMs - lastUidHealthMs) < UID_HEALTH_CACHE_MS) {
            return maxOf(elapsedCpuMs, cachedUidCpuMs) to cachedUidWakelockMs
        }
        lastUidHealthMs = nowMs
        return try {
            val stats: HealthStats = systemHealthManager?.takeMyUidSnapshot()
                ?: return maxOf(elapsedCpuMs, cachedUidCpuMs) to cachedUidWakelockMs
            val userCpu = if (stats.hasMeasurement(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS)) {
                stats.getMeasurement(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS)
            } else 0L
            val sysCpu = if (stats.hasMeasurement(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)) {
                stats.getMeasurement(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)
            } else 0L
            var wakelockMs = 0L
            if (stats.hasTimers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL)) {
                stats.getTimers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL).values.forEach { timer ->
                    wakelockMs += timer.time
                }
            }
            cachedUidCpuMs = userCpu + sysCpu
            cachedUidWakelockMs = wakelockMs
            maxOf(elapsedCpuMs, cachedUidCpuMs) to cachedUidWakelockMs
        } catch (_: Throwable) {
            maxOf(elapsedCpuMs, cachedUidCpuMs) to cachedUidWakelockMs
        }
    }

    companion object {
        private const val POWER_MONITOR_CACHE_MS = 15_000L
        private const val EMPTY_MONITORS_CACHE_MS = 60_000L
        private const val POWER_CALLBACK_TIMEOUT_MS = 1_500L
        private const val THERMAL_HEADROOM_CACHE_MS = 10_000L
        private const val STORAGE_CACHE_MS = 60_000L
        private const val LOCAL_IP_CACHE_MS = 30_000L
        private const val UID_HEALTH_CACHE_MS = 30_000L
    }
}
