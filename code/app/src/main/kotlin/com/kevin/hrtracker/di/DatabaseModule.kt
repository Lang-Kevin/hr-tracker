package com.kevin.hrtracker.di

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.kevin.hrtracker.data.db.HrDatabase
import com.kevin.hrtracker.domain.HrvPosture
import com.kevin.hrtracker.domain.Readiness
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    private val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE Session ADD COLUMN zoneSnapshotJson TEXT")
        }
    }

    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("DELETE FROM SportLabel WHERE isPredefined = 1")
            listOf("Allg. Training", "Beachvolleyball", "Trainingsbike", "Volleyball").forEach { name ->
                database.execSQL("INSERT INTO SportLabel (name, isPredefined) VALUES (?, 1)", arrayOf(name))
            }
        }
    }

    private val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE Session ADD COLUMN deletedAt INTEGER DEFAULT NULL")
        }
    }

    private val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("CREATE TABLE IF NOT EXISTS milestones (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, sessionId INTEGER NOT NULL, atSeconds INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '')")
            database.execSQL("CREATE INDEX IF NOT EXISTS index_milestones_sessionId ON milestones(sessionId)")
        }
    }

    private val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(database: SupportSQLiteDatabase) {
            listOf(
                "activeMs INTEGER", "avgBpm INTEGER", "trimp INTEGER", "hrr60 INTEGER", "rmssd INTEGER",
                "metricsVersion INTEGER NOT NULL DEFAULT 0", "rpe INTEGER"
            ).forEach { database.execSQL("ALTER TABLE Session ADD COLUMN $it") }
        }
    }

    private val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(database: SupportSQLiteDatabase) {
            listOf("rmssdArtefactPct REAL", "rmssdValidBeats INTEGER", "posture TEXT")
                .forEach { database.execSQL("ALTER TABLE Session ADD COLUMN $it") }
            database.execSQL(
                "UPDATE Session SET posture = '${HrvPosture.SITTING.name}' " +
                    "WHERE label = '${Readiness.HRV_LABEL}' AND posture IS NULL"
            )
        }
    }

    private val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE Session ADD COLUMN zoneSeconds TEXT")
        }
    }

    private val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL("ALTER TABLE Session ADD COLUMN deviceName TEXT")
            database.execSQL("ALTER TABLE Session ADD COLUMN deviceAddress TEXT")
            database.execSQL("CREATE TABLE IF NOT EXISTS `ConnectionEvent` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionId` INTEGER NOT NULL, `timestampMs` INTEGER NOT NULL, `type` TEXT NOT NULL, `gattStatus` INTEGER, FOREIGN KEY(`sessionId`) REFERENCES `Session`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_ConnectionEvent_sessionId` ON `ConnectionEvent` (`sessionId`)")
        }
    }

    private val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(database: SupportSQLiteDatabase) {
            // (sessionId, timestampMs) replaces the single-column index: serves WHERE sessionId (incl. FK CASCADE)
            // and ORDER BY timestampMs without a temp sort. The old index must go, Room validates the index set.
            database.execSQL("DROP INDEX IF EXISTS `index_HrSample_sessionId`")
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_HrSample_sessionId_timestampMs` ON `HrSample` (`sessionId`, `timestampMs`)")
        }
    }

    private val predefinedLabels = listOf("Allg. Training", "Beachvolleyball", "Trainingsbike", "Volleyball")

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): HrDatabase =
        Room.databaseBuilder(context, HrDatabase::class.java, "hr_tracker.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    predefinedLabels.forEach { name ->
                        db.execSQL(
                            "INSERT INTO SportLabel (name, isPredefined) VALUES (?, 1)",
                            arrayOf(name)
                        )
                    }
                }
            })
            .build()

    @Provides
    fun provideSessionDao(db: HrDatabase) = db.sessionDao()

    @Provides
    fun provideHrSampleDao(db: HrDatabase) = db.hrSampleDao()

    @Provides
    fun provideSportLabelDao(db: HrDatabase) = db.sportLabelDao()

    @Provides
    fun provideMilestoneDao(db: HrDatabase) = db.milestoneDao()
}
