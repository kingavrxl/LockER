package com.locker.agent

import android.annotation.SuppressLint
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.receiver.LockerDeviceAdminReceiver
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto
import com.locker.agent.worker.OfflineLeaseWorker
import com.locker.agent.worker.ServiceWatchdogWorker
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.TimeUnit

class LockerApp : Application() {

    data class TelemetrySnapshot(
        val batteryLevel: Int,
        val isNetworkConnected: Boolean,
        val networkOperator: String?,
        val wifiSsid: String?,
        val localIp: String?,
        val latitude: Double?,
        val longitude: Double?,
        val deviceMode: String
    )

    data class RegisterOutcome(
        val success: Boolean,
        val httpCode: Int = 0,
        val imei: String = "",
        val authToken: String = "",
        val errorMessage: String? = null
    )

    companion object {
        private const val TAG = "LockerApp"
        const val APP_VERSION = "2.7.0"
        private val syncLock = Any()

        private val httpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        private val dummyIds = setOf(
            "unknown",
            "0123456789abcdef",
            "1234567890abcdef",
            "default",
            "none",
            "null",
            "00000000",
            "000000000000000",
            "111111111111111",
            "9774d56d682e549c"
        )

        fun isValidHardwareId(value: String?): Boolean {
            if (value.isNullOrBlank()) return false
            val clean = value.trim()
            if (clean.length < 4) return false
            return !dummyIds.contains(clean.lowercase())
        }

        fun isDeviceProvisioned(context: Context): Boolean {
            return try {
                Settings.Global.getInt(context.contentResolver, Settings.Global.DEVICE_PROVISIONED, 0) == 1
            } catch (e: Exception) {
                true
            }
        }

        fun isUserSetupComplete(context: Context): Boolean {
            return try {
                Settings.Secure.getInt(context.contentResolver, "user_setup_complete", 0) == 1
            } catch (e: Exception) {
                true
            }
        }

        fun isDeviceOwner(context: Context): Boolean {
            return try {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                dpm.isDeviceOwnerApp(context.packageName)
            } catch (e: Exception) {
                false
            }
        }

        fun isAdminActive(context: Context): Boolean {
            return try {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                dpm.isAdminActive(LockerDeviceAdminReceiver.getComponentName(context))
            } catch (e: Exception) {
                false
            }
        }

        fun getDeviceMode(context: Context): String {
            return when {
                isDeviceOwner(context) -> "DEVICE_OWNER"
                isAdminActive(context) -> "DEVICE_ADMIN"
                else -> "STANDARD"
            }
        }

        fun areAllPermissionsGranted(context: Context): Boolean {
            val isDo = isDeviceOwner(context)
            if (!isDo && !isAdminActive(context)) return false
            if (!isDo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(context)) {
                return false
            }
            val required = mutableListOf(
                android.Manifest.permission.READ_PHONE_STATE,
                android.Manifest.permission.CALL_PHONE,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                required.add(android.Manifest.permission.POST_NOTIFICATIONS)
            }
            for (perm in required) {
                if (androidx.core.content.ContextCompat.checkSelfPermission(context, perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return false
                }
            }
            return true
        }

        @SuppressLint("HardwareIds")
        fun resolveSerialNumber(context: Context): String {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val serial = Build.getSerial()
                    if (isValidHardwareId(serial)) {
                        return serial.trim()
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Build.getSerial: ${e.message}")
            }
            return try {
                val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                if (isValidHardwareId(androidId)) androidId.trim() else ""
            } catch (e: Exception) {
                ""
            }
        }

        @SuppressLint("HardwareIds")
        fun resolveDeviceImei(context: Context): String {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)

            // 1. Tenter lecture IMEI matériel (accessible au Device Owner ou Android < 10)
            try {
                val tm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    var imei = tm?.imei
                    if (!isValidHardwareId(imei)) {
                        imei = tm?.getImei(0)
                    }
                    if (isValidHardwareId(imei)) {
                        val clean = imei!!.trim()
                        prefs.edit().putString("assigned_imei", clean).apply()
                        return clean
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "TelephonyManager imei: ${e.message}")
            }

            // 2. Tenter numéro de série matériel réel
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val serial = Build.getSerial()
                    if (isValidHardwareId(serial)) {
                        val clean = serial.trim()
                        prefs.edit().putString("assigned_imei", clean).apply()
                        return clean
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Build.getSerial: ${e.message}")
            }

            // 3. Utiliser la valeur assignée par le serveur si disponible
            val saved = prefs.getString("assigned_imei", null)
            if (isValidHardwareId(saved)) {
                return saved!!.trim()
            }

            // 4. Repli vers Android ID (unique par appareil & clé de signature)
            try {
                val androidId = Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ANDROID_ID)
                if (isValidHardwareId(androidId)) {
                    return androidId.trim()
                }
            } catch (e: Exception) {
                Log.d(TAG, "Android ID read: ${e.message}")
            }

            // 5. Dernier repli persistant par installation
            val existingUuid = prefs.getString("installation_uuid", null)
            if (isValidHardwareId(existingUuid)) {
                return existingUuid!!
            }
            val newId = "DEV_" + UUID.randomUUID().toString().replace("-", "").take(15).uppercase()
            prefs.edit()
                .putString("installation_uuid", newId)
                .putString("assigned_imei", newId)
                .apply()
            return newId
        }

        @SuppressLint("MissingPermission")
        fun collectTelemetry(context: Context): TelemetrySnapshot {
            val appCtx = context.applicationContext

            val batteryStatus: Intent? = try {
                appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } catch (e: Exception) {
                null
            }
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val batteryLevel = if (level >= 0 && scale > 0) (level * 100) / scale else 100

            val isNetworkConnected = try {
                val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val net = cm?.activeNetwork
                val caps = if (net != null) cm.getNetworkCapabilities(net) else null
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            } catch (e: Exception) {
                true
            }

            val networkOperator = try {
                val tm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                val name = tm?.networkOperatorName?.takeIf { it.isNotBlank() }
                    ?: tm?.simOperatorName?.takeIf { it.isNotBlank() }
                name?.trim()
            } catch (e: Exception) {
                null
            }

            val wifiSsid = try {
                val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val raw = wm?.connectionInfo?.ssid?.replace("\"", "")?.trim()
                if (!raw.isNullOrBlank() && raw != "<unknown ssid>") raw else null
            } catch (e: Exception) {
                null
            }

            val localIp = try {
                var found: String? = null
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            found = addr.hostAddress
                            break
                        }
                    }
                    if (found != null) break
                }
                found
            } catch (e: Exception) {
                null
            }

            var bestLoc: Location? = null
            try {
                val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                if (lm != null) {
                    val providers = listOf(
                        LocationManager.GPS_PROVIDER,
                        LocationManager.NETWORK_PROVIDER,
                        LocationManager.PASSIVE_PROVIDER
                    )
                    for (provider in providers) {
                        if (try { lm.isProviderEnabled(provider) } catch (_: Exception) { false }) {
                            val candidate = try { lm.getLastKnownLocation(provider) } catch (_: Exception) { null }
                            if (candidate != null && (bestLoc == null || candidate.time > bestLoc!!.time)) {
                                bestLoc = candidate
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "collectTelemetry location: ${e.message}")
            }

            var resolvedLat: Double? = bestLoc?.latitude
            var resolvedLon: Double? = bestLoc?.longitude
            if (resolvedLat == null || resolvedLon == null) {
                val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                val cachedLat = prefs.getString("last_lat", null)?.toDoubleOrNull()
                val cachedLon = prefs.getString("last_lon", null)?.toDoubleOrNull()
                if (cachedLat != null && cachedLon != null) {
                    resolvedLat = cachedLat
                    resolvedLon = cachedLon
                }
            }

            return TelemetrySnapshot(
                batteryLevel = batteryLevel,
                isNetworkConnected = isNetworkConnected,
                networkOperator = networkOperator,
                wifiSsid = wifiSsid,
                localIp = localIp,
                latitude = resolvedLat,
                longitude = resolvedLon,
                deviceMode = getDeviceMode(appCtx)
            )
        }

        fun postTelemetryUpdate(context: Context, latitude: Double, longitude: Double) {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("last_lat", latitude.toString())
                .putString("last_lon", longitude.toString())
                .putLong("last_loc_ms", System.currentTimeMillis())
                .apply()

            Thread {
                try {
                    val imei = resolveDeviceImei(appCtx)
                    val token = prefs.getString("device_auth_token", "") ?: ""
                    val telemetry = collectTelemetry(appCtx)
                    val json = JSONObject().apply {
                        put("latitude", latitude)
                        put("longitude", longitude)
                        put("battery_level", telemetry.batteryLevel)
                        put("device_token", token)
                        telemetry.localIp?.let { put("ip_address", it) }
                        telemetry.networkOperator?.let { put("network_operator", it) }
                        telemetry.wifiSsid?.let { put("wifi_ssid", it) }
                    }
                    val url = "${NetworkConfig.getServerUrl(appCtx)}/api/v1/devices/$imei/telemetry"
                    val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    val req = Request.Builder().url(url).post(body).build()
                    httpClient.newCall(req).execute().use { resp ->
                        Log.i(TAG, "Télémétrie GPS transmise ($latitude, $longitude) -> HTTP ${resp.code}")
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "postTelemetryUpdate: ${e.message}")
                }
            }.start()
        }

        @SuppressLint("MissingPermission", "HardwareIds")
        fun resolveSimPhoneNumber(context: Context): String? {
            val appCtx = context.applicationContext
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val sm = appCtx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                    val subId = SubscriptionManager.getDefaultSubscriptionId()
                    if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                        val num = sm?.getPhoneNumber(subId)?.trim()
                        if (!num.isNullOrBlank()) return num
                    }
                }
                val tm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                @Suppress("DEPRECATION")
                val line1 = tm?.line1Number?.trim()
                if (!line1.isNullOrBlank()) return line1
            } catch (_: Exception) {
            }
            return null
        }

        @SuppressLint("HardwareIds")
        fun registerDeviceSync(context: Context, reEnroll: Boolean = false): RegisterOutcome {
            val appCtx = context.applicationContext
            synchronized(syncLock) {
                return try {
                    val imei = resolveDeviceImei(appCtx)
                    val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                    val existingToken = prefs.getString("device_auth_token", "") ?: ""
                    val androidId = try {
                        Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
                    } catch (_: Exception) {
                        ""
                    }
                    val serialDetected = resolveSerialNumber(appCtx)
                    val telemetry = collectTelemetry(appCtx)
                    val simPhone = resolveSimPhoneNumber(appCtx)
                    val localOfflineCounter = prefs.getLong("offline_code_counter", 0L)

                    val json = JSONObject().apply {
                        put("imei", imei)
                        put("android_id", androidId)
                        put("serial_number", serialDetected.ifBlank { imei })
                        put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                        put("device_token", existingToken)
                        put("app_version", APP_VERSION)
                        put("re_enroll", reEnroll)
                        put("device_mode", telemetry.deviceMode)
                        put("permissions_granted", areAllPermissionsGranted(appCtx))
                        put("battery_level", telemetry.batteryLevel)
                        put("offline_code_counter", localOfflineCounter)
                        simPhone?.let { put("phone_number", it) }
                        telemetry.networkOperator?.let { put("network_operator", it) }
                        telemetry.wifiSsid?.let { put("wifi_ssid", it) }
                        telemetry.localIp?.let { put("ip_address", it) }
                        if (telemetry.latitude != null && telemetry.longitude != null) {
                            put("latitude", telemetry.latitude)
                            put("longitude", telemetry.longitude)
                        }
                    }

                    val endpoint = NetworkConfig.getRegisterUrl(appCtx)
                    val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    val request = Request.Builder().url(endpoint).post(body).build()

                    httpClient.newCall(request).execute().use { response ->
                        val respStr = response.body?.string() ?: ""
                        if (response.isSuccessful && respStr.isNotBlank()) {
                            val respObj = JSONObject(respStr)
                            val returnedImei = respObj.optString("imei", imei)
                            val returnedToken = respObj.optString("auth_token", existingToken)
                            val isLocked = respObj.optBoolean("is_locked", false)
                            val rightsRevoked = respObj.optBoolean("rights_revoked", false)
                            val uninstallReq = respObj.optBoolean("uninstall_requested", false)
                            val lockReason = respObj.optString("lock_reason", "Échéance journalière dépassée")
                            val leaseExpiresAt = respObj.optString("lease_expires_at", "")

                            if (returnedToken.isNotBlank() && returnedToken != existingToken) {
                                OfflineCrypto.resetCountersForNewToken(appCtx)
                            }

                            prefs.edit()
                                .putString("assigned_imei", returnedImei)
                                .putString("device_auth_token", returnedToken)
                                .putBoolean("server_removed", false)
                                .apply()

                            if (leaseExpiresAt.isNotBlank() && !isLocked && !rightsRevoked) {
                                OfflineCrypto.syncLeaseFromServer(appCtx, leaseExpiresAt, null)
                            }

                            val policy = LockerPolicyManager(appCtx)
                            val alreadyRevokedLocally = prefs.getBoolean("admin_revocation_allowed", false) &&
                                !policy.isDeviceOwner() && !policy.isAdminActive()

                            if (uninstallReq) {
                                val lastPromptMs = prefs.getLong("last_uninstall_prompt_ms", 0L)
                                if (System.currentTimeMillis() - lastPromptMs > 30_000L) {
                                    prefs.edit().putLong("last_uninstall_prompt_ms", System.currentTimeMillis()).apply()
                                    policy.uninstallLockERApp()
                                }
                            } else if (rightsRevoked && !alreadyRevokedLocally) {
                                policy.revokeAllRightsAndUnenroll()
                            } else if (!rightsRevoked && isLocked) {
                                policy.lockDevice(
                                    lockReason,
                                    NetworkConfig.getSupportPhone(appCtx)
                                )
                            } else if (!rightsRevoked && !isLocked && prefs.getBoolean("is_locked", false)) {
                                policy.unlockDevice()
                            }
                            Log.i(TAG, "Synchronisation Cloud réussie (IMEI=$returnedImei, mode=${telemetry.deviceMode}, v=$APP_VERSION).")
                            RegisterOutcome(
                                success = true,
                                httpCode = response.code,
                                imei = returnedImei,
                                authToken = returnedToken
                            )
                        } else {
                            RegisterOutcome(
                                success = false,
                                httpCode = response.code,
                                errorMessage = "HTTP ${response.code}"
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "registerDeviceSync exception: ${e.message}")
                    RegisterOutcome(
                        success = false,
                        errorMessage = e.localizedMessage ?: "Erreur réseau"
                    )
                }
            }
        }

        fun syncWithCloudNow(context: Context, reEnroll: Boolean = false) {
            val appCtx = context.applicationContext
            Thread {
                registerDeviceSync(appCtx, reEnroll = reEnroll)
            }.start()
        }

        fun scheduleBackgroundWorkers(context: Context) {
            try {
                val wm = WorkManager.getInstance(context.applicationContext)
                val leaseWork = PeriodicWorkRequestBuilder<OfflineLeaseWorker>(6, TimeUnit.HOURS)
                    .build()
                wm.enqueueUniquePeriodicWork(
                    "locker_offline_lease_check",
                    ExistingPeriodicWorkPolicy.KEEP,
                    leaseWork
                )

                val watchdogWork = PeriodicWorkRequestBuilder<ServiceWatchdogWorker>(15, TimeUnit.MINUTES)
                    .build()
                wm.enqueueUniquePeriodicWork(
                    "locker_service_watchdog",
                    ExistingPeriodicWorkPolicy.KEEP,
                    watchdogWork
                )
            } catch (e: Exception) {
                Log.w(TAG, "scheduleBackgroundWorkers: ${e.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Exception non gérée sur ${thread.name}: ${throwable.message}", throwable)
        }

        Log.i(TAG, "Application LockER v$APP_VERSION démarrée (Compatibilité Universelle Android 8-16).")

        // Pendant l'assistant d'installation Android (DEVICE_PROVISIONED == 0), différer
        // le ForegroundService jusqu'à la finalisation complète de Setup Wizard.
        if (isDeviceProvisioned(this) && isUserSetupComplete(this)) {
            scheduleBackgroundWorkers(this)
            LockerPersistentService.start(this)
        } else {
            Log.i(TAG, "Enrôlement Setup Wizard en cours : démarrage du service différé après finalisation.")
        }
    }

    fun resolveDeviceImei(): String = resolveDeviceImei(this)
}
