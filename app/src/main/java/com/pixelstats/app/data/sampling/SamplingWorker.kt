package com.pixelstats.app.data.sampling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
import java.util.concurrent.TimeUnit

/**
 * Battery-friendly background telemetry collector using WorkManager.
 * Honors Doze, never holds long wakelocks, and refreshes all active home-screen widgets.
 */
class SamplingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PixelStatsApp ?: return Result.success()
        return try {
            app.repository.collectSample(
                forceDeepShizuku = false,
                persistToDb = true,
                isBackground = true
            )
            PixelStatsCompactWidget().updateAll(applicationContext)
            PixelStatsMediumWidget().updateAll(applicationContext)
            PixelStatsLargeWidget().updateAll(applicationContext)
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

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            SamplingScheduler.schedule(context)
        }
    }
}
