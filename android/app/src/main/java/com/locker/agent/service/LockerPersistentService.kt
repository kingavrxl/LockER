package com.locker.agent.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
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
import com.locker.agent.receiver.SmsCommandReceiver
import com.locker.agent.ui.LockScreenActivity
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto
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
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private var activeWebSocket: WebSocket? = null
    @Volatile
    private var isWebSocketConnected = false
    @Volatile
    private var freshLocation: Pair<Double, Double>? = null
    private var lastLocationFixAttemptMs: Long = 0L
    private val processedCommandIds = LinkedHashSet<Long>()
    private val smsCommandReceiver = SmsCommandReceiver()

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

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (hasFine || hasCoarse) {
                fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            try {
                startForeground(NOTIF_ID, notification, fgType)
            } catch (e: Exception) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            policyManager = LockerPolicyManager(this)
            createNotificationChannel()
            startForegroundCompat(buildForegroundNotification())

            if (policyManager.isDeviceOwner() && LockerApp.isDeviceProvisioned(this)) {
                policyManager.setupDeviceOwnerPolicies()
            }

            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenReceiver, screenFilter, ContextCompat.RECEIVER_EXPORTED)

            val smsFilter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
                priority = 999
            }
            ContextCompat.registerReceiver(this, smsCommandReceiver, smsFilter, ContextCompat.RECEIVER_EXPORTED)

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

    private fun markCommandProcessedIfNew(commandId: Long): Boolean {
        if (commandId <= 0L) return true
        synchronized(processedCommandIds) {
            if (processedCommandIds.contains(commandId)) {
                return false
            }
            processedCommandIds.add(commandId)
            if (processedCommandIds.size > 150) {
                val first = processedCommandIds.firstOrNull()
                if (first != null) processedCommandIds.remove(first)
            }
            return true
        }
    }

    private fun handleServerCommand(json: JSONObject) {
        val action = json.optString("action")
        if (action.isBlank()) return

        val commandId = json.optLong("command_id", -1L)
        if (!markCommandProcessedIfNew(commandId)) {
            Log.d(TAG, "Commande #$commandId ($action) déjà exécutée — ignorée.")
            return
        }

        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val reason = json.optString("reason", "Action administrative Cloud")
        val supportPhone = json.optString("support_phone", NetworkConfig.getSupportPhone(applicationContext))

        when (action) {
            "LOCK" -> {
                Log.w(TAG, "Ordre LOCK reçu (cmd=#$commandId) !")
                policyManager.lockDevice(reason, supportPhone)
            }
            "UNLOCK" -> {
                Log.i(TAG, "Ordre UNLOCK reçu (cmd=#$commandId) !")
                val leaseExpiry = json.optString("lease_expires_at", "")
                val remSec = if (json.has("lease_remaining_seconds")) json.optLong("lease_remaining_seconds", -1L) else -1L
                OfflineCrypto.syncLeaseFromServer(
                    applicationContext,
                    leaseExpiry.ifBlank { null },
                    if (remSec >= 0L) remSec else null
                )
                policyManager.unlockDevice()
            }
            "RENEW_LEASE" -> {
                val leaseExpiry = json.optString("lease_expires_at", "")
                val remSec = if (json.has("lease_remaining_seconds")) json.optLong("lease_remaining_seconds", -1L) else -1L
                OfflineCrypto.syncLeaseFromServer(
                    applicationContext,
                    leaseExpiry.ifBlank { null },
                    if (remSec >= 0L) remSec else null
                )
                Log.i(TAG, "Bail local prolongé : $leaseExpiry")
            }
            "REVOKE_RIGHTS" -> {
                Log.w(TAG, "Ordre REVOKE_RIGHTS reçu (cmd=#$commandId) !")
                policyManager.revokeAllRightsAndUnenroll()
            }
            "UNINSTALL_APP" -> {
                Log.w(TAG, "Ordre UNINSTALL_APP reçu (cmd=#$commandId) !")
                prefs.edit().putLong("last_uninstall_prompt_ms", System.currentTimeMillis()).apply()
                policyManager.uninstallLockERApp()
            }
            "PING_GPS" -> {
                Log.i(TAG, "Ordre PING_GPS reçu (cmd=#$commandId) : acquisition GPS active + envoi immédiat !")
                requestSingleLocationIfNeeded(force = true, uploadImmediately = true)
            }
            "SYNC_NOW" -> {
                Log.i(TAG, "Ordre SYNC_NOW reçu (cmd=#$commandId) : synchronisation & GPS !")
                requestSingleLocationIfNeeded(force = true, uploadImmediately = true)
                LockerApp.syncWithCloudNow(applicationContext, reEnroll = false)
            }
            "RING_ALARM" -> {
                val msg = json.optString("message", "Localisation sonore déclenchée par l'administrateur.")
                policyManager.triggerRingAlarm(msg)
            }
            "SHOW_MESSAGE" -> {
                val title = json.optString("title", "Message Administrateur LockER")
                val msg = json.optString("message", "Veuillez contacter votre gestionnaire de flotte.")
                policyManager.showAdminMessage(title, msg)
            }
        }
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
                                val cmdId = json.optLong("command_id", -1L)
                                if (cmdId > 0L) {
                                    try {
                                        webSocket.send("""{"type":"cmd_ack","command_id":$cmdId}""")
                                    } catch (_: Exception) {
                                    }
                                }
                                if (json.has("action")) {
                                    handleServerCommand(json)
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

                    val ws = client.newWebSocket(request, listener)
                    activeWebSocket = ws

                    var elapsedMs = 0L
                    while (isActive && socketAlive) {
                        delay(5000)
                        elapsedMs += 5000
                        if (elapsedMs >= 20_000L && socketAlive) {
                            elapsedMs = 0L
                            val pingOk = try {
                                ws.send("""{"type":"ping"}""")
                            } catch (_: Exception) {
                                false
                            }
                            if (!pingOk) {
                                socketAlive = false
                                updateWsState(false)
                            }
                        }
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
                        requestSingleLocationIfNeeded(force = false, uploadImmediately = false)

                        val imei = LockerApp.resolveDeviceImei(applicationContext)
                        val token = prefs.getString("device_auth_token", "") ?: ""
                        if (token.isBlank()) {
                            LockerApp.registerDeviceSync(applicationContext)
                        } else {
                            val telemetry = LockerApp.collectTelemetry(applicationContext)
                            val activeLat = telemetry.latitude ?: freshLocation?.first
                            val activeLon = telemetry.longitude ?: freshLocation?.second
                            val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
                            val simPhone = LockerApp.resolveSimPhoneNumber(applicationContext)
                            val localOfflineCounter = prefs.getLong("offline_code_counter", 0L)

                            val json = JSONObject().apply {
                                put("imei", imei)
                                put("android_id", androidId)
                                put("device_token", token)
                                put("app_version", LockerApp.APP_VERSION)
                                put("device_mode", telemetry.deviceMode)
                                put("permissions_granted", LockerApp.areAllPermissionsGranted(applicationContext))
                                put("battery_level", telemetry.batteryLevel)
                                put("is_network_connected", telemetry.isNetworkConnected)
                                put("offline_code_counter", localOfflineCounter)
                                simPhone?.let { put("phone_number", it) }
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

                                        // 1. Exécuter d'abord toute file de commandes en attente (y compris PING_GPS, RING_ALARM, SHOW_MESSAGE, SYNC_NOW, UNINSTALL_APP, REVOKE_RIGHTS)
                                        val pending = respJson.optJSONArray("pending_commands")
                                        var handledUninstallInQueue = false
                                        if (pending != null) {
                                            for (i in 0 until pending.length()) {
                                                val cmdObj = pending.optJSONObject(i) ?: continue
                                                if (cmdObj.optString("action") == "UNINSTALL_APP") {
                                                    handledUninstallInQueue = true
                                                }
                                                handleServerCommand(cmdObj)
                                            }
                                        }

                                        val uninstallReq = respJson.optBoolean("uninstall_requested", false)
                                        if (uninstallReq && !handledUninstallInQueue) {
                                            val lastPromptMs = prefs.getLong("last_uninstall_prompt_ms", 0L)
                                            if (System.currentTimeMillis() - lastPromptMs > 45_000L) {
                                                Log.w(TAG, "Désinstallation ordonnée confirmée par le serveur (fallback heartbeat) !")
                                                prefs.edit().putLong("last_uninstall_prompt_ms", System.currentTimeMillis()).apply()
                                                policyManager.uninstallLockERApp()
                                            }
                                        }

                                        val rightsRevoked = respJson.optBoolean("rights_revoked", false)
                                        val alreadyRevokedLocally = prefs.getBoolean("admin_revocation_allowed", false) &&
                                            !policyManager.isDeviceOwner() && !policyManager.isAdminActive()
                                        if (rightsRevoked && !alreadyRevokedLocally) {
                                            Log.w(TAG, "Révocation des droits confirmée par le serveur !")
                                            policyManager.revokeAllRightsAndUnenroll()
                                        }

                                        val isLockedOnServer = respJson.optBoolean("is_locked", false)
                                        val lockReason = respJson.optString("lock_reason", "Échéance journalière dépassée (≥ 3 jours)")
                                        val supportPhone = respJson.optString("support_phone", NetworkConfig.getSupportPhone(applicationContext))
                                        val leaseExpires = respJson.optString("lease_expires_at", "")
                                        val leaseRemSec = if (respJson.has("lease_remaining_seconds")) respJson.optLong("lease_remaining_seconds", -1L) else -1L
                                        val returnedImei = respJson.optString("imei", "")
                                        val returnedToken = respJson.optString("auth_token", "")
                                        val isCurrentlyLocked = prefs.getBoolean("is_locked", false)

                                        if (returnedToken.isNotBlank() && returnedToken != token) {
                                            OfflineCrypto.resetCountersForNewToken(applicationContext)
                                        }

                                        val editor = prefs.edit()
                                        if (returnedImei.isNotBlank()) editor.putString("assigned_imei", returnedImei)
                                        if (returnedToken.isNotBlank() && returnedToken != token) editor.putString("device_auth_token", returnedToken)
                                        editor.apply()

                                        if (!rightsRevoked && !isLockedOnServer && (leaseExpires.isNotBlank() || leaseRemSec >= 0L)) {
                                            OfflineCrypto.syncLeaseFromServer(
                                                applicationContext,
                                                leaseExpires.ifBlank { null },
                                                if (leaseRemSec >= 0L) leaseRemSec else null
                                            )
                                        }

                                        if (!rightsRevoked && isLockedOnServer) {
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
                                        } else if (isCurrentlyLocked && !isLockedOnServer) {
                                            Log.i(TAG, "DÉVERROUILLAGE CONFIRMÉ PAR LE SERVEUR CLOUD")
                                            policyManager.unlockDevice()
                                        }
                                    }
                                } else if (response.code == 404) {
                                    val isCurrentlyLocked = prefs.getBoolean("is_locked", false)
                                    Log.w(TAG, "Terminal supprimé côté serveur (404). Locked=$isCurrentlyLocked")
                                    val editor = prefs.edit()
                                        .remove("device_auth_token")
                                        .remove("assigned_imei")
                                    if (!isCurrentlyLocked) {
                                        editor.putBoolean("server_removed", true)
                                    }
                                    editor.apply()
                                    activeWebSocket?.close(1000, "Device removed")
                                    updateWsState(false)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Ping heartbeat HTTP exception: ${e.message}")
                }

                val interval = if (isWebSocketConnected) 25000L else 12000L
                delay(interval)
            }
        }
    }

    private fun startLockWatchdogLoop() {
        serviceScope.launch {
            while (isActive) {
                val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                var isLocked = prefs.getBoolean("is_locked", false)
                if (!isLocked && OfflineCrypto.isLocalLeaseExpired(applicationContext)) {
                    Log.w(TAG, "Bail hors-ligne expiré ou horloge altérée -> verrouillage automatique local !")
                    policyManager.lockDevice(
                        reason = "Bail hors-ligne expiré — Reconnexion Internet ou code hors-ligne requis",
                        supportPhone = NetworkConfig.getSupportPhone(applicationContext)
                    )
                    isLocked = true
                }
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
    private fun requestSingleLocationIfNeeded(force: Boolean = false, uploadImmediately: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastLocationFixAttemptMs < 30_000L) return
        lastLocationFixAttemptMs = nowMs

        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasFine && !hasCoarse) {
                Log.w(TAG, "Permission localisation non accordée sur l'appareil.")
                return
            }

            if (uploadImmediately) {
                // Envoyer d'abord la dernière position connue disponible sans attendre le verrou satellite complet
                val fallback = LockerApp.collectTelemetry(applicationContext)
                if (fallback.latitude != null && fallback.longitude != null) {
                    LockerApp.postTelemetryUpdate(applicationContext, fallback.latitude, fallback.longitude)
                }
            }

            val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            for (provider in providers) {
                if (!try { lm.isProviderEnabled(provider) } catch (_: Exception) { false }) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(this)) { loc ->
                            if (loc != null) {
                                freshLocation = Pair(loc.latitude, loc.longitude)
                                LockerApp.postTelemetryUpdate(applicationContext, loc.latitude, loc.longitude)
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
                                LockerApp.postTelemetryUpdate(applicationContext, location.latitude, location.longitude)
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
        try {
            startForegroundCompat(buildForegroundNotification())
        } catch (_: Exception) {
        }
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
        try {
            unregisterReceiver(smsCommandReceiver)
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
