package io.paila.bridge

import android.app.Activity
import android.app.ActivityManager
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
import io.paila.bridge.admin.DeviceOwnerController
import io.paila.bridge.capabilities.DeviceStatusProvider
import io.paila.bridge.capabilities.NotificationBridge
import io.paila.bridge.capabilities.SensorRadioProvider
import io.paila.bridge.capabilities.UiAutomationBridge

/**
 * Phase 3 PAILA Live Status Face & Owner Control Dashboard on its dedicated smartphone:
 * - Calm Live / Paused status banner with instant physical Pause / Resume kill-switch
 * - Live telemetry (Pocket / Docked mode, battery %, Device-Owner managed badge)
 * - Optional Device-Owner Lock-Task Live Face mode and one-tap managed policy sync
 * - NFC tag intake, permission shortcuts, and pending Tier-2 owner approvals
 */
class MainActivity : Activity() {

    private lateinit var liveBannerView: TextView
    private lateinit var statusView: TextView
    private lateinit var pauseButton: Button
    private lateinit var kioskButton: Button
    private lateinit var applyPolicyButton: Button
    private lateinit var approvalsContainer: LinearLayout
    private lateinit var deviceOwnerController: DeviceOwnerController
    private lateinit var localDeviceStatusProvider: DeviceStatusProvider

    private val bridgeStateListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                syncLockTaskIfRequested()
                refreshDashboard()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceOwnerController = DeviceOwnerController(this)
        localDeviceStatusProvider = DeviceStatusProvider(this)
        handleNfcIntent(intent)
        startBridgeService()
        buildUi()
        refreshDashboard()
    }

    override fun onStart() {
        super.onStart()
        PailaBridgeService.addStateListener(bridgeStateListener)
    }

    override fun onStop() {
        PailaBridgeService.removeStateListener(bridgeStateListener)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleNfcIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        syncLockTaskIfRequested()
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
            setPadding(40, 56, 40, 48)
            setBackgroundColor(Color.parseColor("#08111F"))
        }

        val title = TextView(this).apply {
            text = "PAILA"
            textSize = 30f
            setTextColor(Color.parseColor("#F8FAFC"))
        }

        liveBannerView = TextView(this).apply {
            textSize = 18f
            setPadding(24, 20, 24, 20)
            setBackgroundColor(Color.parseColor("#111D31"))
            setTextColor(Color.parseColor("#34D399"))
        }

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 18, 0, 22)
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        pauseButton = makeButton("Pause PAILA (Mute Actions)") { togglePauseSwitch() }
        kioskButton = makeButton("Toggle Live-Face Lock-Task") { toggleKioskLockTask() }
        applyPolicyButton = makeButton("Apply Device-Owner Policies") {
            val res = deviceOwnerController.applyManagedPolicies()
            val msg = if (res.optBoolean("ok")) {
                "Policies applied (${res.optInt("grantedPermissionsCount")} perms granted)"
            } else {
                res.optString("error", "Not a Device Owner")
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            refreshDashboard()
        }

        btnRow.addView(pauseButton)
        btnRow.addView(makeButton("Refresh Status & Approvals") { refreshDashboard() })
        btnRow.addView(kioskButton)
        btnRow.addView(applyPolicyButton)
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
        root.addView(liveBannerView)
        root.addView(statusView)
        root.addView(btnRow)
        root.addView(approvalsHeader)
        root.addView(approvalsContainer)

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun togglePauseSwitch() {
        val prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        val gate = PailaBridgeService.activePolicyGate
        val nextPaused = if (gate != null) {
            !gate.paused
        } else {
            !prefs.getBoolean(PailaBridgeService.KEY_PAUSED, false)
        }
        gate?.paused = nextPaused
        prefs.edit().putBoolean(PailaBridgeService.KEY_PAUSED, nextPaused).apply()
        val label = if (nextPaused) "PAILA paused — all actions blocked" else "PAILA resumed"
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        refreshDashboard()
    }

    private fun toggleKioskLockTask() {
        if (deviceOwnerController.isDeviceOwner() && !deviceOwnerController.isLockTaskPermitted()) {
            deviceOwnerController.applyManagedPolicies()
        }
        if (!deviceOwnerController.isDeviceOwner() || !deviceOwnerController.isLockTaskPermitted()) {
            Toast.makeText(this, "Lock-Task requires Device-Owner QR setup", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, PailaBridgeService.kioskModeRequested)
        val next = !current
        if (next) {
            deviceOwnerController.applyManagedPolicies()
        }
        PailaBridgeService.kioskModeRequested = next
        prefs.edit()
            .putBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, next)
            .apply()
        syncLockTaskIfRequested()
        refreshDashboard()
    }

    private fun syncLockTaskIfRequested() {
        if (!deviceOwnerController.isDeviceOwner() || !deviceOwnerController.isLockTaskPermitted()) return
        val prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        val requested = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, PailaBridgeService.kioskModeRequested)
        PailaBridgeService.kioskModeRequested = requested
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val inLockTask = am != null && am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        try {
            if (requested && !inLockTask) {
                startLockTask()
            } else if (!requested && inLockTask) {
                stopLockTask()
            }
        } catch (_: Exception) {
        }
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
        val prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        val port = PailaBridgeService.runningPort
        val paused = PailaBridgeService.activePolicyGate?.paused
            ?: prefs.getBoolean(PailaBridgeService.KEY_PAUSED, false)
        val kioskRequested = prefs.getBoolean(
            DeviceOwnerController.KEY_KIOSK_REQUESTED,
            PailaBridgeService.kioskModeRequested
        )
        PailaBridgeService.kioskModeRequested = kioskRequested
        val isDeviceOwner = deviceOwnerController.isDeviceOwner()
        val telemetry = (PailaBridgeService.activeDeviceStatusProvider ?: localDeviceStatusProvider).getStatus(
            ambientLux = PailaBridgeService.activeSensorRadioProvider?.ambientLux,
            isNearProximity = PailaBridgeService.activeSensorRadioProvider?.nearProximity
        )

        val modeHint = telemetry?.optString("modeHint", "pocket")?.uppercase() ?: "POCKET"
        val batteryPct = telemetry?.optInt("batteryPct", -1) ?: -1
        val charging = telemetry?.optBoolean("charging", false) == true

        if (paused) {
            liveBannerView.text = "PAUSED · Actions muted on this device"
            liveBannerView.setTextColor(Color.parseColor("#FBBF24"))
            pauseButton.text = "Resume PAILA"
        } else {
            val battText = if (batteryPct >= 0) "$batteryPct%" + if (charging) " (charging)" else "" else "—"
            liveBannerView.text = "● LIVE · $modeHint · Battery $battText"
            liveBannerView.setTextColor(Color.parseColor("#34D399"))
            pauseButton.text = "Pause PAILA (Mute Actions)"
        }

        kioskButton.isEnabled = isDeviceOwner
        applyPolicyButton.isEnabled = isDeviceOwner
        kioskButton.text = if (kioskRequested) {
            "Exit Live-Face Lock-Task"
        } else {
            "Enter Live-Face Lock-Task"
        }

        val lines = listOf(
            "Provisioning: " + if (isDeviceOwner) "DEVICE OWNER (Managed Dedicated Phone)" else "Standard Mode",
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
