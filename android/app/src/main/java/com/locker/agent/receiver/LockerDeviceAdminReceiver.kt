package com.locker.agent.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.locker.agent.LockerApp
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig
import com.locker.agent.worker.PostProvisioningWorker
import java.util.concurrent.TimeUnit

class LockerDeviceAdminReceiver : DeviceAdminReceiver() {

    companion object {
        private const val TAG = "LockerDeviceAdmin"

        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, LockerDeviceAdminReceiver::class.java)
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(TAG, "Locker Device Admin activé avec succès.")
        context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("admin_revocation_allowed", false)
            .putBoolean("rights_locked", true)
            .apply()
        val policyManager = LockerPolicyManager(context)
        if (policyManager.isDeviceOwner()) {
            policyManager.setupDeviceOwnerPolicies()
        }
        LockerApp.scheduleBackgroundWorkers(context)
        Toast.makeText(context, "Protection LockER activée", Toast.LENGTH_SHORT).show()
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        Log.i(TAG, "Enrôlement Device Owner (QR / NFC / ADB) terminé avec succès.")

        NetworkConfig.applyFromIntent(context, intent)

        // Initialiser les politiques sûres sans bloquer la sortie de Setup Wizard
        val policyManager = LockerPolicyManager(context)
        policyManager.setupInitialProvisioningPolicies()

        // Planifier la finalisation post-SetupWizard (indispensable sous Android 9/10/11 et 12+)
        try {
            val postWork = OneTimeWorkRequestBuilder<PostProvisioningWorker>()
                .setInitialDelay(5, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "locker_post_provisioning",
                ExistingWorkPolicy.REPLACE,
                postWork
            )
        } catch (e: Exception) {
            Log.w(TAG, "Planification PostProvisioningWorker: ${e.message}")
        }

        LockerApp.syncWithCloudNow(context)
        if (LockerApp.isDeviceProvisioned(context) && LockerApp.isUserSetupComplete(context)) {
            LockerPersistentService.start(context)
        }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val prefs = context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val allowedByAdmin = prefs.getBoolean("admin_revocation_allowed", false)
        if (allowedByAdmin) {
            return "Révocation autorisée par l'administrateur LockER."
        }

        // Bloquer toute tentative locale de révocation tant que l'admin n'a pas cliqué sur "Révoquer droits"
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            if (dpm.isAdminActive(getComponentName(context))) {
                dpm.lockNow()
            }
        } catch (_: Exception) {
        }
        LockerPolicyManager(context).lockDevice(
            "Révocation refusée : seul l'administrateur LockER peut révoquer les droits de cet appareil.",
            NetworkConfig.getSupportPhone(context)
        )
        return "⛔ Action refusée : seul l'administrateur LockER peut révoquer ces droits depuis la plateforme."
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Log.w(TAG, "Locker Device Admin désactivé.")
    }
}
