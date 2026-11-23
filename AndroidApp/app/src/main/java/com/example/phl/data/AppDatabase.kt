package com.example.phl.data

import com.example.phl.data.unity.ShoulderExtensionFlexionResultDao
import android.content.Context
import androidx.room.Database
import androidx.room.migration.Migration
import androidx.room.Room.databaseBuilder
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.phl.BuildConfig
import com.example.phl.data.ball.BallTestRaw
import com.example.phl.data.ball.BallTestRawDao
import com.example.phl.data.ball.BallTestResult
import com.example.phl.data.ball.BallTestResultDao
import com.example.phl.data.mas.MasTestRaw
import com.example.phl.data.mas.MasTestRawDao
import com.example.phl.data.sensation.TactileSensation
import com.example.phl.data.sensation.TactileSensationDao
import com.example.phl.data.spasticity.Spasticity
import com.example.phl.data.spasticity.SpasticityDao
import com.example.phl.data.tilt.TiltTestResult
import com.example.phl.data.tilt.TiltTestResultDao
import com.example.phl.data.unity.Game5FingerTapResult
import com.example.phl.data.unity.Game5FingerTapResultDao
import com.example.phl.data.unity.RawScoreRecord
import com.example.phl.data.unity.RawScoreRecordDao
import com.example.phl.data.unity.ShoulderExtensionFlexionResult
import com.example.phl.data.video.VideoSessionDao
import com.example.phl.data.video.VideoSessionRecord
import java.util.UUID

@Database(
    entities = [
        TactileSensation::class,
        Spasticity::class,
        BallTestRaw::class,
        BallTestResult::class,
        TiltTestResult::class,
        MasTestRaw::class,
        ShoulderExtensionFlexionResult::class,
        Game5FingerTapResult::class,
        RawScoreRecord::class,
        VideoSessionRecord::class
    ],
    version = 15
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun tactileSensationDao(): TactileSensationDao
    abstract fun spasticityDao(): SpasticityDao
    abstract fun ballTestRawDao(): BallTestRawDao
    abstract fun ballTestResultDao(): BallTestResultDao
    abstract fun tiltTestResultDao(): TiltTestResultDao
    abstract fun masTestRawDao(): MasTestRawDao
    abstract fun shoulderExtensionFlexionResultDao(): ShoulderExtensionFlexionResultDao
    abstract fun game5FingerTapResultDao(): Game5FingerTapResultDao
    abstract fun rawScoreRecordDao(): RawScoreRecordDao
    abstract fun videoSessionDao(): VideoSessionDao

    companion object {
        // SCORE-DB §7: explicit migrations only. The destructive fallback is
        // debug-only so a release build can never silently wipe patient history.
        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `game5_finger_tap_result` ("
                        + "`tapCounts` TEXT NOT NULL, "
                        + "`sessionId` TEXT NOT NULL, "
                        + "`startTime` INTEGER NOT NULL, "
                        + "`endTime` INTEGER NOT NULL, "
                        + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_game5_finger_tap_result_sessionId` "
                        + "ON `game5_finger_tap_result` (`sessionId`)"
                )
            }
        }

        internal val MIGRATION_13_14 = object : Migration(13, 14) {
            // Score sync (SCORE-DB §6.2/§8): session identity + sync bookkeeping.
            // Game1 rows predate sessionIds, so each existing row is backfilled
            // with a fresh UUID (it will sync to the server on the first run).
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `shoulder_extension_flexion_result` " +
                        "ADD COLUMN `sessionId` TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE `shoulder_extension_flexion_result` " +
                        "ADD COLUMN `synced` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `shoulder_extension_flexion_result` " +
                        "ADD COLUMN `syncTimestamp` INTEGER NOT NULL DEFAULT 0"
                )
                val cursor = db.query(
                    "SELECT `id` FROM `shoulder_extension_flexion_result` WHERE `sessionId` = ''"
                )
                try {
                    while (cursor.moveToNext()) {
                        db.execSQL(
                            "UPDATE `shoulder_extension_flexion_result` " +
                                "SET `sessionId` = ? WHERE `id` = ?",
                            arrayOf(UUID.randomUUID().toString(), cursor.getLong(0).toString())
                        )
                    }
                } finally {
                    cursor.close()
                }
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_shoulder_extension_flexion_result_sessionId` " +
                        "ON `shoulder_extension_flexion_result` (`sessionId`)"
                )
                db.execSQL(
                    "ALTER TABLE `game5_finger_tap_result` " +
                        "ADD COLUMN `synced` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `game5_finger_tap_result` " +
                        "ADD COLUMN `syncTimestamp` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        internal val MIGRATION_14_15 = object : Migration(14, 15) {
            // Video sync: recorded eye-tracking/reading sessions waiting for
            // the score server's media store.
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `video_sessions` (" +
                        "`sessionId` TEXT NOT NULL, " +
                        "`testType` TEXT NOT NULL, " +
                        "`videoPath` TEXT NOT NULL, " +
                        "`faceLogPath` TEXT, " +
                        "`fileSizeBytes` INTEGER NOT NULL, " +
                        "`startTime` INTEGER NOT NULL, " +
                        "`endTime` INTEGER NOT NULL, " +
                        "`metadataJson` TEXT NOT NULL, " +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`synced` INTEGER NOT NULL DEFAULT 0, " +
                        "`syncTimestamp` INTEGER NOT NULL DEFAULT 0, " +
                        "`localDeleted` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_video_sessions_sessionId` " +
                        "ON `video_sessions` (`sessionId`)"
                )
            }
        }

        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `raw_score_records` ("
                        + "`sessionId` TEXT NOT NULL, "
                        + "`game` TEXT NOT NULL, "
                        + "`startTime` INTEGER NOT NULL, "
                        + "`endTime` INTEGER NOT NULL, "
                        + "`scoreJson` TEXT NOT NULL, "
                        + "`synced` INTEGER NOT NULL, "
                        + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)"
                )
            }
        }

        private var db: AppDatabase? = null
        fun getInstance(context: Context?): AppDatabase {
            if (db == null) {
                val builder = databaseBuilder(
                    context!!,
                    AppDatabase::class.java,
                    "tactile_sensation_database"
                )
                db = if (BuildConfig.DEBUG) {
                    builder.fallbackToDestructiveMigration()
                } else {
                    builder
                }.addMigrations(MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15).build()
            }
            return db!!
        }
    }
}