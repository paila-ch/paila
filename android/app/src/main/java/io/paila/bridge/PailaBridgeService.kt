package io.paila.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.paila.bridge.admin.DeviceOwnerController
import io.paila.bridge.capabilities.CommsProvider
import io.paila.bridge.capabilities.DeviceStatusProvider
import io.paila.bridge.capabilities.MediaProvider
import io.paila.bridge.capabilities.NotificationBridge
import io.paila.bridge.capabilities.SensorRadioProvider
import io.paila.bridge.capabilities.UiAutomationBridge
import io.paila.bridge.mcp.McpServer
import io.paila.bridge.mcp.ToolDefinition
import io.paila.bridge.mcp.ToolRegistry
import io.paila.bridge.mcp.optNonNullString
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyGate
import io.paila.bridge.ui.ActivityEntry
import io.paila.bridge.ui.ActivityLog
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Foreground service hosting the local-only PAILA Hardware MCP Server (127.0.0.1:8765).
 */
class PailaBridgeService : Service() {

    private lateinit var sensorRadioProvider: SensorRadioProvider
    private lateinit var mediaProvider: MediaProvider
    private var mcpServer: McpServer? = null

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val bridgeToken = getOrCreateToken(prefs, KEY_BRIDGE_TOKEN)
        val ownerToken = getOrCreateToken(prefs, KEY_OWNER_TOKEN)
        val allowlist = prefs.getStringSet(KEY_ALLOWED_RECIPIENTS, emptySet()) ?: emptySet()

        val deviceStatus = DeviceStatusProvider(this)
        val deviceOwner = DeviceOwnerController(this)
        val comms = CommsProvider(this)
        sensorRadioProvider = SensorRadioProvider(this).apply { startSensors() }
        mediaProvider = MediaProvider(this).apply { initTts() }
        activeMediaProvider = mediaProvider

        val gate = PolicyGate(
            allowedRecipients = allowlist,
            onApprovalDecided = { notifyStateChanged() }
        ).apply {
            paused = prefs.getBoolean(KEY_PAUSED, false)
        }
        kioskModeRequested = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, false)
        val registry = ToolRegistry(
            policyGate = gate,
            activePackageProvider = { UiAutomationBridge.resolveActivePackage() },
            notificationPackageResolver = { key -> NotificationBridge.getPackageForKey(key) },
            onToolExecuted = { toolName, ok, approvalRequired ->
                // Approval requests surface as cards on the face, not as timeline moments.
                if (!approvalRequired) activityLog.record(toolName, ok)
                notifyStateChanged()
            }
        )
        registerAllTools(registry, deviceStatus, deviceOwner, comms, sensorRadioProvider, mediaProvider, gate)

        val server = McpServer(
            registry = registry,
            bridgeToken = bridgeToken,
            ownerToken = ownerToken,
            port = DEFAULT_PORT
        )
        try {
            server.start()
            mcpServer = server
            runningPort = server.boundPort
            activePolicyGate = gate
            activeDeviceStatusProvider = deviceStatus
            activeSensorRadioProvider = sensorRadioProvider
        } catch (_: Exception) {
            runningPort = -1
            activePolicyGate = null
            activeDeviceStatusProvider = null
            activeSensorRadioProvider = null
        }

        startForegroundNotification()
        notifyStateChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        mcpServer?.stop()
        mcpServer = null
        runningPort = -1
        activePolicyGate = null
        activeDeviceStatusProvider = null
        activeSensorRadioProvider = null
        activeMediaProvider = null
        notifyStateChanged()
        sensorRadioProvider.stopSensors()
        mediaProvider.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        val channelId = "paila_bridge_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "PAILA Bridge Service",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val statusText = if (runningPort > 0) {
            "Local MCP server active on 127.0.0.1:$runningPort"
        } else {
            "Local MCP server failed to bind port $DEFAULT_PORT"
        }
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("PAILA Hardware Bridge")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1001, notif)
        }
    }

    private fun registerAllTools(
        registry: ToolRegistry,
        deviceStatus: DeviceStatusProvider,
        deviceOwner: DeviceOwnerController,
        comms: CommsProvider,
        sensors: SensorRadioProvider,
        media: MediaProvider,
        gate: PolicyGate
    ) {
        registry.register(
            ToolDefinition(
                name = "phone.device_status",
                description = "Read battery, charging, thermal, network, and Pocket vs Docked mode hints.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = {
                    deviceStatus.getStatus(
                        ambientLux = sensors.ambientLux,
                        isNearProximity = sensors.nearProximity
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.notifications_list",
                description = "List active phone notifications and whether each supports headless direct reply.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("limit" to "integer"),
                handler = { args -> NotificationBridge.listNotifications(args.optInt("limit", 30)) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.notify_reply",
                description = "Send a direct reply to a messenger notification without opening the app UI.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("key" to "string", "text" to "string", required = listOf("key", "text")),
                handler = { args ->
                    NotificationBridge.directReply(
                        context = this,
                        key = args.optNonNullString("key", ""),
                        replyText = args.optNonNullString("text", ""),
                        expectedPackage = args.optNonNullString("packageName", "")
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.sms_list",
                description = "Read recent SMS messages on PAILA's own SIM.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("limit" to "integer"),
                handler = { args -> comms.listRecentSms(args.optInt("limit", 10)) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.sms_send",
                description = "Send an SMS from PAILA's own SIM (Tier 1 for allowlisted contacts, Tier 2 otherwise).",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("to" to "string", "body" to "string", required = listOf("to", "body")),
                handler = { args -> comms.sendSms(args.optNonNullString("to", ""), args.optNonNullString("body", "")) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.call_status",
                description = "Check whether PAILA's phone is currently in a call.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = { comms.callStatus() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.call_place",
                description = "Place a voice call (Tier 2: always requires explicit owner approval).",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = schemaOf("number" to "string", "mode" to "string", required = listOf("number")),
                handler = { args ->
                    comms.placeCall(args.optNonNullString("number", ""), args.optNonNullString("mode", "sip"))
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.location_get",
                description = "Read last known GPS/network location.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = { sensors.getLastLocation() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.ble_scan",
                description = "List Bluetooth status and paired devices for proximity/wearable awareness.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = { sensors.getBluetoothSummary() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.nfc_last",
                description = "Read metadata from the most recently tapped NFC tag.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = { sensors.getLastNfcTag() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.ui_dump",
                description = "Dump compact semantic UI node tree from the active window via AccessibilityService.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("maxNodes" to "integer", "maxDepth" to "integer"),
                handler = { args ->
                    UiAutomationBridge.dumpTree(
                        maxNodes = args.optInt("maxNodes", 80),
                        maxDepth = args.optInt("maxDepth", 8)
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.ui_act",
                description = "Perform semantic UI action (click_text, set_text, scroll_forward, scroll_backward, global_back, global_home, global_recents).",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("action" to "string", "text" to "string", "target" to "string", required = listOf("action")),
                handler = { args -> UiAutomationBridge.performAction(args) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.media_status",
                description = "Inspect camera inventory, microphone/TTS readiness, and audio volume.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = { media.getMediaStatus() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.camera_snap",
                description = "Verify camera permission and resolve the requested lens (front/back); no image is captured yet.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("lens" to "string"),
                handler = { args -> media.cameraSnapMetadata(args.optNonNullString("lens", "back")) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_speak",
                description = "Speak short text aloud through PAILA's on-device TTS engine.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("text" to "string", required = listOf("text")),
                handler = { args -> media.speak(args.optNonNullString("text", "")) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.approvals_list",
                description = "List pending and recent Tier-2 owner approval requests.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("onlyPending" to "boolean"),
                handler = { args ->
                    val arr = JSONArray()
                    gate.listApprovals(args.optBoolean("onlyPending", true)).forEach { arr.put(it.toJson()) }
                    JSONObject().put("ok", true).put("approvals", arr)
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.device_owner_status",
                description = "Inspect Android Enterprise Device Owner provisioning, lock-task readiness, runtime permissions, and physical pause state.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = {
                    deviceOwner.getStatus(
                        policyGatePaused = gate.paused,
                        kioskRequested = kioskModeRequested
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.kiosk_mode",
                description = "Enable or disable PAILA Live-Face Lock-Task kiosk mode on a Device-Owner provisioned phone (Tier 2: always requires owner approval).",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = schemaOf("enable" to "boolean", required = listOf("enable")),
                handler = { args ->
                    if (!args.has("enable") || args.opt("enable") !is Boolean) {
                        JSONObject().put("ok", false).put("error", "Boolean 'enable' is required")
                    } else {
                        val enable = args.getBoolean("enable")
                        if (deviceOwner.isDeviceOwner() && (enable || !deviceOwner.isLockTaskPermitted())) {
                            deviceOwner.applyManagedPolicies()
                        }
                        if (!deviceOwner.isDeviceOwner() || !deviceOwner.isLockTaskPermitted()) {
                            JSONObject()
                                .put("ok", false)
                                .put("isDeviceOwner", deviceOwner.isDeviceOwner())
                                .put("error", "Lock-Task kiosk mode requires Device Owner provisioning")
                        } else {
                            kioskModeRequested = enable
                            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, enable)
                                .apply()
                            notifyStateChanged()
                            JSONObject()
                                .put("ok", true)
                                .put("kioskModeRequested", enable)
                                .put("note", "Live-Face Lock-Task state updated.")
                        }
                    }
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.device_owner_clear",
                description = "Release Android Device Owner and clear managed policies (Tier 2: always requires explicit owner approval).",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = emptySchema(),
                handler = {
                    val res = deviceOwner.clearDeviceOwner()
                    if (res.optBoolean("ok")) {
                        kioskModeRequested = false
                        notifyStateChanged()
                    }
                    res
                }
            )
        )
    }

    private fun emptySchema(): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject())

    private fun schemaOf(vararg props: Pair<String, String>, required: List<String> = emptyList()): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, t) -> properties.put(k, JSONObject().put("type", t)) }
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", properties)
        if (required.isNotEmpty()) {
            schema.put("required", JSONArray(required))
        }
        return schema
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val PREFS_NAME = "paila_bridge_prefs"
        const val KEY_BRIDGE_TOKEN = "bridge_token"
        const val KEY_OWNER_TOKEN = "owner_token"
        const val KEY_ALLOWED_RECIPIENTS = "allowed_recipients"
        const val KEY_PAUSED = "policy_gate_paused"

        @Volatile var runningPort: Int = -1
            private set
        @Volatile var activePolicyGate: PolicyGate? = null
            private set
        @Volatile var activeDeviceStatusProvider: DeviceStatusProvider? = null
            private set
        @Volatile var activeSensorRadioProvider: SensorRadioProvider? = null
            private set
        @Volatile var activeMediaProvider: MediaProvider? = null
            private set
        @Volatile var kioskModeRequested: Boolean = false
            internal set

        private val activityLog = ActivityLog(capacity = ActivityLog.DEFAULT_CAPACITY)

        /** Newest-first friendly timeline source for the Live Companion Face (max 10, in-memory only). */
        fun recentActivity(): List<ActivityEntry> = activityLog.snapshot()

        private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

        fun addStateListener(listener: () -> Unit) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: () -> Unit) {
            stateListeners.remove(listener)
        }

        internal fun notifyStateChanged() {
            stateListeners.forEach { listener ->
                try {
                    listener()
                } catch (_: Exception) {
                }
            }
        }

        fun getOrCreateToken(prefs: android.content.SharedPreferences, key: String): String {
            val existing = prefs.getString(key, null)
            if (!existing.isNullOrBlank()) return existing
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val created = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            prefs.edit().putString(key, created).apply()
            return created
        }
    }
}
