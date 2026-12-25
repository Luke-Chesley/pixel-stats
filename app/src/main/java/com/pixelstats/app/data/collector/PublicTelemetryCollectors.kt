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
        val updatedElapsedMs: Long,
        val lastDeltaSec: Double? = null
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
        val intervalSec: Double?,
        val usingConsumerFallback: Boolean = false
    )

    val EMPTY = AggregateResult(
        rails = emptyList(),
        slices = emptyList(),
        isWarmingUp = false,
        intervalSec = null,
        usingConsumerFallback = false
    )

    fun aggregate(
        readings: List<RawMonitorReading>,
        prevStates: MutableMap<String, RailState>,
        nowElapsedMs: Long
    ): AggregateResult {
        val result = mutableListOf<PowerRailReading>()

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
                        updatedElapsedMs = nowElapsedMs,
                        lastDeltaSec = null
                    )
                }
                r.timestampMs > prev.timestampMs && r.energyUws < prev.energyUws -> {
                    // Hardware counter reset / wrap: re-baseline cleanly
                    RailState(
                        energyUws = r.energyUws,
                        timestampMs = r.timestampMs,
                        powerMw = 0.0,
                        hasLiveDelta = false,
                        updatedElapsedMs = nowElapsedMs,
                        lastDeltaSec = null
                    )
                }
                r.timestampMs > prev.timestampMs -> {
                    val deltaSec = (r.timestampMs - prev.timestampMs) / 1000.0
                    if (deltaSec >= 0.5) {
                        val deltaUws = r.energyUws - prev.energyUws
                        val mw = (deltaUws / 1000.0) / deltaSec
                        RailState(
                            energyUws = r.energyUws,
                            timestampMs = r.timestampMs,
                            powerMw = mw,
                            hasLiveDelta = true,
                            updatedElapsedMs = nowElapsedMs,
                            lastDeltaSec = deltaSec
                        )
                    } else {
                        prev
                    }
                }
                (nowElapsedMs - prev.updatedElapsedMs) > STALE_RAIL_MS -> {
                    prev.copy(powerMw = 0.0, hasLiveDelta = false, lastDeltaSec = null)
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
        val usingConsumers = nonTotalMeasurements.isEmpty() && nonTotalConsumers.isNotEmpty()
        val sourceRails = if (!usingConsumers) nonTotalMeasurements else nonTotalConsumers
        val liveSource = sourceRails.filter { it.hasLiveDelta }

        if (liveSource.isEmpty()) {
            return AggregateResult(
                rails = sortedRails,
                slices = emptyList(),
                isWarmingUp = sourceRails.isNotEmpty(),
                intervalSec = null,
                usingConsumerFallback = usingConsumers
            )
        }

        val selectedIntervalSec = liveSource.mapNotNull { prevStates[it.rawName]?.lastDeltaSec }.maxOrNull()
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
            intervalSec = selectedIntervalSec,
            usingConsumerFallback = usingConsumers
        )
    }
}

/**
 * Coordinates PowerMonitor discovery, error backoff, and 120s staleness expiry so repeated
 * read failures never hammer SystemHealthManager or leave stale watts displayed indefinitely.
 */
internal class RailPollCoordinator<M>(
    private val normalIntervalMs: Long = 15_000L,
    private val emptyDiscoveryCacheMs: Long = 60_000L,
    private val maxStaleMs: Long = PowerMonitorAggregator.STALE_RAIL_MS
) {
    private var cachedMonitors: List<M> = emptyList()
    private var lastDiscoveryAttemptMs: Long = 0L
    private var lastAttemptElapsedMs: Long = 0L
    private var lastValidElapsedMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private val prevRailEnergy = ConcurrentHashMap<String, PowerMonitorAggregator.RailState>()
    private var cachedResult: PowerMonitorAggregator.AggregateResult = PowerMonitorAggregator.EMPTY

    @Synchronized
    private fun expireIfStale(nowMs: Long) {
        if (lastValidElapsedMs > 0L && (nowMs - lastValidElapsedMs) > maxStaleMs) {
            cachedResult = PowerMonitorAggregator.EMPTY
            prevRailEnergy.replaceAll { _, state ->
                state.copy(powerMw = 0.0, hasLiveDelta = false, lastDeltaSec = null)
            }
        }
    }

    @Synchronized
    fun reset() {
        cachedResult = PowerMonitorAggregator.EMPTY
        lastAttemptElapsedMs = 0L
        lastValidElapsedMs = 0L
        consecutiveFailures = 0
        prevRailEnergy.clear()
    }

    private fun currentRetryIntervalMs(): Long = when (consecutiveFailures) {
        0 -> normalIntervalMs
        1 -> maxOf(normalIntervalMs, 30_000L)
        else -> maxOf(normalIntervalMs, 60_000L)
    }

    suspend fun poll(
        nowMs: Long,
        forceRefresh: Boolean,
        discover: suspend () -> List<M>,
        readReadings: suspend (List<M>) -> List<PowerMonitorAggregator.RawMonitorReading>?
    ): PowerMonitorAggregator.AggregateResult {
        expireIfStale(nowMs)

        val intervalMs = currentRetryIntervalMs()
        if (!forceRefresh && lastAttemptElapsedMs > 0L && (nowMs - lastAttemptElapsedMs) < intervalMs) {
            return cachedResult
        }

        val monitors = synchronized(this) { cachedMonitors }.ifEmpty {
            if (!forceRefresh && lastDiscoveryAttemptMs > 0L && (nowMs - lastDiscoveryAttemptMs) < emptyDiscoveryCacheMs) {
                return cachedResult
            }
            synchronized(this) { lastDiscoveryAttemptMs = nowMs }
            val discovered = discover()
            synchronized(this) {
                if (discovered.isNotEmpty()) {
                    cachedMonitors = discovered
                } else {
                    lastAttemptElapsedMs = nowMs
                    consecutiveFailures++
                }
            }
            discovered
        }
        if (monitors.isEmpty()) {
            expireIfStale(nowMs)
            return cachedResult
        }

        val rawReadings = readReadings(monitors)
        return synchronized(this) {
            lastAttemptElapsedMs = nowMs
            if (rawReadings == null || rawReadings.isEmpty()) {
                consecutiveFailures++
                expireIfStale(nowMs)
                cachedResult
            } else {
                consecutiveFailures = 0
                lastValidElapsedMs = nowMs
                PowerMonitorAggregator.aggregate(rawReadings, prevRailEnergy, nowMs).also {
                    cachedResult = it
                }
            }
        }
    }
}

data class SelfHealthReading(
    val processCpuMs: Long,
    val uidCpuMs: Long?,
    val uidWakelockMs: Long?
)

/**
 * Zero-privilege public Android 15/16/17 collectors.
 * Respects hardware refresh cadences (ODPM rails, thermal/CPU/GPU headroom),
 * applies callback deadlines, caches negative discovery and slow syscalls,
 * backs off rail read failures, and preserves signed net battery current.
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

    // ODPM PowerMonitor coordinator (15s cadence, 30s/60s failure backoff, 120s expiry)
    private val railCoordinator = RailPollCoordinator<PowerMonitor>(
        normalIntervalMs = POWER_MONITOR_CACHE_MS,
        emptyDiscoveryCacheMs = EMPTY_MONITORS_CACHE_MS,
        maxStaleMs = PowerMonitorAggregator.STALE_RAIL_MS
    )

    // Thermal headroom cache (rate-limited by Android; expires after STALE_HEADROOM_MS)
    @Volatile
    private var cachedThermalHeadroom: Float? = null
    @Volatile
    private var lastThermalHeadroomMs: Long = 0L
    @Volatile
    private var lastValidThermalHeadroomMs: Long = 0L

    // Android 16+ CPU/GPU headroom cache honoring minIntervalMillis
    @Volatile
    private var cachedCpuHeadroom: Double? = null
    @Volatile
    private var lastCpuHeadroomMs: Long = 0L
    @Volatile
    private var lastValidCpuHeadroomMs: Long = 0L
    @Volatile
    private var cachedGpuHeadroom: Double? = null
    @Volatile
    private var lastGpuHeadroomMs: Long = 0L
    @Volatile
    private var lastValidGpuHeadroomMs: Long = 0L

    // Storage cache (StatFs changes slowly)
    @Volatile
    private var cachedStorage: StorageSnapshot? = null
    @Volatile
    private var lastStorageMs: Long = 0L

    // Throttled self UID HealthStats snapshot (avoids Binder external stats refresh every 2.5s)
    @Volatile
    private var lastUidHealthMs: Long = 0L
    @Volatile
    private var cachedUidCpuMs: Long? = null
    @Volatile
    private var cachedUidWakelockMs: Long? = null

    fun resetStatefulCaches() {
        railCoordinator.reset()
        synchronized(this) {
            prevRxBytes = -1L
            prevTxBytes = -1L
            prevNetTimeMs = 0L
            lastRxPerSec = 0L
            lastTxPerSec = 0L
            cachedLocalIp = null
            cachedLocalIpTimeMs = 0L
            cachedActiveNetwork = null
        }
        cachedThermalHeadroom = null
        lastThermalHeadroomMs = 0L
        lastValidThermalHeadroomMs = 0L
        cachedCpuHeadroom = null
        lastCpuHeadroomMs = 0L
        lastValidCpuHeadroomMs = 0L
        cachedGpuHeadroom = null
        lastGpuHeadroomMs = 0L
        lastValidGpuHeadroomMs = 0L
    }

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
        val shm = systemHealthManager ?: return PowerMonitorAggregator.EMPTY
        val nowMs = SystemClock.elapsedRealtime()
        return railCoordinator.poll(
            nowMs = nowMs,
            forceRefresh = forceRefresh,
            discover = { fetchSupportedPowerMonitors(shm) },
            readReadings = { monitors ->
                val readings = fetchPowerMonitorReadings(shm, monitors)
                readings?.let { r ->
                    monitors.mapNotNull { monitor ->
                        val energyUws = r.getConsumedEnergy(monitor)
                        if (energyUws == PowerMonitorReadings.ENERGY_UNAVAILABLE.toLong() || energyUws < 0L) {
                            return@mapNotNull null
                        }
                        val tsMs = r.getTimestampMillis(monitor).takeIf { it > 0L } ?: nowMs
                        PowerMonitorAggregator.RawMonitorReading(
                            rawName = monitor.name,
                            isConsumer = monitor.type == PowerMonitor.POWER_MONITOR_TYPE_CONSUMER,
                            energyUws = energyUws,
                            timestampMs = tsMs
                        )
                    }
                }
            }
        )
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
                lastValidThermalHeadroomMs = nowMs
            } else if (lastValidThermalHeadroomMs > 0L && (nowMs - lastValidThermalHeadroomMs) > STALE_HEADROOM_MS) {
                cachedThermalHeadroom = null
            }
        }
        return status to cachedThermalHeadroom
    }

    /**
     * Uses Android 16+ (API 36+) public SystemHealthManager CPU & GPU headroom APIs,
     * honoring each API's minIntervalMillis and expiring stale readings after 60s.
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
            if (freshCpu != null) {
                cachedCpuHeadroom = freshCpu
                lastValidCpuHeadroomMs = nowMs
            } else if (lastValidCpuHeadroomMs > 0L && (nowMs - lastValidCpuHeadroomMs) > STALE_HEADROOM_MS) {
                cachedCpuHeadroom = null
            }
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
            if (freshGpu != null) {
                cachedGpuHeadroom = freshGpu
                lastValidGpuHeadroomMs = nowMs
            } else if (lastValidGpuHeadroomMs > 0L && (nowMs - lastValidGpuHeadroomMs) > STALE_HEADROOM_MS) {
                cachedGpuHeadroom = null
            }
        }

        return cachedCpuHeadroom to cachedGpuHeadroom
    }

    fun readMemory(): MemorySnapshot {
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)

        val procMem = try {
            File("/proc/meminfo").bufferedReader().useLines { lines ->
                DumpsysParsers.parseProcMemInfo(lines)
            }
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
        val rawRx = TrafficStats.getTotalRxBytes()
        val rawTx = TrafficStats.getTotalTxBytes()
        val totalRx = rawRx.coerceAtLeast(0L)
        val totalTx = rawTx.coerceAtLeast(0L)

        if (rawRx < 0L || rawTx < 0L) {
            lastRxPerSec = 0L
            lastTxPerSec = 0L
        } else if (prevRxBytes < 0L || (nowMs - prevNetTimeMs) > MAX_NET_DELTA_WINDOW_MS) {
            // Re-baseline on first read or after long background sleep so averages never masquerade as live speed
            prevRxBytes = rawRx
            prevTxBytes = rawTx
            prevNetTimeMs = nowMs
            lastRxPerSec = 0L
            lastTxPerSec = 0L
        } else if (nowMs > prevNetTimeMs) {
            val dtSec = (nowMs - prevNetTimeMs) / 1000.0
            if (dtSec >= 0.25) {
                lastRxPerSec = (((rawRx - prevRxBytes).coerceAtLeast(0L)) / dtSec).toLong()
                lastTxPerSec = (((rawTx - prevTxBytes).coerceAtLeast(0L)) / dtSec).toLong()
                prevRxBytes = rawRx
                prevTxBytes = rawTx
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
            cachedLocalIp = if (activeNet == null) {
                null
            } else {
                val fromLinkProps = try {
                    connectivityManager.getLinkProperties(activeNet)
                        ?.linkAddresses
                        ?.asSequence()
                        ?.map { it.address }
                        ?.filterIsInstance<Inet4Address>()
                        ?.firstOrNull { !it.isLoopbackAddress }
                        ?.hostAddress
                } catch (_: Throwable) {
                    null
                }
                fromLinkProps ?: if (caps != null) {
                    try {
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
                } else {
                    null
                }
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
     * Reads Pixel Stats' own process CPU (always cheap) and throttled nullable UID HealthStats
     * snapshot (every 30s) without mixing process time into missing or cached UID counters.
     */
    fun readSelfHealthStats(forceRefresh: Boolean = false): SelfHealthReading {
        val processCpuMs = Process.getElapsedCpuTime()
        val nowMs = SystemClock.elapsedRealtime()
        if (!forceRefresh && lastUidHealthMs > 0L && (nowMs - lastUidHealthMs) < UID_HEALTH_CACHE_MS) {
            return SelfHealthReading(processCpuMs, cachedUidCpuMs, cachedUidWakelockMs)
        }
        lastUidHealthMs = nowMs
        return try {
            val stats: HealthStats = systemHealthManager?.takeMyUidSnapshot()
                ?: return SelfHealthReading(processCpuMs, cachedUidCpuMs, cachedUidWakelockMs)
            val hasUser = stats.hasMeasurement(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS)
            val hasSys = stats.hasMeasurement(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)
            val uidCpu = if (hasUser || hasSys) {
                (if (hasUser) stats.getMeasurement(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS) else 0L) +
                    (if (hasSys) stats.getMeasurement(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS) else 0L)
            } else {
                null
            }
            var wakelockMs: Long? = null
            if (stats.hasTimers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL)) {
                var sum = 0L
                stats.getTimers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL).values.forEach { timer ->
                    sum += timer.time
                }
                wakelockMs = sum
            }
            cachedUidCpuMs = uidCpu
            cachedUidWakelockMs = wakelockMs
            SelfHealthReading(processCpuMs, cachedUidCpuMs, cachedUidWakelockMs)
        } catch (_: Throwable) {
            SelfHealthReading(processCpuMs, cachedUidCpuMs, cachedUidWakelockMs)
        }
    }

    companion object {
        private const val POWER_MONITOR_CACHE_MS = 15_000L
        private const val EMPTY_MONITORS_CACHE_MS = 60_000L
        private const val POWER_CALLBACK_TIMEOUT_MS = 1_500L
        private const val THERMAL_HEADROOM_CACHE_MS = 10_000L
        private const val STALE_HEADROOM_MS = 60_000L
        private const val MAX_NET_DELTA_WINDOW_MS = 30_000L
        private const val STORAGE_CACHE_MS = 60_000L
        private const val LOCAL_IP_CACHE_MS = 30_000L
        private const val UID_HEALTH_CACHE_MS = 30_000L
    }
}
