package com.pixelstats.app.data.sampling

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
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
 * with no widgets, waits outside collectMutex for planned background diagnostics,
 * isolates per-widget-ID update failures (propagating CancellationException),
 * and unbinds Shizuku when screen-off.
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
            val features = app.preferences.featureControls.first()
            if (!features.isEffectivelyBackgroundActive) {
                app.shizukuBridge.unbind()
                return Result.success()
            }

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
            app.repository.awaitActiveDiagnostics()

            if (features.isEffectivelyWidgetsActive) {
                updateWidgetsPerId(applicationContext)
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

    private suspend fun updateWidgetsPerId(context: Context) {
        val manager = GlanceAppWidgetManager(context)
        val targets: List<Pair<Class<out GlanceAppWidget>, () -> GlanceAppWidget>> = listOf(
            PixelStatsCompactWidget::class.java to { PixelStatsCompactWidget() },
            PixelStatsMediumWidget::class.java to { PixelStatsMediumWidget() },
            PixelStatsLargeWidget::class.java to { PixelStatsLargeWidget() }
        )
        var total = 0
        var failures = 0
        for ((widgetClass, factory) in targets) {
            val ids = try {
                manager.getGlanceIds(widgetClass)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                failures++
                continue
            }
            val widget = factory()
            for (glanceId in ids) {
                total++
                try {
                    widget.update(context, glanceId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    failures++
                }
            }
        }
        if (failures > 0) {
            runCatching { Log.w("SamplingWorker", "Failed updating $failures/$total widgets") }
        }
    }
}

object SamplingScheduler {
    private const val WORK_NAME = "pixel_stats_periodic_sampler"

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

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
