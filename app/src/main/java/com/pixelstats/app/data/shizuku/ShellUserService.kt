package com.pixelstats.app.data.shizuku

import android.content.Context
import android.os.Binder
import android.os.Process
import androidx.annotation.Keep
import com.pixelstats.app.BuildConfig
import com.pixelstats.app.IShellService
import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * Verifies that every Binder caller is the expected Pixel Stats application UID.
 * Fails closed when caller identity cannot be proven (including legacy no-Context binding).
 */
internal class CallerVerifier(
    private val expectedPackage: String = BuildConfig.APPLICATION_ID,
    private val packagesForUidLookup: ((Int) -> Array<String>?)?,
    private val fallbackPackageUidLookup: (String, Int) -> Int? = ::queryPackageUidViaCmd
) {
    private val lockedCallerUid = AtomicInteger(-1)

    fun enforce(callingUid: Int) {
        val userId = callingUid / PER_USER_RANGE
        val appId = callingUid % PER_USER_RANGE
        if (callingUid < 0 || appId !in FIRST_APP_ID..LAST_APP_ID) {
            throw SecurityException("Non-app Binder caller UID: $callingUid")
        }

        val locked = lockedCallerUid.get()
        if (locked != -1) {
            if (callingUid == locked) return
            throw SecurityException("Unauthorized Binder caller UID: $callingUid (locked to $locked)")
        }

        val authorized = if (packagesForUidLookup != null) {
            packagesForUidLookup.invoke(callingUid)?.contains(expectedPackage) == true
        } else {
            val expectedUid = fallbackPackageUidLookup(expectedPackage, userId)
            expectedUid != null && expectedUid == callingUid
        }

        if (!authorized) {
            throw SecurityException("Unauthorized Binder caller UID: $callingUid")
        }

        lockedCallerUid.compareAndSet(-1, callingUid)
        if (lockedCallerUid.get() != callingUid) {
            throw SecurityException("Unauthorized Binder caller UID: $callingUid")
        }
    }

    companion object {
        private const val PER_USER_RANGE = 100_000
        private const val FIRST_APP_ID = 10_000
        private const val LAST_APP_ID = 19_999
        private const val CMD_TIMEOUT_SECONDS = 2L

        fun queryPackageUidViaCmd(pkg: String, userId: Int): Int? {
            var process: java.lang.Process? = null
            val matcher = Regex("""^package:${Regex.escape(pkg)}\s+uid:(\d+)\s*$""")
            val exec = Executors.newSingleThreadExecutor { r ->
                Thread(r, "ps-uid-verify").apply { isDaemon = true }
            }
            return try {
                process = ProcessBuilder(
                    listOf(
                        "/system/bin/cmd",
                        "package",
                        "list",
                        "packages",
                        "-U",
                        "--user",
                        userId.toString(),
                        pkg
                    )
                ).redirectErrorStream(true).start()
                val activeProcess = process
                val future = exec.submit<Int?> {
                    BufferedReader(InputStreamReader(activeProcess.inputStream, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            matcher.matchEntire(line.trim())?.groupValues?.get(1)?.toIntOrNull()?.let {
                                return@submit it
                            }
                        }
                        null
                    }
                }
                future.get(CMD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: Throwable) {
                null
            } finally {
                process?.destroyForcibly()
                runCatching { process?.waitFor(200, TimeUnit.MILLISECONDS) }
                exec.shutdownNow()
            }
        }
    }
}

/**
 * Filters diagnostic stdout streams inside the privileged shell process to keep Binder
 * payloads compact, omit process CLI arguments, and explicitly mark truncation.
 */
internal object DiagnosticOutputFilter {
    const val TRUNCATED_MARKER = "\n<<TRUNCATED>>"
    private const val MAX_RAW_SCAN_BYTES = 8 * 1024 * 1024

    private val uidLinePrefixRegex =
        Regex("""^(?:UID|Uid)\s+(?:u\d+(?:ai|a|s|i|sdk)\d+|\d+):""")
    private val psLineRegex = Regex("""^\s*(\d+)\s+(\d+)\s+(.+)$""")
    private val whitespaceRegex = Regex("""\s+""")
    private val btDeviceLineRegex =
        Regex("""([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}).*?name=""")
    private val btRelevantDetailRegex =
        Regex("""batteryLevel|mConnectionState|\b(?:STATE_CONNECTED|CONNECTED|DISCONNECTED|DISCONNECTING|CONNECTING)\b""", RegexOption.IGNORE_CASE)

    fun readFiltered(
        cmd: DiagnosticCommand,
        input: InputStream,
        maxOutputBytes: Int,
        maxRawScanBytes: Int = MAX_RAW_SCAN_BYTES
    ): String {
        val rawLimitHit = AtomicBoolean(false)
        val totalRawBytesRead = java.util.concurrent.atomic.AtomicLong(0L)
        val bounded = object : FilterInputStream(input) {
            override fun read(): Int {
                val cur = totalRawBytesRead.get()
                if (cur >= maxRawScanBytes) {
                    rawLimitHit.set(true)
                    return -1
                }
                val b = super.read()
                if (b >= 0) totalRawBytesRead.incrementAndGet()
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val remaining = (maxRawScanBytes - totalRawBytesRead.get()).toInt()
                if (remaining <= 0) {
                    rawLimitHit.set(true)
                    return -1
                }
                val n = super.read(b, off, minOf(len, remaining))
                if (n > 0) totalRawBytesRead.addAndGet(n.toLong())
                return n
            }
        }

        val out = StringBuilder()
        var outBytes = 0
        var truncated = false
        var inBatterySection = false
        var batterySectionEnded = false
        val budget = (maxOutputBytes - TRUNCATED_MARKER.toByteArray(Charsets.UTF_8).size)
            .coerceAtLeast(256)

        fun appendLine(line: String): Boolean {
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1
            if (outBytes + lineBytes > budget) {
                truncated = true
                return false
            }
            if (out.isNotEmpty()) out.append('\n')
            out.append(line)
            outBytes += lineBytes
            return true
        }

        BufferedReader(InputStreamReader(bounded, Charsets.UTF_8), 8192).use { reader ->
            when (cmd) {
                DiagnosticCommand.BATTERYSTATS_CHARGED -> {
                    var sectionHeaderIndent = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (!inBatterySection) {
                            if (trimmed.startsWith("Estimated power use (mAh):")) {
                                inBatterySection = true
                                sectionHeaderIndent = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                                if (!appendLine(line)) break
                            }
                            continue
                        }

                        if (trimmed.isEmpty()) {
                            if (!appendLine("")) break
                            continue
                        }

                        val leadingSpaces = line.indexOfFirst { !it.isWhitespace() }
                        val isUidRow = leadingSpaces >= sectionHeaderIndent &&
                            uidLinePrefixRegex.containsMatchIn(trimmed)
                        if (!isUidRow && leadingSpaces <= sectionHeaderIndent) {
                            if (totalRawBytesRead.get() >= maxRawScanBytes) {
                                // Partial line at raw scan boundary may be a cut-off UID header
                                truncated = true
                            } else {
                                batterySectionEnded = true
                            }
                            break
                        }
                        if (!appendLine(line)) break
                    }
                }

                DiagnosticCommand.PS_MEMORY -> {
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("PID")) continue
                        val m = psLineRegex.find(line) ?: continue
                        val pid = m.groupValues[1]
                        val rssKb = m.groupValues[2].toLongOrNull() ?: continue
                        if (rssKb <= 0L) continue
                        val args = m.groupValues[3].trim()
                        if (args.startsWith("[") && args.endsWith("]")) continue
                        val procName = args.split(whitespaceRegex, limit = 2).first()
                        if (!appendLine("$pid $rssKb $procName")) break
                    }
                }

                DiagnosticCommand.BLUETOOTH_MANAGER -> {
                    var inDeviceBlock = false
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) {
                            if (inDeviceBlock) {
                                inDeviceBlock = false
                                if (!appendLine("")) break
                            }
                            continue
                        }
                        if (btDeviceLineRegex.containsMatchIn(line)) {
                            inDeviceBlock = true
                            if (!appendLine(line)) break
                        } else if (!line.startsWith(" ") && !line.startsWith("\t")) {
                            if (inDeviceBlock) {
                                inDeviceBlock = false
                                if (!appendLine("Section:")) break
                            }
                        } else if (inDeviceBlock && btRelevantDetailRegex.containsMatchIn(line)) {
                            if (!appendLine(line)) break
                        }
                    }
                }

                else -> {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!appendLine(line)) break
                    }
                }
            }
        }

        if (rawLimitHit.get()) {
            if (cmd == DiagnosticCommand.BATTERYSTATS_CHARGED) {
                if (!inBatterySection || !batterySectionEnded) {
                    truncated = true
                }
            } else {
                truncated = true
            }
        }
        if (truncated) {
            out.append(TRUNCATED_MARKER)
        }
        return out.toString()
    }
}

/**
 * Runs inside Shizuku's privileged shell (uid 2000) process.
 * Strictly executes fixed-argv read-only diagnostics without a shell interpreter,
 * enforces fail-closed Binder caller UID verification, filters stdout in-process,
 * drains stderr separately, and applies hard subprocess timeouts using a persistent
 * 2-thread daemon reader executor.
 */
class ShellUserService() : IShellService.Stub() {

    private var appContext: Context? = null
    private val readerExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "ps-diag-reader").apply { isDaemon = true }
    }

    @Volatile
    private var callerVerifier = CallerVerifier(
        expectedPackage = BuildConfig.APPLICATION_ID,
        packagesForUidLookup = null
    )

    @Keep
    constructor(context: Context) : this() {
        this.appContext = context
        val pm = context.packageManager
        this.callerVerifier = CallerVerifier(
            expectedPackage = BuildConfig.APPLICATION_ID,
            packagesForUidLookup = { uid -> pm.getPackagesForUid(uid) }
        )
    }

    override fun runDiagnostic(diagnosticId: Int, maxBytes: Int): String {
        enforceAuthorizedAppCaller()
        val cmd = DiagnosticCommand.fromId(diagnosticId)
            ?: return "ERROR: Unknown diagnostic ID"

        val cappedBytes = maxBytes.coerceIn(4 * 1024, 512 * 1024)
        var process: java.lang.Process? = null
        var stderrFuture: java.util.concurrent.Future<String>? = null
        var stdoutFuture: java.util.concurrent.Future<String>? = null
        return try {
            process = ProcessBuilder(cmd.argv)
                .redirectErrorStream(false)
                .start()
            val activeProcess = process
            stderrFuture = readerExecutor.submit<String> {
                activeProcess.errorStream.use { err ->
                    val buf = ByteArray(256)
                    val captured = StringBuilder()
                    var total = 0
                    while (true) {
                        val n = err.read(buf)
                        if (n <= 0) break
                        if (total < 256) {
                            val take = minOf(n, 256 - total)
                            captured.append(String(buf, 0, take, Charsets.UTF_8))
                            total += take
                        }
                    }
                    captured.toString().trim()
                }
            }
            stdoutFuture = readerExecutor.submit<String> {
                activeProcess.inputStream.use { input ->
                    DiagnosticOutputFilter.readFiltered(cmd, input, cappedBytes)
                }
            }
            val stdout = stdoutFuture.get(DIAGNOSTIC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val errPreview = runCatching { stderrFuture.get(300, TimeUnit.MILLISECONDS) }.getOrDefault("")
            if (stdout.isBlank()) {
                val exited = runCatching { activeProcess.waitFor(200, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                if (exited && activeProcess.exitValue() != 0) {
                    return "ERROR: Diagnostic exited with code ${activeProcess.exitValue()}"
                }
                if (errPreview.isNotBlank()) {
                    return "ERROR: Diagnostic returned no stdout"
                }
            }
            stdout
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        } finally {
            stdoutFuture?.cancel(true)
            stderrFuture?.cancel(true)
            runCatching { process?.inputStream?.close() }
            runCatching { process?.errorStream?.close() }
            runCatching { process?.outputStream?.close() }
            process?.destroyForcibly()
            runCatching { process?.waitFor(200, TimeUnit.MILLISECONDS) }
        }
    }

    override fun getUid(): Int {
        enforceAuthorizedAppCaller()
        return Process.myUid()
    }

    override fun destroy() {
        val callerUid = Binder.getCallingUid()
        if (callerUid != 0 && callerUid != 2000) {
            enforceAuthorizedAppCaller()
        }
        readerExecutor.shutdownNow()
        exitProcess(0)
    }

    private fun enforceAuthorizedAppCaller() {
        callerVerifier.enforce(Binder.getCallingUid())
    }

    companion object {
        private const val DIAGNOSTIC_TIMEOUT_SECONDS = 4L
    }
}
