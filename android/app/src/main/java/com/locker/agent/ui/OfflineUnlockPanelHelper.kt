package com.locker.agent.ui

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.locker.agent.R
import com.locker.agent.util.OfflineCrypto

/**
 * Attache le panneau tactile de saisie de code hors-ligne (9 chiffres)
 * de manière identique sur LockScreenActivity (Device Owner) et LockOverlayManager (Standard Overlay),
 * sans dépendre du clavier système ni d'Internet.
 */
object OfflineUnlockPanelHelper {

    private fun formatDigits(raw: String): String {
        val clean = raw.take(9)
        if (clean.isEmpty()) return "--- --- ---"
        val sb = StringBuilder()
        for (i in clean.indices) {
            if (i > 0 && i % 3 == 0) sb.append("-")
            sb.append(clean[i])
        }
        return sb.toString()
    }

    fun bind(
        rootView: View,
        context: Context,
        onUnlocked: (OfflineCrypto.OfflineCodeMatch) -> Unit,
        onLocked: (OfflineCrypto.OfflineCodeMatch) -> Unit = {}
    ) {
        val btnToggle = rootView.findViewById<Button>(R.id.btnOfflineUnlock) ?: return
        val panel = rootView.findViewById<LinearLayout>(R.id.offlineCodePanel) ?: return
        val tvDigits = rootView.findViewById<TextView>(R.id.tvOfflineCodeDigits) ?: return
        val tvStatus = rootView.findViewById<TextView>(R.id.tvOfflineCodeStatus) ?: return
        val btnClear = rootView.findViewById<Button>(R.id.btnKeyBackspace) ?: return
        val btnSubmit = rootView.findViewById<Button>(R.id.btnValidateOfflineCode) ?: return

        val digitBuffer = StringBuilder()

        fun refreshDisplay() {
            tvDigits.text = formatDigits(digitBuffer.toString())
        }

        btnToggle.setOnClickListener {
            panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            tvStatus.text = "Entrez le code à 9 chiffres fourni par votre gestionnaire"
            tvStatus.setTextColor(Color.parseColor("#CBD5E1"))
        }

        val digitButtons = listOf(
            R.id.btnKey0 to "0",
            R.id.btnKey1 to "1",
            R.id.btnKey2 to "2",
            R.id.btnKey3 to "3",
            R.id.btnKey4 to "4",
            R.id.btnKey5 to "5",
            R.id.btnKey6 to "6",
            R.id.btnKey7 to "7",
            R.id.btnKey8 to "8",
            R.id.btnKey9 to "9"
        )

        for ((btnId, digit) in digitButtons) {
            rootView.findViewById<Button>(btnId)?.setOnClickListener {
                if (digitBuffer.length < 9) {
                    digitBuffer.append(digit)
                    refreshDisplay()
                    tvStatus.text = ""
                }
            }
        }

        btnClear.setOnClickListener {
            if (digitBuffer.isNotEmpty()) {
                digitBuffer.deleteCharAt(digitBuffer.length - 1)
                refreshDisplay()
            }
        }
        btnClear.setOnLongClickListener {
            digitBuffer.setLength(0)
            refreshDisplay()
            true
        }

        btnSubmit.setOnClickListener {
            val entered = digitBuffer.toString()
            if (entered.length < 9) {
                tvStatus.text = "Veuillez saisir les 9 chiffres du code."
                tvStatus.setTextColor(Color.parseColor("#F59E0B"))
                return@setOnClickListener
            }

            when (val outcome = OfflineCrypto.verifyAndConsumeOfflineCode(context, entered)) {
                is OfflineCrypto.OfflineCodeOutcome.Success -> {
                    digitBuffer.setLength(0)
                    refreshDisplay()
                    if (outcome.match.isUnlock) {
                        tvStatus.text = "✓ Code valide ! Déblocage (+${outcome.match.leaseHours}h)..."
                        tvStatus.setTextColor(Color.parseColor("#10B981"))
                        onUnlocked(outcome.match)
                    } else {
                        tvStatus.text = "🔒 Verrouillage hors-ligne activé."
                        tvStatus.setTextColor(Color.parseColor("#EF4444"))
                        onLocked(outcome.match)
                    }
                }
                is OfflineCrypto.OfflineCodeOutcome.Cooldown -> {
                    tvStatus.text = "Trop d'essais. Réessayez dans ${outcome.remainingSeconds}s."
                    tvStatus.setTextColor(Color.parseColor("#EF4444"))
                }
                is OfflineCrypto.OfflineCodeOutcome.NoAuthToken -> {
                    tvStatus.text = "Terminal non initialisé en ligne (clé absente)."
                    tvStatus.setTextColor(Color.parseColor("#EF4444"))
                }
                is OfflineCrypto.OfflineCodeOutcome.Invalid -> {
                    tvStatus.text = "Code hors-ligne incorrect ou déjà utilisé."
                    tvStatus.setTextColor(Color.parseColor("#EF4444"))
                }
            }
        }

        refreshDisplay()
    }
}
