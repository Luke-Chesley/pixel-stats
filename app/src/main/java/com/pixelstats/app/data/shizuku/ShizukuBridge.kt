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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal interface ShizukuRuntime {
    fun addListeners(
        onBinderReceived: () -> Unit,
        onBinderDead: () -> Unit,
        onPermissionResult: (requestCode: Int, grantResult: Int) -> Unit
    )
    fun pingBinder(): Boolean
    fun isPreV11(): Boolean
    fun checkSelfPermission(): Int
    fun requestPermission(requestCode: Int)
    fun bindUserService(connection: ServiceConnection)
    fun unbindUserService(connection: ServiceConnection, remove: Boolean)
    fun toShellService(binder: IBinder?): IShellService?
    fun isServiceAlive(service: IShellService): Boolean
    fun isAnyShizukuInstalled(): Boolean
}

private class RealShizukuRuntime(
    private val context: Context,
    private val knownPackages: List<String>,
    private val packageCacheMs: Long,
    private val clockElapsedMs: () -> Long
) : ShizukuRuntime {

    @Volatile
    private var cachedInstalledResult: Boolean = false
    @Volatile
    private var lastInstalledCheckElapsedMs: Long = 0L

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE * 100 + ShizukuBridge.SHELL_SERVICE_PROTOCOL_VERSION)
    }

    override fun addListeners(
        onBinderReceived: () -> Unit,
        onBinderDead: () -> Unit,
        onPermissionResult: (requestCode: Int, grantResult: Int) -> Unit
    ) {
        Shizuku.addBinderReceivedListenerSticky { onBinderReceived() }
        Shizuku.addBinderDeadListener { onBinderDead() }
        Shizuku.addRequestPermissionResultListener { code, result -> onPermissionResult(code, result) }
    }

    override fun pingBinder(): Boolean = Shizuku.pingBinder()

    override fun isPreV11(): Boolean = Shizuku.isPreV11()

    override fun checkSelfPermission(): Int = Shizuku.checkSelfPermission()

    override fun requestPermission(requestCode: Int) {
        Shizuku.requestPermission(requestCode)
    }

    override fun bindUserService(connection: ServiceConnection) {
        Shizuku.bindUserService(userServiceArgs, connection)
    }

    override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {
        Shizuku.unbindUserService(userServiceArgs, connection, remove)
    }

    override fun toShellService(binder: IBinder?): IShellService? {
        return if (binder != null && binder.pingBinder()) {
            IShellService.Stub.asInterface(binder)
        } else {
            null
        }
    }

    override fun isServiceAlive(service: IShellService): Boolean =
        try {
            service.asBinder().isBinderAlive
        } catch (_: Throwable) {
            false
        }

    override fun isAnyShizukuInstalled(): Boolean {
        val nowMs = clockElapsedMs()
        if (lastInstalledCheckElapsedMs > 0L && (nowMs - lastInstalledCheckElapsedMs) < packageCacheMs) {
            return cachedInstalledResult
        }
        val pm = context.packageManager
        val installed = knownPackages.any { pkg ->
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

/**
 * Manages Shizuku permission, authoritative idempotent enable/disable policy, protocol versioning,
 * per-attempt bind callbacks, non-blocking Binder deadlines, cancellation cleanup, backoff, and
 * adaptive foreground (90s) / background (10s) idle UserService auto-unbind.
 */
class ShizukuBridge internal constructor(
    private val runtime: ShizukuRuntime,
    private val clockElapsedMs: () -> Long,
    private val bridgeScope: CoroutineScope,
    private val bindTimeoutMs: Long = BIND_TIMEOUT_MS,
    private val execTimeoutMs: Long = EXEC_TIMEOUT_MS
) {
    constructor(context: Context) : this(
        runtime = RealShizukuRuntime(
            context = context.applicationContext,
            knownPackages = KNOWN_SHIZUKU_PACKAGES,
            packageCacheMs = PACKAGE_CACHE_MS,
            clockElapsedMs = { SystemClock.elapsedRealtime() }
        ),
        clockElapsedMs = { SystemClock.elapsedRealtime() },
        bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    companion object {
        const val REQUEST_CODE = 1107
        const val SHELL_SERVICE_PROTOCOL_VERSION = 2
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val EXEC_TIMEOUT_MS = 5_000L
        internal const val FOREGROUND_IDLE_UNBIND_DELAY_MS = 90_000L
        internal const val BACKGROUND_IDLE_UNBIND_DELAY_MS = 10_000L
        internal const val FAILURE_BACKOFF_MS = 15_000L
        private const val PACKAGE_CACHE_MS = 30_000L
        private val KNOWN_SHIZUKU_PACKAGES = listOf(
            "moe.shizuku.privileged.api",
            "af.shizuku.plus.api",
            "io.github.vvb2060.shizuku",
            "moe.shizuku.plus"
        )
    }

    private inner class AttemptConnection(
        val attemptGen: Long,
        val deferred: CompletableDeferred<IShellService?>
    ) : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = runtime.toShellService(service)
            val reject = synchronized(policyLock) {
                val allowed = policyEnabled &&
                    generation.get() == attemptGen &&
                    activeConnection === this &&
                    isUsablePermission()
                if (!allowed) {
                    if (activeConnection === this) {
                        activeConnection = null
                        shellService = null
                    }
                    if (pendingConnect === deferred) {
                        pendingConnect = null
                    }
                    true
                } else {
                    shellService = stub
                    if (stub != null) {
                        bindsCounter.incrementAndGet()
                        _status.value = ShizukuStatus.CONNECTED
                    } else {
                        activeConnection = null
                        _status.value = ShizukuStatus.ERROR
                    }
                    if (pendingConnect === deferred) {
                        pendingConnect = null
                    }
                    false
                }
            }

            if (reject) {
                unbindConnectionAsync(this, countUnbind = false)
                deferred.complete(null)
                if (!policyEnabled) {
                    _status.value = ShizukuStatus.DISABLED
                }
                return
            }
            deferred.complete(stub)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            var cleared = false
            synchronized(policyLock) {
                if (activeConnection === this) {
                    activeConnection = null
                    shellService = null
                    generation.incrementAndGet()
                    idleUnbindJob?.cancel()
                    idleUnbindJob = null
                    cleared = true
                }
            }
            if (cleared) {
                deferred.complete(null)
                refreshStatus()
            }
        }
    }

    private val _status = MutableStateFlow(ShizukuStatus.DISABLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val commandCounter = AtomicLong(0L)
    val commandsRun: Long get() = commandCounter.get()

    private val bindsCounter = AtomicLong(0L)
    val bindsCount: Long get() = bindsCounter.get()

    private val unbindsCounter = AtomicLong(0L)
    val unbindsCount: Long get() = unbindsCounter.get()

    private val failureCounter = AtomicLong(0L)
    val failuresCount: Long get() = failureCounter.get()

    private val activeExecCount = AtomicInteger(0)

    private val generation = AtomicLong(0L)
    val currentGeneration: Long get() = generation.get()

    private val policyLock = Any()
    private var policyInitialized: Boolean = false

    // Defaults to false until authoritative DataStore preference snapshot arrives
    @Volatile
    private var policyEnabled: Boolean = false
    val isPolicyEnabled: Boolean get() = policyEnabled

    @Volatile
    private var isForegroundActive: Boolean = false
    internal val foregroundActive: Boolean get() = isForegroundActive

    @Volatile
    private var backoffUntilElapsedMs: Long = 0L
    internal val backoffUntilMs: Long get() = backoffUntilElapsedMs

    private val binderExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "ps-shizuku-binder").apply { isDaemon = true }
    }
    private val unbindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ps-shizuku-unbind").apply { isDaemon = true }
    }
    private val bindMutex = Mutex()

    @Volatile
    private var shellService: IShellService? = null
    @Volatile
    private var activeConnection: AttemptConnection? = null
    @Volatile
    private var pendingConnect: CompletableDeferred<IShellService?>? = null
    @Volatile
    private var idleUnbindJob: Job? = null

    init {
        try {
            runtime.addListeners(
                onBinderReceived = { refreshStatus() },
                onBinderDead = {
                    val pending: CompletableDeferred<IShellService?>?
                    synchronized(policyLock) {
                        generation.incrementAndGet()
                        idleUnbindJob?.cancel()
                        idleUnbindJob = null
                        shellService = null
                        activeConnection = null
                        pending = pendingConnect
                        pendingConnect = null
                    }
                    pending?.complete(null)
                    _status.value = if (policyEnabled) ShizukuStatus.NOT_RUNNING else ShizukuStatus.DISABLED
                },
                onPermissionResult = { requestCode, grantResult ->
                    if (requestCode == REQUEST_CODE) {
                        if (!policyEnabled) {
                            _status.value = ShizukuStatus.DISABLED
                        } else if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            clearBackoff()
                            refreshStatus()
                        } else {
                            synchronized(policyLock) {
                                generation.incrementAndGet()
                            }
                            unbind()
                            _status.value = ShizukuStatus.PERMISSION_REQUIRED
                        }
                    }
                }
            )
        } catch (_: Throwable) {
            // Safe fallback in unit tests or environments without Shizuku binder
        }
        refreshStatus()
    }

    fun setForegroundActive(active: Boolean) {
        val prev = isForegroundActive
        isForegroundActive = active
        if (prev && !active && shellService != null && activeExecCount.get() == 0) {
            scheduleIdleUnbind(BACKGROUND_IDLE_UNBIND_DELAY_MS)
        }
    }

    fun setPolicyEnabled(enabled: Boolean): Long {
        val nextGen: Long
        val pendingToCancel: CompletableDeferred<IShellService?>?
        val connToUnbind: AttemptConnection?
        synchronized(policyLock) {
            if (policyInitialized && policyEnabled == enabled) {
                return generation.get()
            }
            policyInitialized = true
            policyEnabled = enabled
            nextGen = generation.incrementAndGet()
            if (!enabled) {
                idleUnbindJob?.cancel()
                idleUnbindJob = null
                pendingToCancel = pendingConnect
                pendingConnect = null
                connToUnbind = activeConnection
                activeConnection = null
                shellService = null
            } else {
                pendingToCancel = null
                connToUnbind = null
                backoffUntilElapsedMs = 0L
            }
        }

        if (!enabled) {
            pendingToCancel?.complete(null)
            if (connToUnbind != null) {
                unbindConnectionAsync(connToUnbind, countUnbind = true)
            }
            _status.value = ShizukuStatus.DISABLED
        } else {
            refreshStatus()
        }
        return nextGen
    }

    fun clearBackoff() {
        backoffUntilElapsedMs = 0L
    }

    fun isUsablePermission(): Boolean {
        if (!policyEnabled) return false
        return try {
            runtime.pingBinder() && runtime.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun canPublishForGeneration(expectedGen: Long): Boolean =
        policyEnabled && generation.get() == expectedGen && isUsablePermission()

    fun refreshStatus(): ShizukuStatus {
        if (!policyEnabled) {
            _status.value = ShizukuStatus.DISABLED
            return ShizukuStatus.DISABLED
        }
        var connToUnbind: AttemptConnection? = null
        val current = try {
            when {
                !runtime.pingBinder() ->
                    if (runtime.isAnyShizukuInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
                runtime.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
                    ShizukuStatus.PERMISSION_REQUIRED
                shellService?.let { runtime.isServiceAlive(it) } == true ->
                    ShizukuStatus.CONNECTED
                else ->
                    ShizukuStatus.CONNECTING
            }
        } catch (_: Throwable) {
            if (runtime.isAnyShizukuInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
        }

        if (current == ShizukuStatus.PERMISSION_REQUIRED ||
            current == ShizukuStatus.NOT_RUNNING ||
            current == ShizukuStatus.NOT_INSTALLED
        ) {
            val pending: CompletableDeferred<IShellService?>?
            synchronized(policyLock) {
                if (activeConnection != null || shellService != null) {
                    generation.incrementAndGet()
                    connToUnbind = activeConnection
                    activeConnection = null
                    shellService = null
                }
                pending = pendingConnect
                pendingConnect = null
                idleUnbindJob?.cancel()
                idleUnbindJob = null
            }
            pending?.complete(null)
            if (connToUnbind != null) {
                unbindConnectionAsync(connToUnbind!!, countUnbind = true)
            }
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
            if (runtime.pingBinder() && !runtime.isPreV11()) {
                runtime.requestPermission(REQUEST_CODE)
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
        if (clockElapsedMs() < backoffUntilElapsedMs) {
            return@withContext false
        }
        bindMutex.withLock {
            if (!policyEnabled) {
                _status.value = ShizukuStatus.DISABLED
                return@withLock false
            }
            if (clockElapsedMs() < backoffUntilElapsedMs) {
                return@withLock false
            }

            // Always verify binder availability & permission BEFORE reusing any cached shellService
            val st = refreshStatus()
            if (st == ShizukuStatus.DISABLED ||
                st == ShizukuStatus.NOT_INSTALLED ||
                st == ShizukuStatus.NOT_RUNNING ||
                st == ShizukuStatus.PERMISSION_REQUIRED
            ) {
                return@withLock false
            }

            idleUnbindJob?.cancel()
            idleUnbindJob = null

            val existing = shellService
            if (st == ShizukuStatus.CONNECTED && existing != null && runtime.isServiceAlive(existing)) {
                _status.value = ShizukuStatus.CONNECTED
                return@withLock true
            }

            val deferred = CompletableDeferred<IShellService?>()
            val bindGen: Long
            val attemptConn: AttemptConnection
            synchronized(policyLock) {
                if (!policyEnabled) {
                    _status.value = ShizukuStatus.DISABLED
                    return@withLock false
                }
                bindGen = generation.get()
                attemptConn = AttemptConnection(bindGen, deferred)
                activeConnection = attemptConn
                pendingConnect = deferred
                _status.value = ShizukuStatus.CONNECTING
            }

            var succeeded = false
            try {
                // Run bindUserService on the dedicated daemon executor so the deadline starts immediately
                // even if bindUserService itself blocks inside IPC.
                val bound = withTimeoutOrNull(bindTimeoutMs) {
                    binderExecutor.execute {
                        try {
                            val stillValid = synchronized(policyLock) {
                                policyEnabled &&
                                    generation.get() == bindGen &&
                                    activeConnection === attemptConn &&
                                    isUsablePermission()
                            }
                            if (!stillValid) {
                                deferred.complete(null)
                                return@execute
                            }
                            runtime.bindUserService(attemptConn)
                        } catch (_: Throwable) {
                            deferred.complete(null)
                        }
                    }
                    deferred.await()
                }

                val validAfterBind = synchronized(policyLock) {
                    bound != null &&
                        policyEnabled &&
                        generation.get() == bindGen &&
                        activeConnection === attemptConn &&
                        isUsablePermission()
                }

                if (!validAfterBind) {
                    failureCounter.incrementAndGet()
                    synchronized(policyLock) {
                        if (pendingConnect === deferred) pendingConnect = null
                        if (activeConnection === attemptConn) {
                            activeConnection = null
                            shellService = null
                        }
                        if (generation.get() == bindGen) {
                            generation.incrementAndGet()
                        }
                        if (policyEnabled) {
                            backoffUntilElapsedMs = clockElapsedMs() + FAILURE_BACKOFF_MS
                        }
                    }
                    unbindConnectionAsync(attemptConn, countUnbind = true)
                    _status.value = when {
                        !policyEnabled -> ShizukuStatus.DISABLED
                        !isUsablePermission() -> refreshStatus()
                        else -> ShizukuStatus.BIND_TIMEOUT
                    }
                    return@withLock false
                }

                succeeded = true
                true
            } finally {
                if (!succeeded) {
                    var shouldCleanup = false
                    synchronized(policyLock) {
                        if (pendingConnect === deferred) pendingConnect = null
                        if (activeConnection === attemptConn) {
                            activeConnection = null
                            shellService = null
                            generation.incrementAndGet()
                            shouldCleanup = true
                        }
                    }
                    deferred.complete(null)
                    if (shouldCleanup) {
                        unbindConnectionAsync(attemptConn, countUnbind = true)
                    } else if (policyEnabled && shellService != null && activeExecCount.get() == 0) {
                        scheduleIdleUnbind()
                    }
                }
            }
        }
    }

    suspend fun exec(
        command: DiagnosticCommand,
        maxBytes: Int = 256 * 1024,
        expectedGeneration: Long = generation.get()
    ): String? = withContext(Dispatchers.IO) {
        if (!canPublishForGeneration(expectedGeneration)) return@withContext null
        if (!ensureConnected()) return@withContext null
        if (!canPublishForGeneration(expectedGeneration)) {
            if (policyEnabled && shellService != null && activeExecCount.get() == 0) {
                scheduleIdleUnbind()
            }
            return@withContext null
        }
        val service = shellService ?: return@withContext null

        idleUnbindJob?.cancel()
        idleUnbindJob = null
        activeExecCount.incrementAndGet()
        try {
            val resultDeferred = CompletableDeferred<String?>()
            val callGen = generation.get()
            commandCounter.incrementAndGet()
            val result = withTimeoutOrNull(execTimeoutMs) {
                binderExecutor.execute {
                    val out = try {
                        if (!canPublishForGeneration(callGen)) {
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

            if (!canPublishForGeneration(expectedGeneration)) {
                return@withContext null
            }

            if (result == null) {
                failureCounter.incrementAndGet()
                backoffUntilElapsedMs = clockElapsedMs() + FAILURE_BACKOFF_MS
                synchronized(policyLock) {
                    if (generation.get() == callGen) {
                        generation.incrementAndGet()
                    }
                }
                unbind()
                return@withContext null
            }

            if (result.startsWith("ERROR:")) {
                failureCounter.incrementAndGet()
                return@withContext null
            }
            result
        } finally {
            if (activeExecCount.decrementAndGet() == 0 && policyEnabled && shellService != null) {
                scheduleIdleUnbind()
            }
        }
    }

    internal val hasPendingIdleUnbind: Boolean
        get() = idleUnbindJob?.isActive == true

    private fun scheduleIdleUnbind(
        delayMs: Long = if (isForegroundActive) FOREGROUND_IDLE_UNBIND_DELAY_MS else BACKGROUND_IDLE_UNBIND_DELAY_MS
    ) {
        idleUnbindJob?.cancel()
        idleUnbindJob = bridgeScope.launch {
            delay(delayMs)
            if (activeExecCount.get() == 0) {
                unbind()
            }
        }
    }

    private fun unbindConnectionAsync(connection: ServiceConnection, countUnbind: Boolean) {
        if (countUnbind) {
            unbindsCounter.incrementAndGet()
        }
        unbindExecutor.execute {
            runCatching { runtime.unbindUserService(connection, true) }
        }
    }

    fun unbind() {
        val connToUnbind: AttemptConnection?
        val pending: CompletableDeferred<IShellService?>?
        synchronized(policyLock) {
            idleUnbindJob?.cancel()
            idleUnbindJob = null
            connToUnbind = activeConnection
            activeConnection = null
            shellService = null
            pending = pendingConnect
            pendingConnect = null
        }
        pending?.complete(null)
        if (connToUnbind != null) {
            unbindConnectionAsync(connToUnbind, countUnbind = true)
        }
        refreshStatus()
    }
}
