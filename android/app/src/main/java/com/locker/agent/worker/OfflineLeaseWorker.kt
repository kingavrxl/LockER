package com.locker.agent.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto
import java.time.Instant

/**
 * Surveillance hors-ligne :
 * Exécuté périodiquement par WorkManager (en plus de la boucle 5s de LockerPersistentService).
 * Si le téléphone est coupé d'Internet et que le bail expire (ou si l'horloge a été reculée),
 * le téléphone est automatiquement verrouillé en local.
 */
class OfflineLeaseWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "OfflineLeaseWorker"

        fun parseLeaseInstant(raw: String): Instant = OfflineCrypto.parseLeaseInstant(raw)
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val isLocked = prefs.getBoolean("is_locked", false)

        if (!isLocked && OfflineCrypto.isLocalLeaseExpired(ctx)) {
            Log.w(TAG, "Le bail de validité locale a expiré hors-ligne. Verrouillage forcé.")
            LockerPolicyManager(ctx).lockDevice(
                reason = "Bail hors-ligne expiré — Reconnexion Internet ou code hors-ligne requis",
                supportPhone = NetworkConfig.getSupportPhone(ctx)
            )
        }

        LockerPersistentService.start(ctx)
        return Result.success()
    }
}
