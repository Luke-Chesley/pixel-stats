package com.pixelstats.app.ui

import android.app.Application
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pixelstats.app.PixelStatsApp
import com.pixelstats.app.data.sampling.SamplingScheduler
import com.pixelstats.app.domain.AggregatedStats
import com.pixelstats.app.domain.AggregationEngine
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

    val shizukuEnabled: StateFlow<Boolean> = repo.prefs.shizukuEnabled.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = true
    )

    private val _selectedWindow = MutableStateFlow(TimeWindow.ONE_HOUR)
    val selectedWindow: StateFlow<TimeWindow> = _selectedWindow.asStateFlow()

    private val _aggregated = MutableStateFlow(
        AggregationEngine.compute(TimeWindow.ONE_HOUR, emptyList())
    )
    val aggregated: StateFlow<AggregatedStats> = _aggregated.asStateFlow()

    // In-memory rolling live ring buffer (last 60 ticks while foreground app is open)
    private val _livePowerRing = MutableStateFlow<List<Float>>(emptyList())
    val livePowerRing: StateFlow<List<Float>> = _livePowerRing.asStateFlow()

    private val _liveNetRing = MutableStateFlow<List<Float>>(emptyList())
    val liveNetRing: StateFlow<List<Float>> = _liveNetRing.asStateFlow()

    private val _placedWidgets = MutableStateFlow<List<WidgetConfig>>(emptyList())
    val placedWidgets: StateFlow<List<WidgetConfig>> = _placedWidgets.asStateFlow()

    private var pollingJob: Job? = null

    fun startForegroundPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val snap = repo.collectSample(
                    forceDeepShizuku = (tick == 0),
                    persistToDb = true,
                    isBackground = false
                )
                appendLiveRings(snap)
                if (tick % 3 == 0) {
                    refreshAggregation()
                    refreshPlacedWidgets()
                }
                tick++
                delay(2_500L)
            }
        }
    }

    fun stopForegroundPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun selectWindow(window: TimeWindow) {
        _selectedWindow.value = window
        viewModelScope.launch { refreshAggregation() }
    }

    fun forceRefreshNow() {
        viewModelScope.launch {
            val snap = repo.collectSample(
                forceDeepShizuku = true,
                persistToDb = true,
                isBackground = false
            )
            appendLiveRings(snap)
            refreshAggregation()
            refreshPlacedWidgets()
            updateAllHomeWidgets()
        }
    }

    fun requestShizukuPermission() {
        repo.shizuku.requestPermission()
        viewModelScope.launch {
            delay(1_200L)
            forceRefreshNow()
        }
    }

    fun testShizukuConnection() {
        viewModelScope.launch {
            repo.shizuku.ensureConnected()
            forceRefreshNow()
        }
    }

    fun setPollingProfile(profile: PollingProfile) {
        viewModelScope.launch {
            repo.prefs.setPollingProfile(profile)
            SamplingScheduler.schedule(app, profile)
        }
    }

    fun setShizukuEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.prefs.setShizukuEnabled(enabled)
            if (enabled) forceRefreshNow()
        }
    }

    suspend fun refreshPlacedWidgets() {
        val ids = repo.getAllActiveWidgetIds()
        _placedWidgets.value = ids.map { (id, sizeClass) ->
            repo.prefs.getWidgetConfig(id, sizeClass)
        }
    }

    private suspend fun refreshAggregation() {
        _aggregated.value = repo.getAggregatedStats(_selectedWindow.value)
    }

    private suspend fun updateAllHomeWidgets() {
        try {
            PixelStatsCompactWidget().updateAll(app)
            PixelStatsMediumWidget().updateAll(app)
            PixelStatsLargeWidget().updateAll(app)
        } catch (_: Throwable) {
        }
    }

    private fun appendLiveRings(snap: LiveTelemetrySnapshot) {
        val power = kotlin.math.abs(snap.battery.powerMw).toFloat()
        val netKbps = (snap.network.rxBytesPerSec + snap.network.txBytesPerSec) / 1024f
        _livePowerRing.value = (_livePowerRing.value + power).takeLast(40)
        _liveNetRing.value = (_liveNetRing.value + netKbps).takeLast(40)
    }
}
