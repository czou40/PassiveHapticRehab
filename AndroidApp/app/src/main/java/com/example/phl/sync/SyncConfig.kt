package com.example.phl.sync

import android.util.Base64

/**
 * Score sync deployment config (SCORE-DB §6.2).
 *
 * These tablets ship preloaded and set up: the server URL, patient identity,
 * and auth token are baked in here — the user never sees any of it.
 *
 * TODO(before shipping): replace the two values below per tablet:
 *   1. PATIENT_ID  — printed by `uv run score-server create-patient`.
 *   2. OBFUSCATED_TOKEN — regenerate from the printed token with
 *                    [obfuscate] (keep the helper for regeneration; the token
 *                    must never appear in source in plaintext).
 *
 * SERVER_URL points at the public deployment behind a TLS-terminating reverse
 * proxy (see score_server/README "Security model"); it is https so no
 * cleartext-traffic allowance is needed for sync.
 *
 * If a tablet is lost, kill its token with
 * `uv run score-server disable-patient <patientId>` on the server.
 */
object SyncConfig {

    const val API_VERSION = 1

    const val SERVER_URL = "https://phr.nonobviousnonsense.club"
    const val PATIENT_ID = "ff4c845a-855d-432b-9d7f-9cc19ece9b94"

    // Obfuscation is a deliberate small hurdle against casual source/strings
    // inspection, not a security boundary — these are single-purpose,
    // revocable tokens on patient-owned tablets.
    private const val OBFUSCATED_TOKEN = "KjIoBTFoEWodPSoFD2sTDSkXMGw0MQI5DT1jIzAwAmoULz0TFSAgdxdrHjAuCy0="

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
