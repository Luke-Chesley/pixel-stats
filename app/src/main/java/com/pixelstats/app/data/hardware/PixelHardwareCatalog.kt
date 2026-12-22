package com.pixelstats.app.data.hardware

/**
 * Hardware rail, thermal sensor, and cooling device mapping tailored from real
 * Pixel 11 Pro ("grizzly", Android 17 / API 37) telemetry dumps, with smart
 * auto-discovery fallback so any Pixel (6-11+) renders clean labels.
 */
object PixelHardwareCatalog {

    data class RailMeta(
        val displayName: String,
        val subsystemGroup: String,
        val isTotalBus: Boolean = false
    )

    data class SensorMeta(
        val displayName: String,
        val category: String,
        val defaultThrottleC: Double? = null
    )

    // Exact 32 ODPM rails + EnergyConsumers verified on Pixel 11 Pro ("grizzly")
    private val knownRails: Map<String, RailMeta> = mapOf(
        // CPU clusters & DSU
        "S13M_VDD_CPU0" to RailMeta("CPU Little (CL0)", "CPU"),
        "S3M_VDD_CPU1" to RailMeta("CPU Mid (CL1)", "CPU"),
        "S2M_VDD_CPU2" to RailMeta("CPU Big (CL2)", "CPU"),
        "S5M_VDD_DSU" to RailMeta("CPU DSU / L3", "CPU"),
        "S11M_VDD_DSU_M" to RailMeta("CPU DSU Memory", "CPU"),
        "CPUCL0" to RailMeta("CPU Little (Consumer)", "CPU"),
        "CPUCL1" to RailMeta("CPU Mid (Consumer)", "CPU"),
        "CPUCL2" to RailMeta("CPU Big (Consumer)", "CPU"),

        // GPU & AI / DSP
        "S2S_VDD_GPU" to RailMeta("GPU Core", "GPU"),
        "GPU" to RailMeta("GPU (Consumer)", "GPU"),
        "S7M_VDD_TPU" to RailMeta("Tensor TPU", "TPU / AI"),
        "TPU" to RailMeta("Tensor TPU (Consumer)", "TPU / AI"),
        "S4M_VDD_AUR" to RailMeta("Aurora DSP", "TPU / AI"),

        // Display & Audio
        "VSYS_DISPLAY" to RailMeta("OLED Display", "Display"),
        "DISPLAY" to RailMeta("Display (Consumer)", "Display"),
        "VSYS_TSPKR" to RailMeta("Top Speaker", "Audio"),

        // Radios
        "VSYS_MODEM_G1" to RailMeta("Modem Rail G1", "Modem"),
        "VSYS_MODEM_G2" to RailMeta("Modem Rail G2", "Modem"),
        "VSYS_RFFE" to RailMeta("Cellular RF Front-End", "Modem"),
        "MODEM" to RailMeta("Modem (Consumer)", "Modem"),
        "VSYS_WLAN_BT_MMWAVE" to RailMeta("Wi-Fi / BT / mmWave", "Wi-Fi & BT"),

        // Memory & Storage
        "S4S_VDD2H_MEM" to RailMeta("LPDDR Memory (VDD2H)", "Memory"),
        "S5S_VDDQ_MEM" to RailMeta("LPDDR I/O (VDDQ)", "Memory"),
        "S8S_VDD_GMC" to RailMeta("Memory Controller (GMC)", "Memory"),
        "S11S_UFS_VCC" to RailMeta("UFS Flash Storage", "Storage"),

        // Camera & Multimedia
        "VSYS_CAMERA" to RailMeta("Camera Subsystem", "Camera"),
        "CAMERA" to RailMeta("Camera (Consumer)", "Camera"),
        "S1S_VDD_MM" to RailMeta("Multimedia / Video", "Media"),

        // SoC Infrastructure & Total Rail
        "S1M_VDD_AMB" to RailMeta("Ambient / Always-On", "SoC & Infra"),
        "S9M_VDD_AOSS" to RailMeta("AOSS Core", "SoC & Infra"),
        "S10M_VDD_AOSS_OD" to RailMeta("AOSS Overdrive", "SoC & Infra"),
        "S9S_VDD_INFRA" to RailMeta("SoC Fabric / Infra", "SoC & Infra"),
        "S10S_VDD_INFRA_MM_GPU_AUR_M" to RailMeta("Shared MM/GPU/DSP Infra", "SoC & Infra"),
        "S6M_LLDO1" to RailMeta("Main LDO 1", "SoC & Infra"),
        "S8M_LLDO2" to RailMeta("Main LDO 2", "SoC & Infra"),
        "S3S_LLDO1" to RailMeta("Sub LDO 1", "SoC & Infra"),
        "S6S_LLDO2" to RailMeta("Sub LDO 2", "SoC & Infra"),
        "S7S_MLDO" to RailMeta("Mid LDO", "SoC & Infra"),
        "S12S" to RailMeta("Mixed Aux Rail", "SoC & Infra"),
        "VSYS_ALL" to RailMeta("Total System Bus (VSYS)", "Total Bus", isTotalBus = true)
    )

    // Internal virtual hints/deltas in Pixel thermalservice that are not physical °C sensors
    private val ignoredThermalSensors: Set<String> = setOf(
        "USB-MINUS-CHARGING",
        "BG-TASKS-THROTTLING-HINT",
        "DEVICE-SCREEN-AOD-OFF-HINT",
        "VIRTUAL-USB-THROTTLING",
        "VIRTUAL-USB-UI",
        "thb_hda",
        "ShutdownMode",
        "EARLY-WARNING-SENSOR",
        "cellular-emergency",
        "VIRTUAL-SKIN-LEGACY",
        "VIRTUAL-SKIN-MODEL",
        "VIRTUAL-SKIN-ODPM-MODEL",
        "VIRTUAL-SKIN-PREDICTION-MODEL",
        "VIRTUAL-SKIN-SPEAKER-MODEL",
        "VIRTUAL-SKIN-CHARGE",
        "VIRTUAL-SKIN-CHARGE-BOOST",
        "VIRTUAL-SKIN-CHARGE-PERSIST",
        "VIRTUAL-SKIN-CHARGE-WIRED",
        "VIRTUAL-SKIN-SPEAKER",
        "VT-FORECAST-NOW",
        "VT-FORECAST-30SEC",
        "VT-FORECAST-60SEC",
        "VT-FORECAST-30SEC-BACK",
        "VT-FORECAST-60SEC-BACK"
    )

    private val knownSensors: Map<String, SensorMeta> = mapOf(
        "VIRTUAL-SKIN" to SensorMeta("Skin (Virtual)", "Chassis", 39.0),
        "BIG" to SensorMeta("CPU Big Cluster", "CPU", 90.0),
        "MID" to SensorMeta("CPU Mid Cluster", "CPU", 85.0),
        "MIDLL" to SensorMeta("CPU Little Cluster", "CPU", 85.0),
        "GPU" to SensorMeta("GPU Die", "GPU", 80.0),
        "soc_therm" to SensorMeta("SoC Board", "SoC", 45.0),
        "battery" to SensorMeta("Battery Pack", "Battery", 45.0),
        "disp0_therm" to SensorMeta("OLED Display", "Display", 48.0),
        "rfpa_therm" to SensorMeta("Cellular RF PA", "Modem", 50.0),
        "charging_therm" to SensorMeta("Charging IC", "Power", 48.4),
        "usb_pwr_therm" to SensorMeta("USB-C Port", "Power", 45.0),
        "north_therm" to SensorMeta("Upper Frame", "Chassis", 42.0),
        "quiet_therm" to SensorMeta("Lower Board", "Chassis", 42.0),
        "flash_therm" to SensorMeta("Camera Flash / Back", "Chassis", 42.0),
        "AMBIENT-TEMP-ESTIMATION" to SensorMeta("Estimated Ambient", "Ambient", null)
    )

    private val knownCoolingDevices: Map<String, String> = mapOf(
        "cpufreq-cpu0" to "CPU Little Freq Cap",
        "cpufreq-cpu2" to "CPU Mid Freq Cap",
        "cpufreq-cpu6" to "CPU Big Freq Cap",
        "gpu" to "GPU Freq Cap",
        "tpu" to "Tensor TPU Cap",
        "aurora" to "Aurora DSP Cap",
        "modem_soc" to "Modem SoC Cap",
        "modem_mmw" to "5G mmWave Cap",
        "modem_rfpa" to "Cellular RF Cap",
        "chg_mdis" to "Charging Thermal Cap",
        "usbc-port" to "USB-C Protection",
        "thermal-uclamp-0" to "CPU0 Uclamp",
        "thermal-uclamp-2" to "CPU2 Uclamp",
        "thermal-uclamp-6" to "CPU6 Uclamp"
    )

    private val bracketedChannelRegex = Regex("""^\[([^\]]+)\](?::(.*))?$""")

    internal fun normalizeRailChannel(rawName: String): Pair<String, String> {
        val stripped = rawName
            .trim()
            .removePrefix("[ODPM] ")
            .removePrefix("POWER_RAIL_")
            .trim()
        bracketedChannelRegex.matchEntire(stripped)?.let { m ->
            val channel = m.groupValues[1].trim()
            val subsystemHint = m.groupValues[2].trim()
            return channel to subsystemHint
        }
        val colonIdx = stripped.indexOf(':')
        if (colonIdx > 0) {
            return stripped.substring(0, colonIdx).trim() to stripped.substring(colonIdx + 1).trim()
        }
        val parenIdx = stripped.indexOf(" (")
        if (parenIdx > 0) {
            val channel = stripped.substring(0, parenIdx).trim()
            val hint = stripped.substring(parenIdx + 2).removeSuffix(")").trim()
            return channel to hint
        }
        return stripped to ""
    }

    fun resolveRail(rawName: String): RailMeta {
        val (channel, subsystemHint) = normalizeRailChannel(rawName)
        knownRails[channel]?.let { return it }
        knownRails[channel.uppercase()]?.let { return it }
        knownRails[rawName.trim()]?.let { return it }

        val upperChannel = channel.uppercase()
        val upperHint = subsystemHint.uppercase()
        return when {
            upperChannel == "VSYS_ALL" || upperChannel == "VSYS_PWR" || upperHint == "BATTERY" ->
                RailMeta(channel, "Total Bus", isTotalBus = true)
            upperChannel.contains("CPU") || upperChannel.contains("DSU") -> RailMeta(prettify(channel), "CPU")
            upperChannel.contains("GPU") -> RailMeta(prettify(channel), "GPU")
            upperChannel.contains("TPU") || upperChannel.contains("AUR") || upperChannel.contains("NPU") ->
                RailMeta(prettify(channel), "TPU / AI")
            upperChannel.contains("DISP") || upperChannel.contains("OLED") -> RailMeta(prettify(channel), "Display")
            upperChannel.contains("MODEM") || upperChannel.contains("RFFE") || upperChannel.contains("CELL") ->
                RailMeta(prettify(channel), "Modem")
            upperChannel.contains("WLAN") || upperChannel.contains("WIFI") || upperChannel.contains("BT") ->
                RailMeta(prettify(channel), "Wi-Fi & BT")
            upperChannel.contains("MEM") || upperChannel.contains("DDR") || upperChannel.contains("GMC") ->
                RailMeta(prettify(channel), "Memory")
            upperChannel.contains("UFS") -> RailMeta(prettify(channel), "Storage")
            upperChannel.contains("CAM") -> RailMeta(prettify(channel), "Camera")
            upperChannel.contains("MM") || upperChannel.contains("VIDEO") -> RailMeta(prettify(channel), "Media")
            upperChannel.contains("SPKR") || upperChannel.contains("AUDIO") -> RailMeta(prettify(channel), "Audio")
            else -> RailMeta(prettify(channel), "SoC & Infra")
        }
    }

    fun isUsefulThermalSensor(rawName: String, tempC: Double): Boolean {
        if (rawName in ignoredThermalSensors) return false
        if (tempC <= -20.0 || tempC > 130.0 || tempC == 0.0) return false
        return true
    }

    fun resolveSensor(rawName: String): SensorMeta {
        knownSensors[rawName]?.let { return it }
        val upper = rawName.uppercase()
        val cat = when {
            upper.contains("CPU") || upper.contains("BIG") || upper.contains("MID") || upper.contains("LITTLE") -> "CPU"
            upper.contains("GPU") -> "GPU"
            upper.contains("BATT") -> "Battery"
            upper.contains("SKIN") -> "Chassis"
            upper.contains("DISP") -> "Display"
            upper.contains("MODEM") || upper.contains("RF") -> "Modem"
            upper.contains("CHG") || upper.contains("USB") -> "Power"
            else -> "SoC"
        }
        return SensorMeta(prettify(rawName), cat)
    }

    fun resolveCoolingDevice(rawName: String): String =
        knownCoolingDevices[rawName] ?: prettify(rawName)

    private fun prettify(raw: String): String =
        raw.replace('_', ' ')
            .replace('-', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { token ->
                if (token.length <= 3 && token.all { it.isUpperCase() || it.isDigit() }) {
                    token
                } else {
                    token.lowercase().replaceFirstChar { it.uppercase() }
                }
            }
}
