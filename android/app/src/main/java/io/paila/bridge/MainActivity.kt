package io.paila.bridge

import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.paila.bridge.admin.DeviceOwnerController
import io.paila.bridge.capabilities.DeviceStatusProvider
import io.paila.bridge.capabilities.GeminiLiveClient
import io.paila.bridge.capabilities.NotificationBridge
import io.paila.bridge.capabilities.SensorRadioProvider
import io.paila.bridge.capabilities.SherpaVoiceManager
import io.paila.bridge.capabilities.UiAutomationBridge
import io.paila.bridge.policy.ApprovalRequest
import io.paila.bridge.policy.ApprovalStatus
import io.paila.bridge.policy.DecisionOutcome
import io.paila.bridge.voice.GeminiLiveProtocol
import io.paila.bridge.voice.HandOffRequest
import io.paila.bridge.ui.AppUsage
import io.paila.bridge.ui.ApprovalCards
import io.paila.bridge.ui.CompanionSetupStatus
import io.paila.bridge.ui.CompanionState
import io.paila.bridge.ui.FaceCallbacks
import io.paila.bridge.ui.FaceSnapshot
import io.paila.bridge.ui.MemoryCallbacks
import io.paila.bridge.ui.MemoryScreenView
import io.paila.bridge.ui.MemorySnapshot
import io.paila.bridge.ui.UploadedAttachment
import io.paila.bridge.ui.OrderApiClient
import io.paila.bridge.ui.PailaFaceView
import io.paila.bridge.ui.PailaFact
import io.paila.bridge.ui.PailaProposal
import io.paila.bridge.ui.PinnedAction
import io.paila.bridge.ui.RemoteUiProfile
import io.paila.bridge.ui.UiProfile
import io.paila.bridge.ui.OrderMessage
import io.paila.bridge.ui.VoiceSuggestionsResult
import io.paila.bridge.ui.OrderStep
import io.paila.bridge.ui.PailaHaloView
import io.paila.bridge.ui.PailaHumanFormatter
import io.paila.bridge.ui.PailaOrder
import io.paila.bridge.ui.PailaPalette
import io.paila.bridge.ui.PailaTheme
import io.paila.bridge.ui.PailaWidgets
import io.paila.bridge.ui.PillStyle
import io.paila.bridge.ui.QrView
import io.paila.bridge.ui.SetupCompanionHelper
import io.paila.bridge.ui.UiLocale
import io.paila.bridge.ui.UpcomingCalendarEvent
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * PAILA's calm, dependency-free on-phone companion organized into three zones:
 * 1. Everyday Face (home) + paged Today list + Order detail: halo, human headline,
 *    full-screen approval takeover, voice-first input, E-Ink-safe whisper status line.
 * 2. 4-step Onboarding Wizard (Hello, My senses, My brain, Connect with your phone via QR).
 * 3. Everyday Settings (look, language, phone pairing, senses, get help) + hidden Developer
 *    Drawer unlocked by 7 taps on the version line.
 */
class MainActivity : Activity() {

    private enum class Screen { WIZARD, FACE, ALL_TODAY, SUPPORT, SETTINGS, DEVELOPER, ORDER_DETAIL, LIVE_CHAT, MEMORY }
    private lateinit var usage: AppUsage
    private var liveUserHeard = false
    private data class LiveChatEntry(val role: String, var text: String)
    private val liveChatEntries = ArrayList<LiveChatEntry>()
    private val liveHandoffEntries = HashMap<String, Pair<LiveChatEntry, String>>()
    private var liveChatArchived = false
    private var liveChatSessionSeq = 0
    private var liveAssistantTurnOpen = false
    private val liveIdleTimeoutMs = 5 * 60_000L
    private val liveIdleRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        if (liveVoiceClient != null || liveVoiceConnecting) {
            val msg = tr(
                "Gespräch nach 5 Minuten ohne Eingabe beendet.",
                "Voice session ended after 5 minutes of inactivity."
            )
            appendLiveTranscript("system", msg)
            stopDirectLiveSession()
            if (screen != Screen.LIVE_CHAT) showWhisper(msg)
            refreshCurrentScreen()
        }
    }

    private fun resetLiveIdleTimer() {
        pollHandler.removeCallbacks(liveIdleRunnable)
        if (liveVoiceClient != null || liveVoiceConnecting) {
            pollHandler.postDelayed(liveIdleRunnable, liveIdleTimeoutMs)
        }
    }

    private fun cancelLiveIdleTimer() {
        pollHandler.removeCallbacks(liveIdleRunnable)
    }

    private data class LiveSnapshot(
        val paused: Boolean,
        val pending: List<ApprovalRequest>,
        val batteryPct: Int,
        val charging: Boolean,
        val modeHint: String,
        val powerSave: Boolean,
        val port: Int,
        val isDeviceOwner: Boolean,
        val kioskRequested: Boolean
    )

    private data class CheckItem(
        val done: Boolean,
        val optional: Boolean,
        val title: String,
        val explanation: String,
        val actionLabel: String?,
        val action: (() -> Unit)?
    )

    private sealed class TodayRow(val timestampMs: Long) {
        class SupportRow(val preview: String, val messageCount: Int, ts: Long) : TodayRow(ts)
        class OrderRow(val order: PailaOrder) : TodayRow(order.updatedAt)
        class MomentRow(val time: String, val label: String, val ok: Boolean, ts: Long) : TodayRow(ts)
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var deviceOwnerController: DeviceOwnerController
    private lateinit var localDeviceStatusProvider: DeviceStatusProvider
    private lateinit var orderApiClient: OrderApiClient
    private lateinit var palette: PailaPalette
    private lateinit var ui: PailaWidgets
    private var locale = UiLocale.EN

    private var screen = Screen.FACE
    private var wizardStep = 1
    private var wizardMinStep = 1
    private var wizardOpenedFromSettings = false
    private var releaseArmed = false
    private var selectedOrderId: String? = null
    private var todayPage = 0
    private var typeBoxExpanded = false
    private var wizardKeyInputVisible = false
    private var versionTapCount = 0
    private var lastVersionTapMs = 0L
    private var detectedClipboardBotToken: String? = null
    private var dismissedClipboardBotToken: String? = null

    private var cachedOrders: List<PailaOrder> = emptyList()
    private var cachedProposals: List<PailaProposal> = emptyList()
    private var cachedFacts: List<PailaFact>? = null
    private val decidingProposalIds = mutableSetOf<String>()
    private val busyFactIds = mutableSetOf<String>()
    private var selectedOrderDetail: PailaOrder? = null
    private var cachedSetupStatus: CompanionSetupStatus? = null
    private var brainReachable: Boolean? = null
    private var whisperMessage: String = ""
    private var lastExecutingApprovalId: String? = null
    private var pendingSubmittedOrderId: String? = null
    private var supportCheckBusy = false
    private var supportTunnelConnected = false
    private var lastSupportUpdatedAt = 0L
    private val supportThread = mutableListOf<Pair<String, String>>()
    private var isActivityStarted = false
    private var orderPollInFlight = false
    private var proposalPollInFlight = false
    private var factPollInFlight = false
    private var setupPollInFlight = false
    private var uiProfilePollInFlight = false
    private var uiProfileUpdatesInFlight = 0
    /** Choices made in the app that the Brain has not confirmed yet; re-sent on the next successful poll. */
    private var unsentUiProfile: String? = null
    private var unsentUiTheme: String? = null
    private var renderedFaceProfile: UiProfile? = null
    private var lanSetupStartInFlight = false
    private var googleAuthInFlight = false
    private var cachedLanSetupUrl: String = ""
    private var lanSetupLastAttemptMs = 0L
    private val pendingAttachments = mutableListOf<UploadedAttachment>()
    private var attachmentUploadBusy = false
    private var orderStepsExpanded = false
    private var activeScrollView: ScrollView? = null
    private var lastAutoScrolledSignature = ""
    private var isSpeakingTts = false
    private var speakingMessageTag: String? = null
    private var boundMediaProvider: io.paila.bridge.capabilities.MediaProvider? = null
    private var activeReplyInputRef: EditText? = null
    private var editingLastPrompt = false
    private var voiceSwitchStatus = ""
    private var voiceSuggestions: VoiceSuggestionsResult? = null
    private var voiceSuggestionsLoading = false
    private var voiceSuggestionsLang = ""
    private var voiceSuggestionsNote = ""
    private var inAppRecordingForReply = false

    /** The chat a Live conversation is about ("Talk about this"), or null for a free conversation. */
    private var liveTopic: PailaOrder? = null
    private var voiceUploadInFlight = false
    @Volatile private var liveVoiceClient: GeminiLiveClient? = null
    private var liveVoiceConnecting = false
    /** Bumped on every start/stop so a token that arrives late never opens a session nobody wants. */
    private var liveVoiceGeneration = 0
    /** Brain order id -> Live 4 tool call id still waiting for its result. */
    private val liveHandoffCalls = mutableMapOf<String, String>()
    private val liveCancelledCallIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val pollHandler = Handler(Looper.getMainLooper())
    private val whisperClearRunnable = Runnable {
        if (!isFinishing && !isDestroyed && ::palette.isInitialized && !palette.isEInk && palette.animate) {
            whisperMessage = ""
            if (screen == Screen.FACE) refreshCurrentScreen()
        }
    }
    private fun currentPollIntervalMs(): Long {
        val orderScreen = screen == Screen.FACE || screen == Screen.ORDER_DETAIL || screen == Screen.ALL_TODAY || screen == Screen.LIVE_CHAT
        return if (orderScreen && isAnyOrderRunning()) ORDER_POLL_RUNNING_INTERVAL_MS else ORDER_POLL_INTERVAL_MS
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isActivityStarted || isFinishing || isDestroyed) return
            if (usage.isUploadDue()) orderApiClient.uploadUsageAsync(usage.log)
            if (shouldPollCurrentScreen()) {
                refreshRemoteDataForScreen()
                pollHandler.postDelayed(this, currentPollIntervalMs())
            }
        }
    }

    /** Updates the dynamic parts of the current screen in place; rebuilt by [render]. */
    private var refreshCurrentScreen: () -> Unit = {}
    /** Last rendered content signatures, so unchanged lists are never redrawn (no E-Ink flashes). */
    private val renderedSignatures = mutableMapOf<String, String>()
    /** Typed as Any so pre-API-33 runtimes never resolve OnBackInvokedCallback. */
    private var backCallback: Any? = null

    private val bridgeStateListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                bindSpeakingListener()
                syncLockTaskIfRequested()
                checkExecutedApprovalWhisper()
                refreshCurrentScreen()
            }
        }
    }

    private fun checkExecutedApprovalWhisper() {
        val trackedId = lastExecutingApprovalId ?: return
        val req = PailaBridgeService.activePolicyGate?.getApproval(trackedId) ?: return
        when (req.status) {
            ApprovalStatus.EXECUTED -> {
                lastExecutingApprovalId = null
                showWhisper(tr("Erledigt.", "Done."))
            }
            ApprovalStatus.FAILED -> {
                lastExecutingApprovalId = null
                showWhisper(tr("Fehlgeschlagen.", "Failed."))
            }
            ApprovalStatus.EXPIRED -> {
                lastExecutingApprovalId = null
                showWhisper(tr("Diese Anfrage ist leider abgelaufen.", "This request has already expired."))
            }
            ApprovalStatus.DENIED -> {
                lastExecutingApprovalId = null
            }
            else -> Unit
        }
    }

    private fun bindSpeakingListener() {
        val media = PailaBridgeService.activeMediaProvider
        if (media === boundMediaProvider) return
        boundMediaProvider?.setOnSpeakingChangedListener(null)
        boundMediaProvider = media
        isSpeakingTts = media?.isSpeaking() == true
        speakingMessageTag = media?.activeSpeechTag()
        media?.setOnSpeakingChangedListener { speaking, tag ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                isSpeakingTts = speaking
                speakingMessageTag = if (speaking) tag else null
                if (screen == Screen.ORDER_DETAIL || screen == Screen.FACE) {
                    refreshCurrentScreen()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        usage = AppUsage(this)
        countCrashes()
        deviceOwnerController = DeviceOwnerController(this)
        localDeviceStatusProvider = DeviceStatusProvider(this)
        orderApiClient = OrderApiClient {
            prefs.getString(PailaBridgeService.KEY_BRIDGE_TOKEN, "") ?: ""
        }

        val restored = savedInstanceState?.getString(STATE_SCREEN)?.let { name ->
            Screen.entries.firstOrNull { it.name == name }
        }
        if (restored != null) {
            screen = restored
            wizardStep = savedInstanceState.getInt(STATE_WIZARD_STEP, 1).coerceIn(1, WIZARD_STEPS)
            wizardMinStep = savedInstanceState.getInt(STATE_WIZARD_MIN_STEP, 1).coerceIn(1, WIZARD_STEPS)
            wizardOpenedFromSettings = savedInstanceState.getBoolean(STATE_WIZARD_FROM_SETTINGS, false)
            selectedOrderId = savedInstanceState.getString(STATE_SELECTED_ORDER_ID)
            todayPage = savedInstanceState.getInt(STATE_TODAY_PAGE, 0).coerceAtLeast(0)
            typeBoxExpanded = savedInstanceState.getBoolean(STATE_TYPE_EXPANDED, false)
            if (screen == Screen.ORDER_DETAIL && selectedOrderId.isNullOrBlank()) {
                screen = Screen.FACE
            }
        } else {
            screen = if (PailaTheme.isOnboardingCompleted(this)) Screen.FACE else Screen.WIZARD
        }

        locale = PailaTheme.locale(this)
        handleNfcIntent(intent)
        startBridgeService()
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SCREEN, screen.name)
        outState.putInt(STATE_WIZARD_STEP, wizardStep)
        outState.putInt(STATE_WIZARD_MIN_STEP, wizardMinStep)
        outState.putBoolean(STATE_WIZARD_FROM_SETTINGS, wizardOpenedFromSettings)
        outState.putString(STATE_SELECTED_ORDER_ID, selectedOrderId)
        outState.putInt(STATE_TODAY_PAGE, todayPage)
        outState.putBoolean(STATE_TYPE_EXPANDED, typeBoxExpanded)
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        PailaBridgeService.addStateListener(bridgeStateListener)
        bindSpeakingListener()
        startPolling()
    }

    override fun onStop() {
        isActivityStarted = false
        usage.log.save()
        boundMediaProvider?.setOnSpeakingChangedListener(null)
        boundMediaProvider = null
        PailaBridgeService.activeMediaProvider?.setOnSpeakingChangedListener(null)
        if (PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true) {
            PailaBridgeService.activeMediaProvider?.stopInteractiveRecording()
            inAppRecordingForReply = false
        }
        stopDirectLiveSession()
        stopPolling()
        PailaBridgeService.removeStateListener(bridgeStateListener)
        super.onStop()
    }

    override fun onDestroy() {
        stopDirectLiveSession()
        stopPolling()
        pollHandler.removeCallbacks(whisperClearRunnable)
        orderApiClient.shutdown()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        usage.touch(event, window.decorView, screen.name.lowercase(Locale.ROOT))
        return super.dispatchTouchEvent(event)
    }

    private fun countCrashes() {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        if (system is CrashCounter) return
        Thread.setDefaultUncaughtExceptionHandler(CrashCounter(usage, system))
    }

    /** The activity is created again and again in one process, so the handler must not stack up. */
    private class CrashCounter(
        private val usage: AppUsage,
        private val next: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            usage.count("crash.app")
            usage.log.save()
            next?.uncaughtException(thread, error)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleNfcIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        bindSpeakingListener()
        syncLockTaskIfRequested()
        checkClipboardForBotToken()
        // A rebuild would drop typed (or just dictated) text, so keep the old skin until the draft is gone.
        val themeChanged = ::palette.isInitialized &&
            PailaTheme.resolvedThemeMode(this, cachedAmbientLux()) != palette.mode
        val faceProfileChanged = screen == Screen.FACE &&
            renderedFaceProfile != null &&
            renderedFaceProfile != PailaTheme.uiProfile(this)
        if ((themeChanged || faceProfileChanged) && !hasVisibleDraft(window.decorView)) {
            render()
        } else {
            refreshCurrentScreen()
        }
        refreshRemoteDataForScreen()
        startPolling()
    }

    /** Android 10+ only exposes the clipboard once the window has focus, which follows onResume. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val before = detectedClipboardBotToken
        checkClipboardForBotToken()
        if (detectedClipboardBotToken != before) refreshCurrentScreen()
    }

    @Deprecated("Using Activity.onActivityResult to keep zero AndroidX dependencies")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQUEST_SPEECH_RECOGNITION -> {
                val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    usage.reached("talk.heard")
                    submitOrder(spoken, source = "voice", inputToClear = null, sendButton = null)
                }
            }
            REQUEST_SPEECH_REPLY -> {
                val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    val existingInput = activeReplyInputRef
                    if (existingInput != null && screen == Screen.ORDER_DETAIL) {
                        val cur = existingInput.text?.toString().orEmpty().trim()
                        existingInput.setText(if (cur.isEmpty()) spoken else "$cur $spoken")
                        existingInput.setSelection(existingInput.text?.length ?: 0)
                    } else if (selectedOrderId != null) {
                        if (isAnyOrderRunning()) {
                            toast(tr("PAILA arbeitet noch…", "PAILA is still working…"))
                            return
                        }
                        orderApiClient.replyOrderAsync(selectedOrderId!!, spoken) { updated ->
                            if (!isFinishing && !isDestroyed) {
                                if (updated != null) {
                                    upsertCachedOrder(updated)
                                    if (updated.id == selectedOrderId) selectedOrderDetail = updated
                                    startPolling()
                                } else {
                                    toast(tr("Anfrage läuft noch oder Gehirn nicht erreichbar.", "Request still running or brain unreachable."))
                                }
                                refreshCurrentScreen()
                            }
                        }
                    }
                }
            }
            REQUEST_PICK_ATTACHMENT -> {
                val uri = data?.data ?: return
                handlePickedAttachment(uri)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RUNTIME_PERMISSIONS) {
            refreshCurrentScreen()
        }
    }

    @Deprecated("Only reached below API 33; newer releases use OnBackInvokedCallback")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!navigateBack()) super.onBackPressed()
    }

    private fun startBridgeService() {
        startForegroundService(Intent(this, PailaBridgeService::class.java))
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
                showWhisper(tr("NFC-Tag erkannt.", "NFC tag captured."))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Rendering & Navigation
    // ---------------------------------------------------------------------------------------

    private fun tr(de: String, en: String): String = if (locale == UiLocale.DE) de else en

    private fun javaLocale(): Locale = if (locale == UiLocale.DE) Locale.GERMAN else Locale.ENGLISH

    /** Voice language for read-aloud content (chat replies, newspapers); falls back to the UI language. */
    private fun speechLocale(text: String): Locale = when (PailaHumanFormatter.detectSpeechLanguage(text)) {
        UiLocale.DE -> Locale.GERMAN
        UiLocale.EN -> Locale.ENGLISH
        null -> javaLocale()
    }

    private fun hasVisibleDraft(view: View): Boolean = when {
        view.visibility != View.VISIBLE -> false
        view is EditText -> !view.text.isNullOrBlank()
        view is ViewGroup -> (0 until view.childCount).any { hasVisibleDraft(view.getChildAt(it)) }
        else -> false
    }

    private fun cachedAmbientLux(): Float? = PailaBridgeService.activeSensorRadioProvider?.ambientLux

    /** Rebuilds the whole view tree for the current screen, theme and language. */
    private fun render() {
        palette = PailaTheme.palette(this, ambientLux = cachedAmbientLux())
        locale = PailaTheme.locale(this)
        ui = PailaWidgets(this, palette)
        renderedSignatures.clear()

        val screenWidthDp = resources.configuration.screenWidthDp
        val maxColPx = when {
            screenWidthDp >= TABLET_WIDE_MIN_WIDTH_DP &&
                (screen == Screen.ORDER_DETAIL || (screen == Screen.FACE && PailaTheme.uiProfile(this) == UiProfile.SIMPLE)) ->
                if (screenWidthDp <= TABLET_WIDE_CONTENT_DP) LinearLayout.LayoutParams.MATCH_PARENT else ui.dp(TABLET_WIDE_CONTENT_DP)
            screenWidthDp >= TABLET_MIN_WIDTH_DP -> ui.dp(TABLET_MAX_CONTENT_DP)
            else -> LinearLayout.LayoutParams.MATCH_PARENT
        }
        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(14), ui.dp(20), ui.dp(10))
            layoutParams = FrameLayout.LayoutParams(maxColPx, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        }
        val stickyFooter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(12))
            layoutParams = FrameLayout.LayoutParams(maxColPx, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(28))
            layoutParams = FrameLayout.LayoutParams(maxColPx, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        }
        refreshCurrentScreen = when (screen) {
            Screen.WIZARD -> buildWizard(column, stickyHeader)
            Screen.FACE -> buildFace(column)
            Screen.ALL_TODAY -> buildAllToday(column, stickyHeader)
            Screen.SUPPORT -> buildSupport(column, stickyHeader)
            Screen.SETTINGS -> buildSettings(column, stickyHeader)
            Screen.DEVELOPER -> buildDeveloper(column, stickyHeader)
            Screen.ORDER_DETAIL -> buildOrderDetail(column, stickyHeader, stickyFooter)
            Screen.LIVE_CHAT -> buildLiveChat(column, stickyHeader, stickyFooter)
            Screen.MEMORY -> buildMemory(column, stickyHeader)
        }

        val frame = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            addView(column)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.bg)
            addView(frame)
        }
        activeScrollView = scroll
        lastAutoScrolledSignature = ""
        val rootView: View = if (stickyHeader.childCount > 0 || stickyFooter.childCount > 0) {
            column.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(if (stickyFooter.childCount > 0) 16 else 28))
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(palette.bg)
                if (stickyHeader.childCount > 0) {
                    val headerFrame = FrameLayout(this@MainActivity).apply {
                        setBackgroundColor(palette.bg)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        addView(stickyHeader)
                    }
                    val divider = View(this@MainActivity).apply {
                        setBackgroundColor(palette.cardBorder)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(1))
                    }
                    addView(headerFrame)
                    addView(divider)
                }
                addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                if (stickyFooter.childCount > 0) {
                    val footerDivider = View(this@MainActivity).apply {
                        setBackgroundColor(palette.cardBorder)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(1))
                    }
                    val footerFrame = FrameLayout(this@MainActivity).apply {
                        setBackgroundColor(palette.bg)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        addView(stickyFooter)
                    }
                    addView(footerDivider)
                    addView(footerFrame)
                }
            }
        } else {
            scroll
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            rootView.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(rootView)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            rootView.requestApplyInsets()
        }
        window.setBackgroundDrawable(ColorDrawable(palette.bg))
        applySystemBarColors()
        updateBackHandling()
        refreshCurrentScreen()
    }

    private fun applySystemBarColors() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (palette.isDark) 0 else lightBars, lightBars)
        } else {
            @Suppress("DEPRECATION")
            val lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            val current = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (palette.isDark) {
                current and lightFlags.inv()
            } else {
                current or lightFlags
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = palette.bg
            @Suppress("DEPRECATION")
            window.navigationBarColor = palette.bg
        }
    }

    private fun showScreen(next: Screen) {
        if (next != screen && PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true) {
            PailaBridgeService.activeMediaProvider?.stopInteractiveRecording()
            inAppRecordingForReply = false
        }
        if (screen == Screen.SETTINGS && next != Screen.SETTINGS && !SherpaVoiceManager.isBusy()) {
            voiceSwitchStatus = ""
        }
        if (next != screen) usage.screen(next.name.lowercase(Locale.ROOT))
        screen = next
        render()
        startPolling()
        refreshRemoteDataForScreen()
    }

    private fun openWizard(fromSettings: Boolean, step: Int = 1, standaloneStep: Boolean = false) {
        val clamped = step.coerceIn(1, WIZARD_STEPS)
        wizardStep = clamped
        wizardMinStep = if (standaloneStep) clamped else 1
        wizardOpenedFromSettings = fromSettings
        showScreen(Screen.WIZARD)
    }

    /** @return true when the back press was consumed by in-app navigation. */
    private fun navigateBack(): Boolean = when {
        screen == Screen.LIVE_CHAT -> {
            // Keep Live Chat running in the background; only "End voice session" stops it.
            selectedOrderId = null
            selectedOrderDetail = null
            showScreen(Screen.FACE)
            true
        }
        screen == Screen.ORDER_DETAIL -> {
            selectedOrderId = null
            selectedOrderDetail = null
            editingLastPrompt = false
            activeReplyInputRef = null
            showScreen(Screen.FACE)
            true
        }
        screen == Screen.ALL_TODAY || screen == Screen.SUPPORT -> {
            showScreen(Screen.FACE)
            true
        }
        screen == Screen.DEVELOPER || screen == Screen.MEMORY -> {
            showScreen(Screen.SETTINGS)
            true
        }
        screen == Screen.SETTINGS -> {
            showScreen(Screen.FACE)
            true
        }
        screen == Screen.WIZARD && wizardStep > wizardMinStep -> {
            goToWizardStep(wizardStep - 1)
            true
        }
        screen == Screen.WIZARD && wizardOpenedFromSettings -> {
            showScreen(Screen.SETTINGS)
            true
        }
        else -> false
    }

    private fun updateBackHandling() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val consumesBack = screen == Screen.SETTINGS ||
            screen == Screen.DEVELOPER ||
            screen == Screen.MEMORY ||
            screen == Screen.ALL_TODAY ||
            screen == Screen.SUPPORT ||
            screen == Screen.ORDER_DETAIL ||
            screen == Screen.LIVE_CHAT ||
            (screen == Screen.WIZARD && (wizardStep > wizardMinStep || wizardOpenedFromSettings))
        val registered = backCallback as OnBackInvokedCallback?
        if (consumesBack && registered == null) {
            val callback = OnBackInvokedCallback { navigateBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            backCallback = callback
        } else if (!consumesBack && registered != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(registered)
            backCallback = null
        }
    }

    private fun TextView.update(value: CharSequence) {
        if (text.toString() != value.toString()) text = value
    }

    private inline fun renderIfChanged(key: String, signature: String, block: () -> Unit) {
        if (renderedSignatures[key] == signature) return
        renderedSignatures[key] = signature
        block()
    }

    /** Shows a calm inline whisper on the Face (zero E-Ink toast ghosting); falls back to toast elsewhere. */
    private fun showWhisper(message: String) {
        if (screen == Screen.FACE) {
            whisperMessage = message
            pollHandler.removeCallbacks(whisperClearRunnable)
            if (::palette.isInitialized && !palette.isEInk && palette.animate) {
                pollHandler.postDelayed(whisperClearRunnable, WHISPER_FADE_MS)
            }
            refreshCurrentScreen()
        } else {
            toast(message)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Zone 1 — Everyday Live Companion Face (one screen, zero jargon)
    // ---------------------------------------------------------------------------------------

    private fun buildFace(column: LinearLayout): () -> Unit {
        val profile = PailaTheme.uiProfile(this)
        renderedFaceProfile = profile
        val approvalCards = ApprovalCards(
            ui = ui,
            locale = { locale },
            onDecideApproval = { id, approve -> decideApproval(id, approve) },
            onDecideProposal = { id, approve -> decideProposal(id, approve) }
        )
        return PailaFaceView.build(
            context = this,
            column = column,
            ui = ui,
            palette = palette,
            locale = locale,
            profile = profile,
            readSnapshot = { readFaceSnapshot() },
            callbacks = FaceCallbacks(
                onOpenSettings = { showScreen(Screen.SETTINGS) },
                onOpenSupport = { showScreen(Screen.SUPPORT) },
                onWakeBrain = {
                    showWhisper(tr("Ich wecke mein Gehirn auf…", "Waking up my brain…"))
                    if (!SetupCompanionHelper.launchPackage(this@MainActivity, SetupCompanionHelper.PKG_TERMUX)) {
                        fetchSetupStatus()
                        fetchOrders(force = true)
                    }
                },
                onTalk = { launchVoiceOrder() },
                onTypeTap = { orderInput ->
                    val latest = cachedOrders.firstOrNull()
                    if (latest != null) {
                        typeBoxExpanded = false
                        editingLastPrompt = false
                        selectedOrderId = latest.id
                        selectedOrderDetail = latest
                        showScreen(Screen.ORDER_DETAIL)
                        activeReplyInputRef?.let { focusInputWithKeyboard(it) }
                    } else {
                        typeBoxExpanded = !typeBoxExpanded
                        refreshCurrentScreen()
                        if (typeBoxExpanded) {
                            focusInputWithKeyboard(orderInput)
                        } else {
                            hideKeyboard(orderInput)
                        }
                    }
                },
                onSendText = { rawText, input, sendBtn ->
                    hideKeyboard(input)
                    submitOrder(rawText, source = "app", inputToClear = input, sendButton = sendBtn)
                },
                onAttachFile = { launchAttachmentPicker() },
                onTogglePause = { togglePauseSwitch() },
                onSayHello = {
                    usage.count("hello")
                    sayHello()
                },
                onStopSpeaking = { PailaBridgeService.activeMediaProvider?.stopSpeaking() },
                onStopActiveOrder = {
                    usage.count("order.stopped")
                    val runningId = cachedOrders.firstOrNull { isRunningOrderStatus(it.status) }?.id
                        ?: selectedOrderDetail?.takeIf { isRunningOrderStatus(it.status) }?.id
                    if (!runningId.isNullOrBlank()) {
                        orderApiClient.cancelOrderAsync(runningId) { updated ->
                            if (isFinishing || isDestroyed) return@cancelOrderAsync
                            if (updated != null) {
                                upsertCachedOrder(updated)
                                if (selectedOrderDetail?.id == updated.id) selectedOrderDetail = updated
                                if (pendingSubmittedOrderId == updated.id) pendingSubmittedOrderId = null
                                showWhisper(tr("Abgebrochen.", "Stopped."))
                                refreshCurrentScreen()
                            }
                        }
                    }
                },
                onReplayLastAnswer = {
                    usage.reached("replay")
                    val reply = latestAssistantReplyText()
                    if (reply.isNotBlank()) speakSimpleText(reply)
                },
                onSpeakPinnedNote = {
                    val note = PailaTheme.pinnedNote(this)
                    if (note.isNotBlank()) speakSimpleText(note)
                },
                onOpenPinnedNote = {
                    openPinnedNoteChat()
                },
                onOpenAllToday = {
                    todayPage = 0
                    showScreen(Screen.ALL_TODAY)
                },
                onPinnedActionTap = { action ->
                    val slot = PailaTheme.pinnedActions(this).indexOf(action) + 1
                    if (slot in 1..3) usage.reached("pin.$slot")
                    submitOrder(action.prompt, source = "app", inputToClear = null, sendButton = null)
                },
                onShowWhisper = { msg -> showWhisper(msg) },
                onRenderAttachments = { row, scroll -> renderAttachmentChips(row, scroll) },
                onRenderToday = { list, allLink -> renderToday(list, allLink) },
                onBuildApprovalCard = { req -> approvalCards.approval(req) },
                onBuildProposalCard = { prop -> approvalCards.proposal(prop) },
                onStateColor = { st -> stateColor(st) },
                onStyledChatInput = { hint -> styledChatInput(hint) },
                onCompactComposerButton = { label, desc, primary, onClick ->
                    compactComposerIconButton(label, desc, primary = primary, onClick = onClick)
                },
                onBindEnterToSend = { input, onSend -> bindEnterToSend(input, onSend) },
                onHorizontalChipStrip = { row, topDp, bottomDp ->
                    horizontalChipStrip(row, topMarginDp = topDp, bottomMarginDp = bottomDp)
                },
                onRenderIfChanged = { key, sig, block -> renderIfChanged(key, sig, block) }
            )
        )
    }

    private fun isInternetReachable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun readFaceSnapshot(): FaceSnapshot {
        val snap = readSnapshot()
        val runningOrder = cachedOrders.firstOrNull { isRunningOrderStatus(it.status) }
        val effectiveReachable = brainReachable != false
        val internetReachable = isInternetReachable()
        val pendingProposals = cachedProposals.filter { it.status == "pending" && it.id !in decidingProposalIds }
        val state = PailaHumanFormatter.resolveCompanionState(
            paused = snap.paused,
            pendingApprovals = snap.pending.size + pendingProposals.size,
            runningOrderTitle = runningOrder?.title,
            brainReachable = effectiveReachable,
            internetReachable = internetReachable
        )
        val runningStep = runningOrder?.steps?.lastOrNull()?.label?.let { localizeStepLabel(it) }
        val copy = PailaHumanFormatter.formatHeadline(
            state = state,
            locale = locale,
            runningOrderTitle = runningOrder?.title,
            runningStepLabel = runningStep,
            brainReachable = effectiveReachable,
            internetReachable = internetReachable
        )
        val mode = PailaHumanFormatter.formatModeLabel(snap.modeHint, snap.powerSave, locale)
        val battery = PailaHumanFormatter.formatBattery(snap.batteryPct, snap.charging, locale)

        val approvalTakeover = !snap.paused && (snap.pending.isNotEmpty() || pendingProposals.isNotEmpty())
        if ((snap.paused || approvalTakeover) && PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true) {
            PailaBridgeService.activeMediaProvider?.stopInteractiveRecording()
            inAppRecordingForReply = false
        }
        if ((snap.paused || approvalTakeover) && (liveVoiceClient != null || liveVoiceConnecting)) {
            stopDirectLiveSession()
        }
        val unpairedHint = if (cachedSetupStatus?.reachable == true && cachedSetupStatus?.telegramPaired == false) {
            tr("Noch nicht mit deinem Handy verbunden.", "Not connected to your phone yet.")
        } else {
            ""
        }
        return FaceSnapshot(
            state = state,
            headline = copy.headline,
            subtext = copy.subtext,
            modeLabel = mode,
            batteryLabel = battery,
            paused = snap.paused,
            bridgeReady = snap.port > 0,
            pendingApprovals = snap.pending,
            pendingProposals = pendingProposals,
            isOrderBusy = isAnyOrderRunning(),
            voiceAvailable = isVoiceInputAvailable(),
            isRecordingFace = PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true && !inAppRecordingForReply,
            isLiveVoiceActive = liveVoiceClient != null || liveVoiceConnecting,
            voiceUploadInFlight = voiceUploadInFlight,
            isSpeakingTts = isSpeakingTts || PailaBridgeService.activeMediaProvider?.isSpeaking() == true,
            typeBoxExpanded = typeBoxExpanded,
            activeWhisper = whisperMessage.ifBlank { unpairedHint },
            pinnedActions = PailaTheme.pinnedActions(this),
            upcomingEvents = cachedUpcomingEvents,
            lastReplyText = latestAssistantReplyText(),
            recentCount = cachedOrders.size,
            pinnedNote = PailaTheme.pinnedNote(this),
            brainReachable = effectiveReachable,
            internetReachable = internetReachable
        )
    }

    private fun latestAssistantReplyText(): String {
        val sorted = cachedOrders.sortedByDescending { it.updatedAt }
        for (order in sorted) {
            val msg = order.messages.lastOrNull { it.role.equals("assistant", ignoreCase = true) && it.text.isNotBlank() }
            if (msg != null) return msg.text.trim()
            if (order.status == "done" && order.summary.isNotBlank()) return order.summary.trim()
        }
        return ""
    }

    private fun speakSimpleText(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val media = PailaBridgeService.activeMediaProvider ?: return
        media.speak(
            text = clean,
            locale = speechLocale(clean),
            rate = PailaTheme.ttsRate(this),
            flush = true
        )
        refreshCurrentScreen()
    }

    private fun buildSupport(column: LinearLayout, stickyHeader: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { showScreen(Screen.FACE) }
        stickyHeader.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(ui.text(tr("Hilfe & Support", "Help & Support"), 24f, bold = true), ui.blockParams(bottomMarginDp = 6))
        column.addView(
            ui.text(
                tr(
                    "Der Support-Hub prüft dieses Gerät automatisch und antwortet dir direkt hier.",
                    "The Support Hub checks this device automatically and replies right here."
                ),
                15f,
                palette.textMuted
            ),
            ui.blockParams(bottomMarginDp = 14)
        )

        val threadContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val statusLine = ui.text("", 14f, palette.accent).apply { visibility = View.GONE }
        val threadCard = ui.card().apply {
            addView(threadContainer)
            addView(statusLine, ui.blockParams(topMarginDp = 8))
        }
        column.addView(threadCard)

        val noteInput = styledInput(
            tr("Schreib dem Support deine Frage oder Antwort…", "Write your question or reply to Support…"),
            minLinesCount = 2,
            maxLinesCount = 4
        )
        lateinit var sendBtn: Button
        sendBtn = ui.pill(tr("An Support senden", "Send to Support"), PillStyle.PRIMARY) {
            val text = noteInput.text.toString().trim()
            noteInput.setText("")
            startHubSupport(text)
        }
        val tempTunnelBtn = ui.pill(tr("Temporären Fernzugriff erlauben", "Allow temporary remote access"), PillStyle.QUIET) {
            if (!SetupCompanionHelper.startSupportTunnel(this@MainActivity)) {
                toast(tr("Support-Tunnel ist nicht installiert.", "Support tunnel is not installed."))
            }
        }
        column.addView(ui.card().apply {
            addView(noteInput, ui.blockParams(bottomMarginDp = 12))
            addView(sendBtn, ui.blockParams(bottomMarginDp = 6))
            addView(tempTunnelBtn)
        })

        // Automatically run the initial Hub check when entering Support with an empty thread.
        // Posted so it runs after render() has installed this screen's refresher, and with
        // autoCheck=true so merely opening Support never starts the remote-access tunnel.
        column.post {
            if (screen == Screen.SUPPORT && supportThread.isEmpty() && !supportCheckBusy) {
                startHubSupport("", autoCheck = true)
            }
        }

        return {
            ui.setPillEnabled(sendBtn, !supportCheckBusy)
            sendBtn.update(
                if (supportCheckBusy) tr("⏳  Hub prüft Gerät…", "⏳  Hub checking device…")
                else if (supportThread.isEmpty()) tr("Gerät prüfen", "Check device")
                else tr("An Support senden", "Send to Support")
            )
            tempTunnelBtn.visibility = if (!supportCheckBusy) View.VISIBLE else View.GONE
            tempTunnelBtn.update(
                if (supportTunnelConnected) tr("Fernzugriff prüfen / neu verbinden", "Check / reconnect remote access")
                else tr("Temporären Fernzugriff erlauben", "Allow temporary remote access")
            )
            if (supportCheckBusy) {
                statusLine.visibility = View.VISIBLE
                statusLine.update(tr("⏳  Support-Hub prüft dieses Gerät…", "⏳  Support Hub is checking this device…"))
            } else {
                statusLine.visibility = View.GONE
            }
            val sig = locale.name + "|" + supportThread.joinToString("|") { "${it.first}:${it.second}" }
            renderIfChanged("support_thread", sig) {
                threadContainer.removeAllViews()
                if (supportThread.isEmpty()) {
                    threadContainer.addView(
                        ui.text(
                            tr("Verbinde mit Support-Hub…", "Connecting to Support Hub…"),
                            14f,
                            palette.textMuted
                        )
                    )
                    return@renderIfChanged
                }
                val strokePx = ui.dp(palette.borderWidthDp)
                supportThread.forEachIndexed { idx, (role, text) ->
                    val isUser = role == "user"
                    val border = if (isUser) palette.accent else palette.cardBorder
                    val bubble = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = PailaTheme.roundedBox(palette.bg, border, strokePx, ui.dp(12).toFloat())
                        setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                        layoutParams = ui.blockParams(bottomMarginDp = if (idx == supportThread.lastIndex) 0 else 8)
                    }
                    bubble.addView(
                        ui.text(if (isUser) tr("Du", "You") else "Support Hub", 12f, if (isUser) palette.accent else palette.textMuted, bold = true),
                        ui.blockParams(bottomMarginDp = 4)
                    )
                    bubble.addView(ui.text(renderSimpleMarkdown(text), 14f, palette.textPrimary))
                    threadContainer.addView(bubble)
                }
            }
        }
    }

    private fun startHubSupport(rawNote: String, autoCheck: Boolean = false) {
        if (supportCheckBusy) return
        val hubUrl = PailaTheme.supportHubUrl(this)
        val token = PailaTheme.supportToken(this)
        val cleanNote = rawNote.trim()
        if (cleanNote.isNotEmpty()) {
            supportThread.add("user" to cleanNote)
            lastSupportUpdatedAt = System.currentTimeMillis()
        }
        if (token.isBlank()) {
            // Remote access needs an explicit tap; the automatic on-open check never opens the tunnel.
            val tunnelStarted = !autoCheck && SetupCompanionHelper.startSupportTunnel(this)
            supportThread.add(
                "assistant" to if (tunnelStarted) {
                    tr(
                        "Support-Tunnel geöffnet. Für die automatische Hub-Prüfung bitte im Entwickler-Bereich den Support-Token hinterlegen.",
                        "Support tunnel opened. For automatic Hub triage, add the Support token in the Developer drawer."
                    )
                } else {
                    tr(
                        "Kein Support-Token hinterlegt. Bitte im Entwickler-Bereich konfigurieren.",
                        "No Support token set. Add it in the Developer drawer."
                    )
                }
            )
            lastSupportUpdatedAt = System.currentTimeMillis()
            refreshCurrentScreen()
            return
        }
        val historySnapshot = supportThread.toList()
        val setup = cachedSetupStatus
        val localSnapshot = JSONObject()
            .put("model", Build.MODEL ?: "Android")
            .put("appVersion", appVersionString())
            .put("isDeviceOwner", deviceOwnerController.isDeviceOwner())
            .put("bridgeOk", PailaBridgeService.runningPort > 0)
            .put("brainOk", setup?.reachable ?: (brainReachable == true))
            .put("agyInstalled", setup?.agyInstalled == true)
            .put("agyLoggedIn", setup?.agyLoggedIn == true)
            .put("llmConfigured", setup?.llmConfigured == true)
            .put("telegramPaired", setup?.telegramPaired == true)
            .put("googleConnected", setup?.googleConnected == true)
            .put("hasTermux", SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_TERMUX))
            .put("hasTermuxBoot", SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_TERMUX_BOOT))
        supportCheckBusy = true
        refreshCurrentScreen()
        orderApiClient.requestHubSupportAsync(
            hubUrl = hubUrl,
            supportToken = token,
            deviceModel = Build.MODEL ?: "Android",
            appVersion = appVersionString(),
            note = cleanNote,
            history = historySnapshot,
            localSnapshot = localSnapshot
        ) { res ->
            supportCheckBusy = false
            if (isFinishing || isDestroyed) return@requestHubSupportAsync
            supportTunnelConnected = res.tunnelConnected
            val reply = if (res.ok && res.summary.isNotBlank()) {
                res.summary
            } else {
                tr(
                    "Support-Hub gerade nicht erreichbar (${res.error}).",
                    "Support Hub unreachable right now (${res.error})."
                )
            }
            supportThread.add("assistant" to reply)
            lastSupportUpdatedAt = System.currentTimeMillis()
            refreshCurrentScreen()
        }
    }

    private fun buildAllToday(column: LinearLayout, stickyHeader: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { showScreen(Screen.FACE) }
        val pageChip = ui.chip("")
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(back)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(pageChip)
        }
        stickyHeader.addView(topBar)
        column.addView(ui.text(tr("Heute — Alles", "Today — All"), 22f, bold = true), ui.blockParams(bottomMarginDp = 12))

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(ui.card().apply { addView(listContainer) })

        val prevBtn = ui.pill(tr("← Zurück", "← Previous"), PillStyle.SECONDARY) {
            if (todayPage > 0) {
                todayPage -= 1
                refreshCurrentScreen()
            }
        }
        val nextBtn = ui.pill(tr("Weiter →", "Next →"), PillStyle.SECONDARY) {
            todayPage += 1
            refreshCurrentScreen()
        }
        column.addView(ui.row(prevBtn, nextBtn))

        return {
            val allRows = buildMergedTodayRows(includeBackgroundPolls = true)
            val totalPages = ((allRows.size + ALL_TODAY_PAGE_SIZE - 1) / ALL_TODAY_PAGE_SIZE).coerceAtLeast(1)
            todayPage = todayPage.coerceIn(0, totalPages - 1)
            val slice = allRows.drop(todayPage * ALL_TODAY_PAGE_SIZE).take(ALL_TODAY_PAGE_SIZE)

            pageChip.update(tr("Seite ${todayPage + 1} / $totalPages", "Page ${todayPage + 1} / $totalPages"))
            ui.setPillEnabled(prevBtn, todayPage > 0)
            ui.setPillEnabled(nextBtn, todayPage < totalPages - 1)

            val sig = buildTodaySignature(slice) + "|p=$todayPage"
            renderIfChanged("all_today", sig) {
                renderTodayRows(listContainer, slice)
            }
        }
    }

    private fun buildMergedTodayRows(includeBackgroundPolls: Boolean): List<TodayRow> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault())
        val orderRows = cachedOrders.sortedByDescending { it.updatedAt }.map { TodayRow.OrderRow(it) }
        val momentRows = PailaBridgeService.recentActivity()
            .filter { Instant.ofEpochMilli(it.timestampMs).atZone(zone).toLocalDate() == today }
            .filter { includeBackgroundPolls || !PailaHumanFormatter.isBackgroundPollTool(it.toolName) }
            .map { e ->
                TodayRow.MomentRow(
                    time = timeFormat.format(Date(e.timestampMs)),
                    label = PailaHumanFormatter.formatActivityLabel(e.toolName, e.ok, locale),
                    ok = e.ok,
                    ts = e.timestampMs
                )
            }
        val supportRows = if (supportThread.isNotEmpty()) {
            val latest = supportThread.last().second
            listOf(
                TodayRow.SupportRow(
                    preview = PailaHumanFormatter.stripMarkdownForPreview(latest),
                    messageCount = supportThread.size,
                    ts = if (lastSupportUpdatedAt > 0L) lastSupportUpdatedAt else System.currentTimeMillis()
                )
            )
        } else {
            emptyList()
        }
        return if (includeBackgroundPolls) {
            supportRows + (orderRows + momentRows).sortedByDescending { it.timestampMs }
        } else {
            // On the Face, highlight any active Support thread first, then real Orders, then non-poll moments.
            supportRows + orderRows + momentRows.sortedByDescending { it.timestampMs }
        }
    }

    private fun buildTodaySignature(rows: List<TodayRow>): String = buildString {
        append(locale.name).append('|')
        rows.forEach { r ->
            when (r) {
                is TodayRow.SupportRow -> append("S:").append(r.messageCount).append(':').append(r.preview.take(60)).append('|')
                is TodayRow.OrderRow -> append("O:").append(r.order.id).append(':').append(r.order.status)
                    .append(':').append(r.order.updatedAt).append(':').append(r.order.title)
                    .append(':').append(r.order.summary.take(60)).append('|')
                is TodayRow.MomentRow -> append("M:").append(r.time).append(':').append(r.ok).append(':').append(r.label).append('|')
            }
        }
    }

    private fun renderToday(container: LinearLayout, allLink: TextView) {
        val maxRows = if (resources.configuration.screenHeightDp >= TABLET_TALL_HEIGHT_DP) {
            MAX_FACE_TODAY_ROWS_TABLET
        } else {
            MAX_FACE_TODAY_ROWS
        }
        val faceRows = buildMergedTodayRows(includeBackgroundPolls = false)
        val allCount = buildMergedTodayRows(includeBackgroundPolls = true).size
        val visible = faceRows.take(maxRows)
        allLink.visibility = if (allCount > visible.size || allCount > 0) View.VISIBLE else View.GONE
        renderIfChanged("face_today", buildTodaySignature(visible)) {
            renderTodayRows(container, visible)
        }
    }

    private fun renderTodayRows(container: LinearLayout, rows: List<TodayRow>) {
        container.removeAllViews()
        if (rows.isEmpty()) {
            container.addView(ui.text(tr("Heute noch alles ruhig.", "All calm so far today."), 15f, palette.textMuted))
            return
        }
        rows.forEachIndexed { idx, row ->
            val gap = if (idx == rows.lastIndex) 0 else 8
            when (row) {
                is TodayRow.SupportRow -> container.addView(buildSupportTodayRow(row, gap))
                is TodayRow.OrderRow -> container.addView(buildOrderSummaryRow(row.order, gap))
                is TodayRow.MomentRow -> {
                    val line = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = ui.blockParams(bottomMarginDp = gap)
                    }
                    line.addView(ui.text(row.time, 14f, palette.textMuted).apply {
                        minWidth = ui.dp(56)
                        setPadding(0, 0, ui.dp(10), 0)
                    })
                    line.addView(
                        ui.text(
                            (if (row.ok) "✓  " else "!  ") + row.label,
                            15f,
                            if (row.ok) palette.textPrimary else palette.amber
                        ),
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    container.addView(line)
                }
            }
        }
    }

    private fun buildSupportTodayRow(row: TodayRow.SupportRow, bottomMarginDp: Int): LinearLayout {
        val strokePx = ui.dp(2)
        val fill = if (!palette.isEInk) PailaTheme.withAlpha(palette.accent, 0.12f) else palette.card
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PailaTheme.roundedBox(fill, palette.accent, strokePx, ui.dp(14).toFloat())
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
            layoutParams = ui.blockParams(bottomMarginDp = bottomMarginDp)
            isClickable = true
            isFocusable = true
            setOnClickListener { showScreen(Screen.SUPPORT) }
        }
        val badge = ui.chip(tr("Support", "Support"), palette.accent).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
        }
        val title = ui.text(tr("🛠  Hilfe & Support", "🛠  Help & Support"), 15f, palette.accent, bold = true)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 4)
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(badge)
        }
        card.addView(header)
        if (row.preview.isNotBlank()) {
            card.addView(ui.text(row.preview, 13f, palette.textPrimary).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        return card
    }

    private fun stateColor(state: CompanionState): Int = when (state) {
        CompanionState.LIVE -> palette.live
        CompanionState.WORKING -> palette.accent
        CompanionState.WAITING_APPROVAL -> palette.amber
        CompanionState.PAUSED -> palette.paused
        CompanionState.OFFLINE -> palette.paused
    }

    private fun decideProposal(proposalId: String, approve: Boolean) {
        if (!decidingProposalIds.add(proposalId)) return
        usage.reached(if (approve) "decide.yes" else "decide.no")
        refreshCurrentScreen()
        orderApiClient.decideProposalAsync(proposalId, approve) { res ->
            if (isFinishing || isDestroyed) return@decideProposalAsync
            decidingProposalIds.remove(proposalId)
            if (res.ok) {
                cachedProposals = cachedProposals.filterNot { it.id == proposalId }
                if (res.orderId.isNotBlank() && approve) {
                    pendingSubmittedOrderId = res.orderId
                }
                showWhisper(
                    if (approve) tr("Okay — ich mache das jetzt.", "Okay — I'll do that now.")
                    else tr("Abgelehnt — ich mache das nicht.", "Declined — I won't do it.")
                )
            } else {
                showWhisper(res.error.ifBlank { tr("Vorschlag nicht mehr offen.", "Proposal is no longer pending.") })
            }
            fetchProposals(force = true)
            fetchOrders(force = true)
            refreshCurrentScreen()
        }
    }

    private fun decideApproval(approvalId: String, approve: Boolean) {
        val controller = PailaBridgeService.activeApprovalController
        val gate = PailaBridgeService.activePolicyGate
        if (controller == null && gate == null) {
            showWhisper(tr("Ich starte noch — bitte gleich nochmal.", "Still starting up — please try again in a moment."))
            return
        }
        val leaveForeground: () -> Boolean = {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val inLockTask = am != null && am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
            if (inLockTask) false else moveTaskToBack(true)
        }
        val outcome = controller?.decide(approvalId, approve, leaveForeground)
            ?: gate!!.decide(approvalId, approve)
        usage.reached(if (approve) "decide.yes" else "decide.no")
        when (outcome) {
            is DecisionOutcome.Execute,
            is DecisionOutcome.AwaitingBrain -> {
                lastExecutingApprovalId = approvalId
                showWhisper(tr("Genehmigt — wird ausgeführt…", "Approved — running now…"))
            }
            is DecisionOutcome.Denied ->
                showWhisper(tr("Abgelehnt — ich mache das nicht.", "Declined — I won't do it."))
            is DecisionOutcome.Paused ->
                showWhisper(tr("Pausiert — PAILA zuerst fortsetzen.", "Resume PAILA first"))
            is DecisionOutcome.NotFound ->
                showWhisper(tr("Diese Anfrage ist leider abgelaufen.", "This request has already expired."))
            is DecisionOutcome.AlreadyDecided -> {
                if (outcome.request.status == ApprovalStatus.EXPIRED) {
                    showWhisper(tr("Diese Anfrage ist leider abgelaufen.", "This request has already expired."))
                } else {
                    showWhisper(tr("Diese Anfrage wurde bereits entschieden.", "This request was already decided."))
                }
            }
        }
        refreshCurrentScreen()
    }

    private fun sayHello() {
        if (isPaused()) {
            showWhisper(tr("Ich bin pausiert — tippe zuerst auf „Weiter“.", "I'm paused — tap “Resume” first."))
            return
        }
        val media = PailaBridgeService.activeMediaProvider
        if (media == null) {
            showWhisper(tr("Ich starte noch — bitte gleich nochmal.", "Still starting up — please try again in a moment."))
            return
        }
        val greeting = tr(
            "Hallo! Ich bin PAILA. Ich bin wach und für dich da.",
            "Hi! I'm PAILA. I'm awake and here for you."
        )
        val result = media.speak(greeting, javaLocale())
        if (result.optBoolean("ok")) {
            showWhisper(tr("PAILA sagt Hallo 👋", "PAILA says hi 👋"))
        } else {
            showWhisper(tr("Meine Stimme ist noch nicht bereit — versuch es gleich nochmal.", "My voice isn't ready yet — try again in a moment."))
        }
    }

    // ---------------------------------------------------------------------------------------
    // Zone 2 — 4-Step Onboarding Wizard (in PAILA's voice)
    // ---------------------------------------------------------------------------------------

    private fun buildWizard(column: LinearLayout, stickyHeader: LinearLayout): () -> Unit {
        val standalone = wizardOpenedFromSettings && wizardMinStep == WIZARD_STEPS
        if (standalone) {
            val back = ui.pill(tr("← Einstellungen", "← Settings"), PillStyle.SECONDARY) { showScreen(Screen.SETTINGS) }
            stickyHeader.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        } else {
            column.addView(ui.chip(tr("Schritt $wizardStep von $WIZARD_STEPS", "Step $wizardStep of $WIZARD_STEPS"), palette.accent).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = ui.dp(10)
                }
            })
            column.addView(progressBar())
        }

        return when (wizardStep) {
            1 -> buildWizardHello(column)
            2 -> buildWizardSenses(column)
            3 -> buildWizardBrain(column)
            else -> buildWizardPairPhone(column)
        }
    }

    private fun progressBar(): LinearLayout {
        val barHeight = ui.dp(6)
        val segments = (1..WIZARD_STEPS).map { step ->
            View(this).apply {
                val color = if (step <= wizardStep) palette.accent else palette.cardBorder
                background = PailaTheme.roundedBox(color, color, 0, ui.dp(3).toFloat())
                minimumHeight = barHeight
            }
        }
        return ui.row(*segments.toTypedArray(), gapDp = 6).apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                height = barHeight
                bottomMargin = ui.dp(18)
            }
            for (i in 0 until childCount) {
                (getChildAt(i).layoutParams as LinearLayout.LayoutParams).height = barHeight
            }
        }
    }

    private fun wizardHeader(column: LinearLayout, title: String, body: String) {
        column.addView(ui.text(title, 25f, bold = true), ui.blockParams(bottomMarginDp = 8))
        column.addView(ui.text(body, 16f, palette.textMuted), ui.blockParams(bottomMarginDp = 18))
    }

    private fun wizardNav(column: LinearLayout, next: Button) {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { navigateBack() }
        if (wizardStep > 1 || wizardOpenedFromSettings) {
            column.addView(ui.row(back, next))
        } else {
            column.addView(next, ui.blockParams(bottomMarginDp = 12))
        }
    }

    private fun goToWizardStep(step: Int) {
        wizardStep = step.coerceIn(1, WIZARD_STEPS)
        render()
        startPolling()
        refreshRemoteDataForScreen()
    }

    private fun finishOnboarding() {
        PailaTheme.setOnboardingCompleted(this)
        wizardOpenedFromSettings = false
        showScreen(Screen.FACE)
    }

    private fun buildWizardHello(column: LinearLayout): () -> Unit {
        column.addView(PailaHaloView(this).apply { palette = this@MainActivity.palette }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = ui.dp(16)
        })
        wizardHeader(
            column,
            tr("Hallo, ich bin PAILA", "Hello, I'm PAILA"),
            tr(
                "Ich wohne auf diesem eigenen Gerät, das nur für mich da ist — dein persönliches Handy bleibt unberührt. Heikles mache ich nie ohne dein OK.",
                "I live on this dedicated device that's just for me — your own phone stays untouched. I never do anything sensitive without your OK."
            )
        )

        val card = ui.card()
        card.addView(ui.sectionLabel(tr("Sprache", "Language")))
        val langSelected = if (locale == UiLocale.DE) PailaTheme.LANG_DE else PailaTheme.LANG_EN
        card.addView(ui.choiceRow(listOf(PailaTheme.LANG_DE to "Deutsch", PailaTheme.LANG_EN to "English"), langSelected) {
            PailaTheme.setLanguagePreference(this, it)
            render()
        })
        card.addView(ui.sectionLabel(tr("Aussehen", "Look")))
        card.addView(themeChoiceRow(longLabels = true))
        column.addView(card)

        wizardNav(column, ui.pill(tr("Passt so →", "Looks good →"), PillStyle.PRIMARY) { goToWizardStep(2) })
        return {}
    }

    private fun buildWizardSenses(column: LinearLayout): () -> Unit {
        wizardHeader(
            column,
            tr("Meine Sinne", "My senses"),
            tr(
                "Damit ich dir helfen kann, brauche ich ein paar Zugänge. Alles bleibt hier auf meinem Gerät.",
                "To help you I need a few kinds of access. Everything stays right here on my device."
            )
        )
        if (deviceOwnerController.isDeviceOwner() && deviceOwnerController.missingRuntimePermissions().isNotEmpty()) {
            deviceOwnerController.applyManagedPolicies()
        }
        val checklist = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams()
        }
        column.addView(checklist)
        wizardNav(column, ui.pill(tr("Weiter →", "Next →"), PillStyle.PRIMARY) { goToWizardStep(3) })

        return {
            val items = readinessItems()
            renderIfChanged("checklist", locale.name + items.joinToString { "${it.title}:${it.done}:${it.explanation}" }) {
                checklist.removeAllViews()
                items.forEach { checklist.addView(buildCheckRow(it)) }
            }
        }
    }

    private fun buildWizardBrain(column: LinearLayout): () -> Unit {
        wizardHeader(
            column,
            tr("Mein Gehirn", "My brain"),
            tr(
                "Ich prüfe kurz, ob mein Gehirn wach und bereit ist.",
                "I'm checking if my brain is awake and ready."
            )
        )

        val statusView = ui.text("", 17f, bold = true)
        val detailView = ui.text("", 14f, palette.textMuted)
        val installBtn = ui.pill(tr("Gehirn einrichten", "Install brain"), PillStyle.PRIMARY) {
            copyBootstrapCommand()
            SetupCompanionHelper.launchPackage(this@MainActivity, SetupCompanionHelper.PKG_TERMUX)
        }
        val keyToggle = ui.text(tr("Ich habe einen Gemini-Schlüssel", "I have a Gemini key"), 14f, palette.accent, bold = true).apply {
            setPadding(0, ui.dp(8), 0, ui.dp(6))
            setOnClickListener {
                wizardKeyInputVisible = !wizardKeyInputVisible
                refreshCurrentScreen()
            }
        }
        val keyInput = styledInput(tr("Gemini-Schlüssel einfügen…", "Paste Gemini key…"), singleLine = true)
        lateinit var keySaveBtn: Button
        keySaveBtn = ui.pill(tr("Schlüssel speichern", "Save key"), PillStyle.SECONDARY) {
            saveGeminiApiKey(keyInput, keySaveBtn)
        }
        val keyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(keyInput, ui.blockParams(bottomMarginDp = 8))
            addView(keySaveBtn)
        }

        val googleStatusView = ui.text("", 14f, palette.live, bold = true).apply {
            visibility = View.GONE
        }
        lateinit var googleAccountBtn: Button
        googleAccountBtn = ui.pill(
            tr("PAILAs Google-Konto verbinden / erstellen", "Connect / create PAILA's Google account"),
            PillStyle.SECONDARY
        ) {
            launchGoogleAccountConnect(googleAccountBtn)
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("PAILAs eigenes Google-Konto (DIY, gratis)", "PAILA's own Google account (DIY, free)")))
            addView(
                ui.text(
                    tr(
                        "Erstelle oder wähle ein eigenes @gmail.com-Konto nur für PAILA (nie dein privates Konto) und erteile PAILA vollen Zugriff — alles in einem Schritt.",
                        "Create or pick a dedicated @gmail.com account just for PAILA (never your personal one) and grant full access — all in one step."
                    ),
                    14f,
                    palette.textMuted
                ),
                ui.blockParams(bottomMarginDp = 10)
            )
            addView(googleStatusView, ui.blockParams(bottomMarginDp = 8))
            addView(googleAccountBtn)
        })

        column.addView(ui.card().apply {
            addView(statusView, ui.blockParams(bottomMarginDp = 6))
            addView(detailView, ui.blockParams(bottomMarginDp = 12))
            addView(installBtn, ui.blockParams(bottomMarginDp = 8))
            addView(keyToggle)
            addView(keyBox)
        })

        val nextBtn = ui.pill(tr("Weiter →", "Next →"), PillStyle.PRIMARY) { goToWizardStep(4) }
        wizardNav(column, nextBtn)

        return {
            val setup = cachedSetupStatus
            val ready = setup?.reachable == true && (setup.agyLoggedIn || setup.llmConfigured)
            val reachableOnly = setup?.reachable == true && !ready
            when {
                setup == null -> {
                    statusView.update(tr("⏳  Prüfe Verbindung…", "⏳  Checking…"))
                    statusView.setTextColor(palette.textPrimary)
                    detailView.update(tr("Einen kurzen Moment.", "Just a moment."))
                    installBtn.visibility = View.GONE
                }
                ready -> {
                    statusView.update(tr("✓  Mein Gehirn ist wach und bereit.", "✓  My brain is awake and ready."))
                    statusView.setTextColor(palette.live)
                    detailView.update(tr("Du kannst direkt weitermachen.", "You're all set to continue."))
                    installBtn.visibility = View.GONE
                }
                reachableOnly -> {
                    statusView.update(tr("•  Fast fertig — noch anmelden.", "•  Almost ready — sign in once."))
                    statusView.setTextColor(palette.amber)
                    detailView.update(tr("Melde dich kurz an oder nutze deinen Gemini-Schlüssel.", "Sign in once or add your Gemini key below."))
                    installBtn.visibility = View.VISIBLE
                    installBtn.update(tr("Anmeldung öffnen", "Open sign-in"))
                }
                else -> {
                    statusView.update(tr("•  Mein Gehirn schläft noch.", "•  My brain is still asleep."))
                    statusView.setTextColor(palette.amber)
                    detailView.update(tr("Tippe auf „Gehirn einrichten“ — ich kopiere alles Nötige und öffne die Einrichtung.", "Tap “Install brain” — I'll copy the setup command and open the installer."))
                    installBtn.visibility = View.VISIBLE
                    installBtn.update(tr("Gehirn einrichten", "Install brain"))
                }
            }
            keyBox.visibility = if (wizardKeyInputVisible) View.VISIBLE else View.GONE
            if (setup?.googleConnected == true && setup.googleEmail.isNotBlank()) {
                googleStatusView.visibility = View.VISIBLE
                googleStatusView.update("✓  Google: ${setup.googleEmail}")
                googleAccountBtn.update(tr("Google-Konto wechseln", "Switch Google account"))
            } else {
                googleStatusView.visibility = View.GONE
                googleAccountBtn.update(tr("PAILAs Google-Konto verbinden / erstellen", "Connect / create PAILA's Google account"))
            }
        }
    }

    private fun buildWizardPairPhone(column: LinearLayout): () -> Unit {
        wizardHeader(
            column,
            tr("Mit deinem Handy verbinden", "Connect with your phone"),
            tr(
                "Scanne den QR-Code mit deinem privaten Handy und tippe in Telegram auf „Starten“.",
                "Scan the QR code with your personal phone and tap “Start” in Telegram."
            )
        )

        val statusView = ui.text("", 17f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val qrView = QrView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(220), ui.dp(220)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ui.dp(10)
                bottomMargin = ui.dp(12)
            }
        }
        val codeView = ui.text("", 36f, palette.textPrimary, bold = true).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_HORIZONTAL
            letterSpacing = 0.18f
            visibility = View.GONE
        }
        val copyLinkBtn = ui.pill(tr("Link kopieren", "Copy link"), PillStyle.SECONDARY) {
            val link = cachedSetupStatus?.telegramPairingUrl.orEmpty()
            if (link.isNotBlank()) {
                copySensitiveClip("PAILA Telegram link", link)
                toast(tr("Link kopiert.", "Link copied."))
            }
        }.apply { visibility = View.GONE }

        // Clipboard auto-detection banner for @BotFather token
        val clipboardPromptView = ui.text(
            tr("Ich habe einen Bot-Schlüssel in deiner Zwischenablage gefunden — verwenden?", "I found a bot key in your clipboard — use it?"),
            15f,
            palette.textPrimary,
            bold = true
        )
        lateinit var useClipboardBtn: Button
        useClipboardBtn = ui.pill(tr("Ja, verwenden", "Yes, use it"), PillStyle.PRIMARY) {
            val tok = detectedClipboardBotToken ?: return@pill
            applyBotToken(tok, useClipboardBtn)
        }
        val dismissClipboardBtn = ui.pill(tr("Ignorieren", "Ignore"), PillStyle.QUIET) {
            dismissedClipboardBotToken = detectedClipboardBotToken
            detectedClipboardBotToken = null
            refreshCurrentScreen()
        }
        val clipboardCard = ui.card(borderColor = palette.accent).apply {
            visibility = View.GONE
            addView(clipboardPromptView, ui.blockParams(bottomMarginDp = 10))
            addView(ui.row(useClipboardBtn, dismissClipboardBtn).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
            })
        }

        val createBotBtn = ui.pill(tr("@BotFather hier öffnen", "Open @BotFather here"), PillStyle.SECONDARY) {
            if (!SetupCompanionHelper.openUrl(this@MainActivity, BOTFATHER_URL)) {
                toast(tr("Scanne den QR-Code oben mit deinem privaten Handy.", "Scan the QR code above with your personal phone."))
            }
        }
        val manualTokenInput = styledInput(tr("Bot-Schlüssel hier einfügen…", "Paste bot key here…"), singleLine = true)
        lateinit var manualSaveBtn: Button
        manualSaveBtn = ui.pill(tr("Speichern", "Save"), PillStyle.PRIMARY) {
            saveTelegramToken(manualTokenInput, manualSaveBtn)
        }
        val botSetupBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(manualTokenInput, ui.blockParams(bottomMarginDp = 8))
            addView(manualSaveBtn, ui.blockParams(bottomMarginDp = 10))
            addView(createBotBtn)
        }

        column.addView(clipboardCard)
        column.addView(ui.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(statusView, ui.blockParams(bottomMarginDp = 8))
            addView(qrView)
            addView(codeView, ui.blockParams(bottomMarginDp = 10))
            addView(copyLinkBtn, ui.blockParams(bottomMarginDp = 8))
            addView(botSetupBox)
        })

        val standalone = wizardOpenedFromSettings && wizardMinStep == WIZARD_STEPS
        val doneBtn = ui.pill(tr("Fertig — Live-Ansicht öffnen", "Done — open live view"), PillStyle.PRIMARY) {
            finishOnboarding()
        }
        val laterBtn = ui.pill(tr("Später verbinden", "Connect later"), PillStyle.QUIET) {
            finishOnboarding()
        }
        if (standalone) {
            column.addView(doneBtn, ui.blockParams(bottomMarginDp = 8))
        } else {
            wizardNav(column, doneBtn)
            column.addView(laterBtn, ui.blockParams(topMarginDp = 6))
        }

        return {
            val setup = cachedSetupStatus
            val clipToken = detectedClipboardBotToken
            clipboardCard.visibility = if (clipToken != null && setup?.telegramPaired != true) View.VISIBLE else View.GONE

            when {
                setup == null -> {
                    statusView.update(tr("⏳  Prüfe Verbindung…", "⏳  Checking…"))
                    statusView.setTextColor(palette.textPrimary)
                    qrView.data = ""
                    codeView.visibility = View.GONE
                    copyLinkBtn.visibility = View.GONE
                    botSetupBox.visibility = View.GONE
                }
                !setup.reachable -> {
                    statusView.update(tr("Mein Gehirn schläft gerade.", "My brain is asleep right now."))
                    statusView.setTextColor(palette.amber)
                    qrView.data = ""
                    codeView.visibility = View.GONE
                    copyLinkBtn.visibility = View.GONE
                    botSetupBox.visibility = View.GONE
                }
                setup.telegramPaired -> {
                    statusView.update(tr("✓  Wir sind verbunden!", "✓  We're connected!"))
                    statusView.setTextColor(palette.live)
                    qrView.data = ""
                    codeView.visibility = View.GONE
                    copyLinkBtn.visibility = View.GONE
                    botSetupBox.visibility = View.GONE
                    laterBtn.visibility = View.GONE
                }
                setup.telegramConfigured -> {
                    statusView.update(tr("Mit deinem Handy scannen:", "Scan with your phone:"))
                    statusView.setTextColor(palette.textPrimary)
                    qrView.data = setup.telegramPairingUrl
                    if (setup.telegramPairingCode.isNotBlank()) {
                        codeView.visibility = View.VISIBLE
                        codeView.update(setup.telegramPairingCode)
                    } else {
                        codeView.visibility = View.GONE
                    }
                    copyLinkBtn.visibility = if (setup.telegramPairingUrl.isNotBlank()) View.VISIBLE else View.GONE
                    botSetupBox.visibility = View.GONE
                    laterBtn.visibility = View.VISIBLE
                }
                else -> {
                    val lanUrl = setup.lanSetupUrl.ifBlank { cachedLanSetupUrl }
                    if (lanUrl.isBlank() && !lanSetupStartInFlight) {
                        startLanSetupSession()
                    }
                    if (lanUrl.isNotBlank()) {
                        statusView.update(
                            tr(
                                "Mit deinem Handy scannen — öffnet die Schnell-Einrichtung auf deinem Handy (kein Tippen hier):",
                                "Scan with your phone — opens quick setup on your phone (no typing here):"
                            )
                        )
                        qrView.data = lanUrl
                    } else {
                        statusView.update(
                            tr(
                                "Mit deinem Handy scannen → /newbot senden → Schlüssel unten einfügen:",
                                "Scan with your phone → send /newbot → enter the bot key below:"
                            )
                        )
                        qrView.data = BOTFATHER_URL
                    }
                    statusView.setTextColor(palette.textPrimary)
                    codeView.visibility = View.GONE
                    copyLinkBtn.visibility = View.GONE
                    botSetupBox.visibility = View.VISIBLE
                    laterBtn.visibility = if (standalone) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun readinessItems(): List<CheckItem> {
        val isDeviceOwner = deviceOwnerController.isDeviceOwner()
        val total = deviceOwnerController.applicableRuntimePermissions().size
        val missing = deviceOwnerController.missingRuntimePermissions()
        val granted = total - missing.size
        return listOf(
            CheckItem(
                done = isDeviceOwner,
                optional = true,
                title = tr("Eigenes PAILA-Gerät", "Dedicated PAILA device"),
                explanation = if (isDeviceOwner) {
                    tr("Ich verwalte dieses Gerät selbst und habe das Nötige eingerichtet.", "I manage this device myself and set up what I need.")
                } else {
                    tr("Optional: Mit der QR-Einrichtung richte ich mich komplett selbst ein.", "Optional: with QR setup I configure everything myself.")
                },
                actionLabel = null,
                action = null
            ),
            CheckItem(
                done = isNotificationAccessGranted(),
                optional = false,
                title = tr("Benachrichtigungen", "Notifications"),
                explanation = tr("Damit ich Nachrichten sehe und auf deinen Wunsch antworten kann.", "So I can see messages and reply when you ask."),
                actionLabel = tr("Erlauben", "Allow"),
                action = { openSystemSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }
            ),
            CheckItem(
                done = isAccessibilityEnabled(),
                optional = false,
                title = tr("Bedienhilfe", "Accessibility helper"),
                explanation = tr("Damit ich Apps für dich bedienen kann — Heikles nur mit deinem OK.", "So I can use apps for you — sensitive actions only with your OK."),
                actionLabel = tr("Aktivieren", "Enable"),
                action = { openSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
            ),
            CheckItem(
                done = missing.isEmpty(),
                optional = false,
                title = tr("Telefon, SMS, Standort, Kamera & Mikrofon", "Phone, SMS, location, camera & mic"),
                explanation = when {
                    missing.isEmpty() -> tr("Alles erlaubt ($granted/$total).", "All allowed ($granted/$total).")
                    else -> tr("Noch ${missing.size} von $total offen.", "${missing.size} of $total still open.")
                },
                actionLabel = tr("Alle erlauben", "Allow all"),
                action = {
                    if (isDeviceOwner) {
                        deviceOwnerController.applyManagedPolicies()
                        refreshCurrentScreen()
                    } else {
                        val stillMissing = deviceOwnerController.missingRuntimePermissions()
                        if (stillMissing.isNotEmpty()) {
                            requestPermissions(stillMissing.toTypedArray(), REQUEST_RUNTIME_PERMISSIONS)
                        } else {
                            refreshCurrentScreen()
                        }
                    }
                }
            )
        )
    }

    private fun buildCheckRow(item: CheckItem): LinearLayout {
        val statusColor = when {
            item.done -> palette.live
            item.optional -> palette.textMuted
            else -> palette.amber
        }
        val card = ui.card(borderColor = if (item.done) palette.live else palette.cardBorder)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.text(if (item.done) "✓" else if (item.optional) "○" else "•", 20f, statusColor, bold = true).apply {
                minWidth = ui.dp(32)
            })
            addView(ui.text(item.title, 17f, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        card.addView(header, ui.blockParams(bottomMarginDp = 6))
        card.addView(ui.text(item.explanation, 14f, palette.textMuted))
        if (!item.done && item.action != null && item.actionLabel != null) {
            card.addView(ui.pill(item.actionLabel, PillStyle.SECONDARY, item.action), ui.blockParams(topMarginDp = 12))
        }
        return card
    }

    // ---------------------------------------------------------------------------------------
    // Zone 3a — Everyday Settings (clean, boss-friendly)
    // ---------------------------------------------------------------------------------------

    private fun buildSettings(column: LinearLayout, stickyHeader: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { showScreen(Screen.FACE) }
        stickyHeader.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(ui.text(tr("Einstellungen", "Settings"), 24f, bold = true), ui.blockParams(bottomMarginDp = 14))

        // Look, Mode & Language
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Aussehen", "Look")))
            addView(themeChoiceRow(longLabels = false))
            addView(ui.sectionLabel(tr("Ansicht", "Mode")))
            addView(ui.choiceRow(
                listOf(
                    PailaTheme.PROFILE_STANDARD to "Standard",
                    PailaTheme.PROFILE_SIMPLE to tr("Einfach", "Simple")
                ),
                PailaTheme.uiProfile(this@MainActivity).wireValue
            ) { chosen ->
                PailaTheme.setUiProfile(this@MainActivity, chosen)
                syncLocalUiProfileToBrain(profile = chosen)
                render()
            })
            addView(ui.sectionLabel(tr("Sprache", "Language")))
            addView(ui.choiceRow(
                listOf(PailaTheme.LANG_AUTO to "Auto", PailaTheme.LANG_DE to "DE", PailaTheme.LANG_EN to "EN"),
                PailaTheme.languagePreference(this@MainActivity)
            ) {
                PailaTheme.setLanguagePreference(this@MainActivity, it)
                render()
            })
        })

        // Voice & Speaking Speed (LLM-curated per language & device specs)
        val voiceStatusView = ui.text("", 14f, palette.textMuted)
        val hasNonSherpaEngine = SherpaVoiceManager.hasNonSherpaTtsEngine(this@MainActivity)
        val currentVoiceId = SherpaVoiceManager.effectiveVoiceId(this@MainActivity)
        val installedModelId = SherpaVoiceManager.detectInstalledVoiceModel(this@MainActivity)
        val voiceProfile = currentDeviceVoiceProfile()
        if (voiceSuggestionsLang != voiceProfile.lang && !voiceSuggestionsLoading) {
            requestVoiceSuggestions(forceLlm = false)
        }
        val activeSlots = effectiveVoiceSlots(voiceProfile.lang)
        val speedOptions = listOf(
            "0.7" to "0.7×",
            "0.85" to "0.85×",
            "1.0" to "1.0×",
            "1.15" to "1.15×",
            "1.3" to "1.3×"
        )
        val currentRate = PailaTheme.ttsRate(this@MainActivity)
        val selectedSpeedKey = speedOptions.minByOrNull { kotlin.math.abs(it.first.toFloat() - currentRate) }?.first ?: "1.0"
        val sttStatusView = ui.text("", 14f, palette.textMuted)
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Stimme", "Voice")))
            if (hasNonSherpaEngine) {
                val sysSelected = currentVoiceId == PailaTheme.VOICE_SYSTEM
                addView(
                    ui.pill(
                        tr("System", "System"),
                        if (sysSelected) PillStyle.ACCENT else PillStyle.SECONDARY
                    ) {
                        if (!sysSelected) handleVoiceSelection(PailaTheme.VOICE_SYSTEM)
                    }.apply {
                        isSelected = sysSelected
                    },
                    ui.blockParams(bottomMarginDp = 10)
                )
            }
            val slotDefs = listOf(
                Triple("low_power", tr("⚡ Stromsparend (niedrige Leistung)", "⚡ Low power"), "⚡"),
                Triple("female", tr("♀ Weiblich", "♀ Female"), "♀"),
                Triple("male", tr("♂ Männlich", "♂ Male"), "♂")
            )
            for ((slotKey, slotLabel, icon) in slotDefs) {
                val candidate = activeSlots[slotKey] ?: continue
                val isSelected = currentVoiceId != PailaTheme.VOICE_SYSTEM &&
                    (candidate.id == currentVoiceId || (installedModelId != null && candidate.modelDirPrefix == installedModelId))
                val sizeSuffix = if (candidate.sizeMb > 0.0) {
                    " · ${String.format(Locale.US, "%.0f", candidate.sizeMb)} MB"
                } else ""
                val btnLabel = "$icon ${candidate.displayName}$sizeSuffix"
                addView(ui.text(slotLabel, 12f, palette.textMuted, bold = true), ui.blockParams(topMarginDp = 2, bottomMarginDp = 4))
                val pickBtn = ui.pill(btnLabel, if (isSelected) PillStyle.ACCENT else PillStyle.SECONDARY) {
                    handleVoiceCandidateSelection(candidate)
                }.apply {
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
                    isSingleLine = true
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    this.isSelected = isSelected
                }
                val nextSlotBtn = ui.pill("↻", PillStyle.SECONDARY) {
                    requestNextVoice(slotKey)
                }.apply {
                    contentDescription = tr("Nächste Stimme für $slotLabel", "Next voice for $slotLabel")
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
                    ui.setPillEnabled(this, !voiceSuggestionsLoading && !SherpaVoiceManager.isBusy())
                }
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = ui.blockParams(bottomMarginDp = if (candidate.reason.isNotBlank()) 2 else 8)
                    addView(pickBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(nextSlotBtn, LinearLayout.LayoutParams(ui.dp(50), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = ui.dp(8)
                    })
                })
                if (candidate.reason.isNotBlank()) {
                    addView(ui.text(candidate.reason, 12f, palette.textMuted).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }, ui.blockParams(bottomMarginDp = 8))
                }
            }
            val altSetBtn = ui.pill(
                if (voiceSuggestionsLoading) tr("Suche…", "Finding…") else tr("↻  Andere Auswahl", "↻  Alternative set"),
                PillStyle.SECONDARY
            ) {
                requestNextVoice("all")
            }.apply {
                ui.setPillEnabled(this, !voiceSuggestionsLoading && !SherpaVoiceManager.isBusy())
            }
            val testBtn = ui.pill(tr("🔊  Testen", "🔊  Test voice"), PillStyle.SECONDARY) {
                val media = PailaBridgeService.activeMediaProvider
                if (media == null) {
                    toast(tr("Stimme startet noch…", "Voice is still starting…"))
                } else {
                    val sample = tr(
                        "Hallo! So klinge ich mit dieser Stimme und diesem Tempo.",
                        "Hello! This is how I sound with this voice and speaking speed."
                    )
                    val res = media.speak(sample, javaLocale())
                    if (!res.optBoolean("ok")) {
                        toast(tr("Stimme ist noch nicht bereit — gleich nochmal tippen.", "Voice isn't ready yet — try again in a moment."))
                    }
                }
            }
            addView(ui.row(altSetBtn, testBtn, gapDp = 8))
            addView(voiceStatusView, ui.blockParams(bottomMarginDp = 10))
            addView(ui.sectionLabel(tr("Sprechtempo", "Speaking speed")))
            addView(ui.choiceRow(speedOptions, selectedSpeedKey) { chosen ->
                val newRate = chosen.toFloatOrNull() ?: PailaTheme.DEFAULT_TTS_RATE
                PailaTheme.setTtsRate(this@MainActivity, newRate)
                render()
            })
            addView(ui.sectionLabel(tr("Spracherkennung", "Voice input")))
            val sttOptions = listOf(
                PailaTheme.STT_SYSTEM to "System",
                PailaTheme.STT_IN_APP to "In-App"
            )
            addView(ui.choiceRow(sttOptions, PailaTheme.sttMode(this@MainActivity)) { chosen ->
                PailaTheme.setSttMode(this@MainActivity, chosen)
                render()
            })
            addView(sttStatusView)
        })

        // Personal phone pairing
        val phonePairStatus = ui.text("", 16f, bold = true)
        val phonePairBtn = ui.pill(tr("Neu verbinden", "Re-pair phone"), PillStyle.SECONDARY) {
            openWizard(fromSettings = true, step = 4, standaloneStep = true)
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Dein persönliches Handy", "Your personal phone")))
            addView(phonePairStatus, ui.blockParams(bottomMarginDp = 12))
            addView(phonePairBtn)
        })

        // Senses summary
        val senseStatus = ui.text("", 15f, palette.textMuted)
        lateinit var googleSettingsBtn: Button
        googleSettingsBtn = ui.pill(tr("PAILAs Google-Konto verbinden", "Connect PAILA's Google account"), PillStyle.SECONDARY) {
            launchGoogleAccountConnect(googleSettingsBtn)
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("PAILAs Zugänge", "PAILA's access")))
            addView(senseStatus, ui.blockParams(bottomMarginDp = 12))
            addView(googleSettingsBtn, ui.blockParams(bottomMarginDp = 8))
            addView(ui.pill(tr("Einrichtung erneut öffnen", "Reopen setup"), PillStyle.SECONDARY) {
                openWizard(fromSettings = true, step = 1)
            })
        })

        // Durable memory facts
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Erinnerungen", "Memory")))
            addView(ui.text(
                tr(
                    "Fakten ansehen, bestätigen oder löschen, die PAILA sich über dich gemerkt hat.",
                    "View, approve or delete facts PAILA remembers about you."
                ),
                14f,
                palette.textMuted
            ), ui.blockParams(bottomMarginDp = 10))
            addView(ui.pill(tr("Was PAILA sich merkt", "What PAILA remembers"), PillStyle.SECONDARY) {
                showScreen(Screen.MEMORY)
            })
        })

        // Get help (support tunnel)
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Hilfe holen", "Get help")))
            addView(ui.text(
                tr("Startet eine sichere Fernhilfe-Verbindung für Support.", "Starts a secure remote support connection."),
                14f,
                palette.textMuted
            ), ui.blockParams(bottomMarginDp = 10))
            addView(ui.pill(tr("Fernhilfe starten", "Start remote help"), PillStyle.SECONDARY) {
                if (!SetupCompanionHelper.startSupportTunnel(this@MainActivity)) {
                    toast(tr("Fernhilfe-App ist nicht installiert.", "Remote help app is not installed."))
                }
            })
        })

        // Optional Developer button when already unlocked + 7-tap version footer
        val devOpenBtn = ui.pill(tr("Entwickler-Bereich öffnen", "Open Developer drawer"), PillStyle.QUIET) {
            showScreen(Screen.DEVELOPER)
        }.apply {
            visibility = if (PailaTheme.isDeveloperUnlocked(this@MainActivity)) View.VISIBLE else View.GONE
        }
        column.addView(devOpenBtn, ui.blockParams(bottomMarginDp = 8))

        val versionLabel = ui.text(appVersionString(), 13f, palette.textMuted).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            setOnClickListener { handleVersionTap(devOpenBtn) }
        }
        column.addView(versionLabel)

        val brainCompatNotice = ui.text(
            tr("PAILAs Brain braucht ein Update", "PAILA's brain needs an update"),
            13f,
            palette.amber
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        column.addView(brainCompatNotice, ui.blockParams(bottomMarginDp = 6))

        return {
            val setup = cachedSetupStatus
            when {
                setup == null -> {
                    phonePairStatus.update(tr("⏳  Prüfe Verbindung…", "⏳  Checking…"))
                    phonePairStatus.setTextColor(palette.textMuted)
                }
                setup.telegramPaired -> {
                    phonePairStatus.update(tr("✓  Mit deinem Handy verbunden", "✓  Connected to your phone"))
                    phonePairStatus.setTextColor(palette.live)
                    phonePairBtn.update(tr("Neu verbinden", "Re-pair"))
                }
                else -> {
                    phonePairStatus.update(tr("•  Noch nicht verbunden", "•  Not connected yet"))
                    phonePairStatus.setTextColor(palette.amber)
                    phonePairBtn.update(tr("Jetzt verbinden", "Connect now"))
                }
            }

            val yes = "✓"
            val no = "•"
            val missingPerms = deviceOwnerController.missingRuntimePermissions().size
            val googleLine = if (setup?.googleConnected == true && setup.googleEmail.isNotBlank()) {
                "$yes  Google: ${setup.googleEmail}"
            } else {
                "$no  " + tr("PAILAs Google-Konto", "PAILA's Google account")
            }
            googleSettingsBtn.update(
                if (setup?.googleConnected == true) {
                    tr("Google-Konto wechseln", "Switch Google account")
                } else {
                    tr("PAILAs Google-Konto verbinden", "Connect PAILA's Google account")
                }
            )
            senseStatus.update(
                listOf(
                    googleLine,
                    (if (isNotificationAccessGranted()) yes else no) + "  " + tr("Benachrichtigungen", "Notifications"),
                    (if (isAccessibilityEnabled()) yes else no) + "  " + tr("Bedienhilfe", "Accessibility helper"),
                    (if (missingPerms == 0) yes else no) + "  " + tr("Telefon, Kamera & Mikrofon", "Phone, camera & mic"),
                    (if (SetupCompanionHelper.hasTtsEngine(this)) yes else no) + "  " + tr("Stimme", "Voice")
                ).joinToString("\n")
            )
            val activeVoiceId = SherpaVoiceManager.effectiveVoiceId(this)
            val savedLabel = PailaTheme.ttsVoiceLabel(this)
            val activeVoiceLabel = when (activeVoiceId) {
                PailaTheme.VOICE_DII -> "Dii"
                PailaTheme.VOICE_KERSTIN -> "Kerstin"
                PailaTheme.VOICE_THORSTEN -> "Thorsten"
                PailaTheme.VOICE_SYSTEM -> tr("System", "System")
                else -> savedLabel.ifBlank { activeVoiceId }
            }
            val rateLabel = String.format(Locale.US, "%.2f", PailaTheme.ttsRate(this))
                .trimEnd('0').trimEnd('.') + "×"
            val vs = voiceSuggestions
            val srcTag = if (vs != null && matchesVoiceLang(vs.lang, voiceProfile.lang)) {
                when (vs.source) {
                    "llm" -> " · " + tr("KI-Auswahl", "LLM pick")
                    "catalog" -> " · " + tr("Katalog", "Catalog")
                    else -> ""
                }
            } else ""
            voiceStatusView.update(
                when {
                    voiceSwitchStatus.isNotBlank() -> voiceSwitchStatus
                    voiceSuggestionsNote.isNotBlank() -> voiceSuggestionsNote
                    else -> tr("Aktiv: $activeVoiceLabel · Tempo $rateLabel$srcTag", "Active: $activeVoiceLabel · Speed $rateLabel$srcTag")
                }
            )
            val hasRecognizer = SherpaVoiceManager.hasAnySpeechRecognizer(this)
            val sttModeLabel = when (PailaTheme.sttMode(this)) {
                PailaTheme.STT_IN_APP -> tr("In-App Mikrofon → PAILA", "In-App mic → PAILA")
                else -> if (hasRecognizer) {
                    tr("System (Android-Spracherkennung)", "System (Android speech input)")
                } else {
                    tr("Keine System-Spracherkennung — Mikrofon ausgeblendet", "No system voice input — mic hidden")
                }
            }
            sttStatusView.update(sttModeLabel)
            devOpenBtn.visibility = if (PailaTheme.isDeveloperUnlocked(this)) View.VISIBLE else View.GONE
            brainCompatNotice.visibility = if (setup != null && setup.reachable && setup.brainApi < Compat.MIN_BRAIN_API) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
    }

    private fun isVoiceInputAvailable(): Boolean =
        SherpaVoiceManager.isVoiceInputAvailable(this)

    private fun launchInstallConfirmation(confirmIntent: Intent): Boolean {
        if (isFinishing || isDestroyed) return false
        return try {
            startActivity(confirmIntent)
            true
        } catch (_: Exception) {
            toast(tr("Installations-Dialog konnte nicht geöffnet werden.", "Couldn't open install confirmation."))
            false
        }
    }

    private data class DeviceVoiceProfile(
        val lang: String,
        val abi: String,
        val ramMb: Int,
        val cores: Int,
        val model: String
    )

    private fun currentDeviceVoiceProfile(): DeviceVoiceProfile {
        val langPref = PailaTheme.languagePreference(this)
        val lang = when (langPref) {
            PailaTheme.LANG_DE -> "de"
            PailaTheme.LANG_EN -> "en"
            else -> Locale.getDefault().language.ifBlank { "de" }
        }
        val abi = SherpaVoiceManager.selectAbi() ?: "arm64-v8a"
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        val ramMb = try {
            am?.getMemoryInfo(mi)
            (mi.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
        } catch (_: Exception) {
            0
        }
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        return DeviceVoiceProfile(lang = lang, abi = abi, ramMb = ramMb, cores = cores, model = Build.MODEL.orEmpty())
    }

    private fun matchesVoiceLang(remoteLang: String, uiLang: String): Boolean {
        val r = remoteLang.lowercase(Locale.ROOT)
        val u = uiLang.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        return r == u || (u == "de" && r == "deu") || (u == "en" && r == "eng") ||
            (u == "fr" && r == "fra") || (u == "it" && r == "ita")
    }

    private fun effectiveVoiceSlots(lang: String): Map<String, SherpaVoiceManager.VoiceCandidate> {
        val remote = voiceSuggestions
        if (remote != null && remote.ok && remote.slots.isNotEmpty() && matchesVoiceLang(remote.lang, lang)) {
            return remote.slots
        }
        return if (lang.startsWith("en", ignoreCase = true)) {
            linkedMapOf(
                "low_power" to SherpaVoiceManager.VoiceCandidate(
                    id = "vits-inflect-en-nano-v2",
                    displayName = "Inflect en nano v2",
                    lang3 = "eng",
                    modelDirPrefix = "vits-inflect-en-nano-v2",
                    apkArtifactSuffix = "vits-inflect-en-nano-v2",
                    sizeMb = 44.4,
                    gender = "male",
                    qualityTier = "x_low",
                    slot = "low_power",
                    reason = tr("Leichteste englische Stimme", "Lightest offline English voice")
                ),
                "female" to SherpaVoiceManager.VoiceCandidate(
                    id = "vits-piper-en_US-lessac-medium",
                    displayName = "Lessac (US) medium",
                    lang3 = "eng",
                    modelDirPrefix = "vits-piper-en_US-lessac-medium",
                    apkArtifactSuffix = "vits-piper-en_US-lessac-medium",
                    sizeMb = 86.0,
                    gender = "female",
                    qualityTier = "medium",
                    slot = "female"
                ),
                "male" to SherpaVoiceManager.VoiceCandidate(
                    id = "vits-piper-en_US-ryan-medium",
                    displayName = "Ryan (US) medium",
                    lang3 = "eng",
                    modelDirPrefix = "vits-piper-en_US-ryan-medium",
                    apkArtifactSuffix = "vits-piper-en_US-ryan-medium",
                    sizeMb = 86.0,
                    gender = "male",
                    qualityTier = "medium",
                    slot = "male"
                )
            )
        } else {
            linkedMapOf(
                "low_power" to SherpaVoiceManager.SherpaVoice.KERSTIN.toCandidate("low_power"),
                "female" to SherpaVoiceManager.SherpaVoice.DII.toCandidate("female"),
                "male" to SherpaVoiceManager.SherpaVoice.THORSTEN.toCandidate("male")
            )
        }
    }

    private fun requestVoiceSuggestions(forceLlm: Boolean) {
        val profile = currentDeviceVoiceProfile()
        voiceSuggestionsLang = profile.lang
        voiceSuggestionsLoading = true
        orderApiClient.fetchVoiceSuggestionsAsync(
            lang = profile.lang,
            abi = profile.abi,
            ramMb = profile.ramMb,
            cores = profile.cores,
            model = profile.model,
            useLlm = forceLlm
        ) { result ->
            voiceSuggestionsLoading = false
            if (isFinishing || isDestroyed) return@fetchVoiceSuggestionsAsync
            if (result.ok) {
                voiceSuggestions = result
                voiceSuggestionsNote = ""
            }
            if (screen == Screen.SETTINGS) render()
        }
    }

    private fun requestNextVoice(slot: String) {
        if (voiceSuggestionsLoading || SherpaVoiceManager.isBusy()) return
        val profile = currentDeviceVoiceProfile()
        val currentSlots = effectiveVoiceSlots(profile.lang)
        val currentIds = currentSlots.mapValues { it.value.id }
        val vs = voiceSuggestions
        val rejected = if (vs != null && matchesVoiceLang(vs.lang, profile.lang)) {
            vs.rejectedIds
        } else emptyList()
        voiceSuggestionsLoading = true
        voiceSuggestionsNote = tr("Suche nächste Stimme…", "Picking alternative voice…")
        if (screen == Screen.SETTINGS) render()
        orderApiClient.nextVoiceSuggestionAsync(
            lang = profile.lang,
            abi = profile.abi,
            ramMb = profile.ramMb,
            cores = profile.cores,
            model = profile.model,
            slot = slot,
            currentIds = currentIds,
            rejectedIds = rejected,
            useLlm = true
        ) { result ->
            voiceSuggestionsLoading = false
            if (isFinishing || isDestroyed) return@nextVoiceSuggestionAsync
            if (result.ok) {
                voiceSuggestions = result
                voiceSuggestionsNote = if (result.wrapped) {
                    tr("Liste neu gestartet — wieder von vorne.", "Wrapped around to the start of the list.")
                } else ""
            } else {
                voiceSuggestionsNote = ""
                toast(tr("Keine Alternative gefunden (${result.error}).", "Couldn't load alternative (${result.error})."))
            }
            if (screen == Screen.SETTINGS) render()
        }
    }

    private fun handleVoiceCandidateSelection(candidate: SherpaVoiceManager.VoiceCandidate) {
        if (SherpaVoiceManager.isBusy()) {
            toast(tr("Ein Stimmwechsel läuft bereits…", "A voice switch is already in progress…"))
            return
        }
        voiceSwitchStatus = tr("Wechsle zu ${candidate.displayName}…", "Switching to ${candidate.displayName}…")
        if (screen == Screen.SETTINGS) refreshCurrentScreen()
        SherpaVoiceManager.switchVoiceCandidateAsync(
            context = this,
            candidate = candidate,
            onStatus = { msg ->
                if (!isFinishing && !isDestroyed) {
                    voiceSwitchStatus = msg
                    if (screen == Screen.SETTINGS) refreshCurrentScreen()
                }
            },
            onUserConfirmation = { confirmIntent -> launchInstallConfirmation(confirmIntent) },
            onDone = { ok, msg ->
                if (!isFinishing && !isDestroyed) {
                    voiceSwitchStatus = if (ok) "" else msg
                    toast(msg)
                    if (screen == Screen.SETTINGS) render()
                }
            }
        )
    }

    private fun handleVoiceSelection(chosen: String) {
        if (SherpaVoiceManager.isBusy()) {
            toast(tr("Ein Stimmwechsel läuft bereits…", "A voice switch is already in progress…"))
            return
        }
        if (chosen == PailaTheme.VOICE_SYSTEM) {
            SherpaVoiceManager.switchToSystemVoice(this)
            voiceSwitchStatus = ""
            render()
            return
        }
        val voice = SherpaVoiceManager.SherpaVoice.fromId(chosen) ?: return
        handleVoiceCandidateSelection(voice.toCandidate())
    }

    private fun launchGoogleAccountConnect(button: Button? = null) {
        if (googleAuthInFlight) return
        googleAuthInFlight = true
        button?.let { ui.setPillEnabled(it, false) }
        orderApiClient.startGoogleAuthAsync { authUrl ->
            googleAuthInFlight = false
            button?.let { ui.setPillEnabled(it, true) }
            if (isFinishing || isDestroyed) return@startGoogleAuthAsync
            val opened = if (!authUrl.isNullOrBlank()) {
                SetupCompanionHelper.openUrl(this, authUrl)
            } else {
                SetupCompanionHelper.openAddGoogleAccount(this)
            }
            if (!opened) {
                toast(tr("Google-Kontoeinrichtung konnte nicht geöffnet werden.", "Couldn't open Google account setup."))
            }
        }
    }

    private fun handleVersionTap(devOpenBtn: Button) {
        if (PailaTheme.isDeveloperUnlocked(this)) {
            showScreen(Screen.DEVELOPER)
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastVersionTapMs > 2_500L) versionTapCount = 0
        lastVersionTapMs = now
        versionTapCount += 1
        if (versionTapCount >= DEV_UNLOCK_TAPS) {
            versionTapCount = 0
            PailaTheme.setDeveloperUnlocked(this, true)
            devOpenBtn.visibility = View.VISIBLE
            toast(tr("Entwickler-Bereich freigeschaltet.", "Developer drawer unlocked."))
            showScreen(Screen.DEVELOPER)
        } else if (versionTapCount >= 4) {
            val left = DEV_UNLOCK_TAPS - versionTapCount
            toast(tr("Noch ${left}x tippen für Entwickler-Bereich.", "$left more taps for Developer drawer."))
        }
    }

    // ---------------------------------------------------------------------------------------
    // Zone 3b — Hidden Developer Drawer (concierge / power user)
    // ---------------------------------------------------------------------------------------

    private fun buildDeveloper(column: LinearLayout, stickyHeader: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Einstellungen", "← Settings"), PillStyle.SECONDARY) { showScreen(Screen.SETTINGS) }
        stickyHeader.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(ui.text(tr("Entwickler-Bereich", "Developer drawer"), 24f, bold = true), ui.blockParams(bottomMarginDp = 14))

        val endpoint = ui.text("", 14f, palette.textPrimary).apply { setTextIsSelectable(true) }
        val assistantStatusView = ui.text("", 14f, palette.textMuted)
        column.addView(ui.card().apply {
            addView(ui.sectionLabel("Bridge & Brain"))
            addView(endpoint, ui.blockParams(bottomMarginDp = 8))
            addView(assistantStatusView, ui.blockParams(bottomMarginDp = 12))
            addView(ui.pill(tr("Bootstrap-Befehl kopieren", "Copy bootstrap command"), PillStyle.SECONDARY) {
                copyBootstrapCommand()
            }, ui.blockParams(bottomMarginDp = 8))
            addView(ui.pill(tr("Termux / agy öffnen", "Open Termux / agy"), PillStyle.SECONDARY) {
                if (!SetupCompanionHelper.launchPackage(this@MainActivity, SetupCompanionHelper.PKG_TERMUX)) {
                    toast(tr("Termux ist noch nicht installiert.", "Termux is not installed yet."))
                }
            }, ui.blockParams(bottomMarginDp = 8))
            addView(ui.pill(tr("Bridge-Token kopieren", "Copy Bridge Token"), PillStyle.SECONDARY) {
                copyPrefToken(PailaBridgeService.KEY_BRIDGE_TOKEN, "Bridge token")
            }, ui.blockParams(bottomMarginDp = 8))
            addView(ui.pill(tr("Owner-Token kopieren", "Copy Owner Token"), PillStyle.SECONDARY) {
                copyPrefToken(PailaBridgeService.KEY_OWNER_TOKEN, "Owner token")
            })
        })

        // Gemini API Key + Telegram raw token
        val geminiKeyInput = styledInput(tr("Gemini API-Key…", "Gemini API key…"), singleLine = true)
        lateinit var geminiSaveButton: Button
        geminiSaveButton = ui.pill(tr("API-Key speichern", "Save API Key"), PillStyle.SECONDARY) {
            saveGeminiApiKey(geminiKeyInput, geminiSaveButton)
        }
        val telegramStatusView = ui.text("", 14f, palette.textPrimary)
        val telegramTokenInput = styledInput(tr("@BotFather Token…", "@BotFather token…"), singleLine = true)
        lateinit var telegramSaveButton: Button
        telegramSaveButton = ui.pill(tr("Telegram speichern", "Save Telegram"), PillStyle.PRIMARY) {
            saveTelegramToken(telegramTokenInput, telegramSaveButton)
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel("Gemini API & Telegram"))
            addView(geminiKeyInput, ui.blockParams(bottomMarginDp = 8))
            addView(geminiSaveButton, ui.blockParams(bottomMarginDp = 14))
            addView(telegramStatusView, ui.blockParams(bottomMarginDp = 8))
            addView(telegramTokenInput, ui.blockParams(bottomMarginDp = 8))
            addView(telegramSaveButton)
        })

        // Support Hub config (URL + token)
        val hubUrlInput = styledInput(tr("Support-Hub URL…", "Support Hub URL…"), singleLine = true).apply {
            setText(PailaTheme.supportHubUrl(this@MainActivity))
        }
        val hubTokenInput = styledInput(tr("Support-Token…", "Support token…"), singleLine = true)
        val hubSaveButton = ui.pill(tr("Support-Hub speichern", "Save Support Hub"), PillStyle.SECONDARY) {
            val u = hubUrlInput.text.toString().trim()
            val t = hubTokenInput.text.toString().trim()
            if (u.isNotBlank()) PailaTheme.setSupportHubUrl(this@MainActivity, u)
            if (t.isNotBlank()) {
                PailaTheme.setSupportToken(this@MainActivity, t)
                hubTokenInput.setText("")
            }
            toast(tr("Support-Hub gespeichert.", "Support Hub saved."))
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel("Support Hub"))
            addView(hubUrlInput, ui.blockParams(bottomMarginDp = 8))
            addView(hubTokenInput, ui.blockParams(bottomMarginDp = 8))
            addView(hubSaveButton)
        })

        // Device Owner & Kiosk controls
        val ownerStatus = ui.text("", 14f, palette.textMuted)
        val kioskButton = ui.pill("", PillStyle.SECONDARY) { toggleKioskLockTask() }
        val policyButton = ui.pill(tr("Device-Owner-Richtlinien anwenden", "Apply Device-Owner policies"), PillStyle.SECONDARY) {
            applyDeviceOwnerPolicies()
        }
        lateinit var releaseButton: Button
        releaseButton = ui.pill(tr("Device Owner freigeben", "Release Device Owner"), PillStyle.SECONDARY) {
            handleReleaseDeviceOwner(releaseButton)
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel("Device Owner"))
            addView(ownerStatus, ui.blockParams(bottomMarginDp = 10))
            addView(kioskButton, ui.blockParams(bottomMarginDp = 8))
            addView(policyButton, ui.blockParams(bottomMarginDp = 8))
            addView(releaseButton, ui.blockParams(bottomMarginDp = 12))
            addView(ui.pill(tr("Entwickler-Bereich wieder ausblenden", "Hide Developer drawer"), PillStyle.QUIET) {
                PailaTheme.setDeveloperUnlocked(this@MainActivity, false)
                showScreen(Screen.SETTINGS)
            })
        })

        return {
            val snap = readSnapshot()
            val setup = cachedSetupStatus
            endpoint.update("MCP: " + if (snap.port > 0) "http://127.0.0.1:${snap.port}/mcp" else "starting…")
            val yes = "✓"
            val no = "✗"
            assistantStatusView.update(
                listOf(
                    "Termux: " + (if (SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_TERMUX)) yes else no) +
                        "  ·  Boot: " + (if (SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_TERMUX_BOOT)) yes else no),
                    "Brain (127.0.0.1:8780): " + (if (setup?.reachable == true) yes else no),
                    "agy CLI: " + (if (setup?.agyInstalled == true) yes else no) +
                        "  ·  Login: " + (if (setup?.agyLoggedIn == true) yes else no),
                    "Gemini API: " + (if (setup?.llmConfigured == true) yes else no) +
                        if (!setup?.runnerActive.isNullOrBlank()) "  ·  Active: ${setup?.runnerActive}" else ""
                ).joinToString("\n")
            )
            telegramStatusView.update(
                when {
                    setup == null -> "Telegram: checking…"
                    !setup.reachable -> "Telegram: brain unreachable"
                    setup.telegramPaired -> "Telegram: paired ✓"
                    setup.telegramConfigured -> "Telegram: configured (code ${setup.telegramPairingCode})"
                    else -> "Telegram: not configured"
                }
            )
            ownerStatus.update(if (snap.isDeviceOwner) "Device Owner: active ✓" else "Device Owner: not provisioned")
            kioskButton.update(if (snap.kioskRequested) tr("Lock-Task beenden", "Exit Lock-Task") else tr("Lock-Task starten", "Enter Lock-Task"))
            ui.setPillEnabled(kioskButton, snap.isDeviceOwner)
            ui.setPillEnabled(policyButton, snap.isDeviceOwner)
            ui.setPillEnabled(releaseButton, snap.isDeviceOwner)
            if (!snap.isDeviceOwner) {
                releaseArmed = false
                releaseButton.update(tr("Device Owner freigeben", "Release Device Owner"))
            }
        }
    }

    private fun themeChoiceRow(longLabels: Boolean): LinearLayout {
        val selected = PailaTheme.themePreference(this)
        val onSelect: (String) -> Unit = { chosen ->
            PailaTheme.setThemePreference(this, chosen)
            syncLocalUiProfileToBrain(theme = chosen)
            render()
        }
        val row1 = listOf(
            PailaTheme.THEME_AUTO to "Auto",
            PailaTheme.THEME_PAPER to tr("Papier", "Paper"),
            PailaTheme.THEME_WARM_DAY to tr("Warm-Tag", "Warm Day")
        )
        val row2 = listOf(
            PailaTheme.THEME_NIGHT to if (longLabels) tr("Nacht-Modus", "Night mode") else tr("Nacht", "Night"),
            PailaTheme.THEME_AMBER_NIGHT to if (longLabels) tr("Bernstein-Nacht", "Amber Night") else tr("Bernstein", "Amber")
        )
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 4)
            addView(ui.choiceRow(row1, selected, onSelect).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = ui.dp(8)
            })
            addView(ui.choiceRow(row2, selected, onSelect).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = ui.dp(8)
            })
        }
    }

    // ---------------------------------------------------------------------------------------
    // State & System Actions
    // ---------------------------------------------------------------------------------------

    private fun appVersionString(): String = try {
        val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }
        "PAILA ${pi.versionName ?: "0.1"}"
    } catch (_: Exception) {
        "PAILA"
    }

    private fun checkClipboardForBotToken() {
        if (screen != Screen.WIZARD || wizardStep != 4) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val raw = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            val token = PailaHumanFormatter.extractBotFatherToken(raw)
            if (token != null && token != dismissedClipboardBotToken) {
                detectedClipboardBotToken = token
            }
        } catch (_: Exception) {
        }
    }

    private fun isPaused(): Boolean =
        PailaBridgeService.activePolicyGate?.paused ?: prefs.getBoolean(PailaBridgeService.KEY_PAUSED, false)

    private fun isRunningOrderStatus(status: String): Boolean =
        status.trim().lowercase() in setOf("running", "in_progress", "processing", "pending", "queued")

    private fun readSnapshot(): LiveSnapshot {
        val kioskRequested = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, PailaBridgeService.kioskModeRequested)
        PailaBridgeService.kioskModeRequested = kioskRequested
        val sensors = PailaBridgeService.activeSensorRadioProvider
        val telemetry = (PailaBridgeService.activeDeviceStatusProvider ?: localDeviceStatusProvider).getStatus(
            ambientLux = sensors?.ambientLux,
            isNearProximity = sensors?.nearProximity
        )
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return LiveSnapshot(
            paused = isPaused(),
            pending = PailaBridgeService.activePolicyGate?.listApprovals(onlyPending = true).orEmpty(),
            batteryPct = telemetry.optInt("batteryPct", -1),
            charging = telemetry.optBoolean("charging", false),
            modeHint = telemetry.optString("modeHint", "pocket"),
            powerSave = power?.isPowerSaveMode == true,
            port = PailaBridgeService.runningPort,
            isDeviceOwner = deviceOwnerController.isDeviceOwner(),
            kioskRequested = kioskRequested
        )
    }

    private fun isNotificationAccessGranted(): Boolean = try {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val component = ComponentName(this, NotificationBridge::class.java)
        NotificationBridge.connected || nm?.isNotificationListenerAccessGranted(component) == true
    } catch (_: Exception) {
        NotificationBridge.connected
    }

    private fun isAccessibilityEnabled(): Boolean = try {
        if (UiAutomationBridge.isConnected) true
        else {
            val component = ComponentName(this, UiAutomationBridge::class.java)
            val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            enabled.split(':').any { ComponentName.unflattenFromString(it) == component }
        }
    } catch (_: Exception) {
        UiAutomationBridge.isConnected
    }

    private fun openSystemSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                toast(tr("Systemeinstellungen konnten nicht geöffnet werden.", "Couldn't open system settings."))
            }
        }
    }

    private fun togglePauseSwitch() {
        val gate = PailaBridgeService.activePolicyGate
        val nextPaused = !isPaused()
        if (nextPaused) PailaBridgeService.activeMediaProvider?.stopSpeaking()
        gate?.paused = nextPaused
        prefs.edit().putBoolean(PailaBridgeService.KEY_PAUSED, nextPaused).apply()
        showWhisper(
            if (nextPaused) tr("Pausiert — ich führe nichts aus.", "Paused — I won't act on anything.")
            else tr("Ich bin wieder für dich da.", "I'm back for you.")
        )
    }

    private fun applyDeviceOwnerPolicies() {
        val res = deviceOwnerController.applyManagedPolicies()
        toast(
            if (res.optBoolean("ok")) {
                tr("Richtlinien angewendet (${res.optInt("grantedPermissionsCount")}).", "Policies applied (${res.optInt("grantedPermissionsCount")}).")
            } else {
                res.optString("error", "Not a Device Owner")
            }
        )
        refreshCurrentScreen()
    }

    private fun handleReleaseDeviceOwner(button: Button) {
        if (!deviceOwnerController.isDeviceOwner()) {
            releaseArmed = false
            refreshCurrentScreen()
            return
        }
        if (!releaseArmed) {
            releaseArmed = true
            button.update(tr("Nochmal tippen zum Freigeben", "Tap again to release"))
            toast(tr("Nochmal tippen, um Device Owner zu entfernen.", "Tap again to remove Device Owner."))
            return
        }
        releaseArmed = false
        val res = deviceOwnerController.clearDeviceOwner()
        if (res.optBoolean("ok")) {
            PailaBridgeService.kioskModeRequested = false
            syncLockTaskIfRequested()
            toast(tr("Device Owner freigegeben.", "Device Owner released."))
        } else {
            toast(res.optString("error", tr("Freigabe fehlgeschlagen.", "Release failed.")))
        }
        refreshCurrentScreen()
    }

    private fun toggleKioskLockTask() {
        if (deviceOwnerController.isDeviceOwner() && !deviceOwnerController.isLockTaskPermitted()) {
            deviceOwnerController.applyManagedPolicies()
        }
        if (!deviceOwnerController.isDeviceOwner() || !deviceOwnerController.isLockTaskPermitted()) {
            toast(tr("Lock-Task braucht die QR-Einrichtung.", "Lock-Task requires QR setup."))
            return
        }
        val current = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, PailaBridgeService.kioskModeRequested)
        val next = !current
        if (next) deviceOwnerController.applyManagedPolicies()
        PailaBridgeService.kioskModeRequested = next
        prefs.edit().putBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, next).apply()
        syncLockTaskIfRequested()
        refreshCurrentScreen()
    }

    private fun syncLockTaskIfRequested() {
        if (!deviceOwnerController.isDeviceOwner() || !deviceOwnerController.isLockTaskPermitted()) return
        val requested = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, PailaBridgeService.kioskModeRequested)
        PailaBridgeService.kioskModeRequested = requested
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val inLockTask = am != null && am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        try {
            if (requested && !inLockTask) startLockTask()
            else if (!requested && inLockTask) stopLockTask()
        } catch (_: Exception) {
        }
    }

    private fun copyPrefToken(key: String, label: String) {
        val token = PailaBridgeService.getOrCreateToken(prefs, key)
        copySensitiveClip(label, token)
        toast(tr("$label kopiert.", "$label copied."))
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

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------------------------------
    // Order Detail & Companion API Helpers
    // ---------------------------------------------------------------------------------------

    private fun appendLiveTranscript(role: String, delta: String) {
        if (delta.isEmpty()) return
        val target = when {
            role == "assistant" && liveAssistantTurnOpen ->
                liveChatEntries.lastOrNull { it.role == "assistant" }
            role != "system" ->
                liveChatEntries.lastOrNull()?.takeIf { it.role == role }
            else -> null
        }
        if (target != null) {
            val sep = if (target.text.isNotEmpty() && !target.text.last().isWhitespace() && !delta.first().isWhitespace() &&
                delta.first() !in ".,!?;:'\")"
            ) " " else ""
            target.text = target.text + sep + delta
        } else {
            liveChatEntries.add(LiveChatEntry(role, delta.trimStart()))
            if (liveChatEntries.size > 60) liveChatEntries.removeAt(0)
        }
        if (role == "assistant") liveAssistantTurnOpen = true
        if (screen == Screen.LIVE_CHAT) {
            refreshCurrentScreen()
            val sv = activeScrollView
            sv?.postDelayed({
                if (!isFinishing && !isDestroyed && screen == Screen.LIVE_CHAT && activeScrollView === sv) {
                    sv.fullScroll(View.FOCUS_DOWN)
                }
            }, 60)
        }
    }

    private fun buildLiveChat(column: LinearLayout, stickyHeader: LinearLayout, stickyFooter: LinearLayout): () -> Unit {
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val backBtn = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { navigateBack() }
        val titleView = ui.text(tr("🟢 Live-Gespräch", "🟢 Live Chat"), 18f, palette.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = ui.dp(12)
            }
        }
        headerRow.addView(backBtn)
        headerRow.addView(titleView)
        stickyHeader.addView(headerRow)
        stickyHeader.visibility = View.VISIBLE

        val statusView = ui.text("", 14f, palette.textMuted).apply {
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }
        column.addView(statusView)

        val transcriptBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 16)
        }
        column.addView(transcriptBox)

        val footerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val stopOrTalkBtn = ui.pill(tr("⏹  Gespräch beenden", "⏹  End voice session"), PillStyle.PRIMARY) {
            toggleInAppVoiceRecording(forReply = false, topic = liveTopic)
        }
        footerBox.addView(stopOrTalkBtn, ui.blockParams(bottomMarginDp = 0))
        stickyFooter.addView(footerBox)
        stickyFooter.visibility = View.VISIBLE

        val refresh = {
            val isLive = liveVoiceClient != null || liveVoiceConnecting
            val isFallbackRec = PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true
            titleView.update(
                when {
                    isLive -> tr("🟢 Live-Gespräch", "🟢 Live Chat")
                    isFallbackRec -> tr("🔴 Sprachaufnahme", "🔴 Voice recording")
                    else -> tr("Live-Gespräch", "Live Chat")
                }
            )
            statusView.update(
                when {
                    isLive -> tr("Ich höre zu — sprich einfach los.", "I'm listening — just start speaking.")
                    isFallbackRec -> tr("Aufnahme läuft — tippe unten zum Senden.", "Recording — tap below to send.")
                    else -> tr("Gespräch beendet.", "Voice session ended.")
                }
            )
            stopOrTalkBtn.update(
                when {
                    isLive -> tr("⏹  Gespräch beenden", "⏹  End voice session")
                    isFallbackRec -> tr("⏹  Aufnahme senden", "⏹  Stop & send recording")
                    else -> tr("🎤  Sprich mit mir", "🎤  Talk to me")
                }
            )

            val signature = buildString {
                append(locale.name).append('|')
                for (entry in liveChatEntries) {
                    append(entry.role).append(':').append(entry.text.length).append(':').append(entry.text).append('\u0000')
                }
            }
            renderIfChanged("live_chat_transcript", signature) {
                transcriptBox.removeAllViews()
                if (liveChatEntries.isEmpty()) {
                    val emptyCard = ui.card().apply {
                        addView(ui.text(
                            tr("Sobald du sprichst, erscheinen deine Worte und meine Antworten live hier.", "As you speak, your words and my replies appear live here."),
                            15f,
                            palette.textMuted
                        ))
                    }
                    transcriptBox.addView(emptyCard, ui.blockParams(bottomMarginDp = 10))
                } else {
                    for (entry in liveChatEntries) {
                        val label = when (entry.role) {
                            "user" -> tr("Du", "You")
                            "system" -> tr("Hintergrund", "Background")
                            "topic" -> tr("Darüber sprechen wir", "We are talking about")
                            else -> "PAILA"
                        }
                        val accentColor = when (entry.role) {
                            "user" -> palette.accent
                            "system", "topic" -> palette.textMuted
                            else -> palette.textPrimary
                        }
                        val card = ui.card().apply {
                            addView(ui.text(label, 12f, accentColor, bold = true))
                            addView(ui.text(entry.text, 16f, palette.textPrimary).apply {
                                setPadding(0, ui.dp(4), 0, 0)
                            })
                        }
                        transcriptBox.addView(card, ui.blockParams(bottomMarginDp = 10))
                    }
                }
            }
        }
        refresh()
        return refresh
    }

    private fun buildOrderDetail(column: LinearLayout, stickyHeader: LinearLayout, stickyFooter: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { navigateBack() }
        val headerChip = ui.chip("")
        val pinNoteBtn = ui.pill(tr("📌 Merken", "📌 Pin"), PillStyle.QUIET) {
            val order = selectedOrderDetail?.takeIf { it.id == selectedOrderId }
                ?: cachedOrders.firstOrNull { it.id == selectedOrderId }
            val text = order?.messages
                ?.lastOrNull { it.role.equals("assistant", ignoreCase = true) && it.text.isNotBlank() }
                ?.text?.trim()
                ?.ifBlank { order.summary.trim() }
                ?: order?.summary?.trim().orEmpty()
            if (text.isNotBlank()) {
                val current = PailaTheme.pinnedNote(this@MainActivity)
                val currentOrderId = PailaTheme.pinnedNoteOrderId(this@MainActivity)
                if (current == text.take(500).trim() && (currentOrderId.isEmpty() || currentOrderId == order?.id)) {
                    PailaTheme.setPinnedNote(this@MainActivity, "")
                    showWhisper(tr("Notiz entfernt.", "Note unpinned."))
                } else {
                    PailaTheme.setPinnedNote(this@MainActivity, text, order?.id)
                    showWhisper(tr("Als Wichtig auf der Startseite gemerkt.", "Pinned to the home screen."))
                }
            }
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(back)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(pinNoteBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = ui.dp(6)
            })
            addView(headerChip)
        }
        stickyHeader.addView(topBar)

        val titleView = ui.text("", 20f, bold = true)
        val stepsToggle = ui.text("", 13f, palette.textMuted, bold = true).apply {
            setPadding(0, ui.dp(4), 0, ui.dp(4))
            isClickable = true
            setOnClickListener {
                orderStepsExpanded = !orderStepsExpanded
                refreshCurrentScreen()
            }
        }
        val stepsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (orderStepsExpanded) View.VISIBLE else View.GONE
            setPadding(0, ui.dp(8), 0, 0)
        }
        column.addView(ui.card().apply {
            addView(titleView, ui.blockParams(bottomMarginDp = 4))
            addView(stepsToggle)
            addView(stepsContainer)
        })

        // Modern AI Chat Thread + Pinned Live Activity & Single-Line Composer ([+] [Input] [🎤] [↑])
        val messagesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val liveStepsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(ui.dp(4), ui.dp(2), ui.dp(4), ui.dp(4))
        }

        val activityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val strokePx = ui.dp(palette.borderWidthDp)
            background = PailaTheme.roundedBox(palette.bg, palette.accent, strokePx, ui.dp(12).toFloat())
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            layoutParams = ui.blockParams(topMarginDp = 8, bottomMarginDp = 8)
        }
        val activitySpinner: View = if (palette.animate) {
            ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
                isIndeterminate = true
            }
        } else {
            ui.text("⏳", 16f, palette.accent, bold = true)
        }
        val onStopOrder: () -> Unit = {
            val runningId = cachedOrders.firstOrNull { isRunningOrderStatus(it.status) }?.id
                ?: selectedOrderDetail?.takeIf { isRunningOrderStatus(it.status) }?.id
                ?: selectedOrderId
            if (!runningId.isNullOrBlank()) {
                orderApiClient.cancelOrderAsync(runningId) { updated ->
                    if (isFinishing || isDestroyed) return@cancelOrderAsync
                    if (updated != null) {
                        upsertCachedOrder(updated)
                        if (selectedOrderDetail?.id == updated.id) selectedOrderDetail = updated
                        if (pendingSubmittedOrderId == updated.id) pendingSubmittedOrderId = null
                        showWhisper(tr("Abgebrochen.", "Stopped."))
                        refreshCurrentScreen()
                    }
                }
            }
        }
        val activityStopBtn = ui.pill(tr("■ Stopp", "■ Stop"), PillStyle.SECONDARY) {
            onStopOrder()
        }.apply {
            minHeight = ui.dp(40)
            minimumHeight = ui.dp(40)
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
        }
        val activityText = ui.text("", 14f, palette.accent, bold = true)
        activityRow.addView(activitySpinner, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply { rightMargin = ui.dp(10) })
        activityRow.addView(activityText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        activityRow.addView(activityStopBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = ui.dp(8)
        })

        val detailAttachmentsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val detailAttachmentsScroll = horizontalChipStrip(detailAttachmentsRow, topMarginDp = 6, bottomMarginDp = 6).apply {
            visibility = View.GONE
        }

        val replyInput = styledChatInput(tr("Nachricht an PAILA…", "Message PAILA…"))
        activeReplyInputRef = replyInput
        lateinit var replyButton: Button
        val triggerReplySend = {
            hideKeyboard(replyInput)
            submitOrderReply(replyInput, replyButton)
        }
        bindEnterToSend(replyInput) { triggerReplySend() }

        val plusBtn = compactComposerIconButton("+", tr("Datei / Foto anhängen", "Attach file / photo")) {
            launchAttachmentPicker()
        }
        val micBtn = compactComposerIconButton("🎤", tr("Spracheingabe", "Voice input")) {
            launchVoiceReply()
        }
        replyButton = compactComposerIconButton("↑", tr("Senden", "Send"), primary = true) {
            triggerReplySend()
        }
        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = ui.blockParams(topMarginDp = 10, bottomMarginDp = 0)
            addView(plusBtn, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { rightMargin = ui.dp(6) })
            addView(replyInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = ui.dp(6) })
            addView(micBtn, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { rightMargin = ui.dp(6) })
            addView(replyButton, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        }

        val editBanner = ui.chip(tr("✎ Letzte Nachricht bearbeiten  ×", "✎ Editing last prompt  ×"), palette.accent).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            visibility = View.GONE
            isClickable = true
            layoutParams = ui.blockParams(topMarginDp = 4, bottomMarginDp = 4)
            setOnClickListener {
                editingLastPrompt = false
                replyInput.setText("")
                refreshCurrentScreen()
            }
        }

        column.addView(ui.card().apply {
            addView(messagesContainer, ui.blockParams(bottomMarginDp = 4))
        })
        val talkAboutBtn = ui.pill(tr("🎤  Darüber sprechen", "🎤  Talk about this"), PillStyle.PRIMARY) {
            val order = selectedOrderDetail?.takeIf { it.id == selectedOrderId }
                ?: cachedOrders.firstOrNull { it.id == selectedOrderId }
            if (order != null) startTalkAbout(order)
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(topMarginDp = 12, bottomMarginDp = 8)
        }
        column.addView(talkAboutBtn)
        val detailStopSpeakingBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val strokePx = ui.dp(palette.borderWidthDp)
            background = PailaTheme.roundedBox(palette.bg, palette.accent, strokePx, ui.dp(12).toFloat())
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            layoutParams = ui.blockParams(bottomMarginDp = 6)
            addView(
                ui.text(tr("🔊 PAILA liest vor…", "🔊 PAILA is speaking…"), 13f, palette.accent, bold = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(
                ui.chip(tr("⏹ Stoppen", "⏹ Stop"), palette.accent).apply {
                    isClickable = true
                    setOnClickListener { PailaBridgeService.activeMediaProvider?.stopSpeaking() }
                }
            )
        }
        stickyFooter.addView(detailStopSpeakingBar)
        stickyFooter.addView(liveStepsContainer)
        stickyFooter.addView(activityRow)
        stickyFooter.addView(editBanner)
        stickyFooter.addView(detailAttachmentsScroll)
        stickyFooter.addView(composerRow)

        return {
            val order = selectedOrderDetail?.takeIf { it.id == selectedOrderId }
                ?: cachedOrders.firstOrNull { it.id == selectedOrderId }
            renderAttachmentChips(detailAttachmentsRow, detailAttachmentsScroll)
            editBanner.visibility = if (editingLastPrompt) View.VISIBLE else View.GONE
            val anyRunning = isAnyOrderRunning() || voiceUploadInFlight || (order != null && isRunningOrderStatus(order.status))
            replyButton.isEnabled = !anyRunning
            replyButton.alpha = if (anyRunning) 0.4f else 1f
            val replyRecActive = PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true && inAppRecordingForReply
            val voiceAvailable = isVoiceInputAvailable()
            micBtn.visibility = if (voiceAvailable || replyRecActive) View.VISIBLE else View.GONE
            micBtn.isEnabled = !anyRunning || replyRecActive
            micBtn.alpha = if (anyRunning && !replyRecActive) 0.4f else 1f
            micBtn.text = if (replyRecActive) "⏹" else "🎤"
            val speakingNow = isSpeakingTts || PailaBridgeService.activeMediaProvider?.isSpeaking() == true
            detailStopSpeakingBar.visibility = if (speakingNow) View.VISIBLE else View.GONE
            val canTalkAbout = order != null && !anyRunning && !replyRecActive && voiceAvailable &&
                PailaTheme.sttMode(this) == PailaTheme.STT_IN_APP &&
                order.messages.lastOrNull()?.let { it.role.equals("assistant", ignoreCase = true) && it.text.isNotBlank() } == true
            talkAboutBtn.visibility = if (canTalkAbout) View.VISIBLE else View.GONE
            if (order == null) {
                headerChip.update(tr("Lädt…", "Loading…"))
                titleView.update(tr("Auftrag wird geladen…", "Loading order…"))
                stepsToggle.visibility = View.GONE
                liveStepsContainer.visibility = View.GONE
                activityRow.visibility = View.GONE
            } else {
                val (statusLabel, statusColor) = formatOrderStatus(order.status)
                val sourceLabel = formatOrderSource(order.source)
                headerChip.update("$sourceLabel · $statusLabel")
                headerChip.setTextColor(statusColor)
                titleView.update(
                    PailaHumanFormatter.formatOrderTitle(order.title, order.source, locale)
                        .ifBlank { tr("Chat", "Chat") }
                )

                val running = isRunningOrderStatus(order.status)
                val arrow = if (orderStepsExpanded) "▴" else "▾"
                stepsToggle.visibility = View.VISIBLE
                stepsToggle.update("${tr("Aktivität & Schritte", "Activity & steps")} (${order.steps.size}) $arrow")
                stepsContainer.visibility = if (orderStepsExpanded) View.VISIBLE else View.GONE
                if (orderStepsExpanded) {
                    renderOrderSteps(stepsContainer, order.steps, "detail_steps")
                }

                renderOrderMessages(messagesContainer, order)

                if (running) {
                    val lastSentIdx = order.steps.indexOfLast {
                        it.label.trim().equals("Sent to PAILA", ignoreCase = true)
                    }
                    val turnSteps = if (lastSentIdx >= 0) order.steps.subList(lastSentIdx + 1, order.steps.size) else order.steps
                    if (turnSteps.size > 1) {
                        liveStepsContainer.visibility = View.VISIBLE
                        renderOrderSteps(liveStepsContainer, turnSteps.dropLast(1).takeLast(MAX_LIVE_FOOTER_STEPS), "live_steps")
                    } else {
                        liveStepsContainer.visibility = View.GONE
                    }
                    // Streamed steps/drafts keep bumping updatedAt, so count from the start of this turn.
                    val turnStartedAt = order.steps.getOrNull(lastSentIdx)?.ts?.takeIf { it > 0L } ?: order.updatedAt
                    val elapsedSec = ((System.currentTimeMillis() - turnStartedAt).coerceAtLeast(0L) / 1000L)
                    val lastStep = order.steps.lastOrNull()?.label?.let { localizeStepLabel(it) }.orEmpty()
                    val stepSuffix = if (lastStep.isNotEmpty()) " · $lastStep" else ""
                    activityText.update("${tr("PAILA denkt nach…", "PAILA is thinking…")} (${elapsedSec}s)$stepSuffix")
                    activityRow.visibility = View.VISIBLE
                } else {
                    liveStepsContainer.visibility = View.GONE
                    activityRow.visibility = View.GONE
                }

                val lastMsg = order.messages.lastOrNull()
                val scrollSig = "${order.id}|${order.messages.size}|${lastMsg?.ts}|${lastMsg?.text?.length}|${lastMsg?.draft}|$running|${order.steps.size}"
                if (scrollSig != lastAutoScrolledSignature) {
                    val firstLoad = !lastAutoScrolledSignature.startsWith("${order.id}|")
                    lastAutoScrolledSignature = scrollSig
                    val sv = activeScrollView
                    if (sv != null) {
                        val content = sv.getChildAt(0)
                        val distFromBottom = if (content != null) content.bottom - (sv.height + sv.scrollY) else 0
                        if (firstLoad || distFromBottom <= ui.dp(180)) {
                            sv.post {
                                if (!isFinishing && !isDestroyed) {
                                    val child = sv.getChildAt(0)
                                    if (child != null) {
                                        sv.scrollTo(0, maxOf(0, child.height - sv.height))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun buildOrderSummaryRow(order: PailaOrder, bottomMarginDp: Int): LinearLayout {
        val strokePx = ui.dp(palette.borderWidthDp)
        val rowCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PailaTheme.roundedBox(palette.bg, palette.cardBorder, strokePx, ui.dp(14).toFloat())
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
            layoutParams = ui.blockParams(bottomMarginDp = bottomMarginDp)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (selectedOrderId != order.id) {
                    editingLastPrompt = false
                    orderStepsExpanded = false
                }
                selectedOrderId = order.id
                selectedOrderDetail = order
                showScreen(Screen.ORDER_DETAIL)
            }
        }

        val (statusLabel, statusColor) = formatOrderStatus(order.status)
        val badge = ui.chip(statusLabel, statusColor).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
        }
        val displayTitle = PailaHumanFormatter.formatOrderTitle(order.title, order.source, locale)
            .ifBlank { tr("Auftrag", "Order") }
        val titleView = ui.text(displayTitle, 15f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, ui.dp(8), 0)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 4)
            addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(badge)
        }
        rowCard.addView(header)

        val fallbackPrompt = if (order.summary.isBlank()) {
            val formatted = PailaHumanFormatter.formatUserMessageForDisplay(order.prompt, locale)
            listOfNotNull(
                formatted.text.takeIf { it.isNotBlank() },
                formatted.attachments.joinToString(" · ").takeIf { it.isNotBlank() }
            ).joinToString(" ")
        } else {
            order.summary
        }
        val preview = PailaHumanFormatter.stripMarkdownForPreview(fallbackPrompt)
        if (preview.isNotBlank() && !preview.equals(displayTitle, ignoreCase = true)) {
            rowCard.addView(ui.text(preview, 13f, palette.textMuted).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        return rowCard
    }

    private fun renderOrderSteps(container: LinearLayout, steps: List<OrderStep>, signatureKey: String = "detail_steps") {
        val signature = buildString {
            append(locale.name).append('|')
            steps.forEach { append(it.ts).append(':').append(it.ok).append(':').append(it.label).append('|') }
        }
        renderIfChanged(signatureKey, signature) {
            container.removeAllViews()
            if (steps.isEmpty()) {
                container.addView(ui.text(tr("Noch keine Schritte protokolliert.", "No steps recorded yet."), 14f, palette.textMuted))
                return@renderIfChanged
            }
            steps.forEachIndexed { index, step ->
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = ui.blockParams(bottomMarginDp = if (index == steps.lastIndex) 0 else 8)
                }
                val icon = if (step.ok) "✓" else "!"
                val iconColor = if (step.ok) palette.live else coralColor()
                val timeStr = if (step.ts > 0L) formatShortTime(step.ts) else "—"
                line.addView(ui.text(icon, 15f, iconColor, bold = true).apply { minWidth = ui.dp(24) })
                line.addView(ui.text(timeStr, 13f, palette.textMuted).apply {
                    minWidth = ui.dp(54)
                    setPadding(0, 0, ui.dp(8), 0)
                })
                line.addView(ui.text(localizeStepLabel(step.label), 14f, palette.textPrimary), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                container.addView(line)
            }
        }
    }

    private fun localizeStepLabel(raw: String): String = when (raw.trim()) {
        "Sent to PAILA", "Anfrage an PAILA gesendet" -> tr("An PAILA gesendet", "Sent to PAILA")
        "Reply received", "Antwort erhalten" -> tr("Antwort erhalten", "Reply received")
        "Execution failed", "Ausführung fehlgeschlagen" -> tr("Ausführung fehlgeschlagen", "Execution failed")
        "Listening to voice message…" -> tr("Höre Sprachnachricht an…", "Listening to voice message…")
        "Searching the web…" -> tr("Suche im Web…", "Searching the web…")
        "Running a command…" -> tr("Führe einen Befehl aus…", "Running a command…")
        "Reading a file…" -> tr("Lese eine Datei…", "Reading a file…")
        "Updating a file…" -> tr("Aktualisiere eine Datei…", "Updating a file…")
        "Browsing files…" -> tr("Durchsuche Dateien…", "Browsing files…")
        "Searching files…" -> tr("Durchsuche Dateien…", "Searching files…")
        "Opening a web page…" -> tr("Öffne eine Webseite…", "Opening a web page…")
        "Creating an image…" -> tr("Erstelle ein Bild…", "Creating an image…")
        "Delegating a task…" -> tr("Delegiere eine Aufgabe…", "Delegating a task…")
        "Using a tool…" -> tr("Nutze ein Werkzeug…", "Using a tool…")
        "Looked up the calendar" -> tr("Im Kalender nachgeschaut", "Looked up the calendar")
        "Looked up the mails" -> tr("In den E-Mails nachgeschaut", "Looked up the mails")
        "Reading paper (isolated)" -> tr("Lese die Zeitung…", "Reading the paper…")
        "Interrupted by restart" -> tr("Durch Neustart unterbrochen", "Interrupted by restart")
        else -> raw
    }

    private fun renderOrderMessages(container: LinearLayout, order: PailaOrder) {
        val messages = order.messages
        val anyRunning = isAnyOrderRunning()
        val speakingNow = isSpeakingTts || PailaBridgeService.activeMediaProvider?.isSpeaking() == true
        val speakingTag = if (speakingNow) (speakingMessageTag ?: PailaBridgeService.activeMediaProvider?.activeSpeechTag()) else null
        val signature = buildString {
            append(locale.name).append('|').append(order.status).append('|').append(anyRunning)
                .append('|').append(speakingNow).append('|').append(speakingTag.orEmpty()).append('|')
            messages.forEach { append(it.ts).append(':').append(it.role).append(':').append(it.draft).append(':').append(it.text).append('|') }
        }
        renderIfChanged("detail_messages", signature) {
            container.removeAllViews()
            if (messages.isEmpty()) {
                container.addView(ui.text(tr("Schreib eine Nachricht an PAILA.", "Send a message to PAILA."), 14f, palette.textMuted))
                return@renderIfChanged
            }
            val strokePx = ui.dp(palette.borderWidthDp)
            val lastUserMsg = messages.lastOrNull { it.role.equals("user", ignoreCase = true) }?.text.orEmpty()
            messages.forEachIndexed { index, msg ->
                val isUser = msg.role.equals("user", ignoreCase = true)
                val border = if (isUser || msg.draft) palette.accent else palette.cardBorder
                val bubble = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = PailaTheme.roundedBox(palette.bg, border, strokePx, ui.dp(14).toFloat())
                    setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        if (isUser) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (isUser) gravity = Gravity.END
                        leftMargin = ui.dp(if (isUser) 48 else 0)
                        rightMargin = ui.dp(if (isUser) 0 else 20)
                        bottomMargin = ui.dp(if (index == messages.lastIndex) 0 else 10)
                    }
                }
                val who = if (isUser) tr("Du", "You") else "PAILA"
                val timeStr = when {
                    msg.draft -> " · ${tr("schreibt…", "writing…")}"
                    msg.ts > 0L -> " · ${formatShortTime(msg.ts)}"
                    else -> ""
                }
                bubble.addView(
                    ui.text("$who$timeStr", 12f, if (isUser || msg.draft) palette.accent else palette.textMuted, bold = true),
                    LinearLayout.LayoutParams(
                        if (isUser) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = ui.dp(4) }
                )
                val formattedUser = if (isUser) {
                    PailaHumanFormatter.formatUserMessageForDisplay(msg.text, locale)
                } else {
                    null
                }
                if (formattedUser != null) {
                    if (formattedUser.text.isNotBlank()) {
                        bubble.addView(
                            ui.text(renderSimpleMarkdown(formattedUser.text), 14f, palette.textPrimary),
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                        )
                    }
                    if (formattedUser.attachments.isNotEmpty()) {
                        val attachRow = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                topMargin = ui.dp(if (formattedUser.text.isNotBlank()) 6 else 0)
                            }
                        }
                        formattedUser.attachments.forEachIndexed { attachIdx, label ->
                            val chip = ui.chip(label, palette.textPrimary).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
                            }
                            attachRow.addView(chip, LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                if (attachIdx > 0) leftMargin = ui.dp(6)
                            })
                        }
                        bubble.addView(attachRow)
                    }
                } else {
                    bubble.addView(ui.text(renderSimpleMarkdown(msg.text), 14f, palette.textPrimary).apply {
                        movementMethod = android.text.method.LinkMovementMethod.getInstance()
                    })
                }

                val lastUserIdx = messages.indexOfLast { it.role.equals("user", ignoreCase = true) }
                val editableText = formattedUser?.text?.takeIf { it.isNotBlank() }
                if (isUser && index == lastUserIdx && editableText != null && !isRunningOrderStatus(order.status) && !anyRunning) {
                    val editRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            gravity = Gravity.END
                            topMargin = ui.dp(6)
                        }
                    }
                    val editBtn = ui.chip(tr("✎ Bearbeiten", "✎ Edit")).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
                        isClickable = true
                        setOnClickListener {
                            editingLastPrompt = true
                            activeReplyInputRef?.let { inp ->
                                inp.setText(editableText)
                                focusInputWithKeyboard(inp)
                            }
                            refreshCurrentScreen()
                        }
                    }
                    editRow.addView(editBtn)
                    bubble.addView(editRow)
                }

                if (!isUser && !msg.draft && msg.text.isNotBlank()) {
                    val actionsRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = ui.blockParams(topMarginDp = 8, bottomMarginDp = 0)
                    }
                    val copyBtn = ui.chip(tr("📋 Kopieren", "📋 Copy")).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
                        isClickable = true
                        setOnClickListener {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("PAILA", msg.text))
                            toast(tr("Kopiert.", "Copied."))
                        }
                    }
                    val msgSpeakTag = "${order.id}:$index:${msg.ts}"
                    val isSpeakingThis = speakingNow && speakingTag == msgSpeakTag
                    val speakBtn = ui.chip(
                        if (isSpeakingThis) tr("⏹ Stoppen", "⏹ Stop") else tr("🔊 Vorlesen", "🔊 Speak"),
                        if (isSpeakingThis) palette.accent else palette.textPrimary
                    ).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
                        isClickable = true
                        setOnClickListener {
                            val media = PailaBridgeService.activeMediaProvider ?: return@setOnClickListener
                            if (media.isSpeaking() && media.activeSpeechTag() == msgSpeakTag) {
                                media.stopSpeaking()
                            } else {
                                media.speak(msg.text, speechLocale(msg.text), flush = true, tag = msgSpeakTag)
                            }
                        }
                    }
                    actionsRow.addView(copyBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(6) })
                    actionsRow.addView(speakBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(6) })

                    if (index == messages.lastIndex && lastUserMsg.isNotBlank() && !isRunningOrderStatus(order.status) && !anyRunning) {
                        val retryBtn = ui.chip(tr("↻ Erneut", "↻ Retry")).apply {
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
                            isClickable = true
                            setOnClickListener {
                                if (isAnyOrderRunning()) {
                                    toast(tr("PAILA arbeitet noch…", "PAILA is still working…"))
                                    return@setOnClickListener
                                }
                                isEnabled = false
                                alpha = 0.4f
                                val onRetryDone: (PailaOrder?) -> Unit = { updated ->
                                    if (!isFinishing && !isDestroyed) {
                                        isEnabled = true
                                        alpha = 1f
                                        if (updated != null) {
                                            upsertCachedOrder(updated)
                                            if (updated.id == selectedOrderId) selectedOrderDetail = updated
                                            startPolling()
                                        } else {
                                            toast(tr("Anfrage läuft noch oder Gehirn nicht erreichbar.", "Request still running or brain unreachable."))
                                        }
                                        refreshCurrentScreen()
                                    }
                                }
                                if (order.status.trim().lowercase() == "interrupted") {
                                    orderApiClient.retryOrderAsync(order.id, onRetryDone)
                                } else {
                                    orderApiClient.replyOrderAsync(order.id, lastUserMsg, callback = onRetryDone)
                                }
                            }
                        }
                        actionsRow.addView(retryBtn)
                    }
                    bubble.addView(actionsRow)
                }
                container.addView(bubble)
            }
        }
    }

    private fun styledChatInput(hintText: String): EditText = EditText(this).apply {
        val strokePx = ui.dp(palette.borderWidthDp)
        background = PailaTheme.roundedBox(palette.bg, palette.cardBorder, strokePx, ui.dp(18).toFloat())
        hint = hintText
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
        minLines = 1
        maxLines = 4
        isSingleLine = false
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }

    private fun compactComposerIconButton(label: String, desc: String, primary: Boolean = false, onClick: () -> Unit): Button {
        val strokePx = ui.dp(palette.borderWidthDp)
        val fill = if (primary) palette.accent else palette.bg
        val border = if (primary) palette.accent else palette.cardBorder
        val textCol = if (primary) palette.btnPrimaryText else palette.textPrimary
        return Button(this).apply {
            text = label
            contentDescription = desc
            isAllCaps = false
            setTextColor(textCol)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            background = PailaTheme.roundedBox(fill, border, strokePx, ui.dp(22).toFloat())
            setOnClickListener { onClick() }
        }
    }

    private fun bindEnterToSend(input: EditText, onSend: () -> Unit) {
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                onSend()
                true
            } else {
                false
            }
        }
        input.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN && !event.isShiftPressed) {
                onSend()
                true
            } else {
                false
            }
        }
    }

    private fun horizontalChipStrip(row: LinearLayout, topMarginDp: Int = 0, bottomMarginDp: Int = 0): HorizontalScrollView =
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            layoutParams = ui.blockParams(topMarginDp = topMarginDp, bottomMarginDp = bottomMarginDp)
            addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }

    private fun renderAttachmentChips(container: LinearLayout, scrollHost: HorizontalScrollView? = null) {
        container.removeAllViews()
        if (pendingAttachments.isEmpty() && !attachmentUploadBusy) {
            container.visibility = View.GONE
            scrollHost?.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        scrollHost?.visibility = View.VISIBLE
        if (attachmentUploadBusy) {
            container.addView(ui.chip(tr("⏳ Lädt hoch…", "⏳ Uploading…"), palette.accent).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = ui.dp(6)
            })
        }
        pendingAttachments.toList().forEach { att ->
            val chip = ui.chip("📎 ${att.filename}  ×", palette.accent).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
                isClickable = true
                setOnClickListener {
                    pendingAttachments.remove(att)
                    refreshCurrentScreen()
                }
            }
            container.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = ui.dp(6)
            })
        }
    }

    @Suppress("DEPRECATION")
    private fun launchAttachmentPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQUEST_PICK_ATTACHMENT)
        } catch (_: Exception) {
            toast(tr("Keine Dateiauswahl verfügbar.", "No file picker available."))
        }
    }

    private fun handlePickedAttachment(uri: Uri) {
        if (attachmentUploadBusy) {
            toast(tr("Es läuft bereits ein Upload.", "An upload is already in progress."))
            return
        }
        val maxBytes = 10 * 1024 * 1024
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        var filename = "attachment"
        var reportedSize = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { filename = it }
                    }
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                        reportedSize = c.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (reportedSize > maxBytes) {
            toast(tr("Datei ist größer als 10 MB.", "File exceeds 10 MB limit."))
            return
        }
        attachmentUploadBusy = true
        refreshCurrentScreen()
        Thread({
            var tooLarge = false
            val bytes = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    var total = 0
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            tooLarge = true
                            break
                        }
                        out.write(buf, 0, n)
                    }
                    if (tooLarge) null else out.toByteArray()
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (tooLarge) {
                    attachmentUploadBusy = false
                    toast(tr("Datei ist größer als 10 MB.", "File exceeds 10 MB limit."))
                    refreshCurrentScreen()
                    return@runOnUiThread
                }
                if (bytes == null || bytes.isEmpty()) {
                    attachmentUploadBusy = false
                    toast(tr("Datei konnte nicht gelesen werden.", "Could not read file."))
                    refreshCurrentScreen()
                    return@runOnUiThread
                }
                orderApiClient.uploadFileAsync(filename, mime, bytes) { uploaded ->
                    attachmentUploadBusy = false
                    if (isFinishing || isDestroyed) return@uploadFileAsync
                    if (uploaded != null) {
                        pendingAttachments.add(uploaded)
                        toast(tr("Angehängt: ${uploaded.filename}", "Attached: ${uploaded.filename}"))
                    } else {
                        toast(tr("Upload fehlgeschlagen.", "Upload failed."))
                    }
                    refreshCurrentScreen()
                }
            }
        }, "paila-read-attachment").apply {
            isDaemon = true
            start()
        }
    }

    @Suppress("DEPRECATION")
    private fun launchVoiceReply() {
        if (PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true) {
            toggleInAppVoiceRecording(forReply = true)
            return
        }
        if (PailaTheme.sttMode(this) == PailaTheme.STT_IN_APP) {
            toggleInAppVoiceRecording(forReply = true)
            return
        }
        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (locale == UiLocale.DE) "de-DE" else "en-US")
            putExtra(RecognizerIntent.EXTRA_PROMPT, tr("Antwort sprechen…", "Speak your reply…"))
        }
        try {
            startActivityForResult(speechIntent, REQUEST_SPEECH_REPLY)
        } catch (_: Exception) {
            toast(tr("Spracherkennung nicht verfügbar.", "Voice input unavailable."))
        }
    }

    private fun focusInputWithKeyboard(input: EditText) {
        input.post {
            if (isFinishing || isDestroyed || !input.isShown) return@post
            input.requestFocus()
            input.setSelection(input.text?.length ?: 0)
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard(view: View) {
        view.clearFocus()
        val token = view.windowToken ?: currentFocus?.windowToken ?: window?.decorView?.windowToken
        if (token != null) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun styledInput(
        hintText: String,
        minLinesCount: Int = 1,
        maxLinesCount: Int = 4,
        singleLine: Boolean = false
    ): EditText = EditText(this).apply {
        val strokePx = ui.dp(palette.borderWidthDp)
        background = PailaTheme.roundedBox(palette.bg, palette.cardBorder, strokePx, ui.dp(14).toFloat())
        hint = hintText
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        minLines = minLinesCount
        maxLines = maxLinesCount
        isSingleLine = singleLine
        gravity = if (singleLine) Gravity.CENTER_VERTICAL else (Gravity.TOP or Gravity.START)
        inputType = if (singleLine) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
    }

    private fun openPinnedNoteChat() {
        val note = PailaTheme.pinnedNote(this)
        if (note.isBlank()) return
        val savedId = PailaTheme.pinnedNoteOrderId(this)
        val matchedOrder = if (savedId.isNotBlank()) {
            cachedOrders.firstOrNull { it.id == savedId }
                ?: selectedOrderDetail?.takeIf { it.id == savedId }
        } else {
            cachedOrders.firstOrNull { o ->
                val assistantText = o.messages
                    .lastOrNull { it.role.equals("assistant", ignoreCase = true) && it.text.isNotBlank() }
                    ?.text?.trim()?.take(500)?.trim()
                assistantText == note || o.summary.trim().take(500).trim() == note
            }
        }
        val targetId = matchedOrder?.id ?: savedId.takeIf { it.isNotBlank() }
        if (targetId.isNullOrBlank()) {
            showWhisper(tr("Zugehöriger Chat nicht gefunden.", "Linked chat not found."))
            return
        }
        if (savedId.isBlank() && matchedOrder != null) {
            PailaTheme.setPinnedNote(this, note, targetId)
        }
        if (selectedOrderId != targetId) {
            editingLastPrompt = false
            orderStepsExpanded = false
        }
        selectedOrderId = targetId
        selectedOrderDetail = matchedOrder
        showScreen(Screen.ORDER_DETAIL)
    }

    private fun isAnyOrderRunning(): Boolean =
        cachedOrders.any { isRunningOrderStatus(it.status) } ||
            (selectedOrderDetail?.let { isRunningOrderStatus(it.status) } == true)

    private fun submitOrder(rawText: String, source: String, inputToClear: EditText?, sendButton: Button?) {
        if (attachmentUploadBusy) {
            showWhisper(tr("Anhang wird noch hochgeladen…", "Attachment is still uploading…"))
            return
        }
        if (isAnyOrderRunning()) {
            usage.count("blocked.busy")
            showWhisper(tr("PAILA arbeitet noch an der laufenden Anfrage…", "PAILA is still processing the current request…"))
            return
        }
        val text = rawText.trim()
        val attachments = pendingAttachments.toList()
        if (text.isEmpty() && attachments.isEmpty()) {
            showWhisper(tr("Bitte zuerst etwas eingeben.", "Please enter a request first."))
            return
        }
        sendButton?.let { ui.setPillEnabled(it, false) }
        orderApiClient.createOrderAsync(text, source, attachments) { created ->
            sendButton?.let { ui.setPillEnabled(it, true) }
            if (isFinishing || isDestroyed) return@createOrderAsync
            if (created != null) {
                brainReachable = true
                inputToClear?.setText("")
                pendingAttachments.clear()
                editingLastPrompt = false
                typeBoxExpanded = false
                pendingSubmittedOrderId = created.id
                upsertCachedOrder(created)
                selectedOrderId = created.id
                selectedOrderDetail = created
                showScreen(Screen.ORDER_DETAIL)
                fetchOrders(force = true)
            } else {
                brainReachable = false
                usage.count("blocked.brain")
                showWhisper(tr("Mein Gehirn ist gerade nicht erreichbar.", "My brain isn't reachable right now."))
            }
        }
    }

    private fun submitOrderReply(input: EditText, replyButton: Button) {
        val id = selectedOrderId ?: return
        if (attachmentUploadBusy) {
            toast(tr("Anhang wird noch hochgeladen…", "Attachment is still uploading…"))
            return
        }
        if (isAnyOrderRunning()) {
            usage.count("blocked.busy")
            toast(tr("PAILA arbeitet noch — Text bleibt erhalten.", "PAILA is still working — your draft is kept."))
            return
        }
        val text = input.text.toString().trim()
        val attachments = pendingAttachments.toList()
        if (text.isEmpty() && attachments.isEmpty()) {
            toast(tr("Bitte zuerst eine Nachricht eingeben.", "Please enter a message first."))
            return
        }
        val isEdit = editingLastPrompt
        ui.setPillEnabled(replyButton, false)
        val onDone: (PailaOrder?) -> Unit = { updated ->
            ui.setPillEnabled(replyButton, true)
            if (!isFinishing && !isDestroyed) {
                if (updated != null) {
                    input.setText("")
                    pendingAttachments.clear()
                    editingLastPrompt = false
                    upsertCachedOrder(updated)
                    if (updated.id == selectedOrderId) selectedOrderDetail = updated
                    startPolling()
                    refreshCurrentScreen()
                } else {
                    toast(tr("Anfrage läuft noch oder Gehirn nicht erreichbar.", "Request still running or brain unreachable."))
                }
            }
        }
        if (isEdit) {
            orderApiClient.editLastOrderAsync(id, text, attachments, onDone)
        } else {
            orderApiClient.replyOrderAsync(id, text, attachments, onDone)
        }
    }

    @Suppress("DEPRECATION")
    private fun launchVoiceOrder() {
        if (liveVoiceClient != null || liveVoiceConnecting) {
            if (screen != Screen.LIVE_CHAT) {
                showScreen(Screen.LIVE_CHAT)
            } else {
                toggleInAppVoiceRecording(forReply = false)
            }
            return
        }
        if (PailaBridgeService.activeMediaProvider?.isInteractiveRecording() == true) {
            toggleInAppVoiceRecording(forReply = false)
            return
        }
        if (!isInternetReachable()) {
            val offlineMsg = PailaHumanFormatter.offlineSpeechPrompt(locale)
            usage.count("blocked.offline")
            showWhisper(offlineMsg)
            PailaBridgeService.activeMediaProvider?.speak(offlineMsg, javaLocale())
            return
        }
        if (PailaTheme.sttMode(this) == PailaTheme.STT_IN_APP) {
            toggleInAppVoiceRecording(forReply = false)
            return
        }
        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (locale == UiLocale.DE) "de-DE" else "en-US")
            putExtra(RecognizerIntent.EXTRA_PROMPT, tr("Sprich mit PAILA…", "Speak to PAILA…"))
        }
        try {
            startActivityForResult(speechIntent, REQUEST_SPEECH_RECOGNITION)
            usage.count("talk.start")
        } catch (_: ActivityNotFoundException) {
            showWhisper(tr("Spracherkennung ist auf diesem Gerät nicht verfügbar.", "Voice recognition isn't available on this device."))
        } catch (_: Exception) {
            showWhisper(tr("Spracherkennung konnte nicht gestartet werden.", "Couldn't start voice recognition."))
        }
    }

    /** Opens a Live conversation that already knows [order], so nobody has to repeat what the answer was about. */
    private fun startTalkAbout(order: PailaOrder) {
        if (!isInternetReachable()) {
            usage.count("blocked.offline")
            toast(PailaHumanFormatter.offlineSpeechPrompt(locale))
            return
        }
        // Reading aloud would go into the open microphone; a running conversation has another topic.
        PailaBridgeService.activeMediaProvider?.stopSpeaking()
        if (liveVoiceClient != null || liveVoiceConnecting) stopDirectLiveSession()
        usage.count("talk.about")
        toggleInAppVoiceRecording(forReply = false, topic = order)
    }

    private fun topicPreview(order: PailaOrder): String {
        val answer = order.messages.lastOrNull { it.role.equals("assistant", ignoreCase = true) }?.text.orEmpty()
        val text = PailaHumanFormatter.stripMarkdownForPreview(answer)
        return if (text.length > 220) text.take(220).trimEnd() + "…" else text
    }

    private fun toggleInAppVoiceRecording(forReply: Boolean, topic: PailaOrder? = null) {
        if (voiceUploadInFlight) {
            showWhisper(tr("Sprachnachricht wird noch gesendet…", "Voice message is still sending…"))
            return
        }
        if (liveVoiceClient != null || liveVoiceConnecting) {
            stopDirectLiveSession()
            showWhisper(tr("Gespräch beendet.", "Voice session ended."))
            refreshCurrentScreen()
            return
        }
        val media = PailaBridgeService.activeMediaProvider
        if (media == null) {
            showWhisper(tr("Mikrofon startet noch…", "Microphone is still starting…"))
            return
        }
        if (media.isInteractiveRecording()) {
            val wasReply = inAppRecordingForReply
            val targetOrderId = selectedOrderId
            inAppRecordingForReply = false
            val wavBytes = media.stopInteractiveRecording()
            refreshCurrentScreen()
            if (wavBytes == null || wavBytes.isEmpty()) {
                showWhisper(PailaHumanFormatter.silentRecordingWhisper(locale))
                return
            }
            if (isAnyOrderRunning()) {
                toast(tr("PAILA arbeitet noch…", "PAILA is still working…"))
                return
            }
            voiceUploadInFlight = true
            if (!wasReply) usage.reached("talk.heard")
            refreshCurrentScreen()
            showWhisper(tr("Sende Sprachnachricht an PAILA…", "Sending voice message to PAILA…"))
            orderApiClient.uploadFileAsync("voice-input.wav", "audio/wav", wavBytes) { uploaded ->
                if (isFinishing || isDestroyed) {
                    voiceUploadInFlight = false
                    return@uploadFileAsync
                }
                if (uploaded == null) {
                    voiceUploadInFlight = false
                    toast(tr("Sprachnachricht konnte nicht hochgeladen werden.", "Couldn't upload voice message."))
                    refreshCurrentScreen()
                    return@uploadFileAsync
                }
                val voicePrompt = tr(
                    "Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.",
                    "Please listen to this voice message and handle my request directly."
                )
                if (wasReply && targetOrderId != null) {
                    orderApiClient.replyOrderAsync(targetOrderId, voicePrompt, listOf(uploaded)) { updated ->
                        voiceUploadInFlight = false
                        if (!isFinishing && !isDestroyed) {
                            if (updated != null) {
                                editingLastPrompt = false
                                upsertCachedOrder(updated)
                                if (updated.id == selectedOrderId) selectedOrderDetail = updated
                                startPolling()
                            } else {
                                toast(tr("Antwort konnte nicht gesendet werden.", "Couldn't send voice reply."))
                            }
                            refreshCurrentScreen()
                        }
                    }
                } else {
                    orderApiClient.createOrderAsync(voicePrompt, "voice", listOf(uploaded)) { created ->
                        voiceUploadInFlight = false
                        if (!isFinishing && !isDestroyed) {
                            if (created != null) {
                                brainReachable = true
                                typeBoxExpanded = false
                                editingLastPrompt = false
                                pendingSubmittedOrderId = created.id
                                upsertCachedOrder(created)
                                selectedOrderId = created.id
                                selectedOrderDetail = created
                                showWhisper(tr("Sprachnachricht gesendet ✓", "Voice message sent ✓"))
                                showScreen(Screen.ORDER_DETAIL)
                                fetchOrders(force = true)
                            } else {
                                brainReachable = false
                                toast(tr("Gehirn nicht erreichbar.", "Brain unreachable."))
                            }
                            refreshCurrentScreen()
                        }
                    }
                }
            }
            return
        }
        if (isAnyOrderRunning()) {
            usage.count("blocked.busy")
            showWhisper(tr("PAILA arbeitet noch an der laufenden Anfrage…", "PAILA is still processing the current request…"))
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_RUNTIME_PERMISSIONS)
            showWhisper(tr("Bitte Mikrofon-Berechtigung erlauben und nochmal tippen.", "Please allow microphone permission and tap again."))
            return
        }
        inAppRecordingForReply = forReply
        if (forReply) {
            if (!media.startInteractiveRecording()) {
                inAppRecordingForReply = false
                showWhisper(tr("Mikrofon-Aufnahme konnte nicht gestartet werden.", "Couldn't start microphone recording."))
                return
            }
            showWhisper(tr("🔴 Aufnahme läuft — nochmal tippen zum Senden.", "🔴 Recording — tap again to send."))
            refreshCurrentScreen()
            return
        }
        liveChatEntries.clear()
        liveHandoffEntries.clear()
        liveChatArchived = false
        liveChatSessionSeq++
        liveAssistantTurnOpen = false
        liveUserHeard = false
        liveTopic = topic
        topic?.let { liveChatEntries.add(LiveChatEntry("topic", topicPreview(it))) }
        usage.count("talk.start")
        // No whisper here: LIVE_CHAT shows its own status, and an E-Ink Face whisper never fades.
        showScreen(Screen.LIVE_CHAT)
        startDirectLiveSession(
            topicOrderId = topic?.id,
            listener = object : GeminiLiveClient.Listener {
                override fun onReady() {
                    android.util.Log.i("GeminiLive", "onReady")
                    resetLiveIdleTimer()
                    if (!liveAudioActive && !startDirectLiveAudio()) {
                        android.util.Log.w("GeminiLive", "startDirectLiveAudio failed")
                        stopDirectLiveSession()
                        showWhisper(tr("Mikrofon-Aufnahme konnte nicht gestartet werden.", "Couldn't start microphone recording."))
                        refreshCurrentScreen()
                        return
                    }
                    if (screen != Screen.LIVE_CHAT) {
                        showWhisper(tr("🟢 Ich höre zu — tippen zum Zurückkehren.", "🟢 Listening — tap to return."))
                    }
                    refreshCurrentScreen()
                }
                override fun onInputTranscript(delta: String) {
                    if (delta.isNotBlank()) {
                        android.util.Log.i("GeminiLive", "inputTranscript len=${delta.length}")
                        if (!liveUserHeard) {
                            liveUserHeard = true
                            usage.reached("talk.heard")
                        }
                        liveAssistantTurnOpen = false
                        resetLiveIdleTimer()
                        appendLiveTranscript("user", delta)
                    }
                }
                override fun onOutputTranscript(delta: String) {
                    if (delta.isNotBlank()) {
                        android.util.Log.i("GeminiLive", "outputTranscript len=${delta.length}")
                        resetLiveIdleTimer()
                        appendLiveTranscript("assistant", delta)
                        if (screen != Screen.LIVE_CHAT) {
                            showWhisper(delta.take(140))
                        }
                    }
                }
                override fun onAudioChunk(pcmBytes: ByteArray, sampleRateHz: Int) {
                    playDirectLiveAudioChunk(pcmBytes, sampleRateHz)
                }
                override fun onHandOffToBrain(request: HandOffRequest) {
                    resetLiveIdleTimer()
                    appendLiveTranscript(
                        "system",
                        tr("Ich kümmere mich im Hintergrund darum: ", "Handling in background: ") + request.request
                    )
                    if (screen != Screen.LIVE_CHAT) {
                        showWhisper(tr("Ich kümmere mich im Hintergrund darum…", "Handling that in the background…"))
                    }
                }
                override fun onToolCallCancellation(ids: List<String>) {
                    android.util.Log.i("GeminiLive", "toolCallCancellation ids=$ids")
                    liveCancelledCallIds.addAll(ids)
                }
                override fun onInterrupted() {
                    android.util.Log.d("GeminiLive", "onInterrupted")
                    liveAssistantTurnOpen = false
                    stopDirectLivePlayback()
                }
                override fun onTurnComplete() {
                    android.util.Log.d("GeminiLive", "onTurnComplete")
                    liveAssistantTurnOpen = false
                    flushDirectLivePlaybackStart()
                }
                override fun onClosed(fallbackNeeded: Boolean, reason: String) {
                    android.util.Log.i("GeminiLive", "onClosed fallback=$fallbackNeeded reason=$reason")
                    cancelLiveIdleTimer()
                    liveAssistantTurnOpen = false
                    archiveLiveChatToHistory()
                    stopDirectLiveAudio()
                    refreshCurrentScreen()
                }
            },
            onFallbackNeeded = {
                usage.count("talk.fallback")
                stopDirectLiveAudio()
                if (topic != null) {
                    // Without Live, the recording becomes a reply in the same chat, which knows the topic too.
                    selectedOrderId = topic.id
                    selectedOrderDetail = topic
                    showScreen(Screen.ORDER_DETAIL) // the only screen with a stop button for replies
                }
                inAppRecordingForReply = topic != null
                if (!media.startInteractiveRecording()) {
                    inAppRecordingForReply = false
                    showWhisper(tr("Mikrofon-Aufnahme konnte nicht gestartet werden.", "Couldn't start microphone recording."))
                    refreshCurrentScreen()
                    return@startDirectLiveSession
                }
                showWhisper(tr("🔴 Aufnahme läuft — nochmal tippen zum Senden.", "🔴 Recording — tap again to send."))
                refreshCurrentScreen()
            }
        )
        // Start recording immediately (0 ms pre-roll) while Live 4 connects in parallel.
        if (!startDirectLiveAudio()) {
            android.util.Log.w("GeminiLive", "immediate startDirectLiveAudio failed")
            stopDirectLiveSession()
            showWhisper(tr("Mikrofon-Aufnahme konnte nicht gestartet werden.", "Couldn't start microphone recording."))
            refreshCurrentScreen()
        }
    }

    /**
     * Connects a direct Gemini Live 4 session using an ephemeral token minted by the Brain
     * (`POST /voice/live/token`). Calls [onFallbackNeeded] cleanly when the token endpoint or
     * direct WebSocket is unavailable so callers can fall back to the Brain proxy or REST flow.
     */
    internal fun startDirectLiveSession(
        listener: GeminiLiveClient.Listener,
        topicOrderId: String? = null,
        onFallbackNeeded: (String) -> Unit = {}
    ) {
        stopDirectLiveSession()
        val generation = liveVoiceGeneration
        liveVoiceConnecting = true
        refreshCurrentScreen()
        val profileName = if (PailaTheme.uiProfile(this) == UiProfile.SIMPLE) "simple" else "standard"
        val lang = if (locale == UiLocale.DE) "de" else "en"
        val voice = SherpaVoiceManager.effectiveVoiceId(this)
        orderApiClient.requestLiveTokenAsync(
            profile = profileName,
            language = lang,
            sherpaVoice = voice,
            orderId = topicOrderId
        ) { token ->
            if (isFinishing || isDestroyed || generation != liveVoiceGeneration) return@requestLiveTokenAsync
            liveVoiceConnecting = false
            if (token == null) {
                onFallbackNeeded("token_unavailable")
                return@requestLiveTokenAsync
            }
            var clientRef: GeminiLiveClient? = null
            val client = GeminiLiveClient(object : GeminiLiveClient.Listener {
                override fun onReady() {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == liveVoiceGeneration && liveVoiceClient === clientRef) {
                            listener.onReady()
                        }
                    }
                }
                override fun onInputTranscript(delta: String) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == liveVoiceGeneration && liveVoiceClient === clientRef) {
                            listener.onInputTranscript(delta)
                        }
                    }
                }
                override fun onOutputTranscript(delta: String) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == liveVoiceGeneration && liveVoiceClient === clientRef) {
                            listener.onOutputTranscript(delta)
                        }
                    }
                }
                override fun onAudioChunk(pcmBytes: ByteArray, sampleRateHz: Int) {
                    // Runs on the socket thread: drop late chunks so a closed session can't reopen an AudioTrack.
                    val active = liveVoiceClient
                    if (active != null && active === clientRef && active.isReady()) {
                        listener.onAudioChunk(pcmBytes, sampleRateHz)
                    }
                }
                override fun onHandOffToBrain(request: HandOffRequest) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == liveVoiceGeneration && liveVoiceClient === clientRef) {
                            val prevLastSystem = liveChatEntries.lastOrNull { it.role == "system" }
                            listener.onHandOffToBrain(request)
                            val handoffEntry = liveChatEntries.lastOrNull { it.role == "system" }
                                ?.takeIf { it !== prevLastSystem }
                            handleLiveBrainHandoff(request, clientRef, handoffEntry)
                        }
                    }
                }
                override fun onToolCallCancellation(ids: List<String>) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == liveVoiceGeneration && liveVoiceClient === clientRef) {
                            listener.onToolCallCancellation(ids)
                        }
                    }
                }
                override fun onInterrupted() {
                    // Runs on the socket thread so barge-in clears the queue strictly before the next turn's chunks.
                    val active = liveVoiceClient
                    if (active != null && active === clientRef && active.isReady()) {
                        listener.onInterrupted()
                    }
                }
                override fun onTurnComplete() {
                    // Runs on the socket thread so the turn-end marker stays strictly ordered behind this turn's chunks.
                    val active = liveVoiceClient
                    if (active != null && active === clientRef && active.isReady()) {
                        listener.onTurnComplete()
                    }
                }
                override fun onClosed(fallbackNeeded: Boolean, reason: String) {
                    runOnUiThread {
                        if (generation != liveVoiceGeneration) return@runOnUiThread
                        if (liveVoiceClient === clientRef) liveVoiceClient = null
                        if (!isFinishing && !isDestroyed) {
                            listener.onClosed(fallbackNeeded, reason)
                            if (fallbackNeeded) onFallbackNeeded(reason)
                        }
                    }
                }
            })
            clientRef = client
            liveVoiceClient = client
            client.connect(
                auth = GeminiLiveClient.AuthMode.EphemeralToken(token.token, token.wsUrl),
                model = token.model,
                systemInstruction = token.systemInstruction,
                voiceName = token.voiceName,
                includeBrainHandoff = true,
                customToolDeclaration = token.toolJson
            )
            refreshCurrentScreen()
        }
    }

    private class LiveAudioItem(
        val pcmBytes: ByteArray,
        val sampleRateHz: Int,
        val epoch: Int,
        val isTurnEnd: Boolean = false
    )

    private class LiveTrackState(
        val track: android.media.AudioTrack,
        @Volatile var writtenFrames: Long = 0L,
        @Volatile var started: Boolean = false
    )

    @Volatile
    private var liveAudioActive = false
    @Volatile private var liveAudioRecord: android.media.AudioRecord? = null
    private val liveAudioLock = Any()
    @Volatile private var liveAudioTrack: android.media.AudioTrack? = null
    private var liveAudioTrackRate = 0
    private var liveAudioTrackStarted = false
    private var liveAudioTrackBufferedBytes = 0
    @Volatile private var livePlaybackEpoch = 0
    private val liveAudioQueue = java.util.concurrent.LinkedBlockingQueue<LiveAudioItem>(4096)
    private val liveSpkLock = Any()
    @Volatile private var liveSpkThread: Thread? = null

    @Volatile private var liveTrackState: LiveTrackState? = null
    @Volatile private var liveLastPlaybackActiveMs = 0L
    @Volatile private var liveUsingHwAec = false
    private var prevLiveAudioMode: Int? = null
    private var prevLiveSpeakerphoneOn: Boolean? = null

    private fun isOnyxBooxDevice(): Boolean {
        val m = android.os.Build.MANUFACTURER.lowercase(java.util.Locale.US)
        val b = android.os.Build.BRAND.lowercase(java.util.Locale.US)
        val d = android.os.Build.MODEL.lowercase(java.util.Locale.US)
        return "onyx" in m || "boox" in m || "onyx" in b || "boox" in b || "boox" in d || "noteair" in d
    }

    /**
     * Samsung Galaxy Tab S2 VE (MSM8976, e.g. SM-T813 / gts210vewifi on LineageOS 18.1) reports
     * AcousticEchoCanceler.isAvailable() == true via libqcomvoiceprocessing.so, but entering
     * MODE_IN_COMMUNICATION + VOICE_COMMUNICATION routes into Qualcomm's broken compress-voip-call
     * driver (msm_pcm_prepare ret=-22 / "DL data not available"). Force the Boox MODE_NORMAL +
     * AudioSource.MIC + DAC playback-head echo-gate path instead.
     */
    private fun isGalaxyTabS2Device(): Boolean {
        val model = android.os.Build.MODEL.lowercase(java.util.Locale.US)
        val device = android.os.Build.DEVICE.lowercase(java.util.Locale.US)
        val product = android.os.Build.PRODUCT.lowercase(java.util.Locale.US)
        return model.startsWith("sm-t813") ||
            model.startsWith("sm-t819") ||
            model.startsWith("sm-t713") ||
            model.startsWith("sm-t719") ||
            "gts210ve" in device || "gts210ve" in product ||
            "gts28ve" in device || "gts28ve" in product
    }

    private fun supportsHardwareSpeakerAec(): Boolean =
        !isOnyxBooxDevice() && !isGalaxyTabS2Device() && try {
            android.media.audiofx.AcousticEchoCanceler.isAvailable()
        } catch (_: Exception) {
            false
        }

    private fun enterLiveCommAudioMode(): Boolean {
        val am = getSystemService(android.media.AudioManager::class.java) ?: return false
        if (prevLiveAudioMode == null) {
            prevLiveAudioMode = am.mode
            @Suppress("DEPRECATION")
            prevLiveSpeakerphoneOn = am.isSpeakerphoneOn
        }
        return try {
            am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) am.setCommunicationDevice(speaker)
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
            true
        } catch (e: Exception) {
            android.util.Log.w("GeminiLive", "enterLiveCommAudioMode failed: ${e.message}")
            exitLiveCommAudioMode()
            false
        }
    }

    private fun exitLiveCommAudioMode() {
        val am = getSystemService(android.media.AudioManager::class.java) ?: return
        val mode = prevLiveAudioMode ?: return
        val spk = prevLiveSpeakerphoneOn ?: false
        prevLiveAudioMode = null
        prevLiveSpeakerphoneOn = null
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = spk
            am.mode = mode
        } catch (_: Exception) {}
    }

    private fun isLiveSpeakerPhysicallyPlaying(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (liveAudioQueue.isNotEmpty()) {
            liveLastPlaybackActiveMs = now
            return true
        }
        val state = liveTrackState
        if (state != null) {
            val written = state.writtenFrames
            if (written > 0L) {
                if (!state.started) {
                    liveLastPlaybackActiveMs = now
                    return true
                }
                val head = try {
                    state.track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                } catch (_: Exception) {
                    written
                }
                if (head < written) {
                    liveLastPlaybackActiveMs = now
                    return true
                }
            }
        }
        return (now - liveLastPlaybackActiveMs) < 300L
    }

    private fun stopDirectLiveMic() {
        liveAudioActive = false
        liveLastPlaybackActiveMs = 0L
        val rec = liveAudioRecord
        liveAudioRecord = null
        // stop() unblocks a pending read(); the mic thread releases the recorder.
        try { rec?.stop() } catch (_: Exception) {}
    }

    private fun startDirectLiveAudio(): Boolean {
        stopDirectLiveMic()
        val wantHwAec = supportsHardwareSpeakerAec() && enterLiveCommAudioMode()
        val rate = GeminiLiveProtocol.DEFAULT_INPUT_SAMPLE_RATE_HZ
        val minBuf = android.media.AudioRecord.getMinBufferSize(
            rate,
            android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(rate / 5)
        var usedHwAec = wantHwAec
        var recorder = try {
            android.media.AudioRecord(
                if (wantHwAec) android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else android.media.MediaRecorder.AudioSource.MIC,
                rate,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        } catch (_: Exception) {
            null
        }
        if (wantHwAec && (recorder == null || recorder.state != android.media.AudioRecord.STATE_INITIALIZED)) {
            try { recorder?.release() } catch (_: Exception) {}
            exitLiveCommAudioMode()
            usedHwAec = false
            recorder = try {
                android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.MIC,
                    rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            } catch (_: Exception) {
                null
            }
        }
        if (recorder == null || recorder.state != android.media.AudioRecord.STATE_INITIALIZED) {
            try { recorder?.release() } catch (_: Exception) {}
            exitLiveCommAudioMode()
            liveUsingHwAec = false
            return false
        }
        var aec = try {
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                android.media.audiofx.AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            } else null
        } catch (_: Exception) { null }
        if (usedHwAec && aec?.enabled != true) {
            try { aec?.release() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
            aec = null
            exitLiveCommAudioMode()
            usedHwAec = false
            recorder = try {
                android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.MIC,
                    rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            } catch (_: Exception) {
                null
            }
            if (recorder == null || recorder.state != android.media.AudioRecord.STATE_INITIALIZED) {
                try { recorder?.release() } catch (_: Exception) {}
                liveUsingHwAec = false
                return false
            }
        }
        val activeRecorder = recorder
        val activeAec = aec
        val activeNs = try {
            if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                android.media.audiofx.NoiseSuppressor.create(activeRecorder.audioSessionId)?.apply { enabled = true }
            } else null
        } catch (_: Exception) { null }
        liveUsingHwAec = usedHwAec && (activeAec?.enabled == true)
        android.util.Log.i("GeminiLive", "mic started hwAec=$liveUsingHwAec aec=${activeAec != null} ns=${activeNs != null}")
        try {
            activeRecorder.startRecording()
        } catch (_: Exception) {
            try { activeAec?.release() } catch (_: Exception) {}
            try { activeNs?.release() } catch (_: Exception) {}
            activeRecorder.release()
            exitLiveCommAudioMode()
            liveUsingHwAec = false
            return false
        }
        liveAudioRecord = activeRecorder
        liveAudioActive = true
        Thread({
            val buf = ByteArray(3200)
            val preRoll = ArrayDeque<ByteArray>(40)
            try {
                while (liveAudioActive && liveAudioRecord === activeRecorder) {
                    val read = activeRecorder.read(buf, 0, buf.size)
                    if (read < 0) break // ERROR_* (e.g. dead object): don't spin
                    if (read > 0) {
                        val chunk = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        val client = liveVoiceClient
                        if (client == null || !client.isReady()) {
                            if (preRoll.size >= 35) preRoll.removeFirst() // keep ~3.5s pre-roll while connecting
                            preRoll.addLast(chunk)
                        } else {
                            while (preRoll.isNotEmpty()) {
                                client.sendAudioPcm(preRoll.removeFirst(), rate)
                            }
                            // Hardware AEC devices get full-duplex barge-in; Boox/no-AEC uses exact DAC playback-head gate.
                            if (liveUsingHwAec || !isLiveSpeakerPhysicallyPlaying()) {
                                client.sendAudioPcm(chunk, rate)
                            }
                        }
                    }
                }
            } finally {
                // Only this thread releases, so read() never races a release() from the UI thread.
                try { activeRecorder.stop() } catch (_: Exception) {}
                try { activeAec?.release() } catch (_: Exception) {}
                try { activeNs?.release() } catch (_: Exception) {}
                activeRecorder.release()
            }
        }, "paila-live-mic").start()
        return true
    }

    private fun ensureLiveSpeakerThreadLocked() {
        if (liveSpkThread?.isAlive == true) return
        // A late chunk racing stopDirectLiveAudio() must not leave an orphaned speaker thread.
        if (liveVoiceClient?.isReady() != true) return
        val t = Thread({
            while (liveSpkThread === Thread.currentThread()) {
                val item = try {
                    liveAudioQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                if (item.isTurnEnd) startDirectLivePlaybackIfBuffered(item.epoch)
                else writeDirectLiveAudioChunk(item)
            }
        }, "paila-live-spk")
        liveSpkThread = t
        t.start()
    }

    private fun stopLiveSpeakerThread() {
        synchronized(liveSpkLock) {
            livePlaybackEpoch++
            val t = liveSpkThread
            liveSpkThread = null
            t?.interrupt()
            liveAudioQueue.clear()
        }
    }

    private fun playDirectLiveAudioChunk(pcmBytes: ByteArray, sampleRateHz: Int) {
        if (pcmBytes.isEmpty()) return
        synchronized(liveSpkLock) {
            if (liveVoiceClient?.isReady() != true) return
            liveLastPlaybackActiveMs = android.os.SystemClock.elapsedRealtime()
            ensureLiveSpeakerThreadLocked()
            if (liveSpkThread == null) return
            if (!liveAudioQueue.offer(LiveAudioItem(pcmBytes, sampleRateHz, livePlaybackEpoch))) {
                android.util.Log.w("GeminiLive", "liveAudioQueue full, dropping ${pcmBytes.size}B")
            }
        }
    }

    private fun writeDirectLiveAudioChunk(item: LiveAudioItem) {
        synchronized(liveAudioLock) {
            if (item.epoch != livePlaybackEpoch || liveVoiceClient?.isReady() != true) return
            val rate = when {
                item.sampleRateHz > 0 -> item.sampleRateHz
                liveAudioTrackRate > 0 -> liveAudioTrackRate
                else -> 24000
            }
            var track = liveAudioTrack
            if (track != null && liveAudioTrackRate != rate) {
                liveTrackState = null
                try { track.stop(); track.release() } catch (_: Exception) {}
                liveAudioTrack = null
                track = null
                liveAudioTrackRate = 0
                liveAudioTrackStarted = false
                liveAudioTrackBufferedBytes = 0
            }
            if (track == null) {
                val minBuf = android.media.AudioTrack.getMinBufferSize(
                    rate,
                    android.media.AudioFormat.CHANNEL_OUT_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(rate * 4) // 2s of 16-bit mono PCM headroom
                track = try {
                    android.media.AudioTrack.Builder()
                        .setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(
                                    if (liveUsingHwAec) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION
                                    else android.media.AudioAttributes.USAGE_MEDIA
                                )
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            android.media.AudioFormat.Builder()
                                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(minBuf)
                        .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                        .build()
                } catch (_: Exception) {
                    null
                } ?: return
                if (track.state != android.media.AudioTrack.STATE_INITIALIZED) {
                    try { track.release() } catch (_: Exception) {}
                    return
                }
                liveAudioTrack = track
                liveAudioTrackRate = rate
                liveAudioTrackStarted = false
                liveAudioTrackBufferedBytes = 0
                liveTrackState = LiveTrackState(track)
            }
            val trackState = liveTrackState
            try {
                // ~400ms jitter pre-buffer (24kHz * 2 bytes/sample * 0.4s = 19,200 B), capped at half the
                // real buffer: a blocking write into a full, never-started track would hang with the lock held.
                val capacityBytes = track.bufferSizeInFrames * 2
                val rawPreBuf = if (capacityBytes > 0) minOf((rate * 4) / 5, capacityBytes / 2) else (rate * 4) / 5
                val preBufferBytes = (rawPreBuf and 1.inv()).coerceAtLeast(2)
                val pcmBytes = item.pcmBytes
                var offset = 0
                while (offset < pcmBytes.size) {
                    if (item.epoch != livePlaybackEpoch || liveVoiceClient?.isReady() != true) break
                    val remaining = pcmBytes.size - offset
                    val toWrite = if (!liveAudioTrackStarted) {
                        val needed = (preBufferBytes - liveAudioTrackBufferedBytes).coerceAtLeast(2)
                        val aligned = if (needed < remaining) (needed and 1.inv()).coerceAtLeast(2) else remaining
                        minOf(remaining, aligned)
                    } else {
                        remaining
                    }
                    val written = track.write(pcmBytes, offset, toWrite, android.media.AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    if (trackState != null) {
                        trackState.writtenFrames += (written / 2).toLong()
                    }
                    offset += written
                    if (!liveAudioTrackStarted) {
                        liveAudioTrackBufferedBytes += written
                        if (liveAudioTrackBufferedBytes >= preBufferBytes &&
                            item.epoch == livePlaybackEpoch &&
                            liveVoiceClient?.isReady() == true
                        ) {
                            track.play()
                            liveAudioTrackStarted = true
                            trackState?.started = true
                        }
                    } else if (written < toWrite && track.playState != android.media.AudioTrack.PLAYSTATE_PLAYING) {
                        break
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun stopDirectLivePlayback() {
        synchronized(liveSpkLock) {
            livePlaybackEpoch++
            liveAudioQueue.clear()
        }
        // Pause before taking the lock: it wakes a speaker thread blocked in write() on a full buffer.
        try { liveAudioTrack?.pause() } catch (_: Exception) {}
        synchronized(liveAudioLock) {
            try {
                liveAudioTrack?.pause()
                liveAudioTrack?.flush()
            } catch (_: Exception) {}
            liveAudioTrackStarted = false
            liveAudioTrackBufferedBytes = 0
            liveTrackState?.let {
                it.writtenFrames = 0L
                it.started = false
            }
            liveLastPlaybackActiveMs = 0L
        }
    }

    private fun flushDirectLivePlaybackStart() {
        // Ordered behind this turn's queued chunks; the speaker thread starts playback once they are written.
        synchronized(liveSpkLock) {
            if (liveSpkThread != null && liveVoiceClient?.isReady() == true) {
                liveAudioQueue.offer(LiveAudioItem(ByteArray(0), 0, livePlaybackEpoch, isTurnEnd = true))
            }
        }
    }

    private fun startDirectLivePlaybackIfBuffered(epoch: Int) {
        synchronized(liveAudioLock) {
            if (epoch != livePlaybackEpoch || liveVoiceClient?.isReady() != true) return
            val trk = liveAudioTrack ?: return
            if (!liveAudioTrackStarted && liveAudioTrackBufferedBytes > 0) {
                try {
                    trk.play()
                    liveAudioTrackStarted = true
                    liveTrackState?.started = true
                } catch (_: Exception) {}
            }
        }
    }

    private fun stopDirectLiveAudio() {
        stopDirectLiveMic()
        stopLiveSpeakerThread()
        try { liveAudioTrack?.pause() } catch (_: Exception) {} // unblocks a pending write() before we lock
        synchronized(liveAudioLock) {
            val trk = liveAudioTrack
            liveAudioTrack = null
            liveTrackState = null
            liveAudioTrackRate = 0
            liveAudioTrackStarted = false
            liveAudioTrackBufferedBytes = 0
            try { trk?.stop(); trk?.release() } catch (_: Exception) {}
        }
        liveUsingHwAec = false
        exitLiveCommAudioMode()
    }

    private fun archiveLiveChatToHistory() {
        if (liveChatArchived || liveChatEntries.isEmpty()) return
        val snapshot = liveChatEntries
            .filter { (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() }
            .map { it.role to it.text }
        if (snapshot.isEmpty()) return
        val sessionSeq = liveChatSessionSeq
        liveChatArchived = true
        orderApiClient.saveLiveTranscriptAsync(snapshot) { saved ->
            if (isFinishing || isDestroyed) return@saveLiveTranscriptAsync
            if (saved != null) {
                upsertCachedOrder(saved)
                refreshCurrentScreen()
            } else if (sessionSeq == liveChatSessionSeq) {
                liveChatArchived = false
            }
        }
    }

    internal fun stopDirectLiveSession() {
        cancelLiveIdleTimer()
        liveAssistantTurnOpen = false
        archiveLiveChatToHistory()
        liveVoiceGeneration++
        liveVoiceConnecting = false
        liveHandoffCalls.clear()
        liveHandoffEntries.clear()
        liveCancelledCallIds.clear()
        val current = liveVoiceClient
        liveVoiceClient = null
        current?.close()
        stopDirectLiveAudio()
    }

    /** Answers pending `hand_off_to_brain` calls once their Brain order finished, and shows live step progress while running. */
    private fun deliverLiveHandoffResults(orders: List<PailaOrder>) {
        if (liveHandoffCalls.isEmpty()) return
        var progressUpdated = false
        for (order in orders) {
            if (!liveHandoffCalls.containsKey(order.id)) continue
            val status = order.status.trim().lowercase()
            if (status !in setOf("done", "error", "cancelled", "interrupted")) {
                val step = order.steps.lastOrNull()?.label?.let { localizeStepLabel(it) }?.trim().orEmpty()
                val tracked = liveHandoffEntries[order.id]
                if (step.isNotEmpty() && tracked != null) {
                    val (entry, baseText) = tracked
                    val nextText = "$baseText\n⏳ $step"
                    if (entry.text != nextText) {
                        entry.text = nextText
                        progressUpdated = true
                    }
                }
                continue
            }
            val callId = liveHandoffCalls.remove(order.id) ?: continue
            val tracked = liveHandoffEntries.remove(order.id)
            val ok = status == "done"
            val result = if (ok) {
                order.summary.ifBlank { tr("Das ist erledigt.", "That's done.") }
            } else {
                tr("Das hat gerade nicht geklappt.", "That didn't work just now.")
            }
            // The card may have been evicted by the 60-entry cap; then append so the result stays visible.
            if (tracked != null && liveChatEntries.any { it === tracked.first }) {
                tracked.first.text = result
                progressUpdated = true
            } else {
                appendLiveTranscript("system", result)
            }
            val wasCancelled = callId.isNotBlank() && liveCancelledCallIds.remove(callId)
            val sent = if (wasCancelled) {
                val followUp = if (locale == UiLocale.DE) {
                    if (ok) "[Hintergrund-Aufgabe erledigt] Bitte teile dem Nutzer das Ergebnis kurz und ruhig mit: $result"
                    else "[Hintergrund-Aufgabe beendet] Bitte teile dem Nutzer kurz und ruhig mit: $result"
                } else {
                    if (ok) "[Background task finished] Please briefly and calmly tell the user the result: $result"
                    else "[Background task could not be completed] Please briefly and calmly tell the user: $result"
                }
                liveVoiceClient?.sendTextTurn(followUp) == true
            } else {
                liveVoiceClient?.sendToolResponse(callId, result, ok) == true
            }
            android.util.Log.i(
                "GeminiLive",
                "deliverHandoff order=${order.id} callId=$callId ok=$ok len=${result.length} cancelled=$wasCancelled sent=$sent"
            )
        }
        if (progressUpdated && screen == Screen.LIVE_CHAT) {
            refreshCurrentScreen()
        }
    }

    private fun handleLiveBrainHandoff(
        req: HandOffRequest,
        client: GeminiLiveClient?,
        handoffEntry: LiveChatEntry? = null
    ) {
        if (client == null || client !== liveVoiceClient) return
        val isGerman = locale == UiLocale.DE
        val announcement = GeminiLiveProtocol.calmHandoffAnnouncement(isGerman)
        // Silent background handoff: never speak local TTS over Gemini Live 4.
        if (screen != Screen.LIVE_CHAT) {
            showWhisper(announcement)
        }
        // "app", not "voice": this is plain text, and Gemini speaks the result from the tool response,
        // so the Brain must neither ask for a [TRANSCRIPT] line nor speak the reply a second time.
        orderApiClient.createOrderAsync(req.request, "app") { created ->
            if (isFinishing || isDestroyed) return@createOrderAsync
            if (created == null) {
                brainReachable = false
                val offlineNotice = GeminiLiveProtocol.calmOfflineNotice(isGerman)
                if (client === liveVoiceClient) {
                    val wasCancelled = req.callId.isNotBlank() && liveCancelledCallIds.remove(req.callId)
                    if (wasCancelled) {
                        val followUp = if (isGerman) {
                            "[Hintergrund-Aufgabe beendet] Bitte teile dem Nutzer kurz und ruhig mit: $offlineNotice"
                        } else {
                            "[Background task could not be completed] Please briefly and calmly tell the user: $offlineNotice"
                        }
                        client.sendTextTurn(followUp)
                    } else {
                        client.sendToolResponse(req.callId, offlineNotice, ok = false)
                    }
                }
                showWhisper(offlineNotice)
                refreshCurrentScreen()
                return@createOrderAsync
            }
            brainReachable = true
            if (client === liveVoiceClient) {
                liveHandoffCalls[created.id] = req.callId
                if (handoffEntry != null) {
                    liveHandoffEntries[created.id] = handoffEntry to handoffEntry.text
                }
            }
            pendingSubmittedOrderId = created.id
            upsertCachedOrder(created)
            selectedOrderId = created.id
            selectedOrderDetail = created
            startPolling()
            fetchOrders(force = true)
            refreshCurrentScreen()
        }
    }

    private fun saveTelegramToken(input: EditText, saveButton: Button) {
        val token = input.text.toString().trim()
        if (token.isEmpty()) {
            toast(tr("Bitte zuerst einen Bot-Schlüssel eingeben.", "Please enter a bot key first."))
            return
        }
        applyBotToken(token, saveButton) { input.setText("") }
    }

    private fun applyBotToken(token: String, button: Button, onSuccess: (() -> Unit)? = null) {
        ui.setPillEnabled(button, false)
        orderApiClient.configureTelegramAsync(token) { status ->
            ui.setPillEnabled(button, true)
            if (isFinishing || isDestroyed) return@configureTelegramAsync
            if (status != null) {
                detectedClipboardBotToken = null
                // Never re-offer a token that is already applied when the clipboard is re-read.
                dismissedClipboardBotToken = token
                onSuccess?.invoke()
                toast(tr("Bot verbunden — jetzt QR-Code scannen.", "Bot connected — scan the QR code now."))
                fetchSetupStatus()
            } else {
                toast(tr("Mein Gehirn ist gerade nicht erreichbar.", "My brain isn't reachable right now."))
            }
        }
    }

    private fun saveGeminiApiKey(input: EditText, saveButton: Button) {
        val key = input.text.toString().trim()
        if (key.isEmpty()) {
            toast(tr("Bitte zuerst einen Gemini-Schlüssel eingeben.", "Please enter a Gemini key first."))
            return
        }
        ui.setPillEnabled(saveButton, false)
        orderApiClient.configureLlmAsync(key, "gemini") { status ->
            ui.setPillEnabled(saveButton, true)
            if (isFinishing || isDestroyed) return@configureLlmAsync
            if (status != null) {
                input.setText("")
                wizardKeyInputVisible = false
                toast(tr("Schlüssel gespeichert.", "Key saved."))
                fetchSetupStatus()
            } else {
                toast(tr("Mein Gehirn ist gerade nicht erreichbar.", "My brain isn't reachable right now."))
            }
        }
    }

    private fun copyBootstrapCommand() {
        val token = PailaBridgeService.getOrCreateToken(prefs, PailaBridgeService.KEY_BRIDGE_TOKEN).trim()
        if (token.isEmpty()) {
            toast(tr("Verbindung startet noch — gleich nochmal tippen.", "Still starting — tap again in a moment."))
            return
        }
        val escaped = token.replace("'", "'\\''")
        val cmd = "curl -fsSL https://raw.githubusercontent.com/paila-ch/paila/main/brain/scripts/bootstrap.sh | bash -s -- --bridge-token '$escaped' --start"
        copySensitiveClip("PAILA bootstrap", cmd)
        toast(tr("Einrichtungsbefehl kopiert.", "Setup command copied."))
    }

    private fun shouldPollCurrentScreen(): Boolean = when (screen) {
        Screen.FACE, Screen.ORDER_DETAIL, Screen.ALL_TODAY, Screen.LIVE_CHAT -> true
        Screen.SUPPORT -> false
        Screen.WIZARD -> wizardStep >= 3
        Screen.SETTINGS, Screen.DEVELOPER, Screen.MEMORY -> true
    }

    private fun startPolling() {
        pollHandler.removeCallbacks(pollRunnable)
        if (isActivityStarted && shouldPollCurrentScreen()) {
            pollHandler.postDelayed(pollRunnable, currentPollIntervalMs())
        }
    }

    private fun stopPolling() {
        pollHandler.removeCallbacks(pollRunnable)
    }

    private fun refreshRemoteDataForScreen() {
        when (screen) {
            Screen.FACE, Screen.ALL_TODAY -> {
                fetchOrders(force = false)
                fetchProposals(force = false)
                if (screen == Screen.FACE) fetchUiProfile()
                // Keep polling until paired so the "not connected yet" hint clears on its own.
                if (cachedSetupStatus?.telegramPaired != true) fetchSetupStatus()
            }
            Screen.ORDER_DETAIL -> fetchSelectedOrderDetail()
            Screen.LIVE_CHAT -> fetchOrders(force = false)
            Screen.SUPPORT -> {}
            Screen.SETTINGS, Screen.DEVELOPER -> {
                fetchSetupStatus()
                if (screen == Screen.SETTINGS) fetchUiProfile()
            }
            Screen.MEMORY -> fetchFacts()
            Screen.WIZARD -> if (wizardStep >= 3) fetchSetupStatus()
        }
    }

    private fun buildMemory(column: LinearLayout, stickyHeader: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { showScreen(Screen.SETTINGS) }
        stickyHeader.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(ui.text(tr("Was PAILA sich merkt", "What PAILA remembers"), 24f, bold = true), ui.blockParams(bottomMarginDp = 12))
        if (cachedFacts == null && !factPollInFlight) {
            fetchFacts()
        }
        return MemoryScreenView.build(
            column = column,
            ui = ui,
            tr = ::tr,
            snapshot = { MemorySnapshot(cachedFacts, factPollInFlight, busyFactIds.toSet()) },
            callbacks = MemoryCallbacks(
                onDecide = { id, approve -> decideFact(id, approve) },
                onDelete = { id -> deleteFact(id) }
            )
        )
    }

    private fun fetchFacts() {
        if (factPollInFlight) return
        factPollInFlight = true
        orderApiClient.listFactsAsync { facts ->
            factPollInFlight = false
            if (isFinishing || isDestroyed) return@listFactsAsync
            if (facts != null) {
                brainReachable = true
                cachedFacts = facts
            } else {
                brainReachable = false
                cachedFacts = null
            }
            if (screen == Screen.MEMORY) {
                refreshCurrentScreen()
            }
        }
    }

    private fun decideFact(id: String, approve: Boolean) {
        if (!busyFactIds.add(id)) return
        refreshCurrentScreen()
        orderApiClient.decideFactAsync(id, approve) { res ->
            if (isFinishing || isDestroyed) return@decideFactAsync
            busyFactIds.remove(id)
            if (res.ok) {
                cachedFacts = cachedFacts?.let { list ->
                    if (approve) list.map { if (it.id == id) it.copy(status = "approved") else it }
                    else list.filterNot { it.id == id }
                }
            } else if (!res.error.isNullOrBlank()) {
                toast(res.error)
            }
            fetchFacts()
            refreshCurrentScreen()
        }
    }

    private fun deleteFact(id: String) {
        if (!busyFactIds.add(id)) return
        refreshCurrentScreen()
        orderApiClient.deleteFactAsync(id) { res ->
            if (isFinishing || isDestroyed) return@deleteFactAsync
            busyFactIds.remove(id)
            if (res.ok) {
                cachedFacts = cachedFacts?.filterNot { it.id == id }
            } else if (!res.error.isNullOrBlank()) {
                toast(res.error)
            }
            fetchFacts()
            refreshCurrentScreen()
        }
    }

    private var cachedUpcomingEvents: List<UpcomingCalendarEvent> = emptyList()
    private var lastUpcomingEventsFetchAt: Long = 0L

    private fun refreshUpcomingEventsIfDue() {
        if (PailaTheme.uiProfile(this) != UiProfile.SIMPLE) return
        val now = System.currentTimeMillis()
        if (cachedUpcomingEvents.isNotEmpty() && now - lastUpcomingEventsFetchAt < 120_000L) return
        lastUpcomingEventsFetchAt = now
        orderApiClient.getUpcomingEventsAsync(3) { events ->
            if (isFinishing || isDestroyed) return@getUpcomingEventsAsync
            cachedUpcomingEvents = events
            if (screen == Screen.FACE) refreshCurrentScreen()
        }
    }

    private fun fetchUiProfile() {
        refreshUpcomingEventsIfDue()
        if (uiProfilePollInFlight) return
        uiProfilePollInFlight = true
        orderApiClient.getUiProfileAsync { remote ->
            uiProfilePollInFlight = false
            // A local change is on its way to the Brain; its response carries the merged state.
            if (isFinishing || isDestroyed || remote == null || uiProfileUpdatesInFlight > 0) return@getUiProfileAsync
            if (remote.updatedAt <= 0L) {
                seedBrainUiProfile()
            } else if (unsentUiProfile != null || unsentUiTheme != null) {
                syncLocalUiProfileToBrain()
            } else if (remote.updatedAt > PailaTheme.lastUiProfileSyncedAt(this)) {
                applyRemoteUiProfile(remote)
            }
        }
    }

    private fun applyRemoteUiProfile(remote: RemoteUiProfile) {
        val layoutChanged = PailaTheme.uiProfile(this) != remote.profile || PailaTheme.themePreference(this) != remote.theme
        val actionsChanged = PailaTheme.pinnedActions(this) != remote.pinnedActions

        PailaTheme.setUiProfile(this, remote.profile)
        PailaTheme.setThemePreference(this, remote.theme)
        PailaTheme.setPinnedActions(this, remote.pinnedActions)
        PailaTheme.setLastUiProfileSyncedAt(this, remote.updatedAt)

        if (layoutChanged && (screen == Screen.FACE || screen == Screen.SETTINGS) && !hasVisibleDraft(window.decorView)) {
            render()
        } else if (actionsChanged && screen == Screen.FACE) {
            refreshCurrentScreen()
        }
    }

    /** The Brain has no stored profile yet: hand over this phone's choices so a later `/mode` can't reset its theme. */
    private fun seedBrainUiProfile() {
        val profile = PailaTheme.uiProfile(this)
        val theme = PailaTheme.themePreference(this)
        val actions = PailaTheme.pinnedActions(this)
        if (profile == UiProfile.STANDARD && theme == PailaTheme.THEME_AUTO && actions.isEmpty()) return
        syncLocalUiProfileToBrain(profile = profile.wireValue, theme = theme, pinnedActions = actions)
    }

    private fun syncLocalUiProfileToBrain(
        profile: String? = null,
        theme: String? = null,
        pinnedActions: List<PinnedAction>? = null
    ) {
        // Before the first sync the Brain only knows defaults, so always send both choices.
        val firstSync = PailaTheme.lastUiProfileSyncedAt(this) == 0L
        // Seeding (the only caller with pinned actions) retries on its own and must not outrank a Telegram change.
        if (pinnedActions == null) {
            if (profile != null) unsentUiProfile = profile
            if (theme != null) unsentUiTheme = theme
        }
        uiProfileUpdatesInFlight++
        orderApiClient.updateUiProfileAsync(
            profile = profile ?: unsentUiProfile ?: if (firstSync) PailaTheme.uiProfile(this).wireValue else null,
            theme = theme ?: unsentUiTheme ?: if (firstSync) PailaTheme.themePreference(this) else null,
            pinnedActions = pinnedActions
        ) { remote ->
            uiProfileUpdatesInFlight--
            // Apply the full response: it may include a Telegram change this phone has not polled yet.
            if (!isFinishing && !isDestroyed && remote != null && remote.updatedAt > 0L && uiProfileUpdatesInFlight == 0) {
                unsentUiProfile = null
                unsentUiTheme = null
                applyRemoteUiProfile(remote)
            }
        }
    }

    private fun fetchProposals(force: Boolean = false) {
        if (proposalPollInFlight && !force) return
        proposalPollInFlight = true
        orderApiClient.listProposalsAsync(status = "pending", limit = 10) { proposals ->
            proposalPollInFlight = false
            if (isFinishing || isDestroyed) return@listProposalsAsync
            if (proposals != null) {
                cachedProposals = proposals
                if (screen == Screen.FACE) {
                    refreshCurrentScreen()
                }
            }
        }
    }

    private fun fetchOrders(force: Boolean = false) {
        if (orderPollInFlight && !force) return
        orderPollInFlight = true
        orderApiClient.listOrdersAsync(limit = 20) { orders ->
            orderPollInFlight = false
            if (isFinishing || isDestroyed) return@listOrdersAsync
            if (orders != null) {
                brainReachable = true
                cachedOrders = orders
                selectedOrderDetail?.let { sel ->
                    orders.firstOrNull { it.id == sel.id }?.let { fresh ->
                        selectedOrderDetail = fresh
                    }
                }
                deliverLiveHandoffResults(orders)
                val pendingId = pendingSubmittedOrderId
                if (pendingId != null) {
                    val tracked = orders.firstOrNull { it.id == pendingId }
                    if (tracked != null && !isRunningOrderStatus(tracked.status)) {
                        pendingSubmittedOrderId = null
                        whisperMessage = ""
                    }
                }
            } else {
                brainReachable = false
            }
            if (screen == Screen.FACE || screen == Screen.ALL_TODAY) {
                refreshCurrentScreen()
            }
        }
    }

    private fun fetchSelectedOrderDetail() {
        val id = selectedOrderId ?: return
        if (orderPollInFlight) return
        orderPollInFlight = true
        orderApiClient.getOrderAsync(id) { order ->
            orderPollInFlight = false
            if (isFinishing || isDestroyed) return@getOrderAsync
            if (order != null) {
                brainReachable = true
                upsertCachedOrder(order)
                deliverLiveHandoffResults(listOf(order))
                if (order.id == selectedOrderId) selectedOrderDetail = order
                if (screen == Screen.ORDER_DETAIL) refreshCurrentScreen()
            }
        }
    }

    private fun fetchSetupStatus() {
        if (setupPollInFlight) return
        setupPollInFlight = true
        orderApiClient.getSetupStatusAsync { status ->
            setupPollInFlight = false
            if (isFinishing || isDestroyed) return@getSetupStatusAsync
            val wasPaired = cachedSetupStatus?.telegramPaired == true
            cachedSetupStatus = status
            brainReachable = status.reachable
            if (status.lanSetupUrl.isNotBlank()) {
                cachedLanSetupUrl = status.lanSetupUrl
            } else if (status.reachable) {
                // Brain reports no live LAN session (expired, paired or restarted): drop the stale QR.
                cachedLanSetupUrl = ""
            }
            if (!wasPaired && status.telegramPaired && screen == Screen.WIZARD && wizardStep == 4) {
                PailaBridgeService.activeMediaProvider?.speak(
                    tr("Wir sind verbunden!", "We're connected!"),
                    javaLocale()
                )
            }
            if (screen == Screen.SETTINGS || screen == Screen.DEVELOPER || screen == Screen.WIZARD || screen == Screen.FACE) {
                refreshCurrentScreen()
            }
        }
    }

    private fun startLanSetupSession() {
        if (lanSetupStartInFlight) return
        // The wizard re-renders on every 4 s setup poll; don't hammer an old/unsupported brain.
        val now = android.os.SystemClock.elapsedRealtime()
        if (lanSetupLastAttemptMs != 0L && now - lanSetupLastAttemptMs < LAN_SETUP_RETRY_MS) return
        lanSetupLastAttemptMs = now
        lanSetupStartInFlight = true
        orderApiClient.startLanSetupSessionAsync { url ->
            lanSetupStartInFlight = false
            if (isFinishing || isDestroyed) return@startLanSetupSessionAsync
            if (!url.isNullOrBlank()) {
                cachedLanSetupUrl = url
                if (screen == Screen.WIZARD && wizardStep == 4) {
                    refreshCurrentScreen()
                }
            }
        }
    }

    private fun upsertCachedOrder(order: PailaOrder) {
        val next = cachedOrders.toMutableList()
        val idx = next.indexOfFirst { it.id == order.id }
        if (idx >= 0) next[idx] = order else next.add(0, order)
        cachedOrders = next
    }

    private fun coralColor(): Int =
        if (palette.isDark) Color.parseColor("#F87171") else Color.parseColor("#DC2626")

    private fun formatOrderStatus(status: String): Pair<String, Int> = when (status.trim().lowercase()) {
        "done", "completed", "ok", "success" -> tr("Erledigt ✓", "Done ✓") to palette.live
        "running", "in_progress", "processing", "pending", "queued" -> tr("Läuft ⏳", "Working ⏳") to palette.accent
        "waiting_approval", "awaiting_approval", "waiting", "needs_input" -> tr("Wartet ⏳", "Waiting ⏳") to palette.amber
        "interrupted" -> tr("Unterbrochen", "Interrupted") to palette.amber
        "error", "failed", "denied", "cancelled" -> tr("Fehler !", "Error !") to coralColor()
        else -> status.ifBlank { tr("Offen", "Open") } to palette.textMuted
    }

    private fun formatOrderSource(source: String): String = when (source.trim().lowercase()) {
        "voice" -> tr("Sprache", "Voice")
        "telegram" -> "Telegram"
        "proposal" -> tr("Vorschlag", "Proposal")
        "briefing" -> tr("Tagesüberblick", "Briefing")
        else -> "App"
    }

    private fun formatShortTime(tsMs: Long): String =
        DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault()).format(Date(tsMs))

    private fun renderSimpleMarkdown(raw: String): CharSequence {
        if (raw.isBlank()) return ""
        val out = SpannableStringBuilder()
        val lines = raw.replace("\r\n", "\n").split("\n")
        lines.forEachIndexed { idx, rawLine ->
            if (idx > 0) out.append('\n')
            val trimmed = rawLine.trimStart()
            val isHeading = trimmed.startsWith("#") && trimmed.dropWhile { it == '#' }.startsWith(" ")
            val lineText = when {
                isHeading -> trimmed.dropWhile { it == '#' }.trimStart()
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> "• " + trimmed.drop(2)
                else -> rawLine
            }
            val lineStart = out.length
            appendInlineMarkdown(out, lineText)
            if (isHeading && out.length > lineStart) {
                out.setSpan(StyleSpan(Typeface.BOLD), lineStart, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return out
    }

    private fun appendInlineMarkdown(out: SpannableStringBuilder, text: String) {
        var pos = 0
        while (pos < text.length) {
            when {
                text.startsWith("**", pos) -> {
                    val end = text.indexOf("**", pos + 2)
                    if (end > pos + 2) {
                        val spanStart = out.length
                        appendInlineMarkdown(out, text.substring(pos + 2, end))
                        out.setSpan(StyleSpan(Typeface.BOLD), spanStart, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        pos = end + 2
                    } else {
                        out.append(text[pos++])
                    }
                }
                text[pos] == '[' -> {
                    val closeBracket = text.indexOf(']', pos + 1)
                    if (closeBracket > pos + 1 && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                        val closeParen = text.indexOf(')', closeBracket + 2)
                        if (closeParen > closeBracket + 2) {
                            val label = text.substring(pos + 1, closeBracket)
                            val url = text.substring(closeBracket + 2, closeParen).trim()
                            val spanStart = out.length
                            appendInlineMarkdown(out, label)
                            val isExternalLink = url.startsWith("http://", ignoreCase = true) ||
                                url.startsWith("https://", ignoreCase = true) ||
                                url.startsWith("mailto:", ignoreCase = true) ||
                                url.startsWith("tel:", ignoreCase = true)
                            if (isExternalLink && out.length > spanStart) {
                                out.setSpan(android.text.style.URLSpan(url), spanStart, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            pos = closeParen + 1
                            continue
                        }
                    }
                    out.append(text[pos++])
                }
                text[pos] == '*' && pos + 1 < text.length && text[pos + 1] != ' ' && text[pos + 1] != '*' -> {
                    var end = text.indexOf('*', pos + 1)
                    while (end > pos + 1 && end + 1 < text.length && text[end + 1] == '*') {
                        end = text.indexOf('*', end + 2)
                    }
                    if (end > pos + 1 && text[end - 1] != ' ') {
                        val spanStart = out.length
                        appendInlineMarkdown(out, text.substring(pos + 1, end))
                        out.setSpan(StyleSpan(Typeface.ITALIC), spanStart, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        pos = end + 1
                    } else {
                        out.append(text[pos++])
                    }
                }
                text[pos] == '`' -> {
                    val end = text.indexOf('`', pos + 1)
                    if (end > pos + 1) {
                        val spanStart = out.length
                        out.append(text.substring(pos + 1, end))
                        out.setSpan(TypefaceSpan("monospace"), spanStart, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        pos = end + 1
                    } else {
                        out.append(text[pos++])
                    }
                }
                else -> out.append(text[pos++])
            }
        }
    }

    private companion object {
        const val WIZARD_STEPS = 4
        const val MAX_FACE_TODAY_ROWS = 4
        const val MAX_FACE_TODAY_ROWS_TABLET = 6
        const val TABLET_MIN_WIDTH_DP = 720
        const val TABLET_MAX_CONTENT_DP = 640
        const val TABLET_WIDE_MIN_WIDTH_DP = 900
        const val TABLET_WIDE_CONTENT_DP = 920
        const val TABLET_TALL_HEIGHT_DP = 800
        const val MAX_LIVE_FOOTER_STEPS = 3
        const val ALL_TODAY_PAGE_SIZE = 8
        const val DEV_UNLOCK_TAPS = 7
        const val WHISPER_FADE_MS = 4000L
        const val ORDER_POLL_INTERVAL_MS = 4000L
        const val ORDER_POLL_RUNNING_INTERVAL_MS = 1000L
        const val LAN_SETUP_RETRY_MS = 30_000L
        const val REQUEST_RUNTIME_PERMISSIONS = 4201
        const val REQUEST_SPEECH_RECOGNITION = 4202
        const val REQUEST_PICK_ATTACHMENT = 4203
        const val REQUEST_SPEECH_REPLY = 4204
        const val STATE_SCREEN = "paila_screen"
        const val STATE_WIZARD_STEP = "paila_wizard_step"
        const val STATE_WIZARD_MIN_STEP = "paila_wizard_min_step"
        const val STATE_WIZARD_FROM_SETTINGS = "paila_wizard_from_settings"
        const val BOTFATHER_URL = "https://t.me/BotFather"
        const val STATE_SELECTED_ORDER_ID = "paila_selected_order_id"
        const val STATE_TODAY_PAGE = "paila_today_page"
        const val STATE_TYPE_EXPANDED = "paila_type_expanded"
    }
}
