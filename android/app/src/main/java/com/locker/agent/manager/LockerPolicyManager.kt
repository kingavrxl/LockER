package com.locker.agent.manager

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.locker.agent.receiver.LockerDeviceAdminReceiver
import com.locker.agent.ui.LockScreenActivity
import com.locker.agent.util.NetworkConfig

class LockerPolicyManager(private val context: Context) {

    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val adminComponent = LockerDeviceAdminReceiver.getComponentName(context)

    companion object {
        private const val TAG = "LockerPolicyManager"
        private const val LOCK_CHANNEL_ID = "locker_lock_channel"
        private const val LOCK_NOTIF_ID = 9999
    }

    fun isDeviceOwner(): Boolean {
        return try {
            dpm.isDeviceOwnerApp(context.packageName)
        } catch (e: Exception) {
            false
        }
    }

    fun isAdminActive(): Boolean {
        return try {
            dpm.isAdminActive(adminComponent)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Découvre dynamiquement les applications Téléphone / Composeur / Urgence installées
     * sur n'importe quel constructeur Android (Samsung, Tecno, Infinix, Xiaomi, Oppo, Vivo, Pixel, AOSP).
     */
    fun resolveDialerPackages(): Array<String> {
        val packages = linkedSetOf(
            context.packageName,
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.dialer",
            "com.android.incallui",
            "com.android.contacts",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.sh.smart.caller",
            "com.transsion.dialer",
            "com.coloros.dialer",
            "com.oplus.dialer",
            "com.vivo.dialer",
            "com.huawei.contacts"
        )

        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage?.takeIf { it.isNotBlank() }?.let { packages.add(it) }
        } catch (e: Exception) {
            Log.d(TAG, "defaultDialerPackage: ${e.message}")
        }

        val pm = context.packageManager
        val dialIntents = listOf(
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:112")),
            Intent(Intent.ACTION_CALL, Uri.parse("tel:112"))
        )
        for (intent in dialIntents) {
            try {
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                for (info in resolved) {
                    info.activityInfo?.packageName?.takeIf { it.isNotBlank() }?.let { packages.add(it) }
                }
            } catch (e: Exception) {
                Log.d(TAG, "queryIntentActivities dial: ${e.message}")
            }
        }

        return packages.toTypedArray()
    }

    /**
     * Politiques initiales sûres appliquées pendant ADMIN_POLICY_COMPLIANCE / provisioning
     * sans perturber la sortie de l'assistant Setup Wizard Google/OEM.
     */
    fun setupInitialProvisioningPolicies() {
        if (!isDeviceOwner()) return
        try {
            val perms = arrayOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                "android.permission.READ_PHONE_NUMBERS",
                "android.permission.POST_NOTIFICATIONS"
            )
            for (p in perms) {
                try {
                    dpm.setPermissionGrantState(adminComponent, context.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                } catch (pe: Exception) {
                    Log.d(TAG, "setPermissionGrantState $p: ${pe.message}")
                }
            }

            dpm.setLockTaskPackages(adminComponent, resolveDialerPackages())
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_FACTORY_RESET)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_UNINSTALL_APPS)
            Log.i(TAG, "Politiques initiales de provisioning configurées.")
        } catch (e: Exception) {
            Log.e(TAG, "Erreur setupInitialProvisioningPolicies: ${e.message}", e)
        }
    }

    /**
     * Configure les politiques Device Owner durcies : permissions auto-accordées,
     * GPS activé, Kiosk LockTask dynamique et restrictions antivol.
     */
    fun setupDeviceOwnerPolicies() {
        if (!isDeviceOwner()) {
            Log.d(TAG, "Mode Standard/Admin actif (non Device Owner).")
            return
        }

        try {
            try {
                dpm.setPermissionPolicy(adminComponent, DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT)
            } catch (pe: Exception) {
                Log.d(TAG, "setPermissionPolicy: ${pe.message}")
            }

            val perms = arrayOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                "android.permission.ACCESS_BACKGROUND_LOCATION",
                "android.permission.READ_PHONE_NUMBERS",
                "android.permission.POST_NOTIFICATIONS"
            )
            for (p in perms) {
                try {
                    dpm.setPermissionGrantState(adminComponent, context.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                } catch (pe: Exception) {
                    Log.d(TAG, "setPermissionGrantState $p: ${pe.message}")
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    dpm.setLocationEnabled(adminComponent, true)
                } catch (le: Exception) {
                    Log.d(TAG, "setLocationEnabled: ${le.message}")
                }
            }

            dpm.setLockTaskPackages(adminComponent, resolveDialerPackages())

            dpm.setLockTaskFeatures(adminComponent, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_FACTORY_RESET)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_SAFE_BOOT)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_UNINSTALL_APPS)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_ADD_USER)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_DEBUGGING_FEATURES)
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_USB_FILE_TRANSFER)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    dpm.setUserControlDisabledPackages(adminComponent, listOf(context.packageName))
                } catch (ue: Exception) {
                    Log.d(TAG, "setUserControlDisabledPackages: ${ue.message}")
                }
            }

            Log.i(TAG, "Politiques Device Owner durcies configurées avec succès.")
        } catch (e: Exception) {
            Log.e(TAG, "Erreur lors de la configuration des politiques Device Owner: ${e.message}", e)
        }
    }

    /**
     * Déclenche le verrouillage immédiat sur TOUT appareil Android :
     * - En mode Device Owner : LockTaskMode strict + barre de statut désactivée + LockScreenActivity
     * - En mode Standard / Device Admin : Overlay Kiosk plein écran + notification haute priorité + LockScreenActivity
     */
    fun lockDevice(reason: String, supportPhone: String) {
        val cleanReason = reason.ifBlank { "Échéance journalière dépassée" }
        val cleanSupport = supportPhone.ifBlank { NetworkConfig.getSupportPhone(context) }

        val prefs = context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("is_locked", true)
            .putString("lock_reason", cleanReason)
            .putString("support_phone", cleanSupport)
            .apply()

        if (isDeviceOwner()) {
            try {
                dpm.setLockTaskPackages(adminComponent, resolveDialerPackages())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    dpm.setStatusBarDisabled(adminComponent, true)
                }
            } catch (e: Exception) {
                Log.d(TAG, "lockDevice DO prep: ${e.message}")
            }
        } else if (LockOverlayManager.canDrawOverlays(context)) {
            LockOverlayManager.show(context, cleanReason, cleanSupport)
        }

        showFullScreenLockNotification(cleanReason, cleanSupport)

        try {
            val intent = Intent(context, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra("EXTRA_REASON", cleanReason)
                putExtra("EXTRA_SUPPORT_PHONE", cleanSupport)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startActivity direct warning: ${e.message}")
        }
        Log.i(TAG, "Verrouillage de l'appareil activé : $cleanReason")
    }

    private fun showFullScreenLockNotification(reason: String, supportPhone: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    LOCK_CHANNEL_ID,
                    "Verrouillage Flotte",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notification de verrouillage obligatoire"
                    setSound(null, null)
                    enableVibration(true)
                }
                nm.createNotificationChannel(channel)
            }

            val lockIntent = Intent(context, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra("EXTRA_REASON", reason)
                putExtra("EXTRA_SUPPORT_PHONE", supportPhone)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                lockIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, LOCK_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("TERMINAL BLOQUÉ - ÉCHÉANCE DÉPASSÉE")
                .setContentText("Motif : $reason")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setFullScreenIntent(pendingIntent, true)
                .setAutoCancel(false)
                .setOngoing(true)
                .build()

            nm.notify(LOCK_NOTIF_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "showFullScreenLockNotification: ${e.message}")
        }
    }

    /**
     * Déverrouille l'appareil :
     * Rétablit l'état normal, ferme l'overlay, réactive la barre de statut et quitte le mode Kiosk.
     */
    fun unlockDevice() {
        val prefs = context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("is_locked", false).apply()

        LockOverlayManager.hide(context)

        try {
            if (isDeviceOwner() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setStatusBarDisabled(adminComponent, false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "setStatusBarDisabled restore: ${e.message}")
        }

        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(LOCK_NOTIF_ID)
        } catch (e: Exception) {
            Log.d(TAG, "cancel lock notif: ${e.message}")
        }

        val intent = Intent("com.locker.agent.ACTION_UNLOCK").apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)

        try {
            val unlockIntent = Intent(context, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("EXTRA_UNLOCK", true)
            }
            context.startActivity(unlockIntent)
        } catch (e: Exception) {
            Log.w(TAG, "startActivity EXTRA_UNLOCK: ${e.message}")
        }

        Log.i(TAG, "Déverrouillage de l'appareil ordonné avec succès.")
    }

    /**
     * Révoque exclusivement sur ordre de l'administrateur tous les droits de LockER
     * (Device Owner, Device Admin, restrictions et verrouillages) afin de libérer l'appareil.
     */
    fun revokeAllRightsAndUnenroll() {
        val prefs = context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("admin_revocation_allowed", true)
            .putBoolean("rights_locked", false)
            .putBoolean("is_locked", false)
            .putBoolean("server_removed", true)
            .remove("device_auth_token")
            .apply()

        unlockDevice()

        if (isDeviceOwner()) {
            try {
                val restrictions = arrayOf(
                    UserManager.DISALLOW_FACTORY_RESET,
                    UserManager.DISALLOW_SAFE_BOOT,
                    UserManager.DISALLOW_UNINSTALL_APPS,
                    UserManager.DISALLOW_ADD_USER,
                    UserManager.DISALLOW_DEBUGGING_FEATURES,
                    UserManager.DISALLOW_USB_FILE_TRANSFER
                )
                for (r in restrictions) {
                    try {
                        dpm.clearUserRestriction(adminComponent, r)
                    } catch (_: Exception) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        dpm.setUserControlDisabledPackages(adminComponent, emptyList())
                    } catch (_: Exception) {
                    }
                }
                try {
                    dpm.setLockTaskPackages(adminComponent, emptyArray())
                } catch (_: Exception) {
                }
                @Suppress("DEPRECATION")
                dpm.clearDeviceOwnerApp(context.packageName)
                Log.i(TAG, "Device Owner libéré par l'administrateur.")
            } catch (e: Exception) {
                Log.e(TAG, "clearDeviceOwnerApp: ${e.message}", e)
            }
        } else if (isAdminActive()) {
            try {
                dpm.removeActiveAdmin(adminComponent)
                Log.i(TAG, "Device Admin révoqué par l'administrateur.")
            } catch (e: Exception) {
                Log.e(TAG, "removeActiveAdmin: ${e.message}", e)
            }
        }

        try {
            val wm = androidx.work.WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork("locker_offline_lease_check")
            wm.cancelUniqueWork("locker_service_watchdog")
            wm.cancelUniqueWork("locker_post_provisioning")
        } catch (_: Exception) {
        }

        try {
            context.stopService(Intent(context.applicationContext, com.locker.agent.service.LockerPersistentService::class.java))
        } catch (_: Exception) {
        }

        val revokedBroadcast = Intent("com.locker.agent.ACTION_RIGHTS_REVOKED").apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(revokedBroadcast)
        Log.i(TAG, "Révocation complète des droits LockER terminée.")
    }

    /**
     * Révoque les droits MDM/Admin puis déclenche la désinstallation système de LockER.
     */
    fun uninstallLockERApp() {
        revokeAllRightsAndUnenroll()
        val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${context.packageName}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel("locker_alert_channel", "Alertes LockER", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                context,
                1009,
                delIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, "locker_alert_channel")
                .setSmallIcon(android.R.drawable.ic_menu_delete)
                .setContentTitle("Désinstallation LockER ordonnée")
                .setContentText("Appuyez ici pour confirmer la suppression de LockER Agent.")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(9902, notif)
        } catch (e: Exception) {
            Log.d(TAG, "uninstall notif: ${e.message}")
        }
        try {
            context.startActivity(delIntent)
        } catch (e: Exception) {
            Log.w(TAG, "startActivity ACTION_DELETE: ${e.message}")
        }
    }

    fun triggerRingAlarm(reason: String) {
        showAdminMessage("🔔 ALERTE SONORE LOCKER", reason.ifBlank { "Signal d'alerte déclenché par l'administrateur." })
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(context, uri)
            ringtone?.play()
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    if (ringtone?.isPlaying == true) ringtone.stop()
                } catch (_: Exception) {
                }
            }, 10_000L)
        } catch (e: Exception) {
            Log.w(TAG, "triggerRingAlarm: ${e.message}")
        }
    }

    fun showAdminMessage(title: String, message: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel("locker_alert_channel", "Alertes LockER", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val notif = NotificationCompat.Builder(context, "locker_alert_channel")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title.ifBlank { "Message Administrateur LockER" })
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 10000).toInt() + 9000, notif)
        } catch (e: Exception) {
            Log.w(TAG, "showAdminMessage: ${e.message}")
        }
    }
}
