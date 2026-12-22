package com.pixelstats.app.data.parser

import com.pixelstats.app.data.hardware.PixelHardwareCatalog
import com.pixelstats.app.domain.AppDrainEntry
import com.pixelstats.app.domain.BluetoothDeviceBattery
import com.pixelstats.app.domain.CoolingDeviceReading
import com.pixelstats.app.domain.GlobalPowerBreakdown
import com.pixelstats.app.domain.ProcessUsageEntry
import com.pixelstats.app.domain.ThermalSensorReading

/**
 * Pure Kotlin parsers verified directly against Pixel 11 Pro ("grizzly", Android 17 / API 37)
 * dumpsys output. Designed to be streaming/line-oriented to keep heap allocations low.
 */
object DumpsysParsers {

    data class ThermalDumpResult(
        val thermalStatus: Int,
        val sensors: List<ThermalSensorReading>,
        val coolingDevices: List<CoolingDeviceReading>
    )

    data class BatteryStatsResult(
        val breakdown: GlobalPowerBreakdown,
        val appEntries: List<AppDrainEntry>
    )

    data class CpuInfoResult(
        val totalCpuPct: Double,
        val topProcesses: List<ProcessUsageEntry>
    )

    data class ProcMemResult(
        val totalMb: Long,
        val availableMb: Long,
        val swapTotalMb: Long,
        val swapUsedMb: Long
    )

    private val tempRegex =
        Regex("""Temperature\{mValue=([-\d.E]+),\s*mType=([-\d]+),\s*mName=([^,]+),\s*mStatus=(\d+)\}""")
    private val coolingRegex =
        Regex("""CoolingDevice\{mValue=([-\d]+),\s*mType=([-\d]+),\s*mName=([^}]+)\}""")
    private val thresholdRegex =
        Regex("""TemperatureThreshold\{mType=[-\d]+,\s*mName=([^,]+),\s*mHotThrottlingThresholds=\[([^\]]+)\]""")

    fun parseThermalService(raw: String): ThermalDumpResult {
        var thermalStatus = 0
        val halSensors = linkedMapOf<String, ThermalSensorReading>()
        val cachedSensors = linkedMapOf<String, ThermalSensorReading>()
        val cooling = mutableListOf<CoolingDeviceReading>()
        val thresholds = mutableMapOf<String, Double>()

        var section = ""
        raw.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("Thermal Status:") -> {
                    thermalStatus = line.substringAfter("Thermal Status:").trim().toIntOrNull() ?: 0
                }
                line.startsWith("Cached temperatures:") -> section = "cached"
                line.startsWith("Current temperatures from HAL:") -> section = "hal"
                line.startsWith("Current cooling devices from HAL:") -> section = "cooling"
                line.startsWith("Temperature static thresholds from HAL:") -> section = "thresholds"
                line.startsWith("Temperature headroom thresholds:") -> section = "headroom"
                section == "hal" || section == "cached" -> {
                    val m = tempRegex.find(line) ?: return@forEach
                    val value = m.groupValues[1].toDoubleOrNull() ?: return@forEach
                    val name = m.groupValues[3].trim()
                    val status = m.groupValues[4].toIntOrNull() ?: 0
                    if (PixelHardwareCatalog.isUsefulThermalSensor(name, value)) {
                        val meta = PixelHardwareCatalog.resolveSensor(name)
                        val reading = ThermalSensorReading(
                            rawName = name,
                            displayName = meta.displayName,
                            category = meta.category,
                            tempC = value,
                            status = status,
                            throttleStartC = meta.defaultThrottleC
                        )
                        if (section == "hal") halSensors[name] = reading else cachedSensors[name] = reading
                    }
                }
                section == "cooling" -> {
                    val m = coolingRegex.find(line) ?: return@forEach
                    val value = m.groupValues[1].toLongOrNull() ?: return@forEach
                    val type = m.groupValues[2].toIntOrNull() ?: 0
                    val name = m.groupValues[3].trim()
                    cooling += CoolingDeviceReading(
                        rawName = name,
                        displayName = PixelHardwareCatalog.resolveCoolingDevice(name),
                        type = type,
                        value = value
                    )
                }
                section == "thresholds" -> {
                    val m = thresholdRegex.find(line) ?: return@forEach
                    val name = m.groupValues[1].trim()
                    val firstHot = m.groupValues[2]
                        .split(',')
                        .mapNotNull { it.trim().toDoubleOrNull() }
                        .firstOrNull { !it.isNaN() && it > 20.0 }
                    if (firstHot != null) {
                        thresholds[name] = firstHot
                    }
                }
            }
        }

        val activeMap = if (halSensors.isNotEmpty()) halSensors else cachedSensors
        val sensors = activeMap.values.map { s ->
            val halThreshold = thresholds[s.rawName]
            if (halThreshold != null) s.copy(throttleStartC = halThreshold) else s
        }.sortedWith(
            compareBy<ThermalSensorReading> { sensorSortPriority(it.rawName) }
                .thenByDescending { it.tempC }
        )

        return ThermalDumpResult(
            thermalStatus = thermalStatus,
            sensors = sensors,
            coolingDevices = cooling.sortedByDescending { it.value }
        )
    }

    private fun sensorSortPriority(rawName: String): Int = when (rawName) {
        "VIRTUAL-SKIN" -> 0
        "battery" -> 1
        "BIG" -> 2
        "MID" -> 3
        "MIDLL" -> 4
        "GPU" -> 5
        "soc_therm" -> 6
        "disp0_therm" -> 7
        "rfpa_therm" -> 8
        "charging_therm" -> 9
        "usb_pwr_therm" -> 10
        else -> 20
    }

    private val capacityRegex =
        Regex("""Capacity:\s*([\d.]+),\s*Computed drain:\s*([\d.]+),\s*actual drain:\s*([\d.]+)""")
    private val componentLineRegex =
        Regex("""^([A-Za-z0-9_]+):\s*([\d.]+)\s+apps:\s*([\d.]+)""")
    private val uidPowerRegex =
        Regex("""^Uid\s+(u\d+a\d+|\d+):\s*([\d.]+)(?:\s*\(([^)]+)\))?""")
    private val detailTokenRegex =
        Regex("""([a-zA-Z0-9_]+)=([\d.]+)""")

    fun parseBatteryStats(
        raw: String,
        selfUid: Int = -1,
        uidResolver: (Int) -> Pair<String, String> = { uid -> "uid.$uid" to "UID $uid" }
    ): BatteryStatsResult {
        var inPowerSection = false
        var subSection = "global"
        var capacity = 4970.0
        var computedDrain = 0.0
        var actualDrain = 0.0

        val globalComponents = linkedMapOf<String, Double>()
        val screenOnComponents = linkedMapOf<String, Double>()
        val screenOffComponents = linkedMapOf<String, Double>()
        val uidEntries = mutableListOf<AppDrainEntry>()

        raw.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (!inPowerSection) {
                if (trimmed.startsWith("Estimated power use (mAh):")) {
                    inPowerSection = true
                }
                return@forEach
            }

            // End of Estimated power use block when indentation resets to a new top-level section
            if (trimmed.isEmpty() || (rawLine.isNotEmpty() && !rawLine[0].isWhitespace())) {
                if (globalComponents.isNotEmpty() || uidEntries.isNotEmpty()) {
                    inPowerSection = false
                    return@forEach
                }
            }

            capacityRegex.find(trimmed)?.let { m ->
                capacity = m.groupValues[1].toDoubleOrNull() ?: capacity
                computedDrain = m.groupValues[2].toDoubleOrNull() ?: computedDrain
                actualDrain = m.groupValues[3].toDoubleOrNull() ?: actualDrain
                return@forEach
            }

            when {
                trimmed == "Global" -> {
                    subSection = "global"
                    return@forEach
                }
                trimmed.startsWith("(on battery, screen on)") -> {
                    subSection = "screen_on"
                    return@forEach
                }
                trimmed.startsWith("(on battery, screen off") -> {
                    subSection = "screen_off"
                    return@forEach
                }
                trimmed.startsWith("Per-app") || trimmed.startsWith("All apps") -> {
                    subSection = "uids"
                    return@forEach
                }
            }

            uidPowerRegex.find(trimmed)?.let { m ->
                val uid = parseAndroidUid(m.groupValues[1]) ?: return@forEach
                val totalMah = m.groupValues[2].toDoubleOrNull() ?: return@forEach
                val details = m.groupValues[3]
                val parts = mutableMapOf<String, Double>()
                if (details.isNotBlank()) {
                    detailTokenRegex.findAll(details).forEach { tok ->
                        parts[tok.groupValues[1].lowercase()] = tok.groupValues[2].toDoubleOrNull() ?: 0.0
                    }
                }
                val (pkg, label) = uidResolver(uid)
                uidEntries += AppDrainEntry(
                    uid = uid,
                    packageName = pkg,
                    appLabel = label,
                    totalMah = totalMah,
                    sharePct = 0.0,
                    cpuMah = parts["cpu"] ?: 0.0,
                    radioMah = parts["radio"] ?: parts["mobile_radio"] ?: 0.0,
                    wifiMah = parts["wifi"] ?: 0.0,
                    screenMah = parts["screen"] ?: 0.0,
                    wakelockMah = parts["wake"] ?: parts["wakelock"] ?: 0.0,
                    isSelf = (selfUid > 0 && uid == selfUid)
                )
                return@forEach
            }

            componentLineRegex.find(trimmed)?.let { m ->
                val compName = m.groupValues[1]
                val mah = m.groupValues[2].toDoubleOrNull() ?: return@forEach
                when (subSection) {
                    "global" -> globalComponents[compName] = mah
                    "screen_on" -> screenOnComponents[compName] = mah
                    "screen_off" -> screenOffComponents[compName] = mah
                }
            }
        }

        val totalReference = maxOf(
            computedDrain,
            uidEntries.sumOf { it.totalMah },
            0.0001
        )
        val normalizedApps = uidEntries
            .sortedByDescending { it.totalMah }
            .map { entry ->
                entry.copy(sharePct = (entry.totalMah / totalReference * 100.0).coerceIn(0.0, 100.0))
            }

        return BatteryStatsResult(
            breakdown = GlobalPowerBreakdown(
                capacityMah = capacity,
                computedDrainMah = computedDrain,
                actualDrainMah = actualDrain,
                components = globalComponents,
                screenOnComponents = screenOnComponents,
                screenOffComponents = screenOffComponents
            ),
            appEntries = normalizedApps
        )
    }

    internal fun parseAndroidUid(token: String): Int? {
        token.toIntOrNull()?.let { return it }
        val m = Regex("""u(\d+)a(\d+)""").matchEntire(token.trim()) ?: return null
        val user = m.groupValues[1].toIntOrNull() ?: return null
        val appId = m.groupValues[2].toIntOrNull() ?: return null
        return user * 100_000 + 10_000 + appId
    }

    private val cpuTotalRegex = Regex("""([\d.]+)%\s+TOTAL:""")
    private val cpuProcRegex = Regex("""^\s*([\d.]+)%\s+(\d+)/([^:\s]+):""")

    fun parseCpuInfo(raw: String): CpuInfoResult {
        var total = 0.0
        val procs = mutableListOf<ProcessUsageEntry>()
        raw.lineSequence().forEach { line ->
            cpuTotalRegex.find(line)?.let { m ->
                total = m.groupValues[1].toDoubleOrNull() ?: total
            }
            cpuProcRegex.find(line)?.let { m ->
                val pct = m.groupValues[1].toDoubleOrNull() ?: return@forEach
                val pid = m.groupValues[2].toIntOrNull() ?: return@forEach
                val name = m.groupValues[3].trim()
                if (pct > 0.05) {
                    procs += ProcessUsageEntry(pid = pid, name = name, cpuPct = pct)
                }
            }
        }
        return CpuInfoResult(
            totalCpuPct = total.coerceIn(0.0, 100.0),
            topProcesses = procs.sortedByDescending { it.cpuPct }.take(15)
        )
    }

    // Matches lines like: "  215,432K: com.android.systemui (pid 2145 / activities)"
    private val pssProcRegex = Regex("""^\s*([\d,]+)K:\s+([^\s(]+)\s+\(pid\s+(\d+)""")

    fun parseMemInfoProcesses(raw: String): List<ProcessUsageEntry> {
        var inSection = false
        val procs = mutableListOf<ProcessUsageEntry>()
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("Total PSS by process:")) {
                inSection = true
                return@forEach
            }
            if (inSection) {
                if (trimmed.isEmpty() || trimmed.startsWith("Total PSS by OOM")) {
                    inSection = false
                    return@forEach
                }
                pssProcRegex.find(line)?.let { m ->
                    val kb = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return@forEach
                    val name = m.groupValues[2]
                    val pid = m.groupValues[3].toIntOrNull() ?: 0
                    procs += ProcessUsageEntry(pid = pid, name = name, memoryMb = kb / 1024.0)
                }
            }
        }
        return procs.sortedByDescending { it.memoryMb }.take(15)
    }

    fun parseProcMemInfo(raw: String): ProcMemResult {
        var totalKb = 0L
        var availKb = 0L
        var swapTotalKb = 0L
        var swapFreeKb = 0L
        raw.lineSequence().forEach { line ->
            val parts = line.trim().split(Regex("""\s+"""))
            if (parts.size >= 2) {
                val value = parts[1].toLongOrNull() ?: return@forEach
                when (parts[0]) {
                    "MemTotal:" -> totalKb = value
                    "MemAvailable:" -> availKb = value
                    "SwapTotal:" -> swapTotalKb = value
                    "SwapFree:" -> swapFreeKb = value
                }
            }
        }
        return ProcMemResult(
            totalMb = totalKb / 1024L,
            availableMb = availKb / 1024L,
            swapTotalMb = swapTotalKb / 1024L,
            swapUsedMb = ((swapTotalKb - swapFreeKb).coerceAtLeast(0L)) / 1024L
        )
    }

    private val btDeviceRegex =
        Regex("""([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}).*?name=([^,\]]+)""")
    private val btBatteryRegex = Regex("""batteryLevel\s*[=:]\s*(\d+)""", RegexOption.IGNORE_CASE)

    fun parseBluetoothBattery(raw: String): List<BluetoothDeviceBattery> {
        val result = linkedMapOf<String, BluetoothDeviceBattery>()
        var lastAddress: String? = null
        raw.lineSequence().forEach { line ->
            btDeviceRegex.find(line)?.let { m ->
                val addr = m.groupValues[1].uppercase()
                val name = m.groupValues[2].trim().removeSurrounding("\"")
                val batt = btBatteryRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }
                val connected = line.contains("CONNECTED", ignoreCase = true) ||
                    line.contains("mConnectionState=2")
                result[addr] = BluetoothDeviceBattery(
                    name = name.ifBlank { addr },
                    address = addr,
                    batteryPct = batt,
                    connected = connected
                )
                lastAddress = addr
            } ?: run {
                val addr = lastAddress ?: return@run
                val batt = btBatteryRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }
                if (batt != null) {
                    val prev = result[addr]
                    if (prev != null && prev.batteryPct == null) {
                        result[addr] = prev.copy(batteryPct = batt)
                    }
                }
            }
        }
        return result.values
            .filter { it.connected || it.batteryPct != null }
            .sortedByDescending { it.connected }
    }
}
