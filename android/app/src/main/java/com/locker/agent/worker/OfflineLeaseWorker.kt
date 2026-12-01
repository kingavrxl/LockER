package com.locker.agent.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Surveillance hors-ligne :
 * Exécuté périodiquement par WorkManager.
 * Si le téléphone est coupé d'Internet depuis plus de 72 heures et que le bail expire,
 * le téléphone est automatiquement verrouillé en local.
 */
class OfflineLeaseWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "OfflineLeaseWorker"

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
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val leaseExpiryStr = prefs.getString("lease_expires_at", null)
        val isLocked = prefs.getBoolean("is_locked", false)

        if (leaseExpiryStr != null && !isLocked) {
            try {
                val expiry = parseLeaseInstant(leaseExpiryStr)
                val now = Instant.now()

                if (now.isAfter(expiry)) {
                    Log.w(TAG, "Le bail de validité locale a expiré (> 72h hors-ligne). Verrouillage forcé.")
                    LockerPolicyManager(ctx).lockDevice(
                        reason = "Bail hors-ligne expiré (> 72h sans contact avec le serveur)",
                        supportPhone = NetworkConfig.getSupportPhone(ctx)
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erreur lors de la vérification du bail : ${e.message}", e)
            }
        }

        LockerPersistentService.start(ctx)
        return Result.success()
    }
}
