package com.locker.agent.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.locker.agent.manager.LockOverlayManager
import com.locker.agent.manager.LockerPolicyManager

/**
 * Activité dédiée aux actions administrateur temps réel :
 * - Affichage de messages administrateur (SHOW_MESSAGE)
 * - Alerte sonore avec bouton d'arrêt (RING_ALARM)
 * - Confirmation système de désinstallation depuis un contexte Activity premier plan (UNINSTALL)
 */
class RemoteAlertActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"

        const val MODE_MESSAGE = "MESSAGE"
        const val MODE_ALARM = "ALARM"
        const val MODE_UNINSTALL = "UNINSTALL"

        fun createIntent(context: Context, mode: String, title: String, message: String): Intent {
            return Intent(context.applicationContext, RemoteAlertActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_MESSAGE, message)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        renderIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        renderIntent(intent)
    }

    private fun renderIntent(incoming: Intent?) {
        val mode = incoming?.getStringExtra(EXTRA_MODE) ?: MODE_MESSAGE
        val title = incoming?.getStringExtra(EXTRA_TITLE) ?: "Information LockER"
        val message = incoming?.getStringExtra(EXTRA_MESSAGE) ?: ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#E6070D1E"))
            setPadding(48, 48, 48, 48)
        }

        val accentHex = when (mode) {
            MODE_ALARM -> "#F59E0B"
            MODE_UNINSTALL -> "#EF4444"
            else -> "#10B981"
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            background = GradientDrawable().apply {
                cornerRadius = 36f
                setColor(Color.parseColor("#0B152B"))
                setStroke(3, Color.parseColor(accentHex))
            }
        }

        val tvBadge = TextView(this).apply {
            text = when (mode) {
                MODE_ALARM -> "🔔 ALERTE SONORE ADMINISTRATEUR"
                MODE_UNINSTALL -> "🗑️ DÉSINSTALLATION LOCKER"
                else -> "💬 MESSAGE ADMINISTRATEUR LOCKER"
            }
            setTextColor(Color.parseColor(accentHex))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
        }

        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 18, 0, 14)
        }

        val tvBody = TextView(this).apply {
            text = message.ifBlank { "Action ordonnée par l'administrateur de la flotte." }
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 15f
            setPadding(0, 0, 0, 32)
        }

        val btnPrimary = Button(this).apply {
            text = when (mode) {
                MODE_ALARM -> "🔇 ARRÊTER LA SONNERIE"
                MODE_UNINSTALL -> "🗑️ DÉSINSTALLER L'APPLICATION"
                else -> "✓ J'AI COMPRIS / FERMER"
            }
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setPadding(24, 28, 24, 28)
            background = GradientDrawable().apply {
                cornerRadius = 24f
                setColor(Color.parseColor(accentHex))
            }
            setOnClickListener {
                when (mode) {
                    MODE_ALARM -> {
                        LockerPolicyManager.stopRingAlarm(this@RemoteAlertActivity)
                        LockOverlayManager.hideAdminBanner(this@RemoteAlertActivity)
                        finish()
                    }
                    MODE_UNINSTALL -> {
                        LockOverlayManager.hideAdminBanner(this@RemoteAlertActivity)
                        launchSystemUninstall()
                    }
                    else -> {
                        LockOverlayManager.hideAdminBanner(this@RemoteAlertActivity)
                        finish()
                    }
                }
            }
        }

        card.addView(tvBadge)
        card.addView(tvTitle)
        card.addView(tvBody)
        card.addView(btnPrimary)

        if (mode == MODE_UNINSTALL) {
            val btnClose = Button(this).apply {
                text = "Fermer"
                setTextColor(Color.parseColor("#94A3B8"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { finish() }
            }
            card.addView(btnClose)
            // Ouvrir également la boîte système de désinstallation dès l'affichage premier plan
            card.postDelayed({
                if (!isFinishing) {
                    launchSystemUninstall()
                }
            }, 350L)
        }

        root.addView(card)
        setContentView(root)
    }

    private fun launchSystemUninstall() {
        try {
            val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(delIntent)
            finish()
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            } catch (_: Exception) {
            }
        }
    }
}
