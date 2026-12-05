package com.locker.agent.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.locker.agent.LockerApp
import com.locker.agent.R
import com.locker.agent.manager.LockOverlayManager
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class LockScreenActivity : Activity() {

    private lateinit var tvReason: TextView
    private lateinit var btnPayNow: Button
    private lateinit var btnCallSupport: Button
    private lateinit var btnRefreshStatus: Button
    private lateinit var btnEmergencyCall: Button

    private var supportPhoneNumber: String = NetworkConfig.DEFAULT_SUPPORT_PHONE
    private var isUnlockedExplicitly = false
    private var allowDialerUntilElapsed: Long = 0L

    companion object {
        @Volatile
        var isForegroundVisible: Boolean = false
    }

    // Récepteur pour fermer l'activité dès la réception de l'ordre UNLOCK
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.i("LockScreen", "Broadcast ACTION_UNLOCK reçu !")
            performUnlock()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        if (intent?.getBooleanExtra("EXTRA_UNLOCK", false) == true || !prefs.getBoolean("is_locked", false)) {
            Log.i("LockScreen", "onNewIntent avec déverrouillage actif !")
            performUnlock()
            return
        }
        val reason = intent?.getStringExtra("EXTRA_REASON") ?: prefs.getString("lock_reason", null)
        if (!reason.isNullOrBlank()) {
            tvReason.text = "Motif : $reason"
        }
    }

    private fun performUnlock() {
        isUnlockedExplicitly = true
        allowDialerUntilElapsed = 0L
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("is_locked", false).apply()
        LockOverlayManager.hide(this)
        try {
            stopLockTask()
        } catch (e: Exception) {
            Log.w("LockScreen", "stopLockTask: ${e.message}")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        if (intent?.getBooleanExtra("EXTRA_UNLOCK", false) == true || !prefs.getBoolean("is_locked", false)) {
            performUnlock()
            return
        }

        // Configuration plein écran strict et au-dessus de l'écran de verrouillage standard
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_lock_screen)

        tvReason = findViewById(R.id.tvLockReason)
        btnPayNow = findViewById(R.id.btnPayNow)
        btnCallSupport = findViewById(R.id.btnCallSupport)
        btnRefreshStatus = findViewById(R.id.btnRefreshStatus)
        btnEmergencyCall = findViewById(R.id.btnEmergencyCall)

        val reason = intent.getStringExtra("EXTRA_REASON")
            ?: prefs.getString("lock_reason", "Paiement en retard de plus de 3 jours")
            ?: "Paiement en retard de plus de 3 jours"
        supportPhoneNumber = intent.getStringExtra("EXTRA_SUPPORT_PHONE")
            ?: prefs.getString("support_phone", null)
            ?: NetworkConfig.getSupportPhone(this)
        tvReason.text = "Motif : $reason"

        setupActions()

        // Activer LockTaskMode uniquement si l'application est Device Owner (évite le dialogue d'épinglage contournable)
        if (LockerApp.isDeviceOwner(this)) {
            try {
                startLockTask()
            } catch (e: Exception) {
                Log.w("LockScreen", "startLockTask warning: ${e.message}")
            }
        }

        val filter = IntentFilter("com.locker.agent.ACTION_UNLOCK")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(unlockReceiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        isForegroundVisible = true
        allowDialerUntilElapsed = 0L
        LockOverlayManager.clearDialerGrace()

        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("is_locked", false)) {
            performUnlock()
            return
        }

        if (!LockerApp.isDeviceOwner(this) && LockOverlayManager.canDrawOverlays(this)) {
            val reason = prefs.getString("lock_reason", "Échéance dépassée") ?: "Échéance dépassée"
            LockOverlayManager.show(this, reason, supportPhoneNumber)
        }
    }

    private fun openExternalDialer(uri: Uri) {
        try {
            allowDialerUntilElapsed = SystemClock.elapsedRealtime() + 45_000L
            LockOverlayManager.grantDialerGrace(this, 45_000L)
            val dialIntent = Intent(Intent.ACTION_DIAL, uri)
            startActivity(dialIntent)
        } catch (e: Exception) {
            allowDialerUntilElapsed = 0L
            LockOverlayManager.clearDialerGrace()
            Toast.makeText(this, "Composeur téléphonique indisponible.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupActions() {
        btnPayNow.setOnClickListener {
            val options = arrayOf(
                "🟡 MTN Mobile Money (*133#)",
                "🔵 Moov Money Bénin (*880#)",
                "📞 Contacter le Support pour Dépôt Direct"
            )
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Régulariser mon versement Mobile Money")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> openExternalDialer(Uri.parse("tel:" + Uri.encode("*133#")))
                        1 -> openExternalDialer(Uri.parse("tel:" + Uri.encode("*880#")))
                        2 -> openExternalDialer(Uri.parse("tel:$supportPhoneNumber"))
                    }
                }
                .setNegativeButton("Fermer", null)
                .show()
        }

        btnCallSupport.setOnClickListener {
            openExternalDialer(Uri.parse("tel:$supportPhoneNumber"))
        }

        btnEmergencyCall.setOnClickListener {
            openExternalDialer(Uri.parse("tel:112"))
        }

        OfflineUnlockPanelHelper.bind(
            rootView = findViewById(android.R.id.content),
            context = this,
            onUnlocked = { match ->
                Toast.makeText(
                    this@LockScreenActivity,
                    "✓ Déblocage hors-ligne validé (+${match.leaseHours}h) !",
                    Toast.LENGTH_LONG
                ).show()
                LockerPolicyManager(this@LockScreenActivity).unlockDevice()
                performUnlock()
            }
        )

        btnRefreshStatus.setOnClickListener {
            Toast.makeText(this, "Vérification auprès du serveur central...", Toast.LENGTH_SHORT).show()
            Thread {
                try {
                    val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                    val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
                    val imei = LockerApp.resolveDeviceImei(this@LockScreenActivity)
                    val token = prefs.getString("device_auth_token", "") ?: ""
                    val client = OkHttpClient()
                    val json = JSONObject().apply {
                        put("imei", imei)
                        put("android_id", androidId)
                        put("device_token", token)
                    }
                    val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    val request = Request.Builder()
                        .url(NetworkConfig.getHeartbeatUrl(this@LockScreenActivity))
                        .post(body)
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val respBody = response.body?.string() ?: ""
                            val respJson = JSONObject(respBody)
                            val isLocked = respJson.optBoolean("is_locked", true)
                            val leaseExp = respJson.optString("lease_expires_at", "")
                            val leaseRem = if (respJson.has("lease_remaining_seconds")) respJson.optLong("lease_remaining_seconds", -1L) else -1L
                            val returnedImei = respJson.optString("imei", "")
                            val returnedToken = respJson.optString("auth_token", "")
                            val editor = prefs.edit().putBoolean("server_removed", false)
                            if (returnedImei.isNotBlank()) editor.putString("assigned_imei", returnedImei)
                            if (returnedToken.isNotBlank()) editor.putString("device_auth_token", returnedToken)
                            editor.apply()
                            if (!isLocked) {
                                OfflineCrypto.syncLeaseFromServer(
                                    this@LockScreenActivity,
                                    leaseExp.ifBlank { null },
                                    if (leaseRem >= 0L) leaseRem else null
                                )
                            }
                            runOnUiThread {
                                if (!isLocked) {
                                    Toast.makeText(this@LockScreenActivity, "Déverrouillage validé par le serveur !", Toast.LENGTH_LONG).show()
                                    LockerPolicyManager(this@LockScreenActivity).unlockDevice()
                                    com.locker.agent.service.LockerPersistentService.reconnect(this@LockScreenActivity)
                                    performUnlock()
                                } else {
                                    Toast.makeText(this@LockScreenActivity, "Ce terminal est toujours marqué comme bloqué sur le serveur.", Toast.LENGTH_LONG).show()
                                }
                            }
                        } else {
                            runOnUiThread {
                                Toast.makeText(this@LockScreenActivity, "Serveur HTTP ${response.code}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@LockScreenActivity, "Impossible de joindre le serveur central.", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }
    }

    private fun bringBackIfStillLocked() {
        if (isFinishing || isDestroyed || isUnlockedExplicitly) return
        if (SystemClock.elapsedRealtime() < allowDialerUntilElapsed || LockOverlayManager.isDialerGraceActive()) return
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("is_locked", false)) {
            if (!LockerApp.isDeviceOwner(this) && LockOverlayManager.canDrawOverlays(this)) {
                val reason = prefs.getString("lock_reason", "Échéance dépassée") ?: "Échéance dépassée"
                LockOverlayManager.show(this, reason, supportPhoneNumber)
            }
            try {
                val intent = Intent(this, LockScreenActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                startActivity(intent)
            } catch (e: Exception) {
                Log.d("LockScreen", "bringBackIfStillLocked: ${e.message}")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Bloqué pour maintenir le Kiosk
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        bringBackIfStillLocked()
    }

    override fun onPause() {
        super.onPause()
        isForegroundVisible = false
        bringBackIfStillLocked()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            bringBackIfStillLocked()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_HOME || keyCode == KeyEvent.KEYCODE_APP_SWITCH) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        isForegroundVisible = false
        try {
            unregisterReceiver(unlockReceiver)
        } catch (e: Exception) {
            // Déjà désenregistré
        }
    }
}
