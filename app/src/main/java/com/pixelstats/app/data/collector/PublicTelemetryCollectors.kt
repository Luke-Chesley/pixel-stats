package com.pixelstats.app.data.collector

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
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
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Zero-privilege public Android 15/16/17 collectors.
 * Includes Android 15+ SystemHealthManager PowerMonitor (Pixel ODPM hardware rails!),
 * Android 16+ CPU/GPU headroom, PowerManager thermal headroom, and self UID HealthStats.
 */
class PublicTelemetryCollectors(private val context: Context) {

    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val systemHealthManager = context.getSystemService(Context.SYSTEM_HEALTH_SERVICE) as? SystemHealthManager

    // Previous readings for delta-based rate calculations
    private var prevRxBytes: Long = -1L
    private var prevTxBytes: Long = -1L
    private var prevNetTimeMs: Long = 0L

    private var cachedMonitors: List<PowerMonitor>? = null
    private val prevRailEnergy = mutableMapOf<String, Pair<Long, Long>>() // name -> (energyUws, timestampMs)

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
        // Normalize sign: positive = discharging, negative = charging
        val currentUa = if (rawCurrentUa == Long.MIN_VALUE) {
            0L
        } else {
            val magnitude = abs(rawCurrentUa)
            if (isCharging) -magnitude else magnitude
        }

        val chargeCounterUah = batteryManager
            .getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            .takeIf { it != Long.MIN_VALUE && it >= 0 } ?: 0L

        val powerMw = (voltageMv / 1000.0) * (currentUa / 1000.0)
        val isScreenOn = powerManager.isInteractive

        return BatterySnapshot(
            levelPct = levelPct,
            voltageMv = voltageMv,
            currentUa = currentUa,
            powerMw = powerMw,
            tempC = tempC,
            chargeCounterUah = chargeCounterUah,
            isCharging = isCharging,
            chargeSource = chargeSource,
            healthLabel = healthLabel,
            cycleCount = cycleCount,
            isScreenOn = isScreenOn
        )
    }

    /**
     * Reads Pixel's hardware ODPM power rails and EnergyConsumers via Android 15+
     * public SystemHealthManager PowerMonitor API — works even without Shizuku!
     */
    suspend fun readPowerMonitors(): Pair<List<PowerRailReading>, List<SubsystemPowerSlice>> {
        val shm = systemHealthManager ?: return emptyList<PowerRailReading>() to emptyList()
        val monitors = cachedMonitors ?: fetchSupportedPowerMonitors(shm).also {
            if (it.isNotEmpty()) cachedMonitors = it
        }
        if (monitors.isEmpty()) return emptyList<PowerRailReading>() to emptyList()

        val readings = fetchPowerMonitorReadings(shm, monitors) ?: return emptyList<PowerRailReading>() to emptyList()
        val nowMs = SystemClock.elapsedRealtime()

        val result = mutableListOf<PowerRailReading>()
        for (monitor in monitors) {
            val energyUws = readings.getConsumedEnergy(monitor)
            val tsMs = readings.getTimestampMillis(monitor).takeIf { it > 0 } ?: nowMs
            if (energyUws == PowerMonitorReadings.ENERGY_UNAVAILABLE.toLong() || energyUws < 0L) continue

            val rawName = monitor.name
            val meta = PixelHardwareCatalog.resolveRail(rawName)
            val prev = prevRailEnergy[rawName]
            val powerMw = if (prev != null && tsMs > prev.second) {
                val deltaUws = (energyUws - prev.first).coerceAtLeast(0L)
                val deltaSec = (tsMs - prev.second) / 1000.0
                if (deltaSec >= 0.5) (deltaUws / 1000.0) / deltaSec else 0.0
            } else {
                0.0
            }
            prevRailEnergy[rawName] = energyUws to tsMs

            result += PowerRailReading(
                rawName = rawName,
                displayName = meta.displayName,
                subsystemGroup = meta.subsystemGroup,
                energyUws = energyUws,
                powerMw = powerMw,
                isEstimatedConsumer = monitor.type == PowerMonitor.POWER_MONITOR_TYPE_CONSUMER
            )
        }

        val sortedRails = result.sortedWith(
            compareByDescending<PowerRailReading> { it.powerMw }
                .thenByDescending { it.energyUws }
        )

        // Prefer hardware measurement rails (not total bus) for subsystem grouping; fall back to consumers
        val measurementRails = sortedRails.filter {
            !it.isEstimatedConsumer && it.subsystemGroup != "Total Bus"
        }
        val groupingSource = if (measurementRails.any { it.powerMw > 0.0 }) {
            measurementRails
        } else {
            sortedRails.filter { it.subsystemGroup != "Total Bus" }
        }

        val byGroup = groupingSource.groupBy { it.subsystemGroup }
        val totalPower = byGroup.values.sumOf { list -> list.sumOf { it.powerMw } }
        val totalEnergy = byGroup.values.sumOf { list -> list.sumOf { it.energyUws.toDouble() } }

        val slices = byGroup.map { (group, list) ->
            val groupMw = list.sumOf { it.powerMw }
            val share = when {
                totalPower > 0.1 -> (groupMw / totalPower * 100.0)
                totalEnergy > 0.0 -> (list.sumOf { it.energyUws.toDouble() } / totalEnergy * 100.0)
                else -> 0.0
            }
            SubsystemPowerSlice(
                groupName = group,
                powerMw = groupMw,
                sharePct = share.coerceIn(0.0, 100.0),
                railCount = list.size
            )
        }.sortedByDescending { if (totalPower > 0.1) it.powerMw else it.sharePct }

        return sortedRails to slices
    }

    private suspend fun fetchSupportedPowerMonitors(shm: SystemHealthManager): List<PowerMonitor> =
        suspendCancellableCoroutine { cont ->
            try {
                shm.getSupportedPowerMonitors(Runnable::run) { list ->
                    if (cont.isActive) cont.resume(list ?: emptyList())
                }
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(emptyList())
            }
        }

    private suspend fun fetchPowerMonitorReadings(
        shm: SystemHealthManager,
        monitors: List<PowerMonitor>
    ): PowerMonitorReadings? = suspendCancellableCoroutine { cont ->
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

    fun readThermalHeadroom(): Pair<Int, Float?> {
        val status = powerManager.currentThermalStatus
        val headroom = try {
            powerManager.getThermalHeadroom(10).takeIf { !it.isNaN() && it >= 0f }
        } catch (_: Throwable) {
            null
        }
        return status to headroom
    }

    /**
     * Uses Android 16+ (API 36+) public SystemHealthManager CPU & GPU headroom APIs when available.
     * Returns percentage utilized estimate (0..100) derived from headroom, or null if unsupported.
     */
    fun readHeadroomUtilization(): Pair<Double?, Double?> {
        if (Build.VERSION.SDK_INT < 36) return null to null
        val shm = systemHealthManager ?: return null to null
        val cpuHeadroom = try {
            val h = shm.getCpuHeadroom(null)
            if (!h.isNaN() && h >= 0f) (h.toDouble().coerceIn(0.0, 100.0)) else null
        } catch (_: Throwable) {
            null
        }
        val gpuHeadroom = try {
            val h = shm.getGpuHeadroom(null)
            if (!h.isNaN() && h >= 0f) (h.toDouble().coerceIn(0.0, 100.0)) else null
        } catch (_: Throwable) {
            null
        }
        return cpuHeadroom to gpuHeadroom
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
        )
    }

    fun readNetwork(): NetworkSnapshot {
        val nowMs = SystemClock.elapsedRealtime()
        val totalRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        val totalTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)

        var rxPerSec = 0L
        var txPerSec = 0L
        if (prevRxBytes >= 0L && nowMs > prevNetTimeMs) {
            val dtSec = (nowMs - prevNetTimeMs) / 1000.0
            if (dtSec >= 0.25) {
                rxPerSec = (((totalRx - prevRxBytes).coerceAtLeast(0L)) / dtSec).toLong()
                txPerSec = (((totalTx - prevTxBytes).coerceAtLeast(0L)) / dtSec).toLong()
            }
        }
        prevRxBytes = totalRx
        prevTxBytes = totalTx
        prevNetTimeMs = nowMs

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

        val localIp = try {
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

        return NetworkSnapshot(
            transport = transport,
            rxBytesPerSec = rxPerSec,
            txBytesPerSec = txPerSec,
            totalRxMbSinceBoot = totalRx / (1024.0 * 1024.0),
            totalTxMbSinceBoot = totalTx / (1024.0 * 1024.0),
            linkSpeedMbps = linkSpeedMbps,
            signalDbm = signalDbm,
            localIp = localIp
        )
    }

    /**
     * Reads Pixel Stats' own process CPU and wakelock time using Android's public
     * SystemHealthManager.takeMyUidSnapshot() — works even without Shizuku!
     */
    fun readSelfHealthStats(): Pair<Long, Long> {
        val elapsedCpuMs = Process.getElapsedCpuTime()
        return try {
            val stats: HealthStats = systemHealthManager?.takeMyUidSnapshot()
                ?: return elapsedCpuMs to 0L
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
            maxOf(elapsedCpuMs, userCpu + sysCpu) to wakelockMs
        } catch (_: Throwable) {
            elapsedCpuMs to 0L
        }
    }
}
