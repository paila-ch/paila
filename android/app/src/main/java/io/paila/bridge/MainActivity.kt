package io.paila.bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.paila.bridge.capabilities.NotificationBridge
import io.paila.bridge.capabilities.SensorRadioProvider
import io.paila.bridge.capabilities.UiAutomationBridge

/**
 * Live PAILA Bridge dashboard on its dedicated smartphone:
 * - Starts and monitors the local MCP bridge service (127.0.0.1:8765)
 * - Captures NFC tag intents
 * - Shows permission readiness & quick links to Android settings
 * - Renders pending Tier-2 owner approvals with Approve / Deny buttons
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var approvalsContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleNfcIntent(intent)
        startBridgeService()
        buildUi()
        refreshDashboard()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleNfcIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
    }

    private fun startBridgeService() {
        val svcIntent = Intent(this, PailaBridgeService::class.java)
        startForegroundService(svcIntent)
    }

    @Suppress("DEPRECATION")
    private fun handleNfcIntent(intent: Intent) {
        if (intent.action == NfcAdapter.ACTION_TAG_DISCOVERED ||
            intent.action == NfcAdapter.ACTION_TECH_DISCOVERED ||
            intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED
        ) {
            val tag: Tag? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            } else {
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            }
            if (tag != null) {
                SensorRadioProvider.recordNfcTag(tag)
                Toast.makeText(this, "NFC tag captured by PAILA Bridge", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 64, 40, 48)
            setBackgroundColor(Color.parseColor("#070B14"))
        }

        val title = TextView(this).apply {
            text = "PAILA Hardware Bridge"
            textSize = 24f
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 16, 0, 24)
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        btnRow.addView(makeButton("Refresh Status & Approvals") { refreshDashboard() })
        btnRow.addView(makeButton("Copy Bridge Token") { copyPrefToken(PailaBridgeService.KEY_BRIDGE_TOKEN, "Bridge token") })
        btnRow.addView(makeButton("Copy Owner Approval Token") { copyPrefToken(PailaBridgeService.KEY_OWNER_TOKEN, "Owner token") })
        btnRow.addView(makeButton("Enable Notification Access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        btnRow.addView(makeButton("Enable Accessibility Service") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })

        val approvalsHeader = TextView(this).apply {
            text = "Pending Tier-2 Owner Approvals"
            textSize = 18f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 32, 0, 12)
        }
        approvalsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        root.addView(title)
        root.addView(statusView)
        root.addView(btnRow)
        root.addView(approvalsHeader)
        root.addView(approvalsContainer)

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun copyPrefToken(key: String, label: String) {
        val prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        val token = PailaBridgeService.getOrCreateToken(prefs, key)
        copySensitiveClip(label, token)
        Toast.makeText(this, "$label copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun copySensitiveClip(label: String, secret: String) {
        val clip = ClipData.newPlainText(label, secret)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(clip)
    }

    private fun refreshDashboard() {
        val port = PailaBridgeService.runningPort
        val lines = listOf(
            "Endpoint: " + if (port > 0) "http://127.0.0.1:$port/mcp" else "Starting...",
            "Notification Bridge: " + if (NotificationBridge.connected) "CONNECTED" else "Not enabled",
            "Accessibility Bridge: " + if (UiAutomationBridge.isConnected) "CONNECTED" else "Not enabled"
        )
        statusView.text = lines.joinToString("\n")

        approvalsContainer.removeAllViews()
        val pending = PailaBridgeService.activePolicyGate?.listApprovals(onlyPending = true).orEmpty()
        if (pending.isEmpty()) {
            approvalsContainer.addView(TextView(this).apply {
                text = "No pending approvals."
                setTextColor(Color.parseColor("#94A3B8"))
            })
            return
        }
        pending.forEach { req ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 16, 16, 24)
            }
            card.addView(TextView(this).apply {
                text = "${req.toolName} (${req.id})\nReason: ${req.reason}\nArgs: ${req.argsSummary}"
                setTextColor(Color.parseColor("#F1F5F9"))
            })
            card.addView(makeButton("Approve ${req.id}") {
                val (_, token) = PailaBridgeService.activePolicyGate?.decide(req.id, true) ?: (null to null)
                if (token != null) {
                    copySensitiveClip("PAILA Approval Token", token)
                    Toast.makeText(this, "Approved! Token copied.", Toast.LENGTH_SHORT).show()
                }
                refreshDashboard()
            })
            card.addView(makeButton("Deny ${req.id}") {
                PailaBridgeService.activePolicyGate?.decide(req.id, false)
                refreshDashboard()
            })
            approvalsContainer.addView(card)
        }
    }
}
