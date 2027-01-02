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
import io.paila.bridge.approval.ApprovalController
import io.paila.bridge.capabilities.CommsProvider
import io.paila.bridge.capabilities.DeviceInterfaceProvider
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
    private var approvalController: ApprovalController? = null

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val bridgeToken = getOrCreateToken(prefs, KEY_BRIDGE_TOKEN)
        val ownerToken = getOrCreateToken(prefs, KEY_OWNER_TOKEN)
        val allowlist = prefs.getStringSet(KEY_ALLOWED_RECIPIENTS, emptySet()) ?: emptySet()

        val deviceStatus = DeviceStatusProvider(this)
        val deviceOwner = DeviceOwnerController(this)
        val deviceInterfaces = DeviceInterfaceProvider(this)
        val comms = CommsProvider(this)
        sensorRadioProvider = SensorRadioProvider(this).apply { startSensors() }
        mediaProvider = MediaProvider(this).apply { initTts() }
        activeMediaProvider = mediaProvider

        val gate = PolicyGate(
            approvalTtlMs = 15 * 60 * 1000L,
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
        registerAllTools(
            registry,
            deviceStatus,
            deviceOwner,
            deviceInterfaces,
            comms,
            sensorRadioProvider,
            mediaProvider,
            gate,
            listOf(bridgeToken, ownerToken)
        )

        val controller = ApprovalController(
            gate = gate,
            registry = registry,
            activePackage = { UiAutomationBridge.resolveActivePackage() },
            onChanged = { notifyStateChanged() }
        )
        val serverVersion = try {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pi.versionName?.takeIf { it.isNotBlank() } ?: "0.1.0"
        } catch (_: Exception) {
            "0.1.0"
        }
        val server = McpServer(
            registry = registry,
            bridgeToken = bridgeToken,
            ownerToken = ownerToken,
            port = DEFAULT_PORT,
            maxBodyBytes = 2 * 1024 * 1024,
            serverVersion = serverVersion,
            onApproved = { req -> controller.execute(req) }
        )
        try {
            server.start()
            mcpServer = server
            approvalController = controller
            runningPort = server.boundPort
            activePolicyGate = gate
            activeApprovalController = controller
            activeDeviceStatusProvider = deviceStatus
            activeSensorRadioProvider = sensorRadioProvider
        } catch (_: Exception) {
            controller.shutdown()
            approvalController = null
            runningPort = -1
            activePolicyGate = null
            activeApprovalController = null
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
        approvalController?.shutdown()
        approvalController = null
        runningPort = -1
        activePolicyGate = null
        activeApprovalController = null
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
        deviceInterfaces: DeviceInterfaceProvider,
        comms: CommsProvider,
        sensors: SensorRadioProvider,
        media: MediaProvider,
        gate: PolicyGate,
        protectedSecrets: Collection<String> = emptyList()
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
                description = "Perform UI action (click_text, tap with x/y coords, set_text, scroll_forward, scroll_backward, global_back, global_home, global_recents). Use tap for web/DOM controls (e.g. Chromium) where click_text cannot match.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(
                    "action" to "string",
                    "text" to "string",
                    "target" to "string",
                    "x" to "integer",
                    "y" to "integer",
                    "durationMs" to "integer",
                    required = listOf("action")
                ),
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
                description = "Capture a real JPEG photo via Camera2 ('back', 'front', or 'both'). Returns base64 JPEG (auto-saved by MCP proxy to savedPath).",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(
                    "lens" to "string",
                    "maxWidth" to "integer",
                    "quality" to "integer",
                    "flash" to "string"
                ),
                handler = { args ->
                    media.cameraSnap(
                        lens = args.optNonNullString("lens", "back"),
                        maxWidth = args.optInt("maxWidth", 1280),
                        quality = args.optInt("quality", 80),
                        flash = args.optNonNullString("flash", "off")
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_speak",
                description = "Speak text aloud through PAILA's loudspeaker via on-device TTS. Supports locale (e.g. 'de-CH'), rate, pitch, speakerphone, and volumePct.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(
                    "text" to "string",
                    "locale" to "string",
                    "rate" to "number",
                    "pitch" to "number",
                    "speakerphone" to "boolean",
                    "volumePct" to "integer",
                    required = listOf("text")
                ),
                handler = { args ->
                    val locTag = args.optNonNullString("locale", "").trim()
                    val loc = if (locTag.isNotEmpty()) java.util.Locale.forLanguageTag(locTag) else null
                    val vol = if (args.has("volumePct") && !args.isNull("volumePct")) args.optInt("volumePct") else null
                    val rateOverride = if (args.has("rate") && !args.isNull("rate")) {
                        args.optDouble("rate", Double.NaN).takeIf { it.isFinite() }?.toFloat()
                    } else null
                    val pitchVal = args.optDouble("pitch", 1.0).takeIf { it.isFinite() }?.toFloat() ?: 1.0f
                    media.speak(
                        text = args.optNonNullString("text", ""),
                        locale = loc,
                        rate = rateOverride,
                        pitch = pitchVal,
                        speakerphone = args.optBoolean("speakerphone", true),
                        volumePct = vol,
                        // Consecutive tool calls queue up instead of cutting each other off.
                        flush = false
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_synthesize",
                description = "Record text (max 2000 characters) as speech and return it as base64 AAC without playing it. Fails with 'busy' while PAILA is speaking.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("text" to "string", "locale" to "string", required = listOf("text")),
                handler = { args ->
                    media.synthesizeSpeech(
                        text = args.optNonNullString("text", ""),
                        locale = java.util.Locale.forLanguageTag(args.optNonNullString("locale", "de-CH"))
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_stop",
                description = "Immediately stop any active or queued on-device TTS playback.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(),
                handler = { media.stopSpeaking() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_record",
                description = "Record WAV audio from the device microphone (1..30 seconds, 16 kHz mono PCM). Returns base64 WAV + RMS/peak dB.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("durationSec" to "integer", "sampleRate" to "integer"),
                handler = { args ->
                    media.recordAudio(
                        durationSec = args.optInt("durationSec", 5),
                        sampleRate = args.optInt("sampleRate", 16_000)
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_level",
                description = "Measure ambient room noise level (RMS/peak dBFS, quiet/speech hints) via microphone without recording audio.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("durationMs" to "integer"),
                handler = { args -> media.measureAudioLevel(args.optInt("durationMs", 500)) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_play",
                description = "Play a synthesized loudspeaker tone ('chime', 'alert', 'ping', or freqHz+durationMs) or base64 audio file.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(
                    "tone" to "string",
                    "freqHz" to "integer",
                    "durationMs" to "integer",
                    "audioBase64" to "string",
                    "volumePct" to "integer"
                ),
                handler = { args ->
                    val vol = if (args.has("volumePct") && !args.isNull("volumePct")) args.optInt("volumePct") else null
                    media.playAudio(
                        tone = args.optNonNullString("tone", ""),
                        freqHz = args.optInt("freqHz", 880),
                        durationMs = args.optInt("durationMs", 350),
                        audioBase64 = args.optNonNullString("audioBase64", ""),
                        volumePct = vol
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.audio_control",
                description = "Inspect or set loudspeaker/ring/alarm/voice volumes (0..100%), ringerMode ('normal'|'vibrate'|'silent'), micMute, and speakerphone.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(
                    "musicVolumePct" to "integer",
                    "ringVolumePct" to "integer",
                    "alarmVolumePct" to "integer",
                    "voiceVolumePct" to "integer",
                    "ringerMode" to "string",
                    "micMute" to "boolean",
                    "speakerphone" to "boolean"
                ),
                handler = { args -> media.audioControl(args) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.torch_set",
                description = "Turn the device camera flashlight / torch on or off.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("on" to "boolean", "lens" to "string", required = listOf("on")),
                handler = { args -> media.setTorch(args.optBoolean("on", false), args.optNonNullString("lens", "back")) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.vibrate",
                description = "Trigger device haptic vibration (single durationMs or custom patternMs array).",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("durationMs" to "integer", "patternMs" to "array:integer", "amplitude" to "integer"),
                handler = { args ->
                    val pat = mutableListOf<Long>()
                    val arr = args.optJSONArray("patternMs")
                    if (arr != null) {
                        for (i in 0 until arr.length()) pat.add(arr.optLong(i, 0L))
                    }
                    deviceInterfaces.vibrate(
                        durationMs = args.optInt("durationMs", 200),
                        patternMs = pat,
                        amplitude = args.optInt("amplitude", -1)
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.display_control",
                description = "Inspect display geometry/interactive state and optionally adjust brightnessPct (1..100) or screenTimeoutSec.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("brightnessPct" to "integer", "screenTimeoutSec" to "integer"),
                handler = { args ->
                    val br = if (args.has("brightnessPct") && !args.isNull("brightnessPct")) args.optInt("brightnessPct") else null
                    val to = if (args.has("screenTimeoutSec") && !args.isNull("screenTimeoutSec")) args.optInt("screenTimeoutSec") else null
                    deviceInterfaces.displayControl(brightnessPct = br, screenTimeoutSec = to)
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.screen_capture",
                description = "Capture a visual JPEG screenshot of the current screen via AccessibilityService (Android 11+).",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("maxWidth" to "integer", "quality" to "integer"),
                handler = { args ->
                    UiAutomationBridge.takeScreenCapture(
                        maxWidth = args.optInt("maxWidth", 1080),
                        quality = args.optInt("quality", 78)
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.clipboard",
                description = "Read ('get') or write ('set') the Android system clipboard.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("action" to "string", "text" to "string"),
                handler = { args ->
                    deviceInterfaces.clipboard(
                        action = args.optNonNullString("action", "get"),
                        text = args.optNonNullString("text", ""),
                        secrets = protectedSecrets
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.sensors_read",
                description = "Enumerate all hardware sensors on this device and sample live values (accelerometer, gyro, magnetometer, light, proximity, barometer, etc.).",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("sampleMs" to "integer"),
                handler = { args -> deviceInterfaces.readAllSensors(args.optInt("sampleMs", 400)) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.network_info",
                description = "Read Wi-Fi SSID/RSSI/link speed, active transports, and local IP addresses.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = { deviceInterfaces.getNetworkInfo() }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.app_list",
                description = "List installed launchable apps on PAILA's device.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("limit" to "integer"),
                handler = { args -> deviceInterfaces.listApps(args.optInt("limit", 80)) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.app_launch",
                description = "Launch an installed app by packageName or open a URI.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("packageName" to "string", "uri" to "string"),
                handler = { args ->
                    deviceInterfaces.launchApp(
                        packageName = args.optNonNullString("packageName", ""),
                        uri = args.optNonNullString("uri", "")
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.media_list",
                description = "List recent files in Android MediaStore ('images', 'audio', or 'video').",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("kind" to "string", "limit" to "integer"),
                handler = { args ->
                    deviceInterfaces.listMedia(
                        kind = args.optNonNullString("kind", "images"),
                        limit = args.optInt("limit", 20)
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.alarm_set",
                description = "Set a native Android alarm (hour + minute) or countdown timer (timerSeconds).",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf("hour" to "integer", "minute" to "integer", "timerSeconds" to "integer", "message" to "string"),
                handler = { args ->
                    val h = if (args.has("hour") && !args.isNull("hour")) args.optInt("hour") else null
                    val m = if (args.has("minute") && !args.isNull("minute")) args.optInt("minute") else null
                    val t = if (args.has("timerSeconds") && !args.isNull("timerSeconds")) args.optInt("timerSeconds") else null
                    deviceInterfaces.setAlarm(h, m, args.optNonNullString("message", ""), t)
                }
            )
        )
        // === META-INTERFACES ===
        registry.register(
            ToolDefinition(
                name = "phone.capabilities",
                description = "META-INTERFACE: Self-describing manifest of every physical hardware interface, sensor, camera, audio device, permission, and meta-interface on this device.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = emptySchema(),
                handler = {
                    deviceInterfaces.getCapabilities(
                        deviceOwner = deviceOwner,
                        media = media,
                        policyGatePaused = gate.paused,
                        kioskRequested = kioskModeRequested
                    )
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.observe",
                description = "META-INTERFACE: Multimodal sensory fusion snapshot in one call — combine camera ('back'|'front'|'both'), audioLevel/micSec, screen/ui, sensors, network, and notifications.",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = schemaOf(
                    "camera" to "string",
                    "micSec" to "integer",
                    "audioLevel" to "boolean",
                    "screen" to "boolean",
                    "ui" to "boolean",
                    "sensors" to "boolean",
                    "network" to "boolean",
                    "notifications" to "boolean"
                ),
                handler = { args ->
                    val out = JSONObject()
                        .put("ok", true)
                        .put("timestampMs", System.currentTimeMillis())
                        .put("deviceStatus", deviceStatus.getStatus(sensors.ambientLux, sensors.nearProximity))
                    val cam = args.optNonNullString("camera", "").trim()
                    if (cam.isNotEmpty() && !cam.equals("none", ignoreCase = true)) {
                        out.put("camera", media.cameraSnap(lens = cam))
                    }
                    val micSec = args.optInt("micSec", 0)
                    if (micSec > 0) {
                        out.put("audio", media.recordAudio(durationSec = micSec))
                    } else if (args.optBoolean("audioLevel", true)) {
                        out.put("audioLevel", media.measureAudioLevel(400))
                    }
                    if (args.optBoolean("screen", false)) {
                        out.put("screen", UiAutomationBridge.takeScreenCapture())
                    }
                    if (args.optBoolean("ui", false)) {
                        out.put("ui", UiAutomationBridge.dumpTree(maxNodes = 40, maxDepth = 6))
                    }
                    if (args.optBoolean("sensors", true)) {
                        out.put("sensors", deviceInterfaces.readAllSensors(300))
                    }
                    if (args.optBoolean("network", false)) {
                        out.put("network", deviceInterfaces.getNetworkInfo())
                    }
                    if (args.optBoolean("notifications", false)) {
                        out.put("notifications", NotificationBridge.listNotifications(15))
                    }
                    out
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.batch",
                description = "META-INTERFACE: Execute up to 8 phone.* tool calls sequentially in one round-trip, enforcing PolicyGate on every sub-call.",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("calls", JSONObject().put("type", "array").put("items", JSONObject().put("type", "object")))
                        .put("stopOnError", JSONObject().put("type", "boolean")))
                    .put("required", JSONArray(listOf("calls"))),
                contextHandler = { args, context ->
                    val calls = args.optJSONArray("calls")
                    if (calls == null || calls.length() == 0) {
                        JSONObject().put("ok", false).put("error", "Non-empty 'calls' array is required")
                    } else {
                        val stopOnError = args.optBoolean("stopOnError", false)
                        val results = JSONArray()
                        var allOk = true
                        val count = minOf(calls.length(), 8)
                        for (i in 0 until count) {
                            val item = calls.optJSONObject(i)
                            if (item == null) {
                                allOk = false
                                results.put(JSONObject().put("tool", "").put("ok", false).put("error", "Each call must be a JSON object"))
                                if (stopOnError) break
                                continue
                            }
                            val subTool = item.optNonNullString("tool", "").trim()
                            if (subTool.isEmpty() || subTool == "phone.batch") {
                                allOk = false
                                results.put(JSONObject().put("tool", subTool).put("ok", false).put("error", "Invalid or recursive sub-tool"))
                                if (stopOnError) break
                                continue
                            }
                            val subArgs = item.optJSONObject("arguments") ?: JSONObject()
                            val res = registry.execute(
                                subTool,
                                subArgs,
                                JSONObject().put("source", context.source)
                            )
                            if (!res.ok) allOk = false
                            results.put(JSONObject().put("tool", subTool).put("ok", res.ok).put("result", res.payload))
                            if (!res.ok && stopOnError) break
                        }
                        JSONObject().put("ok", allOk).put("count", results.length()).put("results", results)
                    }
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.intent_dispatch",
                description = "META-INTERFACE: Dispatch an arbitrary Android Activity or Broadcast Intent (Tier 2: always requires owner approval).",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = schemaOf("action" to "string", "uri" to "string", "mimeType" to "string", "packageName" to "string", "mode" to "string", "extras" to "object"),
                handler = { args -> deviceInterfaces.dispatchIntent(args) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.content_query",
                description = "META-INTERFACE: Query allowlisted read-only Android ContentProviders (contacts, calendar, media, sms, call_log, settings).",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = schemaOf("uri" to "string", "projection" to "array:string", "selection" to "string", "sortOrder" to "string", "limit" to "integer", required = listOf("uri")),
                handler = { args -> deviceInterfaces.queryContent(args) }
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
                name = "phone.device_reboot",
                description = "Reboot PAILA's dedicated device cleanly via Android Device Owner (Tier 2: always requires explicit owner approval).",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = schemaOf("delayMs" to "integer"),
                handler = { args ->
                    deviceOwner.rebootDevice(args.optLong("delayMs", 2500L))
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
        props.forEach { (k, t) ->
            // "array:<itemType>" -> typed array; Gemini function declarations reject arrays without `items`.
            if (t == "array" || t.startsWith("array:")) {
                val itemType = t.substringAfter("array:", "string")
                properties.put(k, JSONObject().put("type", "array").put("items", JSONObject().put("type", itemType)))
            } else {
                properties.put(k, JSONObject().put("type", t))
            }
        }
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
        @Volatile var activeApprovalController: ApprovalController? = null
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
