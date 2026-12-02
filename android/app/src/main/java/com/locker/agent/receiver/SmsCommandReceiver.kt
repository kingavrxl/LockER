package com.locker.agent.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.locker.agent.LockerApp
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto

/**
 * Récepteur de commandes SMS signées HMAC-SHA256 :
 * permet de verrouiller, déverrouiller ou prolonger un terminal Android
 * même lorsque le Wi-Fi et les données mobiles sont coupés (réseau GSM sans Internet).
 */
class SmsCommandReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SmsCommandReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (e: Exception) {
            Log.w(TAG, "getMessagesFromIntent: ${e.message}")
            return
        }
        if (messages.isNullOrEmpty()) return

        // Regrouper les SMS multi-segments par expéditeur
        val grouped = LinkedHashMap<String, StringBuilder>()
        for (sms in messages) {
            val sender = sms.originatingAddress ?: "unknown"
            val body = sms.messageBody ?: continue
            grouped.getOrPut(sender) { StringBuilder() }.append(body)
        }

        val appCtx = context.applicationContext
        val policyManager = LockerPolicyManager(appCtx)
        val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val supportPhone = NetworkConfig.getSupportPhone(appCtx)

        for ((_, builder) in grouped) {
            val fullText = builder.toString()
            val match = OfflineCrypto.verifyAndConsumeSmsCommand(appCtx, fullText) ?: continue

            Log.i(TAG, "Commande SMS authentifiée reçue : ${match.action} (#${match.counter}, arg=${match.arg})")
            LockerPersistentService.start(appCtx)

            when (match.action) {
                "LOCK" -> {
                    policyManager.lockDevice(
                        reason = "Verrouillage hors-ligne par SMS administrateur",
                        supportPhone = supportPhone
                    )
                }
                "UNLOCK" -> {
                    val hours = match.arg.toIntOrNull()?.takeIf { it > 0 } ?: 72
                    OfflineCrypto.extendLocalLease(appCtx, hours)
                    policyManager.unlockDevice()
                }
                "LEASE" -> {
                    val hours = match.arg.toIntOrNull()?.takeIf { it > 0 } ?: 72
                    OfflineCrypto.extendLocalLease(appCtx, hours)
                    if (prefs.getBoolean("is_locked", false)) {
                        policyManager.unlockDevice()
                    }
                }
                "ALARM" -> {
                    policyManager.triggerRingAlarm("Alerte sonore déclenchée par SMS administrateur")
                }
                "PING" -> {
                    LockerApp.syncWithCloudNow(appCtx, reEnroll = false)
                }
                "REVOKE" -> {
                    policyManager.revokeAllRightsAndUnenroll()
                }
            }
        }
    }
}
