package com.locker.agent.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.locker.agent.LockerApp
import com.locker.agent.service.LockerPersistentService

/**
 * Worker de surveillance périodique : garantit le redémarrage automatique du service
 * persistant LockER sur les surcouches constructeur agressives (MIUI, HiOS, XOS, OneUI, ColorOS).
 */
class ServiceWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (LockerApp.isDeviceProvisioned(ctx) && LockerApp.isUserSetupComplete(ctx)) {
            Log.d("ServiceWatchdogWorker", "Vérification de vie du daemon LockER...")
            LockerPersistentService.start(ctx)
        }
        return Result.success()
    }
}
