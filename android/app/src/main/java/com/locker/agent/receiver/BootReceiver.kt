package com.locker.agent.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.locker.agent.LockerApp
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i("BootReceiver", "Événement système reçu : $action")

        LockerApp.scheduleBackgroundWorkers(context)
        LockerPersistentService.start(context)

        // Si le téléphone était verrouillé avant l'extinction ou mise à jour, le reverrouiller immédiatement
        val prefs = context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val isLocked = prefs.getBoolean("is_locked", false)
        if (isLocked) {
            val reason = prefs.getString("lock_reason", "Échéance journalière dépassée") ?: "Échéance journalière dépassée"
            val supportPhone = prefs.getString("support_phone", NetworkConfig.getSupportPhone(context))
                ?: NetworkConfig.getSupportPhone(context)
            LockerPolicyManager(context).lockDevice(reason, supportPhone)
        }
    }
}
