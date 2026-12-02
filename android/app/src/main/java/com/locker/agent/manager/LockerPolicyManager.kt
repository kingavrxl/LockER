package com.locker.agent.manager

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.locker.agent.receiver.LockerDeviceAdminReceiver
import com.locker.agent.ui.LockScreenActivity
import com.locker.agent.ui.RemoteAlertActivity
import com.locker.agent.util.NetworkConfig

class LockerPolicyManager(private val context: Context) {

    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val adminComponent = LockerDeviceAdminReceiver.getComponentName(context)

    companion object {
        private const val TAG = "LockerPolicyManager"
        private const val LOCK_CHANNEL_ID = "locker_lock_channel"
        private const val ALERT_CHANNEL_ID = "locker_alert_channel"
        private const val LOCK_NOTIF_ID = 9999
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeRingtone: Ringtone? = null
        @Volatile
        private var stopAlarmRunnable: Runnable? = null

        fun stopRingAlarm(context: Context? = null) {
            try {
                stopAlarmRunnable?.let { mainHandler.removeCallbacks(it) }
                stopAlarmRunnable = null
            } catch (_: Exception) {
            }
            try {
                activeRingtone?.let {
                    if (it.isPlaying) it.stop()
                }
            } catch (_: Exception) {
            }
            activeRingtone = null
            if (context != null) {
                try {
                    val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                        vm?.defaultVibrator
                    } else {
                        @Suppress("DEPRECATION")
                        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    }
                    vib?.cancel()
                } catch (_: Exception) {
                }
            }
        }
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
                "android.permission.POST_NOTIFICATIONS",
                Manifest.permission.RECEIVE_SMS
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
                "android.permission.POST_NOTIFICATIONS",
                Manifest.permission.RECEIVE_SMS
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
            dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_DATE_TIME)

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
            .commit()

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
        prefs.edit().putBoolean("is_locked", false).commit()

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
     * (Device Owner, Device Admin, restrictions et verrouillages) tout en conservant
     * la liaison serveur active afin que les commandes ultérieures (ex: Désinstaller) fonctionnent.
     */
    fun revokeAllRightsAndUnenroll() {
        val prefs = context.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("admin_revocation_allowed", true)
            .putBoolean("rights_locked", false)
            .putBoolean("is_locked", false)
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
                    UserManager.DISALLOW_USB_FILE_TRANSFER,
                    UserManager.DISALLOW_CONFIG_DATE_TIME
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

        val revokedBroadcast = Intent("com.locker.agent.ACTION_RIGHTS_REVOKED").apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(revokedBroadcast)
        Log.i(TAG, "Révocation complète des droits LockER terminée (liaison distante maintenue).")
    }

    /**
     * Révoque les droits MDM/Admin, attend la libération effective par Android, puis
     * affiche l'invitation système et la bannière/activité de désinstallation de LockER.
     */
    fun uninstallLockERApp() {
        val appCtx = context.applicationContext
        revokeAllRightsAndUnenroll()

        Thread {
            // Laisser Android finaliser la suppression Device Admin avant ACTION_DELETE
            var attempts = 0
            while ((isDeviceOwner() || isAdminActive()) && attempts < 10) {
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    break
                }
                attempts++
            }
            try {
                Thread.sleep(350)
            } catch (_: InterruptedException) {
            }

            val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${appCtx.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }

            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(ALERT_CHANNEL_ID, "Alertes LockER", NotificationManager.IMPORTANCE_HIGH)
                    nm.createNotificationChannel(ch)
                }
                val pi = PendingIntent.getActivity(
                    appCtx,
                    1009,
                    delIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_delete)
                    .setContentTitle("Désinstallation LockER ordonnée")
                    .setContentText("Appuyez ici pour désinstaller LockER Agent.")
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setFullScreenIntent(pi, true)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                nm.notify(9902, notif)
            } catch (e: Exception) {
                Log.d(TAG, "uninstall notif: ${e.message}")
            }

            LockOverlayManager.showAdminBanner(
                context = appCtx,
                title = "🗑️ Désinstallation LockER ordonnée",
                message = "Les droits d'administration ont été libérés. Appuyez ci-dessous pour supprimer l'application.",
                accentHex = "#EF4444",
                primaryButtonLabel = "Désinstaller maintenant"
            ) {
                try {
                    appCtx.startActivity(delIntent)
                } catch (e: Exception) {
                    Log.w(TAG, "overlay ACTION_DELETE: ${e.message}")
                }
            }

            try {
                appCtx.startActivity(
                    RemoteAlertActivity.createIntent(
                        appCtx,
                        RemoteAlertActivity.MODE_UNINSTALL,
                        "Désinstallation ordonnée par l'administrateur",
                        "Les droits LockER ont été révoqués. Confirmez la désinstallation de l'application sur cet appareil."
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "RemoteAlertActivity uninstall: ${e.message}")
                try {
                    appCtx.startActivity(delIntent)
                } catch (e2: Exception) {
                    Log.w(TAG, "startActivity ACTION_DELETE fallback: ${e2.message}")
                }
            }
        }.start()
    }

    fun triggerRingAlarm(reason: String) {
        val appCtx = context.applicationContext
        val cleanReason = reason.ifBlank { "Localisation sonore déclenchée par l'administrateur." }
        stopRingAlarm(appCtx)

        try {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                val curVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
                val targetVol = maxOf(curVol, (maxVol * 85) / 100)
                am.setStreamVolume(AudioManager.STREAM_ALARM, targetVol, 0)
            }
        } catch (e: Exception) {
            Log.d(TAG, "AudioManager boost: ${e.message}")
        }

        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(appCtx, uri)
            if (ringtone != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    ringtone.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ringtone.isLooping = true
                }
                activeRingtone = ringtone
                ringtone.play()
            }
        } catch (e: Exception) {
            Log.w(TAG, "triggerRingAlarm: ${e.message}")
        }

        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null && vib.hasVibrator()) {
                val pattern = longArrayOf(0, 600, 300, 600, 300)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(pattern, 0)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "vibrator alarm: ${e.message}")
        }

        val stopper = Runnable {
            stopRingAlarm(appCtx)
            LockOverlayManager.hideAdminBanner(appCtx)
        }
        stopAlarmRunnable = stopper
        mainHandler.postDelayed(stopper, 25_000L)

        showAdminAlertUi(
            mode = RemoteAlertActivity.MODE_ALARM,
            title = "🔔 ALERTE SONORE LOCKER",
            message = cleanReason,
            accentHex = "#F59E0B",
            buttonLabel = "🔇 Arrêter l'alarme"
        ) {
            stopRingAlarm(appCtx)
        }
    }

    fun showAdminMessage(title: String, message: String) {
        val cleanTitle = title.ifBlank { "Message Administrateur LockER" }
        val cleanMsg = message.ifBlank { "Veuillez contacter votre gestionnaire de flotte." }
        showAdminAlertUi(
            mode = RemoteAlertActivity.MODE_MESSAGE,
            title = cleanTitle,
            message = cleanMsg,
            accentHex = "#10B981",
            buttonLabel = "✓ J'ai lu"
        )
    }

    private fun showAdminAlertUi(
        mode: String,
        title: String,
        message: String,
        accentHex: String,
        buttonLabel: String,
        onOverlayAction: (() -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val alertIntent = RemoteAlertActivity.createIntent(appCtx, mode, title, message)

        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(ALERT_CHANNEL_ID, "Alertes LockER", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                appCtx,
                (System.currentTimeMillis() % 10000).toInt() + 2000,
                alertIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 10000).toInt() + 9000, notif)
        } catch (e: Exception) {
            Log.w(TAG, "showAdminAlertUi notif: ${e.message}")
        }

        LockOverlayManager.showAdminBanner(
            context = appCtx,
            title = title,
            message = message,
            accentHex = accentHex,
            primaryButtonLabel = buttonLabel,
            onPrimaryClick = onOverlayAction
        )

        try {
            val uiBroadcast = Intent("com.locker.agent.ACTION_ADMIN_ALERT").apply {
                setPackage(appCtx.packageName)
                putExtra("mode", mode)
                putExtra("title", title)
                putExtra("message", message)
            }
            appCtx.sendBroadcast(uiBroadcast)
        } catch (_: Exception) {
        }

        try {
            appCtx.startActivity(alertIntent)
        } catch (e: Exception) {
            Log.d(TAG, "RemoteAlertActivity start: ${e.message}")
        }
    }
}
