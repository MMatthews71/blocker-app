package com.blockingapp.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [BlockedApp::class, DailyFocusState::class],
    version = 6,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun blockedAppDao(): BlockedAppDao
    abstract fun dailyFocusStateDao(): DailyFocusStateDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE blocked_apps ADD COLUMN pendingRemoval INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE blocked_apps ADD COLUMN mode TEXT NOT NULL DEFAULT 'BLOCK'")
                db.execSQL("ALTER TABLE daily_focus_state ADD COLUMN musicMsUsed INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE daily_focus_state ADD COLUMN meditationCompleted INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS meditation_sessions (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "startedAt INTEGER NOT NULL, " +
                        "endedAt INTEGER NOT NULL, " +
                        "targetDurationMs INTEGER NOT NULL, " +
                        "completed INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS meditation_taps (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "sessionId INTEGER NOT NULL, " +
                        "tappedAt INTEGER NOT NULL, " +
                        "offsetMs INTEGER NOT NULL)"
                )
            }
        }

        // Removes the meditation feature: drops its tables and rebuilds
        // daily_focus_state without the meditationCompleted column (SQLite has no
        // DROP COLUMN, so the table is recreated and its rows copied over).
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS meditation_taps")
                db.execSQL("DROP TABLE IF EXISTS meditation_sessions")
                db.execSQL(
                    "CREATE TABLE daily_focus_state_new (" +
                        "id INTEGER NOT NULL, " +
                        "dateString TEXT NOT NULL, " +
                        "breaksUsed INTEGER NOT NULL, " +
                        "breakEndsAt INTEGER NOT NULL, " +
                        "musicMsUsed INTEGER NOT NULL, " +
                        "PRIMARY KEY(id))"
                )
                db.execSQL(
                    "INSERT INTO daily_focus_state_new (id, dateString, breaksUsed, breakEndsAt, musicMsUsed) " +
                        "SELECT id, dateString, breaksUsed, breakEndsAt, musicMsUsed FROM daily_focus_state"
                )
                db.execSQL("DROP TABLE daily_focus_state")
                db.execSQL("ALTER TABLE daily_focus_state_new RENAME TO daily_focus_state")
            }
        }

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "focus_db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .build().also { INSTANCE = it }
            }
    }
}
