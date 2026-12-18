package com.bisto.screenrecorder.core

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Salted PIN hashing for the optional app lock.
 *
 * The PIN itself is never stored. [hash] runs SHA-256 over
 * salt-bytes || PIN(UTF-8) and then re-hashes the digest
 * [ITERATIONS] times in total, which makes offline brute-forcing of a
 * short numeric PIN from a leaked preferences file meaningfully more
 * expensive while staying imperceptible at unlock time. The iteration
 * count is part of the stored format: changing it would invalidate
 * existing PINs, so only change it together with a migration.
 *
 * This is a casual privacy lock for the library UI, not encryption:
 * recordings themselves live in MediaStore and are not protected by it.
 */
object PinHash {

    private const val ITERATIONS = 20_000
    private const val SALT_BYTES = 16

    /** Fresh random salt as 32 lowercase hex characters (16 bytes). */
    fun newSalt(): String {
        val bytes = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.toHex()
    }

    /**
     * Salted, iterated SHA-256 of [pin] as 64 lowercase hex characters.
     * [saltHex] is expected to come from [newSalt]; a non-hex salt is
     * used as its UTF-8 bytes instead of throwing.
     */
    fun hash(pin: String, saltHex: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(saltBytes(saltHex))
        var current = digest.digest(pin.toByteArray(Charsets.UTF_8))
        repeat(ITERATIONS - 1) {
            current = digest.digest(current)
        }
        return current.toHex()
    }

    /**
     * True iff [pin] hashes to [expectedHex] under [saltHex]. The final
     * comparison is constant-time ([MessageDigest.isEqual]) so the
     * result does not leak how much of the hash matched. Blank inputs
     * never verify.
     */
    fun verify(pin: String, saltHex: String, expectedHex: String): Boolean {
        if (pin.isEmpty() || saltHex.isEmpty() || expectedHex.isEmpty()) return false
        val candidate = hash(pin, saltHex)
        return MessageDigest.isEqual(
            candidate.toByteArray(Charsets.US_ASCII),
            expectedHex.lowercase().toByteArray(Charsets.US_ASCII),
        )
    }

    private fun saltBytes(saltHex: String): ByteArray {
        val cleaned = saltHex.trim()
        if (cleaned.length % 2 == 0 && cleaned.all { it.isHexDigit() }) {
            return ByteArray(cleaned.length / 2) { i ->
                cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
        return cleaned.toByteArray(Charsets.UTF_8)
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/**
 * SharedPreferences persistence for the app lock ("app_lock"): the PIN
 * salt + hash (never the PIN), the re-lock timeout and whether
 * biometric unlock is enabled. The lock UI / lifecycle handling lives
 * with the integrator; this class only stores and checks.
 */
class AppLockStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("app_lock", Context.MODE_PRIVATE)

    fun isPinSet(): Boolean =
        !prefs.getString(KEY_SALT, null).isNullOrEmpty() &&
            !prefs.getString(KEY_HASH, null).isNullOrEmpty()

    /**
     * Set (or replace) the PIN. Throws [IllegalArgumentException] on a
     * blank PIN; any minimum-length policy is the UI's job.
     */
    fun setPin(pin: String) {
        require(pin.isNotBlank()) { "PIN must not be blank" }
        val salt = PinHash.newSalt()
        prefs.edit()
            .putString(KEY_SALT, salt)
            .putString(KEY_HASH, PinHash.hash(pin, salt))
            .apply()
    }

    /** True iff a PIN is set and [pin] matches it. */
    fun verifyPin(pin: String): Boolean {
        val salt = prefs.getString(KEY_SALT, null) ?: return false
        val expected = prefs.getString(KEY_HASH, null) ?: return false
        return PinHash.verify(pin, salt, expected)
    }

    /**
     * Remove the PIN. Biometric unlock is switched off too, since it
     * only ever bypasses the PIN; [lockTimeoutMin] is kept.
     */
    fun clearPin() {
        prefs.edit()
            .remove(KEY_SALT)
            .remove(KEY_HASH)
            .putBoolean(KEY_BIOMETRIC, false)
            .apply()
    }

    /**
     * Minutes in the background before the app re-locks.
     * 0 = lock immediately when backgrounded. Default 5.
     * Values are clamped to 0..1440 (24 h).
     */
    var lockTimeoutMin: Int
        get() = prefs.getInt(KEY_TIMEOUT_MIN, DEFAULT_TIMEOUT_MIN)
        set(value) {
            prefs.edit().putInt(KEY_TIMEOUT_MIN, value.coerceIn(0, 24 * 60)).apply()
        }

    /** Whether biometric unlock may bypass the PIN. Default false. */
    var biometricEnabled: Boolean
        get() = prefs.getBoolean(KEY_BIOMETRIC, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BIOMETRIC, value).apply()
        }

    private companion object {
        const val KEY_SALT = "pin_salt"
        const val KEY_HASH = "pin_hash"
        const val KEY_TIMEOUT_MIN = "lock_timeout_min"
        const val KEY_BIOMETRIC = "biometric_enabled"
        const val DEFAULT_TIMEOUT_MIN = 5
    }
}
