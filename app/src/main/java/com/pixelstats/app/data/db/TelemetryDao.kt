package com.pixelstats.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TelemetryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSample(sample: TelemetrySampleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRailSamples(samples: List<PowerRailSampleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSelfMetric(metric: SelfMetricEntity)

    @Query("SELECT * FROM telemetry_samples WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    suspend fun getSamplesSince(sinceMs: Long): List<TelemetrySampleEntity>

    @Query("SELECT * FROM telemetry_samples WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    fun observeSamplesSince(sinceMs: Long): Flow<List<TelemetrySampleEntity>>

    @Query("SELECT * FROM telemetry_samples ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getLatestSamples(limit: Int): List<TelemetrySampleEntity>

    @Query("SELECT MAX(timestampMs) FROM telemetry_samples WHERE isCharging = 1")
    suspend fun getLastChargingTimestamp(): Long?

    @Query("SELECT * FROM power_rail_samples WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    suspend fun getRailSamplesSince(sinceMs: Long): List<PowerRailSampleEntity>

    @Query("SELECT * FROM self_metric_samples WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    suspend fun getSelfMetricsSince(sinceMs: Long): List<SelfMetricEntity>

    @Query("SELECT COUNT(*) FROM telemetry_samples")
    suspend fun getTotalSampleCount(): Long

    @Query("SELECT AVG(sampleDurationMs) FROM self_metric_samples")
    suspend fun getAvgSampleDurationMs(): Double?

    @Query("DELETE FROM telemetry_samples WHERE timestampMs < :cutoffMs")
    suspend fun pruneSamplesBefore(cutoffMs: Long)

    @Query("DELETE FROM power_rail_samples WHERE timestampMs < :cutoffMs")
    suspend fun pruneRailSamplesBefore(cutoffMs: Long)

    @Query("DELETE FROM self_metric_samples WHERE timestampMs < :cutoffMs")
    suspend fun pruneSelfMetricsBefore(cutoffMs: Long)
}
