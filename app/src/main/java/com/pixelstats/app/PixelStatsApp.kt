package com.pixelstats.app

import android.app.Application
import com.pixelstats.app.data.TelemetryRepository
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.sampling.SamplingScheduler
import com.pixelstats.app.data.shizuku.ShizukuBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch

class PixelStatsApp : Application() {

    lateinit var database: PixelStatsDatabase
        private set
    lateinit var preferences: PreferencesRepository
        private set
    lateinit var shizukuBridge: ShizukuBridge
        private set
    lateinit var repository: TelemetryRepository
        private set

    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        database = PixelStatsDatabase.getInstance(this)
        preferences = PreferencesRepository(this)
        shizukuBridge = ShizukuBridge(this)
        repository = TelemetryRepository(
            context = this,
            db = database,
            prefs = preferences,
            shizuku = shizukuBridge
        )
        appScope.launch {
            combine(preferences.pollingProfile, preferences.featureControls) { profile, features ->
                profile to features
            }
                .retryWhen { cause, attempt ->
                    if (cause is CancellationException) throw cause
                    delay(minOf(30_000L, 500L * (1L shl minOf(attempt.toInt(), 6))))
                    true
                }
                .collect { (savedProfile, features) ->
                    if (!features.isEffectivelyBackgroundActive || savedProfile.backgroundIntervalMinutes <= 0L) {
                        SamplingScheduler.cancel(this@PixelStatsApp)
                    } else {
                        SamplingScheduler.schedule(this@PixelStatsApp, savedProfile)
                    }
                }
        }
    }
}
