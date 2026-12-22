package com.pixelstats.app.data.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages Shizuku permission, lifecycle, and timeout-guarded UserService binding.
 * Executes only fixed DiagnosticCommand IDs and auto-unbinds after 20s of inactivity
 * so the uid-2000 shell process does not remain resident unnecessarily.
 */
class ShizukuBridge(private val context: Context) {

    companion object {
        const val REQUEST_CODE = 1107
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val EXEC_TIMEOUT_MS = 5_000L
        private const val IDLE_UNBIND_DELAY_MS = 20_000L
        private val KNOWN_SHIZUKU_PACKAGES = listOf(
            "moe.shizuku.privileged.api",
            "af.shizuku.plus.api",
            "io.github.vvb2060.shizuku",
            "moe.shizuku.plus"
        )
    }

    private val _status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val commandCounter = AtomicLong(0L)
    val commandsRun: Long get() = commandCounter.get()

    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindMutex = Mutex()

    @Volatile
    private var shellService: IShellService? = null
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
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = if (service != null && service.pingBinder()) {
                IShellService.Stub.asInterface(service)
            } else {
                null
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
        _status.value = ShizukuStatus.NOT_RUNNING
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    refreshStatus()
                } else {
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

    fun refreshStatus(): ShizukuStatus {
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
        try {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQUEST_CODE)
            }
        } catch (_: Throwable) {
            _status.value = ShizukuStatus.ERROR
        }
    }

    suspend fun ensureConnected(): Boolean = withContext(Dispatchers.IO) {
        bindMutex.withLock {
            idleUnbindJob?.cancel()
            val existing = shellService
            if (existing != null && existing.asBinder().isBinderAlive) {
                _status.value = ShizukuStatus.CONNECTED
                return@withLock true
            }

            val st = refreshStatus()
            if (st == ShizukuStatus.NOT_INSTALLED ||
                st == ShizukuStatus.NOT_RUNNING ||
                st == ShizukuStatus.PERMISSION_REQUIRED
            ) {
                return@withLock false
            }

            val deferred = CompletableDeferred<IShellService?>()
            pendingConnect = deferred
            _status.value = ShizukuStatus.CONNECTING

            try {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
            } catch (_: Throwable) {
                pendingConnect = null
                _status.value = ShizukuStatus.ERROR
                return@withLock false
            }

            val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
            if (bound == null) {
                pendingConnect = null
                // Official Shizuku 13.6.0 hangs on bindUserService on Android 17 (API 37+)
                _status.value = if (Build.VERSION.SDK_INT >= 36) {
                    ShizukuStatus.ANDROID17_BIND_TIMEOUT
                } else {
                    ShizukuStatus.ERROR
                }
                return@withLock false
            }
            true
        }
    }

    suspend fun exec(command: DiagnosticCommand, maxBytes: Int = 256 * 1024): String? =
        withContext(Dispatchers.IO) {
            if (!ensureConnected()) return@withContext null
            val service = shellService ?: return@withContext null
            try {
                commandCounter.incrementAndGet()
                val result = withTimeoutOrNull(EXEC_TIMEOUT_MS) {
                    service.runDiagnostic(command.id, maxBytes)
                }
                scheduleIdleUnbind()
                if (result == null || result.startsWith("ERROR:")) null else result
            } catch (_: Throwable) {
                shellService = null
                refreshStatus()
                null
            }
        }

    private fun scheduleIdleUnbind() {
        idleUnbindJob?.cancel()
        idleUnbindJob = bridgeScope.launch {
            delay(IDLE_UNBIND_DELAY_MS)
            unbind()
        }
    }

    fun unbind() {
        idleUnbindJob?.cancel()
        idleUnbindJob = null
        try {
            if (shellService != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        } catch (_: Throwable) {
        }
        shellService = null
        refreshStatus()
    }

    private fun isAnyShizukuInstalled(): Boolean {
        val pm = context.packageManager
        return KNOWN_SHIZUKU_PACKAGES.any { pkg ->
            try {
                pm.getPackageInfo(pkg, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }
}
