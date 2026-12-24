package com.pixelstats.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

data class WindowHistorySnapshot(
    val samples: List<TelemetrySampleEntity>,
    val selfMetrics: List<SelfMetricEntity>,
    val isFallbackSinceCharge: Boolean
)

@Dao
interface TelemetryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSample(sample: TelemetrySampleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSelfMetric(metric: SelfMetricEntity)

    @Transaction
    suspend fun recordSampleBundle(
        sample: TelemetrySampleEntity,
        selfMetric: SelfMetricEntity,
        pruneCutoffMs: Long?
    ) {
        insertSample(sample)
        insertSelfMetric(selfMetric)
        if (pruneCutoffMs != null) {
            pruneSamplesBefore(pruneCutoffMs)
            pruneSelfMetricsBefore(pruneCutoffMs)
        }
    }

    @Transaction
    suspend fun getWindowHistorySnapshot(
        isSinceCharge: Boolean,
        fixedDurationMs: Long,
        nowWallMs: Long,
        fallbackDurationMs: Long = 24 * 60 * 60_000L
    ): WindowHistorySnapshot {
        var isFallback = false
        val sinceMs = if (isSinceCharge) {
            val lastChargeTs = getLastChargingTimestamp()
            if (lastChargeTs != null) {
                lastChargeTs
            } else {
                isFallback = true
                nowWallMs - fallbackDurationMs
            }
        } else {
            nowWallMs - fixedDurationMs
        }
        return WindowHistorySnapshot(
            samples = getSamplesSince(sinceMs),
            selfMetrics = getSelfMetricsSince(sinceMs),
            isFallbackSinceCharge = isFallback
        )
    }

    @Query("SELECT * FROM telemetry_samples WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    suspend fun getSamplesSince(sinceMs: Long): List<TelemetrySampleEntity>

    @Query("SELECT MAX(timestampMs) FROM telemetry_samples WHERE isCharging = 1")
    suspend fun getLastChargingTimestamp(): Long?

    @Query("SELECT * FROM self_metric_samples WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    suspend fun getSelfMetricsSince(sinceMs: Long): List<SelfMetricEntity>

    @Query("SELECT COUNT(*) FROM telemetry_samples")
    suspend fun getTotalSampleCount(): Long

    @Query("SELECT AVG(sampleDurationMs) FROM self_metric_samples")
    suspend fun getAvgSampleDurationMs(): Double?

    @Query("DELETE FROM telemetry_samples WHERE timestampMs < :cutoffMs")
    suspend fun pruneSamplesBefore(cutoffMs: Long)

    @Query("DELETE FROM self_metric_samples WHERE timestampMs < :cutoffMs")
    suspend fun pruneSelfMetricsBefore(cutoffMs: Long)
}
