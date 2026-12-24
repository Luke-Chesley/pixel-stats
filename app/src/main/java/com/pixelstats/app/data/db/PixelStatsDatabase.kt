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
    version = 3,
    exportSchema = true
)
abstract class PixelStatsDatabase : RoomDatabase() {

    abstract fun telemetryDao(): TelemetryDao

    companion object {
        const val DB_NAME = "pixel_stats.db"
        internal const val MIGRATE_1_2_SQL = "DROP TABLE IF EXISTS power_rail_samples"
        internal val MIGRATE_2_3_SQL = listOf(
            "ALTER TABLE telemetry_samples ADD COLUMN currentValid INTEGER NOT NULL DEFAULT 1",
            "ALTER TABLE telemetry_samples ADD COLUMN cpuValid INTEGER NOT NULL DEFAULT 0",
            "UPDATE telemetry_samples SET cpuValid = CASE WHEN cpuLoadPct > 0.0 THEN 1 ELSE 0 END"
        )

        internal fun migrate1To2(execSql: (String) -> Unit) {
            execSql(MIGRATE_1_2_SQL)
        }

        internal fun migrate2To3(execSql: (String) -> Unit) {
            MIGRATE_2_3_SQL.forEach(execSql)
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                migrate1To2(db::execSQL)
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                migrate2To3(db::execSQL)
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
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
