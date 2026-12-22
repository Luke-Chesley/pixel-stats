package com.pixelstats.app.data.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import com.pixelstats.app.BuildConfig
import com.pixelstats.app.IShellService
import com.pixelstats.app.domain.ShizukuStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages Shizuku permission, authoritative enable/disable policy, protocol versioning,
 * non-blocking Binder deadlines, backoff, and 20s idle UserService auto-unbind.
 */
class ShizukuBridge(private val context: Context) {

    companion object {
        const val REQUEST_CODE = 1107
        const val SHELL_SERVICE_PROTOCOL_VERSION = 2
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val EXEC_TIMEOUT_MS = 5_000L
        private const val IDLE_UNBIND_DELAY_MS = 20_000L
        private const val FAILURE_BACKOFF_MS = 15_000L
        private const val PACKAGE_CACHE_MS = 30_000L
        private val KNOWN_SHIZUKU_PACKAGES = listOf(
            "moe.shizuku.privileged.api",
            "af.shizuku.plus.api",
            "io.github.vvb2060.shizuku",
            "moe.shizuku.plus"
        )
    }

    private val _status = MutableStateFlow(ShizukuStatus.DISABLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val commandCounter = AtomicLong(0L)
    val commandsRun: Long get() = commandCounter.get()

    private val generation = AtomicLong(0L)
    val currentGeneration: Long get() = generation.get()

    // Defaults to false until authoritative DataStore preference snapshot arrives
    @Volatile
    private var policyEnabled: Boolean = false
    val isPolicyEnabled: Boolean get() = policyEnabled

    @Volatile
    private var backoffUntilElapsedMs: Long = 0L

    @Volatile
    private var cachedInstalledResult: Boolean = false
    @Volatile
    private var lastInstalledCheckElapsedMs: Long = 0L

    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val binderExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ps-shizuku-binder").apply { isDaemon = true }
    }
    private val unbindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ps-shizuku-unbind").apply { isDaemon = true }
    }
    private val bindMutex = Mutex()

    @Volatile
    private var shellService: IShellService? = null
    @Volatile
    private var pendingConnect: CompletableDeferred<IShellService?>? = null
    @Volatile
    private var idleUnbindJob: Job? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE * 100 + SHELL_SERVICE_PROTOCOL_VERSION)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = if (service != null && service.pingBinder()) {
                IShellService.Stub.asInterface(service)
            } else {
                null
            }
            if (!policyEnabled) {
                if (stub != null) {
                    binderExecutor.execute {
                        runCatching { Shizuku.unbindUserService(userServiceArgs, this, true) }
                    }
                }
                pendingConnect?.complete(null)
                pendingConnect = null
                _status.value = ShizukuStatus.DISABLED
                return
            }
            shellService = stub
            _status.value = if (stub != null) ShizukuStatus.CONNECTED else ShizukuStatus.ERROR
            pendingConnect?.complete(stub)
            pendingConnect = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        pendingConnect?.complete(null)
        pendingConnect = null
        _status.value = if (policyEnabled) ShizukuStatus.NOT_RUNNING else ShizukuStatus.DISABLED
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE) {
                if (!policyEnabled) {
                    _status.value = ShizukuStatus.DISABLED
                } else if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    clearBackoff()
                    refreshStatus()
                } else {
                    generation.incrementAndGet()
                    unbind()
                    _status.value = ShizukuStatus.PERMISSION_REQUIRED
                }
            }
        }

    init {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {
            // Safe fallback in unit tests or environments without Shizuku binder
        }
        refreshStatus()
    }

    fun setPolicyEnabled(enabled: Boolean): Long {
        val nextGen = generation.incrementAndGet()
        policyEnabled = enabled
        if (!enabled) {
            pendingConnect?.complete(null)
            pendingConnect = null
            unbind()
            _status.value = ShizukuStatus.DISABLED
        } else {
            clearBackoff()
            refreshStatus()
        }
        return nextGen
    }

    fun clearBackoff() {
        backoffUntilElapsedMs = 0L
    }

    fun refreshStatus(): ShizukuStatus {
        if (!policyEnabled) {
            _status.value = ShizukuStatus.DISABLED
            return ShizukuStatus.DISABLED
        }
        val current = try {
            if (!Shizuku.pingBinder()) {
                if (isAnyShizukuInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
            } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                ShizukuStatus.PERMISSION_REQUIRED
            } else if (shellService?.asBinder()?.isBinderAlive == true) {
                ShizukuStatus.CONNECTED
            } else {
                ShizukuStatus.CONNECTING
            }
        } catch (_: Throwable) {
            if (isAnyShizukuInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
        }
        _status.value = current
        return current
    }

    fun requestPermission() {
        if (!policyEnabled) {
            _status.value = ShizukuStatus.DISABLED
            return
        }
        try {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQUEST_CODE)
            }
        } catch (_: Throwable) {
            _status.value = ShizukuStatus.ERROR
        }
    }

    suspend fun ensureConnected(): Boolean = withContext(Dispatchers.IO) {
        if (!policyEnabled) {
            _status.value = ShizukuStatus.DISABLED
            return@withContext false
        }
        if (SystemClock.elapsedRealtime() < backoffUntilElapsedMs) {
            return@withContext false
        }
        bindMutex.withLock {
            if (!policyEnabled) {
                _status.value = ShizukuStatus.DISABLED
                return@withLock false
            }
            if (SystemClock.elapsedRealtime() < backoffUntilElapsedMs) {
                return@withLock false
            }
            idleUnbindJob?.cancel()
            val existing = shellService
            if (existing != null && existing.asBinder().isBinderAlive) {
                _status.value = ShizukuStatus.CONNECTED
                return@withLock true
            }

            val st = refreshStatus()
            if (st == ShizukuStatus.DISABLED ||
                st == ShizukuStatus.NOT_INSTALLED ||
                st == ShizukuStatus.NOT_RUNNING ||
                st == ShizukuStatus.PERMISSION_REQUIRED
            ) {
                return@withLock false
            }

            val bindGen = generation.get()
            val deferred = CompletableDeferred<IShellService?>()
            pendingConnect = deferred
            _status.value = ShizukuStatus.CONNECTING

            // Run bindUserService on the dedicated daemon executor so the deadline starts immediately
            // even if bindUserService itself blocks inside IPC.
            val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                binderExecutor.execute {
                    try {
                        if (!policyEnabled || generation.get() != bindGen) {
                            deferred.complete(null)
                            return@execute
                        }
                        Shizuku.bindUserService(userServiceArgs, serviceConnection)
                    } catch (_: Throwable) {
                        deferred.complete(null)
                    }
                }
                deferred.await()
            }

            if (bound == null || !policyEnabled || generation.get() != bindGen) {
                pendingConnect = null
                generation.incrementAndGet()
                if (!policyEnabled) {
                    unbind()
                    _status.value = ShizukuStatus.DISABLED
                } else {
                    backoffUntilElapsedMs = SystemClock.elapsedRealtime() + FAILURE_BACKOFF_MS
                    cleanupBindAttempt()
                    _status.value = ShizukuStatus.BIND_TIMEOUT
                }
                return@withLock false
            }
            true
        }
    }

    suspend fun exec(
        command: DiagnosticCommand,
        maxBytes: Int = 256 * 1024,
        expectedGeneration: Long = generation.get()
    ): String? = withContext(Dispatchers.IO) {
        if (!policyEnabled || generation.get() != expectedGeneration) return@withContext null
        if (!ensureConnected()) return@withContext null
        if (!policyEnabled || generation.get() != expectedGeneration) return@withContext null
        val service = shellService ?: return@withContext null

        val resultDeferred = CompletableDeferred<String?>()
        val callGen = generation.get()
        commandCounter.incrementAndGet()
        val result = withTimeoutOrNull(EXEC_TIMEOUT_MS) {
            binderExecutor.execute {
                val out = try {
                    if (!policyEnabled || generation.get() != callGen) {
                        null
                    } else {
                        service.runDiagnostic(command.id, maxBytes)
                    }
                } catch (_: Throwable) {
                    null
                }
                resultDeferred.complete(out)
            }
            resultDeferred.await()
        }

        if (!policyEnabled || generation.get() != expectedGeneration) {
            return@withContext null
        }

        if (result == null) {
            backoffUntilElapsedMs = SystemClock.elapsedRealtime() + FAILURE_BACKOFF_MS
            generation.incrementAndGet()
            unbind()
            return@withContext null
        }

        scheduleIdleUnbind()
        if (result.startsWith("ERROR:")) null else result
    }

    private fun scheduleIdleUnbind() {
        idleUnbindJob?.cancel()
        idleUnbindJob = bridgeScope.launch {
            delay(IDLE_UNBIND_DELAY_MS)
            unbind()
        }
    }

    private fun cleanupBindAttempt() {
        shellService = null
        unbindExecutor.execute {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        }
    }

    fun unbind() {
        idleUnbindJob?.cancel()
        idleUnbindJob = null
        val hadService = shellService != null
        shellService = null
        if (hadService) {
            unbindExecutor.execute {
                runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
            }
        }
        refreshStatus()
    }

    private fun isAnyShizukuInstalled(): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        if (lastInstalledCheckElapsedMs > 0L && (nowMs - lastInstalledCheckElapsedMs) < PACKAGE_CACHE_MS) {
            return cachedInstalledResult
        }
        val pm = context.packageManager
        val installed = KNOWN_SHIZUKU_PACKAGES.any { pkg ->
            try {
                pm.getPackageInfo(pkg, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
        cachedInstalledResult = installed
        lastInstalledCheckElapsedMs = nowMs
        return installed
    }
}
