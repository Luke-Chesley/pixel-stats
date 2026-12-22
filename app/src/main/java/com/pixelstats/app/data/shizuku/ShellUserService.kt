package com.pixelstats.app.data.shizuku

import android.os.Process
import com.pixelstats.app.IShellService
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell (uid 2000) process.
 * Strictly read-only diagnostic execution with bounded output streaming
 * to stay well within Binder IPC and Android 17 memory limits.
 */
class ShellUserService : IShellService.Stub() {

    override fun execCommand(command: String, maxBytes: Int): String {
        val allowedPrefixes = listOf(
            "dumpsys battery",
            "dumpsys batterystats",
            "dumpsys thermalservice",
            "dumpsys powerstats",
            "dumpsys cpuinfo",
            "dumpsys meminfo",
            "dumpsys bluetooth_manager",
            "dumpsys diskstats",
            "cat /proc/stat",
            "cat /proc/meminfo",
            "top -b -n 1"
        )
        val trimmed = command.trim()
        if (allowedPrefixes.none { trimmed.startsWith(it) }) {
            return "ERROR: Command not in read-only allowlist"
        }

        val cappedBytes = maxBytes.coerceIn(4 * 1024, 512 * 1024)
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder("sh", "-c", trimmed)
                .redirectErrorStream(true)
                .start()
            val out = ByteArrayOutputStream()
            BufferedInputStream(process.inputStream).use { input ->
                val buf = ByteArray(8192)
                var total = 0
                while (total < cappedBytes) {
                    val toRead = minOf(buf.size, cappedBytes - total)
                    val read = input.read(buf, 0, toRead)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    total += read
                }
            }
            process.destroy()
            out.toString(Charsets.UTF_8.name())
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        } finally {
            process?.destroyForcibly()
        }
    }

    override fun getUid(): Int = Process.myUid()

    override fun destroy() {
        exitProcess(0)
    }
}
