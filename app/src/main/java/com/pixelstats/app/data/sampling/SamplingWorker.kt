package com.pixelstats.app.data.sampling

import android.content.Context
import android.os.PowerManager
import androidx.glance.appwidget.updateAll
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pixelstats.app.PixelStatsApp
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.widget.PixelStatsCompactWidget
import com.pixelstats.app.widget.PixelStatsLargeWidget
import com.pixelstats.app.widget.PixelStatsMediumWidget
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Battery-friendly background telemetry collector using WorkManager.
 * Honors Doze, skips idle Ultra-Eco runs with no widgets, updates only placed widget
 * size classes, and unbinds Shizuku immediately when the screen is off.
 */
class SamplingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PixelStatsApp ?: return Result.success()
        return try {
            val activeWidgets = app.repository.getAllActiveWidgetIds(forceRefresh = true)
            val profile = app.preferences.pollingProfile.first()
            val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            val isInteractive = powerManager.isInteractive

            if (profile == PollingProfile.ULTRA_ECO && !isInteractive && activeWidgets.isEmpty()) {
                return Result.success()
            }

            app.repository.collectSample(
                forceDeepShizuku = false,
                persistToDb = true,
                isBackground = true
            )

            val activeClasses = activeWidgets.map { it.second }.toSet()
            if ("compact" in activeClasses) PixelStatsCompactWidget().updateAll(applicationContext)
            if ("medium" in activeClasses) PixelStatsMediumWidget().updateAll(applicationContext)
            if ("large" in activeClasses) PixelStatsLargeWidget().updateAll(applicationContext)

            if (!isInteractive) {
                app.shizukuBridge.unbind()
            }
            Result.success()
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

object SamplingScheduler {
    private const val WORK_NAME = "pixel_stats_periodic_sampler"

    fun schedule(context: Context, profile: PollingProfile = PollingProfile.BALANCED) {
        val intervalMin = profile.backgroundIntervalMinutes.coerceAtLeast(15L)
        val request = PeriodicWorkRequestBuilder<SamplingWorker>(intervalMin, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }
}
