package com.locker.agent.util

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.locker.agent.LockerApp
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object OfflineCrypto {

    private const val PREFS_NAME = "locker_prefs"
    private const val KEY_CODE_COUNTER = "offline_code_counter"
    private const val KEY_SMS_COUNTER = "last_sms_counter"
    private const val KEY_FAIL_COUNT = "offline_code_fail_count"
    private const val KEY_LOCK_UNTIL_ELAPSED = "offline_code_lock_until_elapsed"
    private const val KEY_LEASE_EXPIRES_AT = "lease_expires_at"
    private const val KEY_LEASE_MONOTONIC_DEADLINE = "lease_monotonic_deadline_ms"
    private const val KEY_LEASE_BOOT_COUNT = "lease_boot_count"
    private const val KEY_LAST_SEEN_EPOCH_MS = "last_seen_epoch_ms"

    private const val CODE_LOOKAHEAD = 200L
    private const val MAX_FAILED_ATTEMPTS = 5
    private const val COOLDOWN_MS = 30_000L

    private val CODE_ACTIONS = listOf(
        Triple("UNLOCK_72H", 72, true),
        Triple("UNLOCK_24H", 24, true),
        Triple("UNLOCK_7D", 24 * 7, true),
        Triple("UNLOCK_30D", 24 * 30, true),
        Triple("LOCK_NOW", 0, false),
    )

    private val SMS_ALLOWED_ACTIONS = setOf("LOCK", "UNLOCK", "LEASE", "PING", "ALARM", "REVOKE")
    private val SMS_REGEX = Regex("LOCKER#([A-Z0-9_]+)#(\\d+)#([A-Za-z0-9_-]+)#([0-9A-Fa-f]{8,16})")

    data class OfflineCodeMatch(
        val actionKey: String,
        val counter: Long,
        val leaseHours: Int,
        val isUnlock: Boolean
    )

    sealed class OfflineCodeOutcome {
        data class Success(val match: OfflineCodeMatch) : OfflineCodeOutcome()
        data class Cooldown(val remainingSeconds: Long) : OfflineCodeOutcome()
        object NoAuthToken : OfflineCodeOutcome()
        object Invalid : OfflineCodeOutcome()
    }

    data class SmsCommandMatch(
        val action: String,
        val counter: Long,
        val arg: String
    )

    fun resetCountersForNewToken(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_CODE_COUNTER, 0L)
            .putLong(KEY_SMS_COUNTER, 0L)
            .putInt(KEY_FAIL_COUNT, 0)
            .putLong(KEY_LOCK_UNTIL_ELAPSED, 0L)
            .apply()
    }

    private fun hmacSha256(secret: String, message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
    }

    private fun computeOfflineCodeRaw(
        authToken: String,
        imei: String,
        actionKey: String,
        counter: Long
    ): String {
        val digest = hmacSha256(authToken.trim(), "CODE|${imei.trim()}|$actionKey|$counter")
        val offset = digest[digest.size - 1].toInt() and 0x0F
        val b0 = digest[offset].toInt() and 0x7F
        val b1 = digest[offset + 1].toInt() and 0xFF
        val b2 = digest[offset + 2].toInt() and 0xFF
        val b3 = digest[offset + 3].toInt() and 0xFF
        val binCode = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        val codeInt = binCode % 1_000_000_000
        return codeInt.toString().padStart(9, '0')
    }

    private fun computeSmsSignature(
        authToken: String,
        imei: String,
        action: String,
        counter: Long,
        arg: String
    ): String {
        val digest = hmacSha256(authToken.trim(), "${imei.trim()}|${action.trim().uppercase()}|$counter|$arg")
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format("%02X", b.toInt() and 0xFF))
        }
        return hex.substring(0, 10)
    }

    @Synchronized
    fun verifyAndConsumeOfflineCode(context: Context, rawInput: String): OfflineCodeOutcome {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowElapsed = SystemClock.elapsedRealtime()
        val lockedUntil = prefs.getLong(KEY_LOCK_UNTIL_ELAPSED, 0L)
        if (lockedUntil > nowElapsed) {
            val remSec = ((lockedUntil - nowElapsed) / 1000L) + 1L
            return OfflineCodeOutcome.Cooldown(remSec)
        }

        val token = prefs.getString("device_auth_token", "")?.trim() ?: ""
        val imei = prefs.getString("assigned_imei", null)?.takeIf { it.isNotBlank() }
            ?: LockerApp.resolveDeviceImei(appCtx)
        if (token.isBlank() || imei.isBlank()) {
            return OfflineCodeOutcome.NoAuthToken
        }

        val cleanDigits = rawInput.replace(Regex("[^0-9]"), "")
        if (cleanDigits.length != 9) {
            return OfflineCodeOutcome.Invalid
        }

        val cleanBytes = cleanDigits.toByteArray(Charsets.UTF_8)
        val lastConsumed = prefs.getLong(KEY_CODE_COUNTER, 0L).coerceAtLeast(0L)
        val start = lastConsumed + 1L
        val end = lastConsumed + CODE_LOOKAHEAD

        for (counter in start..end) {
            for ((actionKey, hours, isUnlock) in CODE_ACTIONS) {
                val expected = computeOfflineCodeRaw(token, imei, actionKey, counter)
                if (MessageDigest.isEqual(cleanBytes, expected.toByteArray(Charsets.UTF_8))) {
                    prefs.edit()
                        .putLong(KEY_CODE_COUNTER, counter)
                        .putInt(KEY_FAIL_COUNT, 0)
                        .putLong(KEY_LOCK_UNTIL_ELAPSED, 0L)
                        .commit()
                    if (isUnlock) {
                        extendLocalLease(appCtx, hours)
                    }
                    return OfflineCodeOutcome.Success(
                        OfflineCodeMatch(
                            actionKey = actionKey,
                            counter = counter,
                            leaseHours = hours,
                            isUnlock = isUnlock
                        )
                    )
                }
            }
        }

        val fails = prefs.getInt(KEY_FAIL_COUNT, 0) + 1
        val editor = prefs.edit().putInt(KEY_FAIL_COUNT, fails)
        if (fails >= MAX_FAILED_ATTEMPTS) {
            editor.putLong(KEY_LOCK_UNTIL_ELAPSED, nowElapsed + COOLDOWN_MS)
            editor.putInt(KEY_FAIL_COUNT, 0)
        }
        editor.apply()
        return OfflineCodeOutcome.Invalid
    }

    @Synchronized
    fun verifyAndConsumeSmsCommand(context: Context, fullMessage: String): SmsCommandMatch? {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString("device_auth_token", "")?.trim() ?: ""
        val imei = prefs.getString("assigned_imei", null)?.takeIf { it.isNotBlank() }
            ?: LockerApp.resolveDeviceImei(appCtx)
        if (token.isBlank() || imei.isBlank() || fullMessage.isBlank()) {
            return null
        }

        val match = SMS_REGEX.find(fullMessage.trim()) ?: return null
        val action = match.groupValues[1].uppercase()
        if (!SMS_ALLOWED_ACTIONS.contains(action)) return null
        val counter = match.groupValues[2].toLongOrNull() ?: return null
        val arg = match.groupValues[3]
        val sig = match.groupValues[4].uppercase()

        val lastSmsCounter = prefs.getLong(KEY_SMS_COUNTER, 0L)
        if (counter <= lastSmsCounter) return null

        val expectedSig = computeSmsSignature(token, imei, action, counter, arg)
        if (!MessageDigest.isEqual(
                sig.toByteArray(Charsets.UTF_8),
                expectedSig.toByteArray(Charsets.UTF_8)
            )
        ) {
            return null
        }

        prefs.edit().putLong(KEY_SMS_COUNTER, counter).commit()
        return SmsCommandMatch(action = action, counter = counter, arg = arg)
    }

    fun parseLeaseInstant(raw: String): Instant {
        return try {
            Instant.parse(raw)
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(raw).toInstant()
            } catch (_: Exception) {
                LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC)
            }
        }
    }

    private fun getBootCount(context: Context): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            } else {
                -1
            }
        } catch (_: Exception) {
            -1
        }
    }

    fun syncLeaseFromServer(
        context: Context,
        leaseExpiresIso: String?,
        remainingSeconds: Long?
    ) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowWall = Instant.now()
        val nowEpochMs = System.currentTimeMillis()
        val editor = prefs.edit().putLong(KEY_LAST_SEEN_EPOCH_MS, nowEpochMs)

        var resolvedRemainingSec = remainingSeconds
        if (!leaseExpiresIso.isNullOrBlank()) {
            editor.putString(KEY_LEASE_EXPIRES_AT, leaseExpiresIso.trim())
            if (resolvedRemainingSec == null) {
                try {
                    val expiry = parseLeaseInstant(leaseExpiresIso.trim())
                    resolvedRemainingSec = Duration.between(nowWall, expiry).seconds.coerceAtLeast(0L)
                } catch (_: Exception) {
                }
            }
        }

        if (resolvedRemainingSec != null && resolvedRemainingSec >= 0L) {
            val deadlineElapsed = SystemClock.elapsedRealtime() + (resolvedRemainingSec * 1000L)
            editor.putLong(KEY_LEASE_MONOTONIC_DEADLINE, deadlineElapsed)
            editor.putInt(KEY_LEASE_BOOT_COUNT, getBootCount(appCtx))
        }
        editor.apply()
    }

    fun extendLocalLease(context: Context, hours: Int) {
        val safeHours = hours.coerceAtLeast(1)
        val expiry = Instant.now().plusSeconds(safeHours * 3600L)
        syncLeaseFromServer(
            context = context,
            leaseExpiresIso = expiry.toString(),
            remainingSeconds = safeHours * 3600L
        )
    }

    fun isLocalLeaseExpired(context: Context): Boolean {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        if (prefs.getBoolean("admin_revocation_allowed", false) || prefs.getBoolean("server_removed", false)) {
            return false
        }

        val nowEpochMs = System.currentTimeMillis()
        val lastSeenEpochMs = prefs.getLong(KEY_LAST_SEEN_EPOCH_MS, 0L)
        // Protection anti-recul manuel de l'horloge système (tolérance 5 min pour NTP/fuseau)
        if (lastSeenEpochMs > 0L && nowEpochMs + 300_000L < lastSeenEpochMs) {
            return true
        }
        if (nowEpochMs > lastSeenEpochMs) {
            prefs.edit().putLong(KEY_LAST_SEEN_EPOCH_MS, nowEpochMs).apply()
        }

        val savedBootCount = prefs.getInt(KEY_LEASE_BOOT_COUNT, -1)
        val currentBootCount = getBootCount(appCtx)
        val monotonicDeadline = prefs.getLong(KEY_LEASE_MONOTONIC_DEADLINE, 0L)
        if (monotonicDeadline > 0L && savedBootCount >= 0 && savedBootCount == currentBootCount) {
            if (SystemClock.elapsedRealtime() > monotonicDeadline) {
                return true
            }
        }

        val leaseExpiryStr = prefs.getString(KEY_LEASE_EXPIRES_AT, null) ?: return false
        return try {
            val expiry = parseLeaseInstant(leaseExpiryStr)
            Instant.now().isAfter(expiry)
        } catch (_: Exception) {
            false
        }
    }

    fun getLeaseRemainingSummary(context: Context): String {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean("admin_revocation_allowed", false)) {
            return "Droits révoqués"
        }
        val leaseStr = prefs.getString(KEY_LEASE_EXPIRES_AT, null) ?: return "En attente de synchro"
        return try {
            val expiry = parseLeaseInstant(leaseStr)
            val secs = Duration.between(Instant.now(), expiry).seconds
            if (secs <= 0) {
                "Expiré (verrouillage actif)"
            } else {
                val hours = secs / 3600
                val mins = (secs % 3600) / 60
                "${hours}h ${mins}m restantes"
            }
        } catch (_: Exception) {
            "Actif"
        }
    }
}
