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
 * dumpsys and Toybox ps output. Uses line-length guards and line-oriented parsing to avoid
 * ReDoS and stay within Android 17 memory limits.
 */
object DumpsysParsers {

    private const val MAX_LINE_LENGTH = 2048

    enum class ParseQuality {
        COMPLETE,
        PARTIAL,
        UNAVAILABLE,
        FAILED
    }

    data class ThermalDumpResult(
        val thermalStatus: Int,
        val sensors: List<ThermalSensorReading>,
        val coolingDevices: List<CoolingDeviceReading>,
        val quality: ParseQuality = ParseQuality.COMPLETE
    )

    data class BatteryStatsResult(
        val breakdown: GlobalPowerBreakdown,
        val appEntries: List<AppDrainEntry>,
        val quality: ParseQuality = ParseQuality.COMPLETE
    )

    data class CpuInfoResult(
        val totalCpuPct: Double?,
        val topProcesses: List<ProcessUsageEntry>,
        val quality: ParseQuality = ParseQuality.COMPLETE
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
        var sawThermalStatus = false
        val isTruncated = raw.contains("<<TRUNCATED>>")
        val halSensors = linkedMapOf<String, ThermalSensorReading>()
        val cachedSensors = linkedMapOf<String, ThermalSensorReading>()
        val cooling = mutableListOf<CoolingDeviceReading>()
        val thresholds = mutableMapOf<String, Double>()

        var section = ""
        raw.lineSequence().forEach { rawLine ->
            if (rawLine.length > MAX_LINE_LENGTH) return@forEach
            val line = rawLine.trim()
            if (line == "<<TRUNCATED>>") return@forEach
            when {
                line.startsWith("Thermal Status:") -> {
                    sawThermalStatus = true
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

        val quality = when {
            raw.isBlank() || (!sawThermalStatus && sensors.isEmpty() && cooling.isEmpty()) -> ParseQuality.FAILED
            isTruncated -> ParseQuality.PARTIAL
            else -> ParseQuality.COMPLETE
        }

        return ThermalDumpResult(
            thermalStatus = thermalStatus,
            sensors = sensors,
            coolingDevices = cooling.sortedByDescending { it.value },
            quality = quality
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
        Regex("""Capacity:\s*([\d.]+),\s*Computed drain:\s*([\d.]+),\s*actual drain:\s*([\d.]+)(?:\s*-\s*([\d.]+))?""")
    private val componentLineRegex =
        Regex("""^([A-Za-z0-9_]+):\s*([\d.]+)\s+apps:\s*([\d.]+)""")
    private val uidPowerRegex =
        Regex("""^(?:UID|Uid)\s+(u\d+(?:ai|a|s|i|sdk)\d+|\d+):\s*([\d.]+)(.*)$""")
    private val detailTokenRegex =
        Regex("""([a-zA-Z0-9_]+)=([\d.]+)""")

    private val uidAppRegex = Regex("""u(\d+)a(\d+)""")
    private val uidSysRegex = Regex("""u(\d+)s(\d+)""")
    private val uidAiRegex = Regex("""u(\d+)ai(\d+)""")
    private val uidIsoRegex = Regex("""u(\d+)i(\d+)""")
    private val uidSdkRegex = Regex("""u(\d+)sdk(\d+)""")

    fun parseBatteryStats(
        raw: String,
        selfUid: Int = -1,
        uidResolver: (Int) -> Pair<String, String> = { uid -> "uid.$uid" to "UID $uid" }
    ): BatteryStatsResult {
        var foundPowerSection = false
        var inPowerSection = false
        var sectionHeaderIndent = 0
        var subSection = "global"
        var activeUidIndent = -1
        var inUidStateBreakdown = false
        var uidStateIndent = -1
        var capacity = 4970.0
        var computedDrain = 0.0
        var actualDrain = 0.0
        var actualDrainMin: Double? = null
        var actualDrainMax: Double? = null
        val isTruncated = raw.contains("<<TRUNCATED>>")

        val globalComponents = linkedMapOf<String, Double>()
        val screenOnComponents = linkedMapOf<String, Double>()
        val screenOffComponents = linkedMapOf<String, Double>()
        val uidEntries = mutableListOf<AppDrainEntry>()

        raw.lineSequence().forEach { rawLine ->
            if (rawLine.length > MAX_LINE_LENGTH) return@forEach
            val trimmed = rawLine.trim()
            if (trimmed == "<<TRUNCATED>>") return@forEach

            if (!inPowerSection) {
                if (!foundPowerSection && trimmed.startsWith("Estimated power use (mAh):")) {
                    inPowerSection = true
                    foundPowerSection = true
                    sectionHeaderIndent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                }
                return@forEach
            }

            // Do not exit on blank lines: Android batterystats separates Global / Per-app with blank lines.
            if (trimmed.isEmpty()) return@forEach

            val leadingSpaces = rawLine.indexOfFirst { !it.isWhitespace() }

            // Check UID rows BEFORE section-exit: Android 16+ places UID lines at sectionHeaderIndent.
            if (leadingSpaces >= sectionHeaderIndent) {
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
                    subSection = "uids"
                    activeUidIndent = leadingSpaces
                    inUidStateBreakdown = false
                    uidStateIndent = -1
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
            }

            if (leadingSpaces in 0..sectionHeaderIndent) {
                inPowerSection = false
                activeUidIndent = -1
                inUidStateBreakdown = false
                uidStateIndent = -1
                return@forEach
            }

            capacityRegex.find(trimmed)?.let { m ->
                capacity = m.groupValues[1].toDoubleOrNull() ?: capacity
                computedDrain = m.groupValues[2].toDoubleOrNull() ?: computedDrain
                val firstActual = m.groupValues[3].toDoubleOrNull()
                val secondActual = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }?.toDoubleOrNull()
                if (firstActual != null && secondActual != null) {
                    actualDrainMin = minOf(firstActual, secondActual)
                    actualDrainMax = maxOf(firstActual, secondActual)
                    actualDrain = (firstActual + secondActual) / 2.0
                } else if (firstActual != null) {
                    actualDrainMin = firstActual
                    actualDrainMax = firstActual
                    actualDrain = firstActual
                }
                return@forEach
            }

            when {
                trimmed == "Global" -> {
                    subSection = "global"
                    activeUidIndent = -1
                    inUidStateBreakdown = false
                    uidStateIndent = -1
                    return@forEach
                }
                trimmed.startsWith("(on battery, screen on)") -> {
                    subSection = "screen_on"
                    activeUidIndent = -1
                    inUidStateBreakdown = false
                    uidStateIndent = -1
                    return@forEach
                }
                trimmed.startsWith("(on battery, screen off") -> {
                    subSection = "screen_off"
                    activeUidIndent = -1
                    inUidStateBreakdown = false
                    uidStateIndent = -1
                    return@forEach
                }
                trimmed.startsWith("Per-app") || trimmed.startsWith("All apps") -> {
                    subSection = "uids"
                    activeUidIndent = -1
                    inUidStateBreakdown = false
                    uidStateIndent = -1
                    return@forEach
                }
                subSection != "uids" && trimmed.startsWith("(") -> {
                    // Route unknown global state breakdowns away from primary/screen-on/screen-off maps
                    subSection = "other_global_state"
                    return@forEach
                }
            }

            // Handle multi-line component continuations following a UID row, skipping per-state subrows
            if (subSection == "uids" && uidEntries.isNotEmpty() && activeUidIndent >= 0 && leadingSpaces > activeUidIndent) {
                if (trimmed.startsWith("(")) {
                    inUidStateBreakdown = true
                    uidStateIndent = leadingSpaces
                    return@forEach
                }
                if (inUidStateBreakdown) {
                    if (leadingSpaces > uidStateIndent) {
                        return@forEach
                    }
                    inUidStateBreakdown = false
                    uidStateIndent = -1
                }
                val matches = detailTokenRegex.findAll(trimmed).toList()
                if (matches.isNotEmpty()) {
                    var prev = uidEntries[uidEntries.lastIndex]
                    matches.forEach { tok ->
                        val v = tok.groupValues[2].toDoubleOrNull() ?: 0.0
                        prev = when (tok.groupValues[1].lowercase()) {
                            "cpu" -> prev.copy(cpuMah = prev.cpuMah + v)
                            "radio", "mobile_radio" -> prev.copy(radioMah = prev.radioMah + v)
                            "wifi" -> prev.copy(wifiMah = prev.wifiMah + v)
                            "screen" -> prev.copy(screenMah = prev.screenMah + v)
                            "wake", "wakelock" -> prev.copy(wakelockMah = prev.wakelockMah + v)
                            else -> prev
                        }
                    }
                    uidEntries[uidEntries.lastIndex] = prev
                    return@forEach
                }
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

        val listedUidSum = uidEntries.sumOf { it.totalMah }
        val normalizedApps = uidEntries
            .sortedByDescending { it.totalMah }
            .map { entry ->
                val appShare = if (listedUidSum > 0.0001) {
                    (entry.totalMah / listedUidSum * 100.0).coerceIn(0.0, 100.0)
                } else {
                    0.0
                }
                val deviceShare = if (computedDrain > 0.0001) {
                    (entry.totalMah / computedDrain * 100.0).coerceIn(0.0, 100.0)
                } else {
                    null
                }
                entry.copy(sharePct = appShare, deviceSharePct = deviceShare)
            }

        val quality = when {
            !foundPowerSection -> ParseQuality.UNAVAILABLE
            isTruncated -> ParseQuality.PARTIAL
            else -> ParseQuality.COMPLETE
        }

        return BatteryStatsResult(
            breakdown = GlobalPowerBreakdown(
                capacityMah = capacity,
                computedDrainMah = computedDrain,
                actualDrainMah = actualDrain,
                components = globalComponents,
                screenOnComponents = screenOnComponents,
                screenOffComponents = screenOffComponents,
                hasPowerSection = foundPowerSection,
                isTruncated = isTruncated,
                actualDrainMinMah = actualDrainMin,
                actualDrainMaxMah = actualDrainMax
            ),
            appEntries = normalizedApps,
            quality = quality
        )
    }

    internal fun parseAndroidUid(token: String): Int? {
        val trimmed = token.trim()
        trimmed.toIntOrNull()?.takeIf { it >= 0 }?.let { return it }

        fun combine(user: Int, appId: Int): Int? {
            val uid = user.toLong() * 100_000L + appId.toLong()
            return if (uid in 0L..Int.MAX_VALUE.toLong()) uid.toInt() else null
        }

        // Telemetry parser accepts AOSP UserHandle.formatUid display forms including SDK sandbox
        // (u0a10005 -> 20005) and FIRST_ISOLATED_UID boundary (u0ai9000 -> 99000).
        uidAppRegex.matchEntire(trimmed)?.let { m ->
            val user = m.groupValues[1].toIntOrNull() ?: return null
            val appId = m.groupValues[2].toIntOrNull() ?: return null
            if (appId !in 0..19_999) return null
            return combine(user, 10_000 + appId)
        }
        uidSysRegex.matchEntire(trimmed)?.let { m ->
            val user = m.groupValues[1].toIntOrNull() ?: return null
            val sysId = m.groupValues[2].toIntOrNull() ?: return null
            if (sysId !in 0..9_999) return null
            return combine(user, sysId)
        }
        uidSdkRegex.matchEntire(trimmed)?.let { m ->
            val user = m.groupValues[1].toIntOrNull() ?: return null
            val sdkId = m.groupValues[2].toIntOrNull() ?: return null
            if (sdkId !in 0..9_999) return null
            return combine(user, 20_000 + sdkId)
        }
        uidAiRegex.matchEntire(trimmed)?.let { m ->
            val user = m.groupValues[1].toIntOrNull() ?: return null
            val aiId = m.groupValues[2].toIntOrNull() ?: return null
            if (aiId !in 0..9_000) return null
            return combine(user, 90_000 + aiId)
        }
        uidIsoRegex.matchEntire(trimmed)?.let { m ->
            val user = m.groupValues[1].toIntOrNull() ?: return null
            val isoId = m.groupValues[2].toIntOrNull() ?: return null
            if (isoId !in 0..999) return null
            return combine(user, 99_000 + isoId)
        }
        return null
    }

    private val cpuTotalRegex = Regex("""([\d.]+)%\s+TOTAL:""")
    private val cpuProcRegex = Regex("""^\s*\+?([\d.]+)%\s+(\d+)/([^:\s]+):""")

    fun parseCpuInfo(raw: String): CpuInfoResult {
        var total: Double? = null
        val isTruncated = raw.contains("<<TRUNCATED>>")
        val procs = mutableListOf<ProcessUsageEntry>()
        raw.lineSequence().forEach { line ->
            if (line.length > MAX_LINE_LENGTH) return@forEach
            if (line.trim() == "<<TRUNCATED>>") return@forEach
            cpuTotalRegex.find(line)?.let { m ->
                total = m.groupValues[1].toDoubleOrNull()?.coerceIn(0.0, 100.0)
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
        val quality = when {
            total == null && procs.isEmpty() -> ParseQuality.FAILED
            total == null || isTruncated -> ParseQuality.PARTIAL
            else -> ParseQuality.COMPLETE
        }
        return CpuInfoResult(
            totalCpuPct = total,
            topProcesses = procs.sortedByDescending { it.cpuPct }.take(15),
            quality = quality
        )
    }

    // Matches Toybox `ps -A -o PID,RSS,ARGS` lines, skipping headers and kernel threads
    private val psLineRegex = Regex("""^\s*(\d+)\s+(\d+)\s+(.+)$""")
    private val whitespaceRegex = Regex("""\s+""")

    fun parsePsMemoryProcesses(raw: String): List<ProcessUsageEntry> {
        val procs = mutableListOf<ProcessUsageEntry>()
        raw.lineSequence().forEach { line ->
            if (line.length > MAX_LINE_LENGTH) return@forEach
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("PID")) return@forEach
            val m = psLineRegex.find(line) ?: return@forEach
            val pid = m.groupValues[1].toIntOrNull() ?: return@forEach
            val rssKb = m.groupValues[2].toDoubleOrNull() ?: return@forEach
            if (rssKb <= 0.0) return@forEach
            val args = m.groupValues[3].trim()
            if (args.startsWith("[") && args.endsWith("]")) return@forEach
            val name = args.split(whitespaceRegex, limit = 2).first()
            procs += ProcessUsageEntry(pid = pid, name = name, memoryMb = rssKb / 1024.0)
        }
        return procs.sortedByDescending { it.memoryMb }.take(15)
    }

    // Matches lines like: "  215,432K: com.android.systemui (pid 2145 / activities)"
    private val pssProcRegex = Regex("""^\s*([\d,]+)K:\s+([^\s(]+)\s+\(pid\s+(\d+)""")

    fun parseMemInfoProcesses(raw: String): List<ProcessUsageEntry> {
        var inSection = false
        val procs = mutableListOf<ProcessUsageEntry>()
        raw.lineSequence().forEach { line ->
            if (line.length > MAX_LINE_LENGTH) return@forEach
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

    fun parseProcMemInfo(raw: String): ProcMemResult = parseProcMemInfo(raw.lineSequence())

    fun parseProcMemInfo(lines: Sequence<String>): ProcMemResult {
        var totalKb = 0L
        var availKb = 0L
        var swapTotalKb = 0L
        var swapFreeKb = 0L
        var foundMask = 0
        for (line in lines) {
            if (line.length > MAX_LINE_LENGTH) continue
            val value = when {
                line.startsWith("MemTotal:") -> {
                    foundMask = foundMask or 1
                    parseProcMemKb(line, "MemTotal:".length)
                }
                line.startsWith("MemAvailable:") -> {
                    foundMask = foundMask or 2
                    parseProcMemKb(line, "MemAvailable:".length)
                }
                line.startsWith("SwapTotal:") -> {
                    foundMask = foundMask or 4
                    parseProcMemKb(line, "SwapTotal:".length)
                }
                line.startsWith("SwapFree:") -> {
                    foundMask = foundMask or 8
                    parseProcMemKb(line, "SwapFree:".length)
                }
                else -> continue
            }
            if (value != null) {
                when {
                    line.startsWith("MemTotal:") -> totalKb = value
                    line.startsWith("MemAvailable:") -> availKb = value
                    line.startsWith("SwapTotal:") -> swapTotalKb = value
                    line.startsWith("SwapFree:") -> swapFreeKb = value
                }
            }
            if (foundMask == 15) break
        }
        return ProcMemResult(
            totalMb = totalKb / 1024L,
            availableMb = availKb / 1024L,
            swapTotalMb = swapTotalKb / 1024L,
            swapUsedMb = ((swapTotalKb - swapFreeKb).coerceAtLeast(0L)) / 1024L
        )
    }

    private fun parseProcMemKb(line: String, startIdx: Int): Long? {
        var i = startIdx
        val len = line.length
        while (i < len && line[i].isWhitespace()) i++
        var num = 0L
        var digits = 0
        while (i < len) {
            val ch = line[i]
            if (ch in '0'..'9') {
                if (digits >= 18) return null
                num = num * 10L + (ch - '0')
                digits++
                i++
            } else {
                break
            }
        }
        return if (digits > 0) num else null
    }

    private val btDeviceRegex =
        Regex("""([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}).*?name=([^,\]]+)""")
    private val btBatteryRegex = Regex("""batteryLevel\s*[=:]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val btStateNumRegex = Regex("""mConnectionState\s*=\s*(\d+)""")
    private val btDisconnectedRegex =
        Regex("""\b(?:DISCONNECTED|DISCONNECTING|CONNECTING)\b""", RegexOption.IGNORE_CASE)
    private val btConnectedRegex =
        Regex("""\b(?:STATE_CONNECTED|CONNECTED)\b""", RegexOption.IGNORE_CASE)

    internal fun parseBtConnectionState(line: String): Boolean? {
        btStateNumRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { code ->
            return when (code) {
                2 -> true
                0, 1, 3 -> false
                else -> null
            }
        }
        if (btDisconnectedRegex.containsMatchIn(line)) return false
        if (btConnectedRegex.containsMatchIn(line)) return true
        return null
    }

    fun parseBluetoothBattery(raw: String): List<BluetoothDeviceBattery> {
        val result = linkedMapOf<String, BluetoothDeviceBattery>()
        var lastAddress: String? = null
        raw.lineSequence().forEach { line ->
            if (line.length > MAX_LINE_LENGTH) return@forEach
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                lastAddress = null
                return@forEach
            }
            btDeviceRegex.find(line)?.let { m ->
                val addr = m.groupValues[1].uppercase()
                val name = m.groupValues[2].trim().removeSurrounding("\"")
                val batt = btBatteryRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }
                val connected = parseBtConnectionState(line) ?: false
                result[addr] = BluetoothDeviceBattery(
                    name = name.ifBlank { addr },
                    address = addr,
                    batteryPct = batt,
                    connected = connected
                )
                lastAddress = addr
            } ?: run {
                // Reset continuation context at unindented section boundaries
                if (!line.startsWith(" ") && !line.startsWith("\t")) {
                    lastAddress = null
                    return@run
                }
                val addr = lastAddress ?: return@run
                val prev = result[addr] ?: return@run
                val batt = btBatteryRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }
                val stateUpdate = parseBtConnectionState(line)
                if ((batt != null && prev.batteryPct == null) || stateUpdate != null) {
                    result[addr] = prev.copy(
                        batteryPct = prev.batteryPct ?: batt,
                        connected = stateUpdate ?: prev.connected
                    )
                }
            }
        }
        return result.values
            .filter { it.connected || it.batteryPct != null }
            .sortedByDescending { it.connected }
    }
}
