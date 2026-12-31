package com.malekplay.safety

import android.content.Context
import android.os.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * PIN verifier with salted PBKDF2 hashes and persisted progressive lockout.
 *
 * All timers use elapsedRealtime (monotonic, continues during deep sleep) plus
 * the wall clock as a secondary anchor: changing the device clock forward or
 * backward must not clear a lockout or end a kids-mode session early.
 */
class ParentalControlManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("malekplay_family", Context.MODE_PRIVATE)

    val isEnabled: Boolean get() = prefs.getBoolean(KEY_ENABLED, false)
    val hasPin: Boolean get() = prefs.contains(KEY_HASH) && prefs.contains(KEY_SALT)
    /** Stable media IDs explicitly approved by the parent. Empty means nothing is approved. */
    val allowedMediaIds: Set<String> get() = prefs.getStringSet(KEY_ALLOWED_MEDIA, emptySet())?.toSet().orEmpty()
    val sessionLimitMinutes: Int get() = prefs.getInt(KEY_SESSION_LIMIT_MIN, 0).coerceAtLeast(0)
    val sessionStartedAtMs: Long get() = prefs.getLong(KEY_SESSION_STARTED_AT_MS, 0L)

    fun remainingLockoutSeconds(): Int {
        val durationMs = prefs.getLong(KEY_LOCK_DURATION, 0L)
        val remaining = remainingMs(
            anchorElapsed = prefs.getLong(KEY_LOCK_ELAPSED, 0L),
            anchorWall = prefs.getLong(KEY_LOCK_UNTIL, 0L) - durationMs,
            durationMs = durationMs
        )
        return if (remaining > 0L) ((remaining + 999L) / 1000L).toInt() else 0
    }

    fun remainingSessionSeconds(): Int {
        val limitMin = sessionLimitMinutes
        if (!isEnabled || limitMin <= 0) return Int.MAX_VALUE
        val durationMs = limitMin * 60_000L
        val anchorElapsed = prefs.getLong(KEY_SESSION_START_ELAPSED, 0L)
        val startedAt = sessionStartedAtMs
        if (anchorElapsed <= 0L && startedAt <= 0L) return limitMin * 60
        val remaining = remainingMs(anchorElapsed, startedAt, durationMs)
        return if (remaining <= 0L) 0 else ((remaining + 999L) / 1000L).toInt()
    }

    /**
     * Milliseconds left on a deadline tracked by both a monotonic and a wall
     * clock anchor. The monotonic anchor is authoritative when it is usable,
     * because neither a forward nor a backward system-clock change can move it.
     * The wall clock is only a fallback for a device reboot (which resets
     * elapsedRealtime), and its elapsed span is clamped to the configured
     * duration so one lockout can never become unbounded.
     */
    private fun remainingMs(anchorElapsed: Long, anchorWall: Long, durationMs: Long): Long {
        if (durationMs <= 0L) return 0L
        val nowElapsed = SystemClock.elapsedRealtime()
        if (anchorElapsed > 0L && nowElapsed >= anchorElapsed) {
            val elapsedUsed = (nowElapsed - anchorElapsed).coerceIn(0L, durationMs)
            return durationMs - elapsedUsed
        }
        if (anchorWall > 0L) {
            val wallUsed = (System.currentTimeMillis() - anchorWall).coerceIn(0L, durationMs)
            return durationMs - wallUsed
        }
        return 0L
    }

    private fun resetLockoutAnchors(editor: android.content.SharedPreferences.Editor) {
        editor.putInt(KEY_FAILURES, 0)
            .putLong(KEY_LOCK_UNTIL, 0L)
            .putLong(KEY_LOCK_DURATION, 0L)
            .putLong(KEY_LOCK_ELAPSED, 0L)
    }

    fun isSessionExpired(): Boolean =
        isEnabled && sessionLimitMinutes > 0 && remainingSessionSeconds() <= 0

    fun setSessionLimitMinutes(minutes: Int) = synchronized(PIN_LOCK) {
        val clean = minutes.coerceIn(0, 240)
        val editor = prefs.edit().putInt(KEY_SESSION_LIMIT_MIN, clean)
        if (isEnabled && clean > 0) {
            editor.putLong(KEY_SESSION_STARTED_AT_MS, System.currentTimeMillis())
                .putLong(KEY_SESSION_START_ELAPSED, SystemClock.elapsedRealtime())
        }
        check(editor.commit()) { "تعذر حفظ مؤقت وضع الأطفال" }
    }

    fun extendSessionAfterPin(pin: String, extraMinutes: Int = 15): Boolean = synchronized(PIN_LOCK) {
        if (!verifyPin(pin)) return@synchronized false
        val cleanMinutes = extraMinutes.coerceIn(5, 180)
        prefs.edit()
            .putInt(KEY_SESSION_LIMIT_MIN, cleanMinutes)
            .putLong(KEY_SESSION_STARTED_AT_MS, System.currentTimeMillis())
            .putLong(KEY_SESSION_START_ELAPSED, SystemClock.elapsedRealtime())
            .commit()
    }

    fun changePin(currentPin: String, newPin: String): Boolean = synchronized(PIN_LOCK) {
        if (!verifyPin(currentPin)) return@synchronized false
        setPin(newPin)
        true
    }

    fun isMediaAllowed(mediaId: String): Boolean = mediaId.isNotBlank() && mediaId in allowedMediaIds

    fun setAllowedMediaIds(mediaIds: Set<String>) = synchronized(PIN_LOCK) {
        val clean = mediaIds.asSequence().map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= MAX_MEDIA_ID_LENGTH }
            .take(MAX_ALLOWED_MEDIA).toSet()
        check(prefs.edit().putStringSet(KEY_ALLOWED_MEDIA, clean).commit()) { "تعذر حفظ قائمة محتوى الأطفال" }
    }

    fun setPin(pin: String) = synchronized(PIN_LOCK) {
        val normalizedPin = normalizePin(pin)
        require(isValidPin(normalizedPin)) { "يجب أن يتكون رمز PIN من 4 إلى 8 أرقام" }
        val salt = ByteArray(SALT_LENGTH).also(SecureRandom()::nextBytes)
        val hash = derive(normalizedPin, salt)
        try {
            check(prefs.edit()
                .putString(KEY_SALT, salt.toHex())
                .putString(KEY_HASH, hash.toHex())
                .also { resetLockoutAnchors(it) }
                .commit()) { "تعذر حفظ إعدادات رمز PIN" }
        } finally {
            salt.fill(0)
            hash.fill(0)
        }
    }

    fun verifyPin(pin: String): Boolean = synchronized(PIN_LOCK) {
        val normalizedPin = normalizePin(pin)
        if (!isValidPin(normalizedPin)) return@synchronized false
        if (remainingLockoutSeconds() > 0) return@synchronized false

        val salt = prefs.getString(KEY_SALT, null)?.hexToBytes()
            ?.takeIf { it.size == SALT_LENGTH } ?: return@synchronized false
        val expected = prefs.getString(KEY_HASH, null)?.hexToBytes()
            ?.takeIf { it.size == HASH_LENGTH } ?: return@synchronized false
        val actual = try {
            derive(normalizedPin, salt)
        } finally {
            salt.fill(0)
        }
        val valid = try {
            MessageDigest.isEqual(expected, actual)
        } finally {
            expected.fill(0)
            actual.fill(0)
        }

        val editor = if (valid) {
            prefs.edit().also { resetLockoutAnchors(it) }
        } else {
            // Legacy versions reset failures to zero when starting a lockout.
            // A retained deadline is evidence of that first threshold, even after expiry.
            val previous = prefs.getInt(KEY_FAILURES, 0).coerceAtLeast(0).let {
                if (it == 0 && prefs.getLong(KEY_LOCK_UNTIL, 0L) > 0L) MAX_FAILURES else it
            }
            val failures = (previous.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val lockDuration = if (failures % MAX_FAILURES == 0 || failures == Int.MAX_VALUE) {
                when (failures / MAX_FAILURES) {
                    1 -> 60_000L
                    2 -> 300_000L
                    else -> 1_800_000L
                }
            } else 0L
            prefs.edit()
                .putInt(KEY_FAILURES, failures)
                .putLong(KEY_LOCK_UNTIL, if (lockDuration > 0L) System.currentTimeMillis() + lockDuration else 0L)
                .putLong(KEY_LOCK_DURATION, lockDuration)
                .putLong(KEY_LOCK_ELAPSED, if (lockDuration > 0L) SystemClock.elapsedRealtime() else 0L)
        }
        check(editor.commit()) { "تعذر تحديث حالة رمز PIN" }
        valid
    }

    fun enableAfterPin(pin: String): Boolean = synchronized(PIN_LOCK) {
        if (!verifyPin(pin)) return@synchronized false
        prefs.edit()
            .putBoolean(KEY_ENABLED, true)
            .putLong(KEY_SESSION_STARTED_AT_MS, System.currentTimeMillis())
            .putLong(KEY_SESSION_START_ELAPSED, SystemClock.elapsedRealtime())
            .commit()
    }

    fun disableAfterPin(pin: String): Boolean = synchronized(PIN_LOCK) {
        if (!verifyPin(pin)) return@synchronized false
        prefs.edit()
            .putBoolean(KEY_ENABLED, false)
            .putLong(KEY_SESSION_STARTED_AT_MS, 0L)
            .putLong(KEY_SESSION_START_ELAPSED, 0L)
            .commit()
    }

    private fun normalizePin(pin: String): String = buildString(pin.length) {
        pin.forEach { character ->
            val digit = Character.digit(character, 10)
            append(if (digit in 0..9) ('0'.code + digit).toChar() else character)
        }
    }

    private fun isValidPin(pin: String): Boolean = pin.matches(Regex("[0-9]{4,8}"))

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val chars = pin.toCharArray()
        return try {
            Pbkdf2HmacSha256.derive(chars, salt, PBKDF2_ITERATIONS, HASH_LENGTH)
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    private fun String.hexToBytes(): ByteArray? {
        if (length % 2 != 0 || !matches(Regex("[0-9a-fA-F]*"))) return null
        return runCatching { chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
    }

    private companion object {
        val PIN_LOCK = Any()
        const val KEY_ENABLED = "child_mode_enabled"
        const val KEY_SALT = "pin_salt"
        const val KEY_HASH = "pin_hash"
        const val KEY_FAILURES = "pin_failures"
        const val KEY_LOCK_UNTIL = "pin_lock_until"
        const val KEY_ALLOWED_MEDIA = "allowed_media_ids"
        const val KEY_SESSION_LIMIT_MIN = "kids_session_limit_min"
        const val KEY_SESSION_STARTED_AT_MS = "kids_session_started_at_ms"
        const val KEY_SESSION_START_ELAPSED = "kids_session_start_elapsed"
        const val KEY_LOCK_DURATION = "pin_lock_duration"
        const val KEY_LOCK_ELAPSED = "pin_lock_elapsed"
        const val MAX_ALLOWED_MEDIA = 10_000
        const val MAX_MEDIA_ID_LENGTH = 512
        const val SALT_LENGTH = 16
        const val HASH_LENGTH = 32
        const val PBKDF2_ITERATIONS = 120_000
        const val MAX_FAILURES = 5
    }
}
