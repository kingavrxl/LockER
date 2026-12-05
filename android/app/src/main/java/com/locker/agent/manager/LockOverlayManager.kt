package com.locker.agent.manager

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.locker.agent.LockerApp
import com.locker.agent.R
import com.locker.agent.ui.OfflineUnlockPanelHelper
import com.locker.agent.util.NetworkConfig
import com.locker.agent.util.OfflineCrypto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Gère une fenêtre Overlay plein écran (TYPE_APPLICATION_OVERLAY) pour garantir
 * un verrouillage Kiosk effectif même sur les appareils non-Device-Owner
 * (téléphones déjà configurés sans réinitialisation d'usine).
 */
object LockOverlayManager {

    private const val TAG = "LockOverlayManager"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient()

    private var overlayView: View? = null
    private var pillView: View? = null
    private var bannerView: View? = null
    private var currentReason: String = "Échéance journalière dépassée"
    private var currentSupportPhone: String = NetworkConfig.DEFAULT_SUPPORT_PHONE

    @Volatile
    private var dialerGraceUntilElapsed: Long = 0L

    fun isDialerGraceActive(): Boolean {
        return SystemClock.elapsedRealtime() < dialerGraceUntilElapsed
    }

    fun grantDialerGrace(context: Context, durationMs: Long = 45_000L) {
        dialerGraceUntilElapsed = SystemClock.elapsedRealtime() + durationMs
        val appCtx = context.applicationContext
        mainHandler.post {
            removeFullOverlayInternal(appCtx)
            val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("is_locked", false) && canDrawOverlays(appCtx)) {
                showReturnPillInternal(appCtx)
            }
        }
    }

    fun clearDialerGrace() {
        dialerGraceUntilElapsed = 0L
    }

    fun canDrawOverlays(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun isShowing(): Boolean = overlayView != null

    fun show(context: Context, reason: String, supportPhone: String) {
        val appCtx = context.applicationContext
        currentReason = reason.ifBlank { "Échéance journalière dépassée" }
        currentSupportPhone = supportPhone.ifBlank { NetworkConfig.getSupportPhone(appCtx) }

        if (!canDrawOverlays(appCtx)) return

        mainHandler.post {
            val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("is_locked", false)) {
                hideInternal(appCtx)
                return@post
            }
            if (isDialerGraceActive()) {
                showReturnPillInternal(appCtx)
                return@post
            }
            removeReturnPillInternal(appCtx)
            if (overlayView != null) {
                overlayView?.findViewById<TextView>(R.id.tvLockReason)?.text = "Motif : $currentReason"
                return@post
            }
            showFullOverlayInternal(appCtx)
        }
    }

    fun hide(context: Context) {
        val appCtx = context.applicationContext
        dialerGraceUntilElapsed = 0L
        mainHandler.post {
            hideInternal(appCtx)
        }
    }

    private fun hideInternal(appCtx: Context) {
        removeFullOverlayInternal(appCtx)
        removeReturnPillInternal(appCtx)
    }

    /**
     * Affiche une bannière flottante interactive (message administrateur, alarme sonore ou confirmation de désinstallation)
     * au-dessus de n'importe quelle application lorsque SYSTEM_ALERT_WINDOW est accordé.
     */
    fun showAdminBanner(
        context: Context,
        title: String,
        message: String,
        accentHex: String = "#10B981",
        primaryButtonLabel: String = "Fermer",
        onPrimaryClick: (() -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        if (!canDrawOverlays(appCtx)) return

        mainHandler.post {
            hideAdminBannerInternal(appCtx)
            try {
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                val card = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(36, 32, 36, 32)
                    background = GradientDrawable().apply {
                        cornerRadius = 28f
                        setColor(Color.parseColor("#F50B152B"))
                        setStroke(3, Color.parseColor(accentHex))
                    }
                }

                val tvTitle = TextView(appCtx).apply {
                    text = title
                    setTextColor(Color.parseColor(accentHex))
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                }

                val tvMsg = TextView(appCtx).apply {
                    text = message
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    setPadding(0, 12, 0, 20)
                }

                val btnRow = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }

                val btnClose = Button(appCtx).apply {
                    text = "Fermer"
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener {
                        hideAdminBannerInternal(appCtx)
                    }
                }

                val btnAction = Button(appCtx).apply {
                    text = primaryButtonLabel
                    setTextColor(Color.WHITE)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(28, 12, 28, 12)
                    background = GradientDrawable().apply {
                        cornerRadius = 18f
                        setColor(Color.parseColor(accentHex))
                    }
                    setOnClickListener {
                        hideAdminBannerInternal(appCtx)
                        onPrimaryClick?.invoke()
                    }
                }

                if (onPrimaryClick != null) {
                    btnRow.addView(btnClose)
                }
                btnRow.addView(btnAction)

                card.addView(tvTitle)
                card.addView(tvMsg)
                card.addView(btnRow)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    getWindowType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = 64
                }

                wm.addView(card, params)
                bannerView = card
            } catch (e: Exception) {
                Log.w(TAG, "showAdminBanner: ${e.message}")
            }
        }
    }

    fun hideAdminBanner(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post {
            hideAdminBannerInternal(appCtx)
        }
    }

    private fun hideAdminBannerInternal(appCtx: Context) {
        val view = bannerView ?: return
        bannerView = null
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeViewImmediate(view)
        } catch (e: Exception) {
            Log.d(TAG, "hideAdminBannerInternal: ${e.message}")
        }
    }

    private fun getWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ERROR
        }
    }

    private fun showFullOverlayInternal(appCtx: Context) {
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val themedCtx = ContextThemeWrapper(appCtx, android.R.style.Theme_DeviceDefault_NoActionBar)
            val root = object : FrameLayout(themedCtx) {
                override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                    if (event?.keyCode == KeyEvent.KEYCODE_BACK ||
                        event?.keyCode == KeyEvent.KEYCODE_HOME ||
                        event?.keyCode == KeyEvent.KEYCODE_APP_SWITCH
                    ) {
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }

            val content = LayoutInflater.from(themedCtx).inflate(R.layout.activity_lock_screen, root, false)
            root.addView(content)

            val tvReason = content.findViewById<TextView>(R.id.tvLockReason)
            val btnPayNow = content.findViewById<Button>(R.id.btnPayNow)
            val btnRefresh = content.findViewById<Button>(R.id.btnRefreshStatus)
            val btnCallSupport = content.findViewById<Button>(R.id.btnCallSupport)
            val btnEmergency = content.findViewById<Button>(R.id.btnEmergencyCall)

            tvReason?.text = "Motif : $currentReason"

            // Sous-menu Mobile Money inline (évite AlertDialog sur un contexte Service)
            var momoPanel: LinearLayout? = null
            btnPayNow?.setOnClickListener {
                val parent = btnPayNow.parent as? LinearLayout
                if (momoPanel == null && parent != null) {
                    val panel = LinearLayout(themedCtx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, 8, 0, 8)
                    }
                    val btnMtn = Button(themedCtx).apply {
                        text = "🟡 MTN Mobile Money (*133#)"
                        setBackgroundColor(Color.parseColor("#F59E0B"))
                        setTextColor(Color.BLACK)
                        setOnClickListener {
                            launchDialer(appCtx, Uri.parse("tel:" + Uri.encode("*133#")))
                        }
                    }
                    val btnMoov = Button(themedCtx).apply {
                        text = "🔵 Moov Money Bénin (*880#)"
                        setBackgroundColor(Color.parseColor("#2563EB"))
                        setTextColor(Color.WHITE)
                        setOnClickListener {
                            launchDialer(appCtx, Uri.parse("tel:" + Uri.encode("*880#")))
                        }
                    }
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 8 }
                    panel.addView(btnMtn, lp)
                    panel.addView(btnMoov, lp)
                    val idx = parent.indexOfChild(btnPayNow) + 1
                    parent.addView(panel, idx)
                    momoPanel = panel
                } else {
                    momoPanel?.visibility = if (momoPanel?.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            }

            btnCallSupport?.setOnClickListener {
                launchDialer(appCtx, Uri.parse("tel:$currentSupportPhone"))
            }

            btnEmergency?.setOnClickListener {
                launchDialer(appCtx, Uri.parse("tel:112"))
            }

            btnRefresh?.setOnClickListener {
                Toast.makeText(appCtx, "Vérification auprès du serveur central...", Toast.LENGTH_SHORT).show()
                verifyPaymentOnServer(appCtx)
            }

            OfflineUnlockPanelHelper.bind(
                rootView = content,
                context = appCtx,
                onUnlocked = { match ->
                    Toast.makeText(
                        appCtx,
                        "✓ Déblocage hors-ligne validé (+${match.leaseHours}h) !",
                        Toast.LENGTH_LONG
                    ).show()
                    LockerPolicyManager(appCtx).unlockDevice()
                }
            )

            val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                getWindowType(),
                flags,
                PixelFormat.OPAQUE
            ).apply {
                gravity = Gravity.CENTER
            }

            wm.addView(root, params)
            overlayView = root
            Log.i(TAG, "Overlay Kiosk LockER affiché avec succès.")
        } catch (e: Exception) {
            Log.e(TAG, "Erreur affichage overlay: ${e.message}", e)
        }
    }

    private fun launchDialer(appCtx: Context, uri: Uri) {
        try {
            grantDialerGrace(appCtx, 45_000L)
            val dialIntent = Intent(Intent.ACTION_DIAL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(dialIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Impossible d'ouvrir le composeur téléphonique: ${e.message}")
            Toast.makeText(appCtx, "Composeur indisponible sur cet appareil.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showReturnPillInternal(appCtx: Context) {
        if (pillView != null) return
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val pill = TextView(appCtx).apply {
                text = "🔒 Retour LockER"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#DC2626"))
                setPadding(26, 14, 26, 14)
                textSize = 12f
                setOnClickListener {
                    clearDialerGrace()
                    val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                    if (prefs.getBoolean("is_locked", false)) {
                        show(appCtx, currentReason, currentSupportPhone)
                    } else {
                        hide(appCtx)
                    }
                }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                getWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 24
                y = 96
            }
            wm.addView(pill, params)
            pillView = pill
        } catch (e: Exception) {
            Log.d(TAG, "showReturnPillInternal: ${e.message}")
        }
    }

    private fun removeFullOverlayInternal(appCtx: Context) {
        val view = overlayView ?: return
        overlayView = null
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeViewImmediate(view)
        } catch (e: Exception) {
            Log.d(TAG, "removeFullOverlayInternal: ${e.message}")
        }
    }

    private fun removeReturnPillInternal(appCtx: Context) {
        val view = pillView ?: return
        pillView = null
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeViewImmediate(view)
        } catch (e: Exception) {
            Log.d(TAG, "removeReturnPillInternal: ${e.message}")
        }
    }

    private fun verifyPaymentOnServer(appCtx: Context) {
        Thread {
            try {
                val prefs = appCtx.getSharedPreferences("locker_prefs", Context.MODE_PRIVATE)
                val imei = LockerApp.resolveDeviceImei(appCtx)
                val androidId = Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
                val token = prefs.getString("device_auth_token", "") ?: ""
                val json = JSONObject().apply {
                    put("imei", imei)
                    put("android_id", androidId)
                    put("device_token", token)
                }
                val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder()
                    .url(NetworkConfig.getHeartbeatUrl(appCtx))
                    .post(body)
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val respBody = resp.body?.string() ?: ""
                        val obj = JSONObject(respBody)
                        val isLocked = obj.optBoolean("is_locked", true)
                        val leaseExp = obj.optString("lease_expires_at", "")
                        val leaseRem = if (obj.has("lease_remaining_seconds")) obj.optLong("lease_remaining_seconds", -1L) else -1L
                        val returnedImei = obj.optString("imei", "")
                        val returnedToken = obj.optString("auth_token", "")
                        val editor = prefs.edit().putBoolean("server_removed", false)
                        if (returnedImei.isNotBlank()) editor.putString("assigned_imei", returnedImei)
                        if (returnedToken.isNotBlank()) editor.putString("device_auth_token", returnedToken)
                        editor.apply()
                        if (!isLocked) {
                            OfflineCrypto.syncLeaseFromServer(
                                appCtx,
                                leaseExp.ifBlank { null },
                                if (leaseRem >= 0L) leaseRem else null
                            )
                        }
                        mainHandler.post {
                            if (!isLocked) {
                                Toast.makeText(appCtx, "Déverrouillage validé par le serveur !", Toast.LENGTH_LONG).show()
                                LockerPolicyManager(appCtx).unlockDevice()
                                com.locker.agent.service.LockerPersistentService.reconnect(appCtx)
                            } else {
                                Toast.makeText(appCtx, "Terminal toujours bloqué sur le serveur.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        mainHandler.post {
                            Toast.makeText(appCtx, "Serveur HTTP ${resp.code}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(appCtx, "Impossible de joindre le serveur central.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }
}
