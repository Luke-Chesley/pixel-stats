package com.pixelstats.app.ui

import android.app.Application
import android.os.SystemClock
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pixelstats.app.PixelStatsApp
import com.pixelstats.app.data.sampling.SamplingScheduler
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.AggregationEngine
import com.pixelstats.app.domain.FeatureControlState
import com.pixelstats.app.domain.LiveTelemetrySnapshot
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.widget.PixelStatsCompactWidget
import com.pixelstats.app.widget.PixelStatsLargeWidget
import com.pixelstats.app.widget.PixelStatsMediumWidget
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as PixelStatsApp
    private val repo = app.repository

    val liveSnapshot: StateFlow<LiveTelemetrySnapshot> = repo.liveSnapshot

    val pollingProfile: StateFlow<PollingProfile> = repo.prefs.pollingProfile.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = PollingProfile.BALANCED
    )

    val featureControls: StateFlow<FeatureControlState> = repo.prefs.featureControls.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = FeatureControlState(shizukuEnabled = false)
    )

    val shizukuEnabled: StateFlow<Boolean> = featureControls
        .map { it.shizukuEnabled }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = false
        )

    private val _selectedWindow = MutableStateFlow(TimeWindow.ONE_HOUR)
    val selectedWindow: StateFlow<TimeWindow> = _selectedWindow.asStateFlow()

    private val _aggregated = MutableStateFlow(
        AggregationEngine.compute(TimeWindow.ONE_HOUR, emptyList())
    )
    val aggregated: StateFlow<AggregatedStats> = _aggregated.asStateFlow()

    // In-memory rolling live ring buffer (last 40 ticks while foreground app is open)
    private val _livePowerRing = MutableStateFlow<List<Float>>(emptyList())
    val livePowerRing: StateFlow<List<Float>> = _livePowerRing.asStateFlow()

    private val _liveNetRing = MutableStateFlow<List<Float>>(emptyList())
    val liveNetRing: StateFlow<List<Float>> = _liveNetRing.asStateFlow()

    private val _placedWidgets = MutableStateFlow<List<WidgetConfig>>(emptyList())
    val placedWidgets: StateFlow<List<WidgetConfig>> = _placedWidgets.asStateFlow()

    private var pollingJob: Job? = null
    private var aggregationJob: Job? = null
    private var manualRefreshJob: Job? = null
    private var currentTab: Int = 0
    private var isActivityStarted: Boolean = false
    private var lastPollElapsedMs: Long = 0L

    init {
        viewModelScope.launch {
            featureControls.collect { controls ->
                if (!controls.masterEnabled) {
                    pollingJob?.cancel()
                    pollingJob = null
                    repo.shizuku.setForegroundActive(false)
                } else if (isActivityStarted && pollingJob?.isActive != true) {
                    launchPollingLoop()
                }
            }
        }
    }

    fun syncInitialTab(tab: Int) {
        val next = tab.coerceIn(0, 3)
        currentTab = next
        repo.setActiveTab(next)
    }

    fun setActiveTab(tab: Int) {
        val next = tab.coerceIn(0, 3)
        if (currentTab == next) return
        currentTab = next
        repo.setActiveTab(next)
        if (!featureControls.value.masterEnabled) return
        if (pollingJob?.isActive == true) {
            viewModelScope.launch {
                val snap = repo.collectSample(
                    forceDeepShizuku = false,
                    persistToDb = false,
                    isBackground = false
                )
                appendLiveRings(snap)
                if (next == 0 || next == 3) {
                    refreshAggregation(_selectedWindow.value)
                }
                if (next == 3) {
                    refreshPlacedWidgets()
                }
            }
        } else if (next == 3) {
            viewModelScope.launch { refreshPlacedWidgets() }
        }
    }

    fun startForegroundPolling() {
        isActivityStarted = true
        if (!featureControls.value.masterEnabled) {
            repo.shizuku.setForegroundActive(false)
            pollingJob?.cancel()
            pollingJob = null
            return
        }
        launchPollingLoop()
    }

    private fun launchPollingLoop() {
        repo.shizuku.setForegroundActive(true)
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                if (!featureControls.value.masterEnabled) {
                    repo.shizuku.setForegroundActive(false)
                    break
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                val shouldForceDeep = tick == 0 &&
                    (lastPollElapsedMs == 0L || (nowElapsed - lastPollElapsedMs) >= 15_000L)
                val snap = repo.collectSample(
                    forceDeepShizuku = shouldForceDeep,
                    persistToDb = true,
                    isBackground = false
                )
                lastPollElapsedMs = SystemClock.elapsedRealtime()
                appendLiveRings(snap)
                if (tick % 3 == 0) {
                    if (currentTab == 0 || currentTab == 3) {
                        refreshAggregation(_selectedWindow.value)
                    }
                    if (currentTab == 3) {
                        refreshPlacedWidgets()
                    }
                }
                tick++
                delay(pollingProfile.value.foregroundPollMs.coerceAtLeast(1_500L))
            }
        }
    }

    fun stopForegroundPolling() {
        isActivityStarted = false
        repo.shizuku.setForegroundActive(false)
        pollingJob?.cancel()
        pollingJob = null
    }

    fun selectWindow(window: TimeWindow) {
        _selectedWindow.value = window
        aggregationJob?.cancel()
        aggregationJob = viewModelScope.launch {
            refreshAggregation(window)
        }
    }

    fun forceRefreshNow() {
        if (!featureControls.value.masterEnabled) return
        if (manualRefreshJob?.isActive == true) return
        manualRefreshJob = viewModelScope.launch {
            repo.shizuku.clearBackoff()
            val snap = repo.collectSample(
                forceDeepShizuku = true,
                persistToDb = true,
                isBackground = false
            )
            lastPollElapsedMs = SystemClock.elapsedRealtime()
            appendLiveRings(snap)
            refreshAggregation(_selectedWindow.value)
            refreshPlacedWidgets()
            if (featureControls.value.isEffectivelyWidgetsActive) {
                updateAllHomeWidgets()
            }
        }
    }

    fun requestShizukuPermission() {
        val controls = featureControls.value
        if (!controls.isEffectivelyShizukuActive) return
        repo.shizuku.clearBackoff()
        repo.shizuku.requestPermission()
    }

    fun testShizukuConnection() {
        val controls = featureControls.value
        if (!controls.isEffectivelyShizukuActive) return
        viewModelScope.launch {
            repo.shizuku.clearBackoff()
            repo.shizuku.ensureConnected()
            forceRefreshNow()
        }
    }

    fun setPollingProfile(profile: PollingProfile) {
        viewModelScope.launch {
            repo.prefs.setPollingProfile(profile)
            if (featureControls.value.isEffectivelyBackgroundActive && profile.backgroundIntervalMinutes > 0L) {
                SamplingScheduler.schedule(app, profile)
            } else {
                SamplingScheduler.cancel(app)
            }
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setMasterEnabledPreference(enabled)
            if (!enabled) {
                pollingJob?.cancel()
                pollingJob = null
                repo.shizuku.setForegroundActive(false)
                SamplingScheduler.cancel(app)
                updateAllHomeWidgets()
            } else {
                if (featureControls.value.backgroundSyncEnabled && pollingProfile.value.backgroundIntervalMinutes > 0L) {
                    SamplingScheduler.schedule(app, pollingProfile.value)
                }
                if (isActivityStarted) {
                    launchPollingLoop()
                }
                forceRefreshNow()
            }
        }
    }

    fun setBackgroundSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setBackgroundSyncEnabledPreference(enabled)
            if (enabled && featureControls.value.masterEnabled && pollingProfile.value.backgroundIntervalMinutes > 0L) {
                SamplingScheduler.schedule(app, pollingProfile.value)
            } else {
                SamplingScheduler.cancel(app)
            }
        }
    }

    fun setHistoryLoggingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setHistoryLoggingEnabledPreference(enabled)
        }
    }

    fun setOdpmRailsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setOdpmRailsEnabledPreference(enabled)
            if (enabled && featureControls.value.masterEnabled) {
                repo.collectSample(forceDeepShizuku = false, persistToDb = false, isBackground = false)
            }
            if (featureControls.value.isEffectivelyWidgetsActive) {
                updateAllHomeWidgets()
            }
        }
    }

    fun setShizukuEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setShizukuEnabledPreference(enabled)
            if (enabled && featureControls.value.masterEnabled) {
                forceRefreshNow()
            } else if (featureControls.value.masterEnabled) {
                repo.collectSample(forceDeepShizuku = false, persistToDb = false, isBackground = false)
                if (featureControls.value.isEffectivelyWidgetsActive) {
                    updateAllHomeWidgets()
                }
            }
        }
    }

    fun setWidgetUpdatesEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setWidgetUpdatesEnabledPreference(enabled)
            updateAllHomeWidgets()
        }
    }

    fun setAllOptionalFeatures(enabled: Boolean) {
        viewModelScope.launch {
            repo.setAllOptionalFeaturesPreference(enabled)
            if (enabled) {
                if (pollingProfile.value.backgroundIntervalMinutes > 0L) {
                    SamplingScheduler.schedule(app, pollingProfile.value)
                }
                if (isActivityStarted) {
                    launchPollingLoop()
                }
                forceRefreshNow()
            } else {
                SamplingScheduler.cancel(app)
                updateAllHomeWidgets()
            }
        }
    }

    suspend fun refreshPlacedWidgets() {
        val ids = repo.getAllActiveWidgetIds()
        _placedWidgets.value = ids.map { (id, sizeClass) ->
            repo.prefs.getWidgetConfig(id, sizeClass)
        }
    }

    private suspend fun refreshAggregation(requestedWindow: TimeWindow) {
        val stats = repo.getAggregatedStats(requestedWindow)
        if (_selectedWindow.value == requestedWindow) {
            _aggregated.value = stats
        }
    }

    private suspend fun updateAllHomeWidgets() {
        runCatching { PixelStatsCompactWidget().updateAll(app) }
        runCatching { PixelStatsMediumWidget().updateAll(app) }
        runCatching { PixelStatsLargeWidget().updateAll(app) }
    }

    private fun appendLiveRings(snap: LiveTelemetrySnapshot) {
        val power = kotlin.math.abs(snap.battery.powerMw).toFloat()
        val netKbps = (snap.network.rxBytesPerSec + snap.network.txBytesPerSec) / 1024f
        _livePowerRing.value = (_livePowerRing.value + power).takeLast(40)
        _liveNetRing.value = (_liveNetRing.value + netKbps).takeLast(40)
    }
}
