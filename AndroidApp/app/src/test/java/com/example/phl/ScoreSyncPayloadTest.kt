package com.example.phl

import com.example.phl.data.unity.Game5FingerTapResult
import com.example.phl.data.unity.ShoulderExtensionFlexionResult
import com.example.phl.sync.ScoreBatchBuilder
import com.example.phl.sync.SyncConfig
import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * SCORE-DB §6.3: the POST /v1/scores body is a cross-language contract with
 * the Python score server. These tests pin the wire shape (camelCase fields
 * mirroring the local tables, batch envelope fields) so a rename or drift on
 * either side fails here before it reaches the server.
 */
@RunWith(RobolectricTestRunner::class)
class ScoreSyncPayloadTest {

    private val gson = Gson()

    private fun shoulder() = ShoulderExtensionFlexionResult(
        minAngles = listOf(10.0, 12.0),
        maxAngles = listOf(80.0, 85.0),
        sessionId = "11111111-2222-3333-4444-555555555555",
        startTime = 1000,
        endTime = 2000
    )

    private fun tap() = Game5FingerTapResult(
        tapCounts = listOf(12.0, 14.0),
        sessionId = "66666666-7777-8888-9999-aaaaaaaaaaaa",
        startTime = 3000,
        endTime = 4000
    )

    @Test
    fun `empty inputs produce no batch`() {
        assertNull(ScoreBatchBuilder.build(emptyList(), emptyList(), "Pixel 8", "0.1.0"))
    }

    @Test
    fun `batch json matches the server contract`() {
        val batch = ScoreBatchBuilder.build(listOf(shoulder()), listOf(tap()), "Pixel 8", "0.1.0")!!
        val root = gson.fromJson(ScoreBatchBuilder.toJson(batch), JsonObject::class.java)

        assertEquals(1, root.get("apiVersion").asInt)
        assertEquals(SyncConfig.PATIENT_ID, root.get("patientId").asString)
        assertEquals("Pixel 8", root.get("deviceModel").asString)
        assertEquals("0.1.0", root.get("appVersion").asString)

        val records = root.getAsJsonArray("records")
        assertEquals(2, records.size())

        // Game1 record: envelope + full row payload with table field names.
        val g1 = records[0].asJsonObject
        assertEquals("Game1", g1.get("game").asString)
        assertEquals("11111111-2222-3333-4444-555555555555", g1.get("sessionId").asString)
        val g1p = g1.getAsJsonObject("payload")
        assertTrue(g1p.has("minAngles"))
        assertTrue(g1p.has("maxAngles"))
        assertTrue(g1p.has("startTime"))
        assertTrue(g1p.has("endTime"))
        assertEquals(1000, g1p.get("startTime").asLong)
        assertEquals(2000, g1p.get("endTime").asLong)

        // Game5 record: tapCounts is the table column name (NOT Unity's
        // fingerTapCount) — the whole local table row is what gets synced.
        val g5 = records[1].asJsonObject
        assertEquals("Game5", g5.get("game").asString)
        assertEquals("66666666-7777-8888-9999-aaaaaaaaaaaa", g5.get("sessionId").asString)
        val g5p = g5.getAsJsonObject("payload")
        assertTrue(g5p.has("tapCounts"))
        assertEquals(2, g5p.getAsJsonArray("tapCounts").size())
        assertEquals(12.0, g5p.getAsJsonArray("tapCounts").get(0).asDouble, 1e-9)
    }

    @Test
    fun `token obfuscation round-trips and hides the plaintext`() {
        val secret = "phr_secret_token_value"
        val encoded = SyncConfig.obfuscate(secret)
        assertTrue(encoded != secret)
        assertEquals(secret, SyncConfig.decodeForTest(encoded))

        // The shipped obfuscated token decodes to something non-trivial, and
        // the decoded plaintext does not appear verbatim in the source file
        // (the obfuscation hides it). The test working directory is the app
        // module, so the path is relative to it.
        val token = SyncConfig.token
        assertTrue(token.length >= 16)
        val source = java.io.File("src/main/java/com/example/phl/sync/SyncConfig.kt").readText()
        assertFalse("decoded token must not appear verbatim in source", source.contains(token))
    }
}
