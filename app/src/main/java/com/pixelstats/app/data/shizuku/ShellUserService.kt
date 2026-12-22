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

    fun readFiltered(
        cmd: DiagnosticCommand,
        input: InputStream,
        maxOutputBytes: Int,
        maxRawScanBytes: Int = MAX_RAW_SCAN_BYTES
    ): String {
        val rawLimitHit = AtomicBoolean(false)
        val bounded = object : FilterInputStream(input) {
            private var bytesRead = 0L

            override fun read(): Int {
                if (bytesRead >= maxRawScanBytes) {
                    rawLimitHit.set(true)
                    return -1
                }
                val b = super.read()
                if (b >= 0) bytesRead++
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val remaining = (maxRawScanBytes - bytesRead).toInt()
                if (remaining <= 0) {
                    rawLimitHit.set(true)
                    return -1
                }
                val n = super.read(b, off, minOf(len, remaining))
                if (n > 0) bytesRead += n
                return n
            }
        }

        val out = StringBuilder()
        var outBytes = 0
        var truncated = false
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
                    var inSection = false
                    var sectionHeaderIndent = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (!inSection) {
                            if (trimmed.startsWith("Estimated power use (mAh):")) {
                                inSection = true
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

                else -> {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!appendLine(line)) break
                    }
                }
            }
        }

        if (rawLimitHit.get() && cmd != DiagnosticCommand.BATTERYSTATS_CHARGED) {
            truncated = true
        } else if (rawLimitHit.get() && cmd == DiagnosticCommand.BATTERYSTATS_CHARGED && out.isEmpty()) {
            truncated = true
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
 * and applies hard subprocess timeouts using one persistent daemon reader executor.
 */
class ShellUserService() : IShellService.Stub() {

    private var appContext: Context? = null
    private val readerExecutor = Executors.newSingleThreadExecutor { runnable ->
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
        return try {
            process = ProcessBuilder(cmd.argv)
                .redirectErrorStream(true)
                .start()
            val activeProcess = process
            val future = readerExecutor.submit<String> {
                activeProcess.inputStream.use { input ->
                    DiagnosticOutputFilter.readFiltered(cmd, input, cappedBytes)
                }
            }
            future.get(DIAGNOSTIC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        } finally {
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
