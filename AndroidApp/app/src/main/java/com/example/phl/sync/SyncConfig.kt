package com.example.phl.sync

import android.util.Base64

/**
 * Score sync deployment config (SCORE-DB §6.2).
 *
 * These tablets ship preloaded and set up: the server URL, patient identity,
 * and auth token are baked in here — the user never sees any of it.
 *
 * TODO(before shipping): replace the three values below per tablet:
 *   1. SERVER_URL  — LAN address of the machine hosting the score server
 *                    (`score-server serve`). Emulator: http://10.0.2.2:8731.
 *   2. PATIENT_ID  — printed by `uv run score-server create-patient`.
 *   3. OBFUSCATED_TOKEN — regenerate from the printed token with
 *                    [obfuscate] (keep the helper for regeneration; the token
 *                    must never appear in source in plaintext).
 *
 * If a tablet is lost, kill its token with
 * `uv run score-server disable-patient <patientId>` on the server.
 */
object SyncConfig {

    const val API_VERSION = 1

    const val SERVER_URL = "http://10.0.2.2:8731"
    const val PATIENT_ID = "00000000-0000-0000-0000-000000000000"

    // Obfuscation is a deliberate small hurdle against casual source/strings
    // inspection, not a security boundary — these are single-purpose,
    // revocable tokens on patient-owned tablets.
    private const val OBFUSCATED_TOKEN = "KjIoBQgfChYbGR8FDRMOEgUIHxsWBRkWEwUOFREfFA=="

    private const val XOR_KEY = 0x5A

    val token: String
        get() = decode(OBFUSCATED_TOKEN)

    fun obfuscate(plain: String): String =
        Base64.encodeToString(xor(plain.encodeToByteArray()), Base64.NO_WRAP)

    private fun decode(encoded: String): String =
        String(xor(Base64.decode(encoded, Base64.NO_WRAP)))

    private fun xor(bytes: ByteArray): ByteArray =
        ByteArray(bytes.size) { i -> (bytes[i].toInt() xor XOR_KEY).toByte() }

    /** Test-only accessor for the private decoder. */
    internal fun decodeForTest(encoded: String): String = decode(encoded)
}
