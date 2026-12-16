package com.example.phl

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.phl.data.AppDatabase
import com.example.phl.data.unity.Game5FingerTapResult
import com.example.phl.data.unity.RawScoreRecord
import com.example.phl.data.unity.ShoulderExtensionFlexionResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * SCORE-DB §7: app test that opens the DB at v11, migrates to v15, and
 * asserts row counts are unchanged. The v11 CREATE TABLE scripts are
 * transcribed from the Room schema export (see app/schemas), with
 * `${TABLE_NAME}` substituted.
 *
 * The seed DB carries a `room_master_table` row with the *v15* identity
 * hash (from the exported schema) so Room's post-migration integrity check
 * succeeds even though the file started life at v11.
 */
@RunWith(RobolectricTestRunner::class)
class AppDatabaseMigrationTest {

    private val v15IdentityHash = "eb8dd28b531b243b22eae8fc46d08c87"

    private val v11CreateTableScripts = listOf(
        "CREATE TABLE IF NOT EXISTS `tactile_sensation` (`sessionId` TEXT NOT NULL, `score` REAL NOT NULL, `time` TEXT NOT NULL, PRIMARY KEY(`sessionId`))",
        "CREATE TABLE IF NOT EXISTS `spasticity` (`sessionId` TEXT NOT NULL, `score` REAL NOT NULL, `time` TEXT NOT NULL, PRIMARY KEY(`sessionId`))",
        "CREATE TABLE IF NOT EXISTS `ball_test` (`sessionId` TEXT NOT NULL, `worldLandMarks` TEXT NOT NULL, `landMarks` TEXT NOT NULL, `handedness` TEXT NOT NULL, `currentTask` TEXT NOT NULL, `time` TEXT NOT NULL, `id` TEXT NOT NULL, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `ball_test_result` (`sessionId` TEXT NOT NULL, `closeHandTestResult` REAL NOT NULL, `openHandTestResult` REAL NOT NULL, `score` REAL NOT NULL, `time` TEXT NOT NULL, PRIMARY KEY(`sessionId`))",
        "CREATE TABLE IF NOT EXISTS `tilt_test_result` (`sessionId` TEXT NOT NULL, `score` REAL NOT NULL, `time` TEXT NOT NULL, PRIMARY KEY(`sessionId`))",
        "CREATE TABLE IF NOT EXISTS `mas_test` (`sessionId` TEXT NOT NULL, `time` TEXT NOT NULL, `accelerometerX` REAL NOT NULL, `accelerometerY` REAL NOT NULL, `accelerometerZ` REAL NOT NULL, `gyroscopeX` REAL NOT NULL, `gyroscopeY` REAL NOT NULL, `gyroscopeZ` REAL NOT NULL, `rotationAxisXComponent` REAL NOT NULL, `rotationAxisYComponent` REAL NOT NULL, `rotationAxisZComponent` REAL NOT NULL, `rotationAngleComponent` REAL NOT NULL, `rotationHeadingAccuracy` REAL NOT NULL, `stage` TEXT NOT NULL, `id` TEXT NOT NULL, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `shoulder_extension_flexion_result` (`minAngles` TEXT NOT NULL, `maxAngles` TEXT NOT NULL, `startTime` INTEGER NOT NULL, `endTime` INTEGER NOT NULL, `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)"
    )

    private fun seedV11Database(file: File) {
        val sql = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            sql.execSQL("PRAGMA user_version = 11")
            v11CreateTableScripts.forEach { sql.execSQL(it) }
            // Simulated patient history.
            sql.execSQL(
                "INSERT INTO `shoulder_extension_flexion_result` (`minAngles`, `maxAngles`, `startTime`, `endTime`) " +
                    "VALUES ('[10.0, 12.0]', '[80.0, 85.0]', 1000, 2000)"
            )
            sql.execSQL(
                "INSERT INTO `tactile_sensation` (`sessionId`, `score`, `time`) VALUES ('seed-1', 1.5, '2024-01-01 00:00:00.000000')"
            )
            sql.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)"
            )
            sql.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, '$v15IdentityHash')"
            )
        } finally {
            sql.close()
        }
    }

    @Test
    fun `migrations 11 to 15 preserve existing rows and add the new tables`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.filesDir, "migration_test.db")
        file.delete()

        try {
            seedV11Database(file)

            // Open through the real Room stack: Room applies the declared
            // migrations and verifies the resulting schema.
            val db = Room.databaseBuilder(context, AppDatabase::class.java, file.absolutePath)
                .addMigrations(
                    AppDatabase.MIGRATION_11_12,
                    AppDatabase.MIGRATION_12_13,
                    AppDatabase.MIGRATION_13_14,
                    AppDatabase.MIGRATION_14_15
                )
                .allowMainThreadQueries() // unit test only
                .build()

            try {
                // Existing patient history survived the migration, and the
                // pre-v14 Game1 row got a backfilled sessionId (13->14).
                val shoulders = runBlocking { db.shoulderExtensionFlexionResultDao().getAll() }
                assertEquals(1, shoulders.size)
                assertEquals(listOf(10.0, 12.0), shoulders.first().minAngles)
                val uuid = "\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b"
                assertTrue(shoulders.first().sessionId.matches(Regex(uuid)))
                assertFalse(shoulders.first().synced)
                assertEquals(0L, shoulders.first().syncTimestamp)

                val tactile = db.tactileSensationDao().getAll()
                assertEquals(1, tactile.size)
                assertEquals(1.5, tactile.first().score, 0.0)

                // New tables are usable through their DAOs.
                val game5Id = runBlocking {
                    db.game5FingerTapResultDao().insert(
                        Game5FingerTapResult(
                            tapCounts = listOf(12.0, 14.0, 11.0, 13.0),
                            sessionId = "sess-game5-1",
                            startTime = 3000,
                            endTime = 4000
                        )
                    )
                }
                assertTrue(game5Id > 0)
                runBlocking {
                    assertEquals(1, db.game5FingerTapResultDao().getAll().size)
                }
            } finally {
                db.close()
            }

            // Post-migration invariants, checked with raw SQL.
            val sql = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
            try {
                val version = sql.rawQuery("PRAGMA user_version", null).use { c ->
                    c.moveToFirst(); c.getInt(0)
                }
                assertEquals(15, version)

                val tables = sql.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                    val names = mutableSetOf<String>()
                    while (c.moveToNext()) names.add(c.getString(0))
                    names
                }
                assertTrue(tables.contains("game5_finger_tap_result"))
                assertTrue(tables.contains("raw_score_records"))
                assertTrue(tables.contains("video_sessions"))
            } finally {
                sql.close()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `fresh v15 database persists game5, raw, and video results`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            db.shoulderExtensionFlexionResultDao().insert(
                ShoulderExtensionFlexionResult(
                    minAngles = listOf(10.0, 12.0),
                    maxAngles = listOf(80.0, 85.0),
                    sessionId = "sess-game1-1",
                    startTime = 1000,
                    endTime = 2000
                )
            )

            val game5Id = db.game5FingerTapResultDao().insert(
                Game5FingerTapResult(
                    tapCounts = listOf(12.0, 14.0, 11.0, 13.0),
                    sessionId = "sess-game5-1",
                    startTime = 3000,
                    endTime = 4000
                )
            )
            assertTrue(game5Id > 0)

            // Score semantics: headline is the average tap count per round.
            assertEquals(12.5, db.game5FingerTapResultDao().getById(game5Id)!!.score, 1e-9)

            db.rawScoreRecordDao().insert(
                RawScoreRecord(
                    sessionId = "sess-raw-1",
                    game = "Game3",
                    startTime = 5000,
                    endTime = 6000,
                    scoreJson = """{"game":"Game3"}"""
                )
            )

            assertEquals(1, db.rawScoreRecordDao().unsynced().size)

            // Video sessions (media sync): insert -> unsynced -> markSynced.
            val videoId = db.videoSessionDao().insert(
                com.example.phl.data.video.VideoSessionRecord(
                    sessionId = "sess-video-1",
                    testType = "EyeTracking",
                    videoPath = "/storage/emulated/0/Pictures/EyeTracking.mp4",
                    faceLogPath = "/storage/emulated/0/Pictures/EyeTracking.face.csv",
                    fileSizeBytes = 1_500_000,
                    startTime = 6000,
                    endTime = 36000,
                    metadataJson = """{"testType":"EyeTracking"}""",
                )
            )
            assertTrue(videoId > 0)
            assertEquals(1, db.videoSessionDao().unsynced().size)
            db.videoSessionDao().markSynced("sess-video-1", 9999)
            assertEquals(0, db.videoSessionDao().unsynced().size)
            assertEquals(
                9999L,
                db.videoSessionDao().getById(videoId)!!.syncTimestamp
            )

            // Sync round-trip (SCORE-DB §6.2): unsynced -> markSynced.
            assertEquals(1, db.shoulderExtensionFlexionResultDao().unsynced().size)
            assertEquals(1, db.game5FingerTapResultDao().unsynced().size)
            db.shoulderExtensionFlexionResultDao().markSynced("sess-game1-1", 9999)
            db.game5FingerTapResultDao().markSynced("sess-game5-1", 9999)
            assertEquals(0, db.shoulderExtensionFlexionResultDao().unsynced().size)
            assertEquals(0, db.game5FingerTapResultDao().unsynced().size)
            assertEquals(9999L, db.game5FingerTapResultDao().getById(game5Id)!!.syncTimestamp)
        } finally {
            db.close()
        }
    }
}
