package com.pixelstats.app.data.shizuku

import android.content.Context
import android.os.Binder
import android.os.Process
import androidx.annotation.Keep
import com.pixelstats.app.BuildConfig
import com.pixelstats.app.IShellService
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell (uid 2000) process.
 * Strictly executes fixed-argv read-only diagnostics without a shell interpreter,
 * enforces Binder caller UID checks, and applies hard subprocess timeouts.
 */
class ShellUserService() : IShellService.Stub() {

    private var appContext: Context? = null
    private val lockedCallerUid = AtomicInteger(-1)

    @Keep
    constructor(context: Context) : this() {
        this.appContext = context
    }

    override fun runDiagnostic(diagnosticId: Int, maxBytes: Int): String {
        enforceAuthorizedAppCaller()
        val cmd = DiagnosticCommand.fromId(diagnosticId)
            ?: return "ERROR: Unknown diagnostic ID"

        val cappedBytes = maxBytes.coerceIn(4 * 1024, 512 * 1024)
        var process: java.lang.Process? = null
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ps-diag-reader").apply { isDaemon = true }
        }
        return try {
            process = ProcessBuilder(cmd.argv)
                .redirectErrorStream(true)
                .start()
            val activeProcess = process
            val future = executor.submit<String> {
                val out = ByteArrayOutputStream()
                BufferedInputStream(activeProcess.inputStream).use { input ->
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
                out.toString(Charsets.UTF_8.name())
            }
            future.get(DIAGNOSTIC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        } finally {
            process?.destroyForcibly()
            runCatching { process?.waitFor(200, TimeUnit.MILLISECONDS) }
            executor.shutdownNow()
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
        exitProcess(0)
    }

    private fun enforceAuthorizedAppCaller() {
        val uid = Binder.getCallingUid()
        if (uid == lockedCallerUid.get()) return

        val ctx = appContext
        if (ctx != null) {
            val packages = ctx.packageManager.getPackagesForUid(uid)
            if (packages?.contains(BuildConfig.APPLICATION_ID) == true) {
                lockedCallerUid.set(uid)
                return
            }
        } else if (uid >= Process.FIRST_APPLICATION_UID && lockedCallerUid.compareAndSet(-1, uid)) {
            return
        }
        throw SecurityException("Unauthorized Binder caller UID: $uid")
    }

    companion object {
        private const val DIAGNOSTIC_TIMEOUT_SECONDS = 4L
    }
}
