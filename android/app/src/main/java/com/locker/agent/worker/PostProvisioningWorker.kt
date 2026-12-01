package com.locker.agent.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.locker.agent.LockerApp
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.service.LockerPersistentService

/**
 * Exécuté après ADMIN_POLICY_COMPLIANCE ou onProfileProvisioningComplete afin de laisser
 * Google / OEM Setup Wizard se terminer proprement avant d'appliquer les restrictions
 * strictes et de démarrer le daemon persistant.
 */
class PostProvisioningWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext

        // Si l'utilisateur est encore dans l'assistant de démarrage, différer sans bloquer
        if ((!LockerApp.isDeviceProvisioned(ctx) || !LockerApp.isUserSetupComplete(ctx)) && runAttemptCount < 12) {
            Log.i("PostProvisioningWorker", "Setup Wizard encore actif (tentative $runAttemptCount), nouvelle vérification différée...")
            return Result.retry()
        }

        Log.i("PostProvisioningWorker", "Finalisation post-enrôlement LockER...")

        val policyManager = LockerPolicyManager(ctx)
        if (policyManager.isDeviceOwner()) {
            policyManager.setupDeviceOwnerPolicies()
        }

        LockerApp.scheduleBackgroundWorkers(ctx)
        LockerApp.registerDeviceSync(ctx)
        LockerPersistentService.start(ctx)
        return Result.success()
    }
}
