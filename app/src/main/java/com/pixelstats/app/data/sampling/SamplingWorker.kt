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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Battery-friendly background telemetry collector using WorkManager.
 * Honors Doze, cancels periodic work for FOREGROUND_ONLY, skips idle Ultra-Eco runs
 * with no widgets, isolates per-widget update failures, and unbinds Shizuku when screen-off.
 */
class SamplingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PixelStatsApp ?: return Result.success()
        val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val isInteractive = powerManager.isInteractive
        var samplePersisted = false
        return try {
            val activeWidgets = app.repository.getAllActiveWidgetIds(forceRefresh = true)
            val profile = app.preferences.pollingProfile.first()

            if (profile.backgroundIntervalMinutes <= 0L) {
                return Result.success()
            }
            if (profile == PollingProfile.ULTRA_ECO && !isInteractive && activeWidgets.isEmpty()) {
                return Result.success()
            }

            app.repository.collectSample(
                forceDeepShizuku = false,
                persistToDb = true,
                isBackground = true
            )
            samplePersisted = true

            val activeClasses = activeWidgets.map { it.second }.toSet()
            if ("compact" in activeClasses) {
                runCatching { PixelStatsCompactWidget().updateAll(applicationContext) }
            }
            if ("medium" in activeClasses) {
                runCatching { PixelStatsMediumWidget().updateAll(applicationContext) }
            }
            if ("large" in activeClasses) {
                runCatching { PixelStatsLargeWidget().updateAll(applicationContext) }
            }
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            if (samplePersisted || runAttemptCount >= 2) Result.success() else Result.retry()
        } finally {
            if (!isInteractive) {
                app.shizukuBridge.unbind()
            }
        }
    }
}

object SamplingScheduler {
    private const val WORK_NAME = "pixel_stats_periodic_sampler"

    fun schedule(context: Context, profile: PollingProfile = PollingProfile.BALANCED) {
        val wm = WorkManager.getInstance(context)
        if (profile.backgroundIntervalMinutes <= 0L) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val intervalMin = profile.backgroundIntervalMinutes.coerceAtLeast(15L)
        val request = PeriodicWorkRequestBuilder<SamplingWorker>(intervalMin, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }
}
