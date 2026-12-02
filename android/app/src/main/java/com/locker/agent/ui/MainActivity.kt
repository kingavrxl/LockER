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
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.locker.agent.LockerApp
import com.locker.agent.R
import com.locker.agent.manager.LockOverlayManager
import com.locker.agent.manager.LockerPolicyManager
import com.locker.agent.receiver.LockerDeviceAdminReceiver
import com.locker.agent.service.LockerPersistentService
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto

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
    private lateinit var tvOfflineStatus: TextView
    private lateinit var tvGpsCoords: TextView
    private lateinit var btnChangeServer: Button
    private lateinit var btnGrantAllAuto: Button
    private lateinit var btnSyncNow: Button
    private lateinit var btnOfflineCode: Button
    private lateinit var btnRequestSms: Button
    private lateinit var btnUninstallApp: Button
    private lateinit var btnRequestAdmin: Button
    private lateinit var btnRequestOverlay: Button
    private lateinit var btnRequestPermissions: Button
    private lateinit var btnRequestBattery: Button

    private lateinit var policyManager: LockerPolicyManager
    private lateinit var dpm: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    private var currentImei: String = ""
    private var serialDetected: String = ""
    private var isGuidedFlowRunning: Boolean = false
    private var guidedFlowStage: Int = 0

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.locker.agent.ACTION_RIGHTS_REVOKED" -> {
                    refreshIdentifiers()
                    refreshReadinessChecklist()
                    Toast.makeText(
                        this@MainActivity,
                        "Droits révoqués par l'administrateur.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                "com.locker.agent.ACTION_ADMIN_ALERT" -> {
                    val mode = intent.getStringExtra("mode") ?: RemoteAlertActivity.MODE_MESSAGE
                    val title = intent.getStringExtra("title") ?: "Message LockER"
                    val msg = intent.getStringExtra("message") ?: ""
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(title)
                        .setMessage(msg)
                        .setPositiveButton(if (mode == RemoteAlertActivity.MODE_ALARM) "🔇 Arrêter l'alarme" else "OK") { _, _ ->
                            if (mode == RemoteAlertActivity.MODE_ALARM) {
                                LockerPolicyManager.stopRingAlarm(this@MainActivity)
                            }
                            LockOverlayManager.hideAdminBanner(this@MainActivity)
                        }
                        .show()
                }
                else -> refreshWsStatusLabel()
            }
        }
    }

    private val runtimePermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshIdentifiers()
        requestActiveLocationFix()
        if (isGuidedFlowRunning) {
            advanceGuidedPermissionFlow(fromStage = 1)
        }
    }

    private val bgLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshReadinessChecklist()
        if (isGuidedFlowRunning) {
            advanceGuidedPermissionFlow(fromStage = 2)
        }
    }

    private val smsPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshReadinessChecklist()
        if (granted) {
            Toast.makeText(this, "✓ Contrôle hors-ligne par SMS activé !", Toast.LENGTH_SHORT).show()
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECEIVE_SMS)) {
            showSmsRestrictedSettingsDialog()
        }
    }

    private val settingsStepLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshIdentifiers()
        refreshReadinessChecklist()
        if (isGuidedFlowRunning) {
            advanceGuidedPermissionFlow(fromStage = guidedFlowStage)
        }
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
                prefs.edit()
                    .putBoolean("admin_revocation_allowed", false)
                    .putBoolean("rights_locked", true)
                    .apply()
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "setupDeviceOwnerPolicies: ${e.message}")
        }

        LockerApp.scheduleBackgroundWorkers(this)
        setupListeners()
        refreshIdentifiers()
        requestActiveLocationFix()

        // Demander automatiquement toutes les autorisations lors de l'installation / import initial
        val revokedByAdmin = prefs.getBoolean("admin_revocation_allowed", false)
        val initialFlowDone = prefs.getBoolean("initial_permissions_prompted", false)
        val hasTelephony = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val hasSmsPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        if (!revokedByAdmin && !LockerApp.areAllPermissionsGranted(this) && !initialFlowDone) {
            prefs.edit().putBoolean("initial_permissions_prompted", true).apply()
            startGuidedPermissionFlow()
        } else {
            if (!revokedByAdmin && hasTelephony && !hasSmsPerm && !prefs.getBoolean("sms_prompted_v27", false)) {
                prefs.edit().putBoolean("sms_prompted_v27", true).apply()
                smsPermLauncher.launch(Manifest.permission.RECEIVE_SMS)
            }
            syncWithCloud(reconnectWs = true, reEnroll = !revokedByAdmin)
            LockerPersistentService.start(this)
        }
        updateLiveGps()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleDeepLink(intent)) {
            refreshIdentifiers()
            val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean("admin_revocation_allowed", false)
                .putBoolean("server_removed", false)
                .apply()
            if (!LockerApp.areAllPermissionsGranted(this)) {
                startGuidedPermissionFlow()
            } else {
                syncWithCloud(reconnectWs = true, reEnroll = true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("is_locked", false) && OfflineCrypto.isLocalLeaseExpired(this)) {
            policyManager.lockDevice(
                reason = "Bail hors-ligne expiré — Reconnexion Internet ou code hors-ligne requis",
                supportPhone = NetworkConfig.getSupportPhone(this)
            )
            finish()
            return
        }
        if (prefs.getBoolean("is_locked", false)) {
            val lockIntent = Intent(this, LockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("EXTRA_REASON", prefs.getString("lock_reason", "Échéance dépassée"))
                putExtra("EXTRA_SUPPORT_PHONE", NetworkConfig.getSupportPhone(this@MainActivity))
            }
            startActivity(lockIntent)
            finish()
            return
        }

        val filter = IntentFilter().apply {
            addAction(LockerPersistentService.ACTION_STATUS_UPDATED)
            addAction("com.locker.agent.ACTION_RIGHTS_REVOKED")
            addAction("com.locker.agent.ACTION_ADMIN_ALERT")
        }
        ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        refreshIdentifiers()
        refreshReadinessChecklist()
        refreshWsStatusLabel()
        requestActiveLocationFix()
        updateLiveGps()
        if (!isGuidedFlowRunning) {
            syncWithCloud(reconnectWs = false, reEnroll = false)
            LockerPersistentService.start(this)
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(statusReceiver)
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
        tvOfflineStatus = findViewById(R.id.tvOfflineStatus)
        tvGpsCoords = findViewById(R.id.tvGpsCoords)
        btnChangeServer = findViewById(R.id.btnChangeServer)
        btnGrantAllAuto = findViewById(R.id.btnGrantAllAuto)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        btnOfflineCode = findViewById(R.id.btnOfflineCode)
        btnRequestSms = findViewById(R.id.btnRequestSms)
        btnUninstallApp = findViewById(R.id.btnUninstallApp)
        btnRequestAdmin = findViewById(R.id.btnRequestAdmin)
        btnRequestOverlay = findViewById(R.id.btnRequestOverlay)
        btnRequestPermissions = findViewById(R.id.btnRequestPermissions)
        btnRequestBattery = findViewById(R.id.btnRequestBattery)

        tvModel.text = "Modèle : ${Build.MANUFACTURER} ${Build.MODEL}".trim()
        tvServerUrl.text = NetworkConfig.getServerUrl(this)
    }

    private fun setupListeners() {
        btnChangeServer.setOnClickListener { showServerConfigDialog() }

        btnGrantAllAuto.setOnClickListener {
            getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("admin_revocation_allowed", false)
                .apply()
            startGuidedPermissionFlow()
        }

        btnSyncNow.setOnClickListener {
            getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("server_removed", false)
                .putBoolean("admin_revocation_allowed", false)
                .apply()
            refreshIdentifiers()
            requestActiveLocationFix()
            if (!LockerApp.areAllPermissionsGranted(this)) {
                startGuidedPermissionFlow()
            } else {
                syncWithCloud(reconnectWs = true, reEnroll = true)
            }
            Toast.makeText(this, "Importation & synchronisation lancées...", Toast.LENGTH_SHORT).show()
        }

        btnOfflineCode.setOnClickListener { showOfflineCodeDialog() }

        btnRequestSms.setOnClickListener {
            smsPermLauncher.launch(Manifest.permission.RECEIVE_SMS)
        }

        btnUninstallApp.setOnClickListener {
            try {
                val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName"))
                startActivity(delIntent)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }

        btnRequestAdmin.setOnClickListener {
            launchAdminPrompt(guided = false)
        }

        btnRequestOverlay.setOnClickListener {
            launchOverlayPrompt(guided = false)
        }

        btnRequestPermissions.setOnClickListener {
            val missing = getMissingRuntimePermissions()
            if (missing.isNotEmpty()) {
                runtimePermsLauncher.launch(missing.toTypedArray())
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
            ) {
                bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }

        btnRequestBattery.setOnClickListener {
            launchBatteryPrompt(guided = false)
        }
    }

    private fun startGuidedPermissionFlow() {
        isGuidedFlowRunning = true
        guidedFlowStage = 0
        advanceGuidedPermissionFlow(fromStage = 0)
    }

    private fun advanceGuidedPermissionFlow(fromStage: Int) {
        if (!isGuidedFlowRunning) return

        // Étape 1 : Permissions runtime (Téléphone, GPS fin, Notifications)
        if (fromStage < 1) {
            val missing = getMissingRuntimePermissions()
            if (missing.isNotEmpty()) {
                guidedFlowStage = 1
                runtimePermsLauncher.launch(missing.toTypedArray())
                return
            }
        }

        // Étape 2 : Localisation en arrière-plan (Android 10+)
        if (fromStage < 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasBg = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (hasFine && !hasBg) {
                guidedFlowStage = 2
                bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                return
            }
        }

        // Étape 3 : Admin Appareil (anti-désinstallation & verrouillage)
        if (fromStage < 3 && !LockerApp.isDeviceOwner(this) && !LockerApp.isAdminActive(this)) {
            guidedFlowStage = 3
            launchAdminPrompt(guided = true)
            return
        }

        // Étape 4 : Superposition d'écran (SYSTEM_ALERT_WINDOW)
        if (fromStage < 4 && !LockerApp.isDeviceOwner(this) && !LockOverlayManager.canDrawOverlays(this)) {
            guidedFlowStage = 4
            launchOverlayPrompt(guided = true)
            return
        }

        // Étape 5 : Plein écran (Android 14+)
        if (fromStage < 5 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !LockerApp.isDeviceOwner(this)) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && !nm.canUseFullScreenIntent()) {
                guidedFlowStage = 5
                try {
                    settingsStepLauncher.launch(
                        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))
                    )
                    return
                } catch (_: Exception) {
                }
            }
        }

        // Étape 6 : Batterie sans restriction
        if (fromStage < 6 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                guidedFlowStage = 6
                launchBatteryPrompt(guided = true)
                return
            }
        }

        // Fin du flux : verrouiller les droits localement et importer toutes les données
        isGuidedFlowRunning = false
        guidedFlowStage = 0
        if (LockerApp.areAllPermissionsGranted(this)) {
            getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("rights_locked", true)
                .putBoolean("admin_revocation_allowed", false)
                .apply()
        }
        refreshReadinessChecklist()
        requestActiveLocationFix()
        syncWithCloud(reconnectWs = true, reEnroll = true)
    }

    private fun launchAdminPrompt(guided: Boolean) {
        try {
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Requis pour protéger l'application contre toute suppression non autorisée. Une fois activé, seul l'administrateur LockER peut révoquer ces droits."
                )
            }
            settingsStepLauncher.launch(intent)
        } catch (e: Exception) {
            if (guided) advanceGuidedPermissionFlow(fromStage = 3)
        }
    }

    private fun launchOverlayPrompt(guided: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                settingsStepLauncher.launch(intent)
            } else if (guided) {
                advanceGuidedPermissionFlow(fromStage = 4)
            }
        } catch (e: Exception) {
            if (guided) advanceGuidedPermissionFlow(fromStage = 4)
        }
    }

    private fun launchBatteryPrompt(guided: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                settingsStepLauncher.launch(intent)
            } else if (guided) {
                advanceGuidedPermissionFlow(fromStage = 6)
            }
        } catch (e: Exception) {
            if (guided) advanceGuidedPermissionFlow(fromStage = 6)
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

    private fun showSmsRestrictedSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle("Activer le contrôle SMS hors-ligne")
            .setMessage(
                "Pour bloquer et débloquer ce téléphone par SMS sans Internet :\n\n" +
                    "1. Appuyez sur « Ouvrir Paramètres ».\n" +
                    "2. Sur Android 13–16 : appuyez sur ⋮ en haut à droite → « Autoriser les paramètres restreints » (si affiché).\n" +
                    "3. Allez dans Autorisations → SMS → Autoriser."
            )
            .setPositiveButton("Ouvrir Paramètres") { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Exception) {
                }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun showOfflineCodeDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Code à 9 chiffres (ex: 482917305)"
        }
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("Code de Contrôle Hors-Ligne")
            .setMessage("Entrez un code à 9 chiffres généré depuis le Dashboard LockER (Bloquer ou Débloquer sans Internet).")
            .setView(container)
            .setPositiveButton("Valider") { _, _ ->
                when (val outcome = OfflineCrypto.verifyAndConsumeOfflineCode(this, input.text.toString())) {
                    is OfflineCrypto.OfflineCodeOutcome.Success -> {
                        if (outcome.match.isUnlock) {
                            policyManager.unlockDevice()
                            Toast.makeText(
                                this,
                                "✓ Bail hors-ligne prolongé (+${outcome.match.leaseHours}h) !",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            policyManager.lockDevice(
                                reason = "Verrouillage hors-ligne par code administrateur",
                                supportPhone = NetworkConfig.getSupportPhone(this)
                            )
                            finish()
                        }
                        refreshReadinessChecklist()
                    }
                    is OfflineCrypto.OfflineCodeOutcome.Cooldown -> {
                        Toast.makeText(this, "Trop d'essais. Réessayez dans ${outcome.remainingSeconds}s.", Toast.LENGTH_LONG).show()
                    }
                    is OfflineCrypto.OfflineCodeOutcome.NoAuthToken -> {
                        Toast.makeText(this, "Synchronisez d'abord une fois le téléphone en ligne.", Toast.LENGTH_LONG).show()
                    }
                    is OfflineCrypto.OfflineCodeOutcome.Invalid -> {
                        Toast.makeText(this, "Code hors-ligne incorrect ou déjà utilisé.", Toast.LENGTH_LONG).show()
                    }
                }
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
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            candidates.add(Manifest.permission.RECEIVE_SMS)
        }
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

    private fun refreshWsStatusLabel() {
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val revokedByAdmin = prefs.getBoolean("admin_revocation_allowed", false)
        if (revokedByAdmin) {
            tvFcmToken.text = "● Push Cloud : Droits révoqués par l'administrateur"
            tvFcmToken.setTextColor(Color.parseColor("#94A3B8"))
            return
        }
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
        val prefs = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
        val revokedByAdmin = prefs.getBoolean("admin_revocation_allowed", false)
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

        if (revokedByAdmin && !isDeviceOwner && !isAdminActive) {
            tvAdminStatus.text = "🔓 Droits révoqués par l'administrateur (Désinstallation libre)"
            tvAdminStatus.setTextColor(Color.parseColor("#F59E0B"))
            btnUninstallApp.visibility = View.VISIBLE
            btnGrantAllAuto.visibility = View.GONE
            btnRequestAdmin.visibility = View.GONE
            btnRequestOverlay.visibility = View.GONE
            btnRequestPermissions.visibility = View.GONE
            btnRequestBattery.visibility = View.GONE
            btnRequestSms.visibility = View.GONE
            return
        }

        btnUninstallApp.visibility = View.GONE

        if (isDeviceOwner) {
            tvAdminStatus.text = "● Droits MDM : Device Owner ACTIF (Seul l'admin peut révoquer)"
            tvAdminStatus.setTextColor(Color.parseColor("#10B981"))
            btnRequestAdmin.visibility = View.GONE
        } else if (isAdminActive) {
            tvAdminStatus.text = "● Droits MDM : Admin ACTIF (Seul l'admin peut révoquer)"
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

        val allGranted = LockerApp.areAllPermissionsGranted(this)
        btnGrantAllAuto.visibility = if (allGranted) View.GONE else View.VISIBLE

        val hasTelephony = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val hasSms = !hasTelephony ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        btnRequestSms.visibility = if (hasTelephony && !hasSms) View.VISIBLE else View.GONE
        val hasToken = !prefs.getString("device_auth_token", "").isNullOrBlank()
        val leaseSummary = OfflineCrypto.getLeaseRemainingSummary(this)
        if (hasToken && hasSms) {
            tvOfflineStatus.text = "● Hors-Ligne (SMS + Code) : ✓ Actif ($leaseSummary)"
            tvOfflineStatus.setTextColor(Color.parseColor("#10B981"))
        } else if (hasToken) {
            tvOfflineStatus.text = "● Hors-Ligne (Code 9 chiffres) : ✓ Actif | SMS : ⚠ Non autorisé ($leaseSummary)"
            tvOfflineStatus.setTextColor(Color.parseColor("#F59E0B"))
        } else {
            tvOfflineStatus.text = "● Hors-Ligne : En attente 1ère synchro en ligne"
            tvOfflineStatus.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestActiveLocationFix() {
        try {
            val hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasLoc) return

            val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (!try { lm.isProviderEnabled(provider) } catch (_: Exception) { false }) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(this)) { loc ->
                        if (loc != null) {
                            displayLocation(loc)
                            LockerApp.postTelemetryUpdate(this, loc.latitude, loc.longitude)
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(provider, object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            displayLocation(location)
                            LockerApp.postTelemetryUpdate(this@MainActivity, location.latitude, location.longitude)
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                        override fun onProviderEnabled(provider: String) {}
                        override fun onProviderDisabled(provider: String) {}
                    }, Looper.getMainLooper())
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun displayLocation(loc: Location) {
        tvGpsCoords.text = "🛰️ GPS Matériel : ${String.format("%.5f", loc.latitude)}° N, ${String.format("%.5f", loc.longitude)}° E"
        tvGpsCoords.setTextColor(Color.parseColor("#10B981"))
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
                displayLocation(loc)
            } else {
                tvGpsCoords.text = "🛰️ GPS Matériel : Recherche du signal satellite..."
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

    private fun syncWithCloud(reconnectWs: Boolean, reEnroll: Boolean = false) {
        tvCloudStatus.text = "● Connexion au Cloud LockER..."
        tvCloudStatus.setTextColor(Color.parseColor("#F59E0B"))

        Thread {
            val outcome = LockerApp.registerDeviceSync(this, reEnroll = reEnroll)
            val revoked = getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                .getBoolean("admin_revocation_allowed", false)
            if (outcome.success) {
                if (reconnectWs) {
                    LockerPersistentService.reconnect(this)
                } else {
                    LockerPersistentService.start(this)
                }
            }
            runOnUiThread {
                if (revoked) {
                    tvCloudStatus.text = "🔓 Droits révoqués par l'administrateur"
                    tvCloudStatus.setTextColor(Color.parseColor("#F59E0B"))
                    refreshReadinessChecklist()
                } else if (outcome.success) {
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
