package com.locker.agent.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.locker.agent.LockerApp
import com.locker.agent.manager.LockOverlayManager
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.ui.LockScreenActivity
import com.locker.agent.util.NetworkConfig
import com.locker.agent.worker.ServiceWatchdogWorker
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class LockerPersistentService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var policyManager: LockerPolicyManager
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // 0 pour maintien WebSocket infini
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private var activeWebSocket: WebSocket? = null
    @Volatile
    private var isWebSocketConnected = false
    @Volatile
    private var freshLocation: Pair<Double, Double>? = null
    private var lastLocationFixAttemptMs: Long = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("is_locked", false) && !LockOverlayManager.isDialerGraceActive()) {
                val reason = prefs.getString("lock_reason", "Échéance dépassée") ?: "Échéance dépassée"
                val support = prefs.getString("support_phone", NetworkConfig.getSupportPhone(applicationContext))
                    ?: NetworkConfig.getSupportPhone(applicationContext)
                if (!policyManager.isDeviceOwner() && LockOverlayManager.canDrawOverlays(applicationContext)) {
                    LockOverlayManager.show(applicationContext, reason, support)
                }
                ensureLockScreenVisible(reason)
            }
        }
    }

    companion object {
        private const val TAG = "LockerDaemon"
        private const val NOTIF_CHANNEL_ID = "locker_service_channel"
        private const val NOTIF_ID = 8888
        const val ACTION_STATUS_UPDATED = "com.locker.agent.STATUS_UPDATED"
        const val ACTION_RECONNECT_WS = "com.locker.agent.RECONNECT_WS"

        fun start(context: Context) {
            val appCtx = context.applicationContext
            try {
                val intent = Intent(appCtx, LockerPersistentService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "startForegroundService différé ($e), planification watchdog WorkManager.")
                try {
                    val req = OneTimeWorkRequestBuilder<ServiceWatchdogWorker>()
                        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                        .build()
                    WorkManager.getInstance(appCtx).enqueueUniqueWork(
                        "locker_service_immediate_kick",
                        ExistingWorkPolicy.REPLACE,
                        req
                    )
                } catch (_: Exception) {
                }
            }
        }

        fun reconnect(context: Context) {
            val appCtx = context.applicationContext
            try {
                val intent = Intent(appCtx, LockerPersistentService::class.java).apply {
                    action = ACTION_RECONNECT_WS
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (e: Exception) {
                start(appCtx)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            policyManager = LockerPolicyManager(this)
            createNotificationChannel()

            val notification = buildForegroundNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }

            if (policyManager.isDeviceOwner() && LockerApp.isDeviceProvisioned(this)) {
                policyManager.setupDeviceOwnerPolicies()
            }

            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenReceiver, screenFilter, ContextCompat.RECEIVER_EXPORTED)

            startCloudWebSocketConnection()
            startPeriodicHeartbeatLoop()
            startLockWatchdogLoop()
            Log.i(TAG, "LockerPersistentService actif en premier plan permanent (100% Native Cloud Push).")
        } catch (e: Exception) {
            Log.e(TAG, "Erreur critique dans onCreate service: ${e.message}", e)
        }
    }

    private fun updateWsState(connected: Boolean) {
        isWebSocketConnected = connected
        getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("ws_connected", connected)
            .apply()
        sendBroadcast(Intent(ACTION_STATUS_UPDATED).setPackage(packageName))
    }

    private fun startCloudWebSocketConnection() {
        serviceScope.launch {
            while (isActive) {
                try {
                    val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                    if (prefs.getBoolean("server_removed", false)) {
                        updateWsState(false)
                        delay(15000)
                        continue
                    }

                    var token = prefs.getString("device_auth_token", "") ?: ""
                    if (token.isBlank()) {
                        val reg = LockerApp.registerDeviceSync(applicationContext)
                        token = reg.authToken
                        if (!reg.success || token.isBlank()) {
                            updateWsState(false)
                            delay(6000)
                            continue
                        }
                    }

                    val imei = LockerApp.resolveDeviceImei(applicationContext)
                    val wsUrl = NetworkConfig.getWebSocketUrl(applicationContext, imei, token)

                    Log.i(TAG, "Connexion WebSocket Cloud vers : $wsUrl")
                    val request = Request.Builder().url(wsUrl).build()
                    var socketAlive = true

                    val listener = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            activeWebSocket = webSocket
                            updateWsState(true)
                            Log.i(TAG, "✓ Liaison WebSocket Cloud sub-50ms établie avec succès !")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            try {
                                val json = JSONObject(text)
                                val action = json.optString("action")
                                val reason = json.optString("reason", "Action administrative Cloud")
                                val supportPhone = json.optString("support_phone", NetworkConfig.getSupportPhone(applicationContext))

                                when (action) {
                                    "LOCK" -> {
                                        Log.w(TAG, "Ordre LOCK direct sub-50ms reçu !")
                                        policyManager.lockDevice(reason, supportPhone)
                                    }
                                    "UNLOCK" -> {
                                        Log.i(TAG, "Ordre UNLOCK direct sub-50ms reçu !")
                                        policyManager.unlockDevice()
                                    }
                                    "RENEW_LEASE" -> {
                                        val leaseExpiry = json.optString("lease_expires_at", "")
                                        if (leaseExpiry.isNotBlank()) {
                                            prefs.edit().putString("lease_expires_at", leaseExpiry).apply()
                                            Log.i(TAG, "Bail local prolongé : $leaseExpiry")
                                        }
                                    }
                                    "REVOKE_RIGHTS" -> {
                                        Log.w(TAG, "Ordre REVOKE_RIGHTS reçu de l'administrateur !")
                                        policyManager.revokeAllRightsAndUnenroll()
                                        stopSelf()
                                    }
                                    "UNINSTALL_APP" -> {
                                        Log.w(TAG, "Ordre UNINSTALL_APP reçu de l'administrateur !")
                                        policyManager.uninstallLockERApp()
                                        stopSelf()
                                    }
                                    "PING_GPS", "SYNC_NOW" -> {
                                        Log.i(TAG, "Ordre $action reçu : actualisation GPS & télémétrie !")
                                        requestSingleLocationIfNeeded(force = true)
                                        LockerApp.syncWithCloudNow(applicationContext)
                                    }
                                    "RING_ALARM" -> {
                                        val msg = json.optString("message", "Localisation sonore déclenchée par l'administrateur.")
                                        policyManager.triggerRingAlarm(msg)
                                    }
                                    "SHOW_MESSAGE" -> {
                                        val title = json.optString("title", "Message LockER Admin")
                                        val msg = json.optString("message", "Veuillez contacter votre gestionnaire de flotte.")
                                        policyManager.showAdminMessage(title, msg)
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Erreur parsing message WebSocket: ${e.message}")
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            socketAlive = false
                            updateWsState(false)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            socketAlive = false
                            updateWsState(false)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            socketAlive = false
                            updateWsState(false)
                            if (response?.code == 403 || response?.code == 404) {
                                prefs.edit().remove("device_auth_token").apply()
                            }
                            Log.d(TAG, "Déconnexion WebSocket Cloud : ${t.message}. Reconnexion automatique...")
                        }
                    }

                    activeWebSocket = client.newWebSocket(request, listener)

                    while (isActive && socketAlive) {
                        delay(5000)
                    }
                } catch (e: Exception) {
                    updateWsState(false)
                    Log.d(TAG, "Erreur boucle WebSocket: ${e.message}")
                }

                delay(5000)
            }
        }
    }

    private fun startPeriodicHeartbeatLoop() {
        serviceScope.launch {
            while (isActive) {
                try {
                    val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                    if (!prefs.getBoolean("server_removed", false)) {
                        requestSingleLocationIfNeeded()

                        val imei = LockerApp.resolveDeviceImei(applicationContext)
                        val token = prefs.getString("device_auth_token", "") ?: ""
                        if (token.isBlank()) {
                            LockerApp.registerDeviceSync(applicationContext)
                        } else {
                            val telemetry = LockerApp.collectTelemetry(applicationContext)
                            val activeLat = telemetry.latitude ?: freshLocation?.first
                            val activeLon = telemetry.longitude ?: freshLocation?.second
                            val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""

                            val json = JSONObject().apply {
                                put("imei", imei)
                                put("android_id", androidId)
                                put("device_token", token)
                                put("device_mode", telemetry.deviceMode)
                                put("permissions_granted", LockerApp.areAllPermissionsGranted(applicationContext))
                                put("battery_level", telemetry.batteryLevel)
                                put("is_network_connected", telemetry.isNetworkConnected)
                                telemetry.networkOperator?.let { put("network_operator", it) }
                                telemetry.wifiSsid?.let { put("wifi_ssid", it) }
                                telemetry.localIp?.let { put("ip_address", it) }
                                if (activeLat != null && activeLon != null) {
                                    put("latitude", activeLat)
                                    put("longitude", activeLon)
                                }
                            }

                            val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                            val request = Request.Builder()
                                .url(NetworkConfig.getHeartbeatUrl(applicationContext))
                                .post(body)
                                .build()

                            client.newCall(request).execute().use { response ->
                                if (response.isSuccessful) {
                                    val responseBody = response.body?.string()
                                    if (!responseBody.isNullOrBlank()) {
                                        val respJson = JSONObject(responseBody)
                                        val uninstallReq = respJson.optBoolean("uninstall_requested", false)
                                        if (uninstallReq) {
                                            Log.w(TAG, "Désinstallation ordonnée confirmée par le serveur !")
                                            policyManager.uninstallLockERApp()
                                            stopSelf()
                                            return@use
                                        }
                                        val rightsRevoked = respJson.optBoolean("rights_revoked", false)
                                        if (rightsRevoked) {
                                            Log.w(TAG, "Révocation des droits confirmée par le serveur !")
                                            policyManager.revokeAllRightsAndUnenroll()
                                            stopSelf()
                                            return@use
                                        }
                                        val isLockedOnServer = respJson.optBoolean("is_locked", false)
                                        val lockReason = respJson.optString("lock_reason", "Échéance journalière dépassée (≥ 3 jours)")
                                        val supportPhone = respJson.optString("support_phone", NetworkConfig.getSupportPhone(applicationContext))
                                        val leaseExpires = respJson.optString("lease_expires_at", "")
                                        val returnedImei = respJson.optString("imei", "")
                                        val returnedToken = respJson.optString("auth_token", "")
                                        val isCurrentlyLocked = prefs.getBoolean("is_locked", false)

                                        val editor = prefs.edit()
                                        if (returnedImei.isNotBlank()) editor.putString("assigned_imei", returnedImei)
                                        if (returnedToken.isNotBlank() && returnedToken != token) editor.putString("device_auth_token", returnedToken)
                                        if (leaseExpires.isNotBlank()) editor.putString("lease_expires_at", leaseExpires)
                                        editor.apply()

                                        if (isLockedOnServer) {
                                            if (!isCurrentlyLocked) {
                                                Log.w(TAG, "VERROUILLAGE CONFIRMÉ PAR LE SERVEUR CLOUD")
                                                policyManager.lockDevice(reason = lockReason, supportPhone = supportPhone)
                                            }
                                            if (!LockOverlayManager.isDialerGraceActive()) {
                                                if (!policyManager.isDeviceOwner() && LockOverlayManager.canDrawOverlays(applicationContext)) {
                                                    LockOverlayManager.show(applicationContext, lockReason, supportPhone)
                                                }
                                                ensureLockScreenVisible(lockReason)
                                            }
                                        } else if (isCurrentlyLocked) {
                                            Log.i(TAG, "DÉVERROUILLAGE CONFIRMÉ PAR LE SERVEUR CLOUD")
                                            policyManager.unlockDevice()
                                        }
                                    }
                                } else if (response.code == 404) {
                                    Log.w(TAG, "Terminal supprimé côté serveur (404). Attente de ré-enrôlement.")
                                    prefs.edit()
                                        .remove("device_auth_token")
                                        .remove("assigned_imei")
                                        .putBoolean("server_removed", true)
                                        .apply()
                                    activeWebSocket?.close(1000, "Device removed")
                                    updateWsState(false)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Ping heartbeat HTTP exception: ${e.message}")
                }

                val interval = if (isWebSocketConnected) 45000L else 15000L
                delay(interval)
            }
        }
    }

    private fun startLockWatchdogLoop() {
        serviceScope.launch {
            while (isActive) {
                val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                val isLocked = prefs.getBoolean("is_locked", false)
                if (isLocked && !LockOverlayManager.isDialerGraceActive()) {
                    val reason = prefs.getString("lock_reason", "Échéance dépassée") ?: "Échéance dépassée"
                    val support = prefs.getString("support_phone", NetworkConfig.getSupportPhone(applicationContext))
                        ?: NetworkConfig.getSupportPhone(applicationContext)
                    if (!policyManager.isDeviceOwner() && LockOverlayManager.canDrawOverlays(applicationContext)) {
                        LockOverlayManager.show(applicationContext, reason, support)
                    }
                    if (!LockScreenActivity.isForegroundVisible) {
                        ensureLockScreenVisible(reason)
                    }
                    delay(1500)
                } else {
                    delay(5000)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestSingleLocationIfNeeded(force: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastLocationFixAttemptMs < 30_000L) return
        lastLocationFixAttemptMs = nowMs

        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            for (provider in providers) {
                if (!try { lm.isProviderEnabled(provider) } catch (_: Exception) { false }) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(this)) { loc ->
                            if (loc != null) {
                                freshLocation = Pair(loc.latitude, loc.longitude)
                            }
                        }
                    } catch (_: Exception) {
                    }
                } else {
                    @Suppress("DEPRECATION")
                    try {
                        lm.requestSingleUpdate(provider, object : LocationListener {
                            override fun onLocationChanged(location: Location) {
                                freshLocation = Pair(location.latitude, location.longitude)
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                            override fun onProviderEnabled(provider: String) {}
                            override fun onProviderDisabled(provider: String) {}
                        }, Looper.getMainLooper())
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "requestSingleLocationIfNeeded: ${e.message}")
        }
    }

    private fun ensureLockScreenVisible(reason: String) {
        try {
            val intent = Intent(this, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra("EXTRA_REASON", reason)
                putExtra("EXTRA_SUPPORT_PHONE", NetworkConfig.getSupportPhone(applicationContext))
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "ensureLockScreenVisible: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RECONNECT_WS) {
            try {
                activeWebSocket?.close(1000, "Reconnect requested")
            } catch (_: Exception) {
            }
            updateWsState(false)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                "Service de Protection LockER",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Maintient la protection antivol et la liaison avec la flotte en arrière-plan"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("LockER MDM Enterprise")
            .setContentText("Liaison Cloud Directe sub-50ms active")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        serviceScope.cancel()
        try {
            activeWebSocket?.close(1000, "Service destroyed")
        } catch (_: Exception) {
        }
        updateWsState(false)
        LockerApp.scheduleBackgroundWorkers(applicationContext)
    }
}
