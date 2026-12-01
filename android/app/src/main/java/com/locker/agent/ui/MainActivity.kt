package com.locker.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.locker.agent.LockerApp
import com.locker.agent.R
import com.locker.agent.manager.LockOverlayManager
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.receiver.LockerDeviceAdminReceiver
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig

class MainActivity : AppCompatActivity() {

    private lateinit var tvCloudStatus: TextView
    private lateinit var tvServerUrl: TextView
    private lateinit var tvModel: TextView
    private lateinit var tvImei: TextView
    private lateinit var tvSerial: TextView
    private lateinit var tvFcmToken: TextView
    private lateinit var tvAdminStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvGpsCoords: TextView
    private lateinit var btnChangeServer: Button
    private lateinit var btnSyncNow: Button
    private lateinit var btnRequestAdmin: Button
    private lateinit var btnRequestOverlay: Button
    private lateinit var btnRequestPermissions: Button
    private lateinit var btnRequestBattery: Button

    private lateinit var policyManager: LockerPolicyManager
    private lateinit var dpm: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    private var currentImei: String = ""
    private var serialDetected: String = ""

    private val wsStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshWsStatusLabel()
        }
    }

    companion object {
        private const val PERMISSION_REQ_CODE = 1001
        private const val ADMIN_REQ_CODE = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("is_locked", false)) {
            val intent = Intent(this, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("EXTRA_REASON", prefs.getString("lock_reason", "Échéance dépassée"))
                putExtra("EXTRA_SUPPORT_PHONE", NetworkConfig.getSupportPhone(this@MainActivity))
            }
            startActivity(intent)
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        policyManager = LockerPolicyManager(this)
        dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        adminComponent = LockerDeviceAdminReceiver.getComponentName(this)

        initViews()
        handleDeepLink(intent)

        try {
            if (dpm.isDeviceOwnerApp(packageName)) {
                policyManager.setupDeviceOwnerPolicies()
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "setupDeviceOwnerPolicies: ${e.message}")
        }

        LockerApp.scheduleBackgroundWorkers(this)
        requestMissingRuntimePermissions()
        setupListeners()
        refreshIdentifiers()

        // Lancement propre de la synchronisation et du service permanent
        syncWithCloud(reconnectWs = false)
        LockerPersistentService.start(this)
        updateLiveGps()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleDeepLink(intent)) {
            refreshIdentifiers()
            syncWithCloud(reconnectWs = true)
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(LockerPersistentService.ACTION_STATUS_UPDATED)
        ContextCompat.registerReceiver(this, wsStatusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        refreshIdentifiers()
        refreshReadinessChecklist()
        refreshWsStatusLabel()
        updateLiveGps()
        syncWithCloud(reconnectWs = false)
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(wsStatusReceiver)
        } catch (_: Exception) {
        }
    }

    private fun handleDeepLink(incoming: Intent?): Boolean {
        val data = incoming?.data ?: return false
        if (data.scheme.equals("locker", ignoreCase = true) && data.host.equals("enroll", ignoreCase = true)) {
            val applied = NetworkConfig.applyFromDeepLink(this, data)
            if (applied) {
                Toast.makeText(
                    this,
                    "Serveur configuré : ${NetworkConfig.getServerUrl(this)}",
                    Toast.LENGTH_LONG
                ).show()
                return true
            }
        }
        return false
    }

    private fun initViews() {
        tvCloudStatus = findViewById(R.id.tvCloudStatus)
        tvServerUrl = findViewById(R.id.tvServerUrl)
        tvModel = findViewById(R.id.tvModel)
        tvImei = findViewById(R.id.tvImei)
        tvSerial = findViewById(R.id.tvSerial)
        tvFcmToken = findViewById(R.id.tvFcmToken)
        tvAdminStatus = findViewById(R.id.tvAdminStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        tvGpsCoords = findViewById(R.id.tvGpsCoords)
        btnChangeServer = findViewById(R.id.btnChangeServer)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        btnRequestAdmin = findViewById(R.id.btnRequestAdmin)
        btnRequestOverlay = findViewById(R.id.btnRequestOverlay)
        btnRequestPermissions = findViewById(R.id.btnRequestPermissions)
        btnRequestBattery = findViewById(R.id.btnRequestBattery)

        tvModel.text = "Modèle : ${Build.MANUFACTURER} ${Build.MODEL}".trim()
        tvServerUrl.text = NetworkConfig.getServerUrl(this)
    }

    private fun setupListeners() {
        btnChangeServer.setOnClickListener { showServerConfigDialog() }

        btnSyncNow.setOnClickListener {
            getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("server_removed", false)
                .apply()
            refreshIdentifiers()
            syncWithCloud(reconnectWs = true)
            Toast.makeText(this, "Synchronisation lancée...", Toast.LENGTH_SHORT).show()
        }

        btnRequestAdmin.setOnClickListener {
            try {
                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
                    putExtra(
                        DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Requis pour protéger l'application contre la désinstallation et permettre le verrouillage à distance LockER."
                    )
                }
                startActivityForResult(intent, ADMIN_REQ_CODE)
            } catch (e: Exception) {
                Toast.makeText(this, "Impossible d'ouvrir Admin Appareil : ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        btnRequestOverlay.setOnClickListener {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Ouvrez Paramètres > Applications > Superposition pour LockER.", Toast.LENGTH_LONG).show()
            }
        }

        btnRequestPermissions.setOnClickListener {
            requestMissingRuntimePermissions(force = true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    val nm = getSystemService(NotificationManager::class.java)
                    if (nm != null && !nm.canUseFullScreenIntent()) {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }
                } catch (_: Exception) {
                }
            }
        }

        btnRequestBattery.setOnClickListener {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Désactivez l'économie de batterie pour LockER dans les Paramètres.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showServerConfigDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(NetworkConfig.getServerUrl(this@MainActivity))
            hint = "https://locker-2nuk.onrender.com ou http://192.168.x.x:8000"
        }
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("Configurer l'URL du Serveur LockER")
            .setMessage("Collez l'URL de votre plateforme Cloud ou réseau local (ou un lien locker://enroll?...).")
            .setView(container)
            .setPositiveButton("Enregistrer & Connecter") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.startsWith("locker://", ignoreCase = true)) {
                    if (NetworkConfig.applyFromDeepLink(this, Uri.parse(raw))) {
                        tvServerUrl.text = NetworkConfig.getServerUrl(this)
                        syncWithCloud(reconnectWs = true)
                    } else {
                        Toast.makeText(this, "Lien locker:// invalide.", Toast.LENGTH_SHORT).show()
                    }
                } else if (NetworkConfig.isValidServerUrl(raw)) {
                    val prev = NetworkConfig.getServerUrl(this)
                    val next = NetworkConfig.normalizeServerUrl(raw)
                    NetworkConfig.setServerUrl(this, next)
                    if (prev != next) {
                        getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                            .edit()
                            .remove("device_auth_token")
                            .remove("assigned_imei")
                            .putBoolean("server_removed", false)
                            .apply()
                    }
                    tvServerUrl.text = next
                    syncWithCloud(reconnectWs = true)
                } else {
                    Toast.makeText(this, "URL invalide (http:// ou https:// requis).", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Défaut Cloud") { _, _ ->
                NetworkConfig.setServerUrl(this, NetworkConfig.DEFAULT_SERVER_URL)
                getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .remove("device_auth_token")
                    .remove("assigned_imei")
                    .putBoolean("server_removed", false)
                    .apply()
                tvServerUrl.text = NetworkConfig.DEFAULT_SERVER_URL
                syncWithCloud(reconnectWs = true)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun getMissingRuntimePermissions(): List<String> {
        val needed = mutableListOf<String>()
        val candidates = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates.add(Manifest.permission.READ_PHONE_NUMBERS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            candidates.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        for (perm in candidates) {
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                needed.add(perm)
            }
        }
        return needed
    }

    private fun requestMissingRuntimePermissions(force: Boolean = false) {
        val needed = getMissingRuntimePermissions()
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), PERMISSION_REQ_CODE)
        } else if (force && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    PERMISSION_REQ_CODE
                )
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshIdentifiers()
        refreshReadinessChecklist()
        updateLiveGps()
    }

    private fun refreshWsStatusLabel() {
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val wsConnected = prefs.getBoolean("ws_connected", false)
        if (wsConnected) {
            tvFcmToken.text = "● Push Cloud : WebSocket Temps Réel ACTIF (<50ms)"
            tvFcmToken.setTextColor(Color.parseColor("#10B981"))
        } else {
            tvFcmToken.text = "● Push Cloud : Connexion WebSocket en cours..."
            tvFcmToken.setTextColor(Color.parseColor("#F59E0B"))
        }
    }

    private fun refreshReadinessChecklist() {
        val isDeviceOwner = LockerApp.isDeviceOwner(this)
        val isAdminActive = LockerApp.isAdminActive(this)
        val hasOverlay = LockOverlayManager.canDrawOverlays(this)
        val missingPerms = getMissingRuntimePermissions()
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null) {
            pm.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }

        if (isDeviceOwner) {
            tvAdminStatus.text = "● Droits MDM : Device Owner ACTIF (Protection maximale)"
            tvAdminStatus.setTextColor(Color.parseColor("#10B981"))
            btnRequestAdmin.visibility = View.GONE
        } else if (isAdminActive) {
            tvAdminStatus.text = "● Droits MDM : Admin Appareil ACTIF (Anti-désinstallation)"
            tvAdminStatus.setTextColor(Color.parseColor("#10B981"))
            btnRequestAdmin.visibility = View.GONE
        } else {
            tvAdminStatus.text = "● Droits MDM : À activer pour protéger l'appareil"
            tvAdminStatus.setTextColor(Color.parseColor("#EF4444"))
            btnRequestAdmin.visibility = View.VISIBLE
        }

        if (isDeviceOwner || hasOverlay) {
            tvOverlayStatus.text = "● Superposition Écran : ✓ Autorisée (Verrouillage instantané)"
            tvOverlayStatus.setTextColor(Color.parseColor("#10B981"))
            btnRequestOverlay.visibility = View.GONE
        } else {
            tvOverlayStatus.text = "● Superposition Écran : ⚠ Requise pour verrouiller depuis l'arrière-plan"
            tvOverlayStatus.setTextColor(Color.parseColor("#F59E0B"))
            btnRequestOverlay.visibility = View.VISIBLE
        }

        btnRequestPermissions.visibility = if (missingPerms.isNotEmpty() && !isDeviceOwner) View.VISIBLE else View.GONE

        if (ignoringBattery) {
            tvBatteryStatus.text = "● Arrière-plan Batterie : ✓ Sans restriction"
            tvBatteryStatus.setTextColor(Color.parseColor("#10B981"))
            btnRequestBattery.visibility = View.GONE
        } else {
            tvBatteryStatus.text = "● Arrière-plan Batterie : ⚠ Restriction active (recommandé : illimité)"
            tvBatteryStatus.setTextColor(Color.parseColor("#F59E0B"))
            btnRequestBattery.visibility = View.VISIBLE
        }
    }

    @SuppressLint("MissingPermission")
    private fun updateLiveGps() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            var loc: Location? = null
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            }
            if (loc == null && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                loc = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            }

            if (loc != null) {
                tvGpsCoords.text = "🛰️ GPS Matériel : ${String.format("%.5f", loc.latitude)}° N, ${String.format("%.5f", loc.longitude)}° E"
                tvGpsCoords.setTextColor(Color.parseColor("#10B981"))
            } else {
                tvGpsCoords.text = "🛰️ GPS Matériel : En attente du signal satellite..."
                tvGpsCoords.setTextColor(Color.parseColor("#F59E0B"))
            }
        } catch (_: Exception) {
            tvGpsCoords.text = "🛰️ GPS Matériel : Actif en arrière-plan"
        }
    }

    @SuppressLint("HardwareIds")
    private fun refreshIdentifiers() {
        tvServerUrl.text = NetworkConfig.getServerUrl(this)
        currentImei = LockerApp.resolveDeviceImei(this)
        serialDetected = LockerApp.resolveSerialNumber(this)
        val androidId = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        } catch (_: Exception) {
            ""
        }

        tvImei.text = "Identifiant / IMEI : $currentImei"
        tvSerial.text = "Série : ${serialDetected.ifBlank { androidId.ifBlank { "-" } }}"
        refreshReadinessChecklist()
        refreshWsStatusLabel()
    }

    private fun syncWithCloud(reconnectWs: Boolean) {
        tvCloudStatus.text = "● Connexion au Cloud LockER..."
        tvCloudStatus.setTextColor(Color.parseColor("#F59E0B"))

        Thread {
            val outcome = LockerApp.registerDeviceSync(this)
            if (outcome.success && reconnectWs) {
                LockerPersistentService.reconnect(this)
            } else if (outcome.success) {
                LockerPersistentService.start(this)
            }
            runOnUiThread {
                if (outcome.success) {
                    currentImei = outcome.imei.ifBlank { currentImei }
                    tvImei.text = "Identifiant / IMEI : $currentImei"
                    tvCloudStatus.text = "● Connecté au Serveur Cloud LockER"
                    tvCloudStatus.setTextColor(Color.parseColor("#10B981"))
                } else {
                    tvCloudStatus.text = "● Hors ligne / Erreur (${outcome.errorMessage ?: "Vérifiez internet"})"
                    tvCloudStatus.setTextColor(Color.parseColor("#EF4444"))
                }
            }
        }.start()
    }
}
