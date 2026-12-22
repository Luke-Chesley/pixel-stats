package com.pixelstats.app

import android.app.Application
import com.pixelstats.app.data.TelemetryRepository
import com.pixelstats.app.data.db.PixelStatsDatabase
import com.pixelstats.app.data.prefs.PreferencesRepository
import com.pixelstats.app.data.sampling.SamplingScheduler
import com.pixelstats.app.data.shizuku.ShizukuBridge

class PixelStatsApp : Application() {

    lateinit var database: PixelStatsDatabase
        private set
    lateinit var preferences: PreferencesRepository
        private set
    lateinit var shizukuBridge: ShizukuBridge
        private set
    lateinit var repository: TelemetryRepository
        private set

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
        SamplingScheduler.schedule(this)
    }
}
