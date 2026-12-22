package com.pixelstats.app

import android.app.Application
import com.pixelstats.app.data.TelemetryRepository
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.sampling.SamplingScheduler
import com.pixelstats.app.data.shizuku.ShizukuBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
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

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
            val savedProfile = runCatching { preferences.pollingProfile.first() }.getOrNull()
                ?: com.pixelstats.app.domain.PollingProfile.BALANCED
            SamplingScheduler.schedule(this@PixelStatsApp, savedProfile)
        }
    }
}
