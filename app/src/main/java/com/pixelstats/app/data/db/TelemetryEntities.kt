package com.pixelstats.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "telemetry_samples",
    indices = [Index(value = ["timestampMs"])]
)
data class TelemetrySampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val batteryLevelPct: Int,
    val voltageMv: Int,
    val currentUa: Long,
    val powerMw: Double,
    val batteryTempC: Double,
    val isCharging: Boolean,
    val isScreenOn: Boolean,
    val cpuLoadPct: Double,
    val ramUsedMb: Long,
    val ramTotalMb: Long,
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
    val skinTempC: Double,
    val socTempC: Double,
    val thermalStatus: Int
)

@Entity(
    tableName = "power_rail_samples",
    indices = [Index(value = ["timestampMs"]), Index(value = ["subsystemGroup"])]
)
data class PowerRailSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val rawName: String,
    val subsystemGroup: String,
    val powerMw: Double,
    val energyUws: Long,
    val isScreenOn: Boolean
)

@Entity(
    tableName = "self_metric_samples",
    indices = [Index(value = ["timestampMs"])]
)
data class SelfMetricEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val sampleDurationMs: Long,
    val elapsedCpuMs: Long,
    val shizukuCommandsTotal: Long,
    val selfBatteryMah: Double?
)
