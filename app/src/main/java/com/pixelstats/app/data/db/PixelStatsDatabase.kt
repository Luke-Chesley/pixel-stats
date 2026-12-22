package com.pixelstats.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        TelemetrySampleEntity::class,
        PowerRailSampleEntity::class,
        SelfMetricEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PixelStatsDatabase : RoomDatabase() {

    abstract fun telemetryDao(): TelemetryDao

    companion object {
        const val DB_NAME = "pixel_stats.db"

        @Volatile
        private var INSTANCE: PixelStatsDatabase? = null

        fun getInstance(context: Context): PixelStatsDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PixelStatsDatabase::class.java,
                    DB_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
