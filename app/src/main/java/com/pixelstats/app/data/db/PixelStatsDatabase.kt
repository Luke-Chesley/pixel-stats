package com.pixelstats.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TelemetrySampleEntity::class,
        SelfMetricEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class PixelStatsDatabase : RoomDatabase() {

    abstract fun telemetryDao(): TelemetryDao

    companion object {
        const val DB_NAME = "pixel_stats.db"
        internal const val MIGRATE_1_2_SQL = "DROP TABLE IF EXISTS power_rail_samples"

        internal fun migrate1To2(execSql: (String) -> Unit) {
            execSql(MIGRATE_1_2_SQL)
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                migrate1To2(db::execSQL)
            }
        }

        @Volatile
        private var INSTANCE: PixelStatsDatabase? = null

        fun getInstance(context: Context): PixelStatsDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PixelStatsDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
