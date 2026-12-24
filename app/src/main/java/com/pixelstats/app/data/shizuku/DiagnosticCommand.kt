package com.pixelstats.app.data.shizuku

/**
 * Fixed, non-shell diagnostic command allowlist executed directly via execve (ProcessBuilder argv).
 * Eliminates shell command injection and argument injection across the Shizuku Binder boundary.
 */
enum class DiagnosticCommand(val id: Int, val argv: List<String>) {
    THERMAL_SERVICE(1, listOf("/system/bin/dumpsys", "thermalservice")),
    BATTERYSTATS_CHARGED(2, listOf("/system/bin/dumpsys", "batterystats", "--charged")),
    CPUINFO(3, listOf("/system/bin/dumpsys", "cpuinfo")),
    PS_MEMORY(4, listOf("/system/bin/ps", "-A", "-o", "PID,RSS,ARGS")),
    BLUETOOTH_MANAGER(5, listOf("/system/bin/dumpsys", "bluetooth_manager"));

    companion object {
        fun fromId(id: Int): DiagnosticCommand? = entries.firstOrNull { it.id == id }
    }
}
