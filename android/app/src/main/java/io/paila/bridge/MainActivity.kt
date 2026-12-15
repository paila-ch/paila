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
import android.graphics.drawable.ColorDrawable
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.paila.bridge.admin.DeviceOwnerController
import io.paila.bridge.capabilities.DeviceStatusProvider
import io.paila.bridge.capabilities.NotificationBridge
import io.paila.bridge.capabilities.SensorRadioProvider
import io.paila.bridge.capabilities.UiAutomationBridge
import io.paila.bridge.policy.ApprovalRequest
import io.paila.bridge.ui.CompanionSetupStatus
import io.paila.bridge.ui.CompanionState
import io.paila.bridge.ui.OrderApiClient
import io.paila.bridge.ui.OrderMessage
import io.paila.bridge.ui.OrderStep
import io.paila.bridge.ui.PailaHaloView
import io.paila.bridge.ui.PailaHumanFormatter
import io.paila.bridge.ui.PailaOrder
import io.paila.bridge.ui.PailaPalette
import io.paila.bridge.ui.PailaTheme
import io.paila.bridge.ui.PailaWidgets
import io.paila.bridge.ui.PillStyle
import io.paila.bridge.ui.SetupCompanionHelper
import io.paila.bridge.ui.UiLocale
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * PAILA's on-phone companion, in three calm modes:
 * 1. First-run 3-step Welcome Wizard (language & look, connect senses, say hello).
 * 2. Live Companion Face: breathing halo, human headline, owner approval cards, pause / say-hi
 *    controls and today's moments.
 * 3. Tucked-away Settings & Developer sheet: look, language, Device-Owner Lock-Task, permission
 *    shortcuts, raw endpoint and sensitive token copy.
 */
class MainActivity : Activity() {

    private enum class Screen { WIZARD, FACE, SETTINGS, ORDER_DETAIL }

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

    private lateinit var prefs: SharedPreferences
    private lateinit var deviceOwnerController: DeviceOwnerController
    private lateinit var localDeviceStatusProvider: DeviceStatusProvider
    private lateinit var orderApiClient: OrderApiClient
    private lateinit var palette: PailaPalette
    private lateinit var ui: PailaWidgets
    private var locale = UiLocale.EN

    private var screen = Screen.FACE
    private var wizardStep = 1
    private var wizardOpenedFromSettings = false
    private var releaseArmed = false
    private var selectedOrderId: String? = null
    private var showAllOrders = false
    private var cachedOrders: List<PailaOrder> = emptyList()
    private var selectedOrderDetail: PailaOrder? = null
    private var cachedSetupStatus: CompanionSetupStatus? = null
    private var isActivityStarted = false
    private var orderPollInFlight = false
    private var setupPollInFlight = false

    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isActivityStarted || isFinishing || isDestroyed) return
            if (screen == Screen.FACE || screen == Screen.ORDER_DETAIL) {
                refreshRemoteDataForScreen()
                pollHandler.postDelayed(this, ORDER_POLL_INTERVAL_MS)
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
                syncLockTaskIfRequested()
                refreshCurrentScreen()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        deviceOwnerController = DeviceOwnerController(this)
        localDeviceStatusProvider = DeviceStatusProvider(this)
        orderApiClient = OrderApiClient {
            prefs.getString(PailaBridgeService.KEY_BRIDGE_TOKEN, "") ?: ""
        }

        val restored = savedInstanceState?.getString(STATE_SCREEN)?.let { name -> Screen.entries.firstOrNull { it.name == name } }
        if (restored != null) {
            screen = restored
            wizardStep = savedInstanceState.getInt(STATE_WIZARD_STEP, 1).coerceIn(1, WIZARD_STEPS)
            wizardOpenedFromSettings = savedInstanceState.getBoolean(STATE_WIZARD_FROM_SETTINGS, false)
            selectedOrderId = savedInstanceState.getString(STATE_SELECTED_ORDER_ID)
            showAllOrders = savedInstanceState.getBoolean(STATE_SHOW_ALL_ORDERS, false)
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
        outState.putBoolean(STATE_WIZARD_FROM_SETTINGS, wizardOpenedFromSettings)
        outState.putString(STATE_SELECTED_ORDER_ID, selectedOrderId)
        outState.putBoolean(STATE_SHOW_ALL_ORDERS, showAllOrders)
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        PailaBridgeService.addStateListener(bridgeStateListener)
        startPolling()
    }

    override fun onStop() {
        isActivityStarted = false
        stopPolling()
        PailaBridgeService.removeStateListener(bridgeStateListener)
        super.onStop()
    }

    override fun onDestroy() {
        stopPolling()
        orderApiClient.shutdown()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleNfcIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        syncLockTaskIfRequested()
        refreshCurrentScreen()
        refreshRemoteDataForScreen()
        startPolling()
    }

    @Deprecated("Using Activity.onActivityResult to keep zero AndroidX dependencies")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SPEECH_RECOGNITION && resultCode == RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                submitOrder(spoken, source = "voice", inputToClear = null, sendButton = null)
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
                toast(tr("NFC-Tag erkannt.", "NFC tag captured."))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------

    private fun tr(de: String, en: String): String = if (locale == UiLocale.DE) de else en

    private fun javaLocale(): Locale = if (locale == UiLocale.DE) Locale.GERMAN else Locale.ENGLISH

    /** Rebuilds the whole view tree for the current screen, theme and language. */
    private fun render() {
        palette = PailaTheme.palette(this)
        locale = PailaTheme.locale(this)
        ui = PailaWidgets(this, palette)
        renderedSignatures.clear()

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(32))
        }
        refreshCurrentScreen = when (screen) {
            Screen.WIZARD -> buildWizard(column)
            Screen.FACE -> buildFace(column)
            Screen.SETTINGS -> buildSettings(column)
            Screen.ORDER_DETAIL -> buildOrderDetail(column)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.bg)
            addView(column)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            // targetSdk 35+ is always edge-to-edge on Android 15+: keep content clear of the bars.
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            scroll.requestApplyInsets()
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
        screen = next
        render()
        startPolling()
        refreshRemoteDataForScreen()
    }

    private fun openWizard(fromSettings: Boolean) {
        wizardStep = 1
        wizardOpenedFromSettings = fromSettings
        showScreen(Screen.WIZARD)
    }

    /** @return true when the back press was consumed by in-app navigation. */
    private fun navigateBack(): Boolean = when {
        screen == Screen.ORDER_DETAIL -> {
            selectedOrderId = null
            selectedOrderDetail = null
            showScreen(Screen.FACE)
            true
        }
        screen == Screen.SETTINGS -> {
            showScreen(Screen.FACE)
            true
        }
        screen == Screen.WIZARD && wizardStep > 1 -> {
            wizardStep -= 1
            render()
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
            screen == Screen.ORDER_DETAIL ||
            (screen == Screen.WIZARD && (wizardStep > 1 || wizardOpenedFromSettings))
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

    /** Sets [value] only when it changed, avoiding needless relayouts and E-Ink refreshes. */
    private fun TextView.update(value: CharSequence) {
        if (text.toString() != value.toString()) text = value
    }

    /** Runs [block] only when [signature] differs from what [key] last rendered. */
    private inline fun renderIfChanged(key: String, signature: String, block: () -> Unit) {
        if (renderedSignatures[key] == signature) return
        renderedSignatures[key] = signature
        block()
    }

    // ---------------------------------------------------------------------------------------
    // Mode 2 — Live Companion Face
    // ---------------------------------------------------------------------------------------

    private fun buildFace(column: LinearLayout): () -> Unit {
        val modeChip = ui.chip("")
        val settingsButton = ui.pill("⚙", PillStyle.QUIET) { showScreen(Screen.SETTINGS) }.apply {
            contentDescription = tr("Einstellungen & Technik", "Settings & tech")
            minWidth = ui.dp(52)
            minimumWidth = ui.dp(52)
            setPadding(ui.dp(8), 0, ui.dp(8), 0)
            textSize = 22f
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 16)
            addView(
                ui.text("PAILA", 26f, bold = true).apply { letterSpacing = 0.14f },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(modeChip)
            addView(settingsButton)
        }
        column.addView(topBar)

        val halo = PailaHaloView(this).apply { palette = this@MainActivity.palette }
        val headline = ui.text("", 22f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val subtext = ui.text("", 15f, palette.textMuted).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val hero = ui.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(20), ui.dp(24), ui.dp(20), ui.dp(24))
            addView(halo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = ui.dp(16)
            })
            addView(headline, ui.blockParams(bottomMarginDp = 6))
            addView(subtext, ui.blockParams())
        }
        column.addView(hero)

        val approvals = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams()
        }
        column.addView(approvals)

        val pauseButton = ui.pill("", PillStyle.SECONDARY) { togglePauseSwitch() }
        val helloButton = ui.pill(tr("Sag Hallo", "Say Hi"), PillStyle.PRIMARY) { sayHello() }
        column.addView(ui.row(helloButton, pauseButton).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = ui.dp(16)
        })

        val orderInput = styledInput(
            tr("Neuer Auftrag oder Frage an PAILA…", "New order or question for PAILA…"),
            minLinesCount = 2,
            maxLinesCount = 4
        )
        lateinit var sendOrderButton: Button
        sendOrderButton = ui.pill(tr("Senden", "Send"), PillStyle.PRIMARY) {
            submitOrder(orderInput.text.toString(), source = "app", inputToClear = orderInput, sendButton = sendOrderButton)
        }
        val micButton = ui.pill(tr("🎤 Sprache", "🎤 Voice"), PillStyle.SECONDARY) { launchVoiceOrder() }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Neuer Auftrag / Frag PAILA…", "New order / Ask PAILA…")))
            addView(orderInput, ui.blockParams(bottomMarginDp = 12))
            addView(ui.row(sendOrderButton, micButton).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
            })
        })

        val toggleOrdersLabel = ui.text(tr("Alle anzeigen", "Show all"), 13f, palette.accent, bold = true).apply {
            setPadding(ui.dp(8), ui.dp(4), ui.dp(4), ui.dp(8))
            setOnClickListener {
                showAllOrders = !showAllOrders
                refreshCurrentScreen()
                fetchOrders(force = true)
            }
        }
        val ordersHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 4)
            addView(
                ui.sectionLabel(tr("Deine Aufträge", "Your orders")),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(toggleOrdersLabel)
        }
        val ordersList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(ui.card().apply {
            addView(ordersHeader)
            addView(ordersList)
        })

        val activityList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Heute erledigt", "Today's moments")))
            addView(activityList)
        })

        return {
            val snap = readSnapshot()
            val state = PailaHumanFormatter.resolveCompanionState(snap.paused, snap.pending.size)
            val copy = PailaHumanFormatter.formatHeadline(state, locale)
            val mode = PailaHumanFormatter.formatModeLabel(snap.modeHint, snap.powerSave, locale)
            val battery = PailaHumanFormatter.formatBattery(snap.batteryPct, snap.charging, locale)

            modeChip.update("$mode · $battery")
            halo.state = state
            halo.contentDescription = copy.headline
            headline.update(copy.headline)
            headline.setTextColor(if (state == CompanionState.LIVE) palette.textPrimary else stateColor(state))
            subtext.update(
                if (snap.port <= 0 && !snap.paused) tr("Ich starte gerade meine Verbindung …", "I'm just starting my connection …")
                else copy.subtext
            )
            pauseButton.update(if (snap.paused) tr("▶  Weiter", "▶  Resume") else tr("❚❚  Pause", "❚❚  Pause"))
            renderIfChanged("pauseStyle", snap.paused.toString()) {
                ui.stylePill(pauseButton, if (snap.paused) PillStyle.ACCENT else PillStyle.SECONDARY)
            }
            ui.setPillEnabled(helloButton, !snap.paused)

            renderIfChanged("approvals", snap.pending.joinToString(",") { it.id }) {
                approvals.removeAllViews()
                snap.pending.forEach { approvals.addView(buildApprovalCard(it)) }
            }
            renderOrdersSummary(ordersList, toggleOrdersLabel)
            renderActivity(activityList)
        }
    }

    private fun stateColor(state: CompanionState): Int = when (state) {
        CompanionState.LIVE -> palette.live
        CompanionState.WAITING_APPROVAL -> palette.amber
        CompanionState.PAUSED -> palette.paused
    }

    private fun buildApprovalCard(req: ApprovalRequest): LinearLayout {
        val formatted = PailaHumanFormatter.formatApprovalPrompt(req.toolName, req.argsSummary, req.source, locale)
        val card = ui.card(borderColor = if (formatted.isUntrustedWarning) palette.amber else palette.accent)
        var detail = formatted.detail
        if (formatted.isUntrustedWarning) {
            val caution = PailaHumanFormatter.untrustedCautionNote(locale)
            card.addView(ui.banner("⚠  $caution"))
            detail = detail.removePrefix(caution).trim()
        }
        card.addView(ui.text(formatted.title, 19f, bold = true), ui.blockParams(bottomMarginDp = 6))
        if (detail.isNotBlank()) {
            card.addView(ui.text(detail, 15f, palette.textMuted), ui.blockParams(bottomMarginDp = 14))
        }
        val approve = ui.pill(formatted.approveLabel, PillStyle.PRIMARY) { decideApproval(req.id, approve = true) }
        val deny = ui.pill(formatted.denyLabel, PillStyle.SECONDARY) { decideApproval(req.id, approve = false) }
        card.addView(ui.row(approve, deny).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
        })
        return card
    }

    private fun decideApproval(approvalId: String, approve: Boolean) {
        val gate = PailaBridgeService.activePolicyGate
        if (gate == null) {
            toast(tr("Ich starte noch — bitte gleich nochmal.", "Still starting up — please try again in a moment."))
            return
        }
        val (_, token) = gate.decide(approvalId, approve)
        when {
            approve && token != null -> {
                copySensitiveClip("PAILA Approval Token", token)
                toast(tr("Freigegeben — Freigabe-Code kopiert.", "Approved — approval code copied."))
            }
            approve -> toast(tr("Diese Anfrage ist leider abgelaufen.", "This request has already expired."))
            else -> toast(tr("Abgelehnt — ich mache das nicht.", "Declined — I won't do it."))
        }
        refreshCurrentScreen()
    }

    private fun renderActivity(container: LinearLayout) {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val entries = PailaBridgeService.recentActivity()
            .filter { Instant.ofEpochMilli(it.timestampMs).atZone(zone).toLocalDate() == today }
            .take(MAX_ACTIVITY_LINES)
        val timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault())
        val formatted = entries.map { entry -> timeFormat.format(Date(entry.timestampMs)) to entry }
        val signature = locale.name + formatted.joinToString("|") { (time, e) -> "$time:${e.toolName}:${e.ok}" }
        renderIfChanged("activity", signature) {
            container.removeAllViews()
            if (formatted.isEmpty()) {
                container.addView(ui.text(tr("Noch keine Aktionen — alles ruhig.", "Nothing yet — all calm."), 15f, palette.textMuted))
                return@renderIfChanged
            }
            formatted.forEach { (time, entry) ->
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = ui.blockParams(bottomMarginDp = 8)
                }
                line.addView(ui.text(time, 14f, palette.textMuted).apply {
                    minWidth = ui.dp(56)
                    setPadding(0, 0, ui.dp(10), 0)
                })
                line.addView(
                    ui.text(
                        (if (entry.ok) "✓  " else "!  ") + PailaHumanFormatter.formatActivityLabel(entry.toolName, entry.ok, locale),
                        15f,
                        if (entry.ok) palette.textPrimary else palette.amber
                    ),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                container.addView(line)
            }
        }
    }

    private fun sayHello() {
        if (isPaused()) {
            toast(tr("Ich bin pausiert — tippe zuerst auf „Weiter“.", "I'm paused — tap “Resume” first."))
            return
        }
        val media = PailaBridgeService.activeMediaProvider
        if (media == null) {
            toast(tr("Ich starte noch — bitte gleich nochmal.", "Still starting up — please try again in a moment."))
            return
        }
        val greeting = tr(
            "Hallo! Ich bin PAILA. Ich bin wach und für dich da.",
            "Hi! I'm PAILA. I'm awake and here for you."
        )
        val result = media.speak(greeting, javaLocale())
        if (result.optBoolean("ok")) {
            toast(tr("PAILA sagt Hallo 👋", "PAILA says hi 👋"))
        } else {
            toast(tr("Meine Stimme ist noch nicht bereit — versuch es gleich nochmal.", "My voice isn't ready yet — try again in a moment."))
        }
    }

    // ---------------------------------------------------------------------------------------
    // Mode 1 — 3-step Welcome Wizard
    // ---------------------------------------------------------------------------------------

    private fun buildWizard(column: LinearLayout): () -> Unit {
        column.addView(ui.chip(tr("Schritt $wizardStep von $WIZARD_STEPS", "Step $wizardStep of $WIZARD_STEPS"), palette.accent).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ui.dp(10)
            }
        })
        column.addView(progressBar())

        return when (wizardStep) {
            1 -> buildWizardWelcome(column)
            2 -> buildWizardSenses(column)
            else -> buildWizardHello(column)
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
                bottomMargin = ui.dp(20)
            }
            for (i in 0 until childCount) {
                (getChildAt(i).layoutParams as LinearLayout.LayoutParams).height = barHeight
            }
        }
    }

    private fun wizardHeader(column: LinearLayout, title: String, body: String) {
        column.addView(ui.text(title, 26f, bold = true), ui.blockParams(bottomMarginDp = 10))
        column.addView(ui.text(body, 16f, palette.textMuted), ui.blockParams(bottomMarginDp = 20))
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
    }

    private fun buildWizardWelcome(column: LinearLayout): () -> Unit {
        column.addView(PailaHaloView(this).apply { palette = this@MainActivity.palette }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = ui.dp(20)
        })
        wizardHeader(
            column,
            tr("Willkommen bei PAILA", "Welcome to PAILA"),
            tr(
                "Schön, dass du da bist! Ich bin PAILA, deine persönliche Assistentin. Ich wohne auf diesem " +
                    "eigenen Telefon, das nur für mich da ist — dein privates Handy bleibt unberührt. " +
                    "Heikle Schritte mache ich nie ohne dein OK.",
                "Lovely to meet you! I'm PAILA, your personal assistant. I live on this dedicated phone " +
                    "that's just for me — your own phone stays untouched. I never take sensitive steps without your OK."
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
        card.addView(ui.text(
            tr(
                "Papier-Modus ist ruhig und kontrastreich — ideal für E-Ink-Geräte wie Boox und für Tageslicht.",
                "Paper mode is calm and high-contrast — ideal for E-Ink devices like Boox and for daylight."
            ),
            14f,
            palette.textMuted
        ))
        column.addView(card)

        wizardNav(column, ui.pill(tr("Weiter →", "Next →"), PillStyle.PRIMARY) { goToWizardStep(2) })
        return {}
    }

    private fun buildWizardSenses(column: LinearLayout): () -> Unit {
        wizardHeader(
            column,
            tr("Sinne verbinden", "Connect my senses"),
            tr(
                "Damit ich dir wirklich helfen kann, brauche ich ein paar Zugänge. Alles bleibt auf diesem " +
                    "Telefon, und für Heikles frage ich dich immer zuerst.",
                "To truly help you I need a few kinds of access. Everything stays on this phone, " +
                    "and I always ask you first before anything sensitive."
            )
        )
        if (deviceOwnerController.isDeviceOwner() && deviceOwnerController.missingRuntimePermissions().isNotEmpty()) {
            // Device Owner can grant runtime permissions itself; idempotent with the provisioning-time apply.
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

    private fun readinessItems(): List<CheckItem> {
        val isDeviceOwner = deviceOwnerController.isDeviceOwner()
        val total = deviceOwnerController.applicableRuntimePermissions().size
        val missing = deviceOwnerController.missingRuntimePermissions()
        val granted = total - missing.size
        return listOf(
            CheckItem(
                done = isDeviceOwner,
                optional = true,
                title = tr("Eigenes PAILA-Telefon (Device Owner)", "Dedicated PAILA phone (Device Owner)"),
                explanation = if (isDeviceOwner) {
                    tr("Perfekt — ich verwalte dieses Telefon selbst und habe mir das Nötige schon eingerichtet.",
                        "Perfect — I manage this phone myself and already set up what I need.")
                } else {
                    tr("Optional: Mit der QR-Einrichtung nach dem Zurücksetzen richte ich mich ganz allein ein. Es geht auch ohne.",
                        "Optional: with QR setup after a factory reset I configure everything myself. It works without, too.")
                },
                actionLabel = null,
                action = null
            ),
            CheckItem(
                done = isNotificationAccessGranted(),
                optional = false,
                title = tr("Benachrichtigungen", "Notifications"),
                explanation = tr("Damit ich Nachrichten sehe und auf deinen Wunsch antworten kann.",
                    "So I can see messages and reply when you want me to."),
                actionLabel = tr("Zugriff erlauben", "Allow access"),
                action = { openSystemSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }
            ),
            CheckItem(
                done = isAccessibilityEnabled(),
                optional = false,
                title = tr("Bedienhilfe", "Accessibility helper"),
                explanation = tr("Damit ich Apps für dich bedienen kann — heikle Apps nur mit deinem OK.",
                    "So I can operate apps for you — sensitive apps only with your OK."),
                actionLabel = tr("Bedienhilfe aktivieren", "Turn on helper"),
                action = { openSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
            ),
            CheckItem(
                done = missing.isEmpty(),
                optional = false,
                title = tr("Telefon, SMS, Standort, Kamera & Mikrofon", "Phone, SMS, location, camera & mic"),
                explanation = when {
                    missing.isEmpty() && isDeviceOwner ->
                        tr("Automatisch erteilt ($granted/$total).", "Granted automatically ($granted/$total).")
                    missing.isEmpty() -> tr("Alles erlaubt ($granted/$total).", "All allowed ($granted/$total).")
                    else -> tr("Noch ${missing.size} von $total offen.", "${missing.size} of $total still open.")
                },
                actionLabel = if (isDeviceOwner) tr("Automatisch erteilen", "Grant automatically") else tr("Erlauben", "Allow"),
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

    private fun buildWizardHello(column: LinearLayout): () -> Unit {
        column.addView(PailaHaloView(this).apply { palette = this@MainActivity.palette }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = ui.dp(20)
        })
        wizardHeader(
            column,
            tr("Sag Hallo & los geht's", "Say hi & let's go"),
            tr(
                "Tippe auf „Hallo PAILA testen“ und hör mir kurz zu. Danach zeige ich dir meine ruhige Live-Ansicht — " +
                    "dort siehst du, was ich tue, und kannst mich jederzeit pausieren.",
                "Tap “Test hello PAILA” and listen for a moment. Then I'll show you my calm live view — " +
                    "where you can see what I'm doing and pause me any time."
            )
        )
        column.addView(ui.pill(tr("Hallo PAILA testen", "Test hello PAILA"), PillStyle.SECONDARY) { sayHello() }, ui.blockParams(bottomMarginDp = 12))
        wizardNav(column, ui.pill(tr("Fertig — Live-Ansicht öffnen", "Done — open live view"), PillStyle.PRIMARY) {
            PailaTheme.setOnboardingCompleted(this)
            wizardOpenedFromSettings = false
            showScreen(Screen.FACE)
        })
        return {}
    }

    // ---------------------------------------------------------------------------------------
    // Mode 3 — Settings & Developer sheet
    // ---------------------------------------------------------------------------------------

    private fun buildSettings(column: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { showScreen(Screen.FACE) }
        column.addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = ui.dp(16)
        })
        column.addView(ui.text(tr("⚙ Einstellungen & Technik", "⚙ Settings & tech"), 24f, bold = true), ui.blockParams(bottomMarginDp = 16))

        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Aussehen", "Look")))
            addView(themeChoiceRow(longLabels = false))
            addView(ui.sectionLabel(tr("Sprache", "Language")))
            addView(ui.choiceRow(
                listOf(PailaTheme.LANG_AUTO to "Auto", PailaTheme.LANG_DE to "DE", PailaTheme.LANG_EN to "EN"),
                PailaTheme.languagePreference(this@MainActivity)
            ) {
                PailaTheme.setLanguagePreference(this@MainActivity, it)
                render()
            })
            addView(ui.pill(tr("Einrichtung erneut öffnen", "Reopen setup"), PillStyle.SECONDARY) { openWizard(fromSettings = true) })
        })

        val ownerStatus = ui.text("", 15f, palette.textMuted)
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
            addView(ownerStatus, ui.blockParams(bottomMarginDp = 12))
            addView(kioskButton, ui.blockParams(bottomMarginDp = 10))
            addView(policyButton, ui.blockParams(bottomMarginDp = 10))
            addView(releaseButton)
        })

        val senseStatus = ui.text("", 15f, palette.textMuted)
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Sinne & Berechtigungen", "Senses & permissions")))
            addView(senseStatus, ui.blockParams(bottomMarginDp = 12))
            addView(ui.pill(tr("Benachrichtigungszugriff", "Notification access"), PillStyle.SECONDARY) {
                openSystemSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }, ui.blockParams(bottomMarginDp = 10))
            addView(ui.pill(tr("Bedienungshilfen", "Accessibility settings"), PillStyle.SECONDARY) {
                openSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            })
        })

        val endpoint = ui.text("", 15f, palette.textPrimary).apply { setTextIsSelectable(true) }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Technik", "Developer")))
            addView(endpoint, ui.blockParams(bottomMarginDp = 12))
            addView(ui.pill(tr("Bridge-Token kopieren", "Copy Bridge Token"), PillStyle.SECONDARY) {
                copyPrefToken(PailaBridgeService.KEY_BRIDGE_TOKEN, "Bridge token")
            }, ui.blockParams(bottomMarginDp = 10))
            addView(ui.pill(tr("Owner-Token kopieren", "Copy Owner Token"), PillStyle.SECONDARY) {
                copyPrefToken(PailaBridgeService.KEY_OWNER_TOKEN, "Owner token")
            })
        })

        val assistantStatusView = ui.text("", 15f, palette.textMuted)
        val telegramStatusView = ui.text("", 15f, palette.textPrimary)
        val telegramTokenInput = styledInput(
            tr("@BotFather Token einfügen…", "Paste @BotFather token…"),
            minLinesCount = 1,
            maxLinesCount = 1,
            singleLine = true
        )
        lateinit var telegramSaveButton: Button
        telegramSaveButton = ui.pill(tr("Telegram speichern", "Save Telegram"), PillStyle.PRIMARY) {
            saveTelegramToken(telegramTokenInput, telegramSaveButton)
        }
        val telegramCopyLinkButton = ui.pill(tr("Kopplungs-Link kopieren", "Copy pairing link"), PillStyle.SECONDARY) {
            val link = cachedSetupStatus?.telegramPairingUrl.orEmpty()
            if (link.isNotBlank()) {
                copySensitiveClip("PAILA Telegram link", link)
                toast(tr("Kopplungs-Link kopiert.", "Pairing link copied."))
            }
        }
        val geminiKeyInput = styledInput(
            tr("Gemini API-Key (optional, ohne agy)…", "Gemini API key (optional, no agy)…"),
            minLinesCount = 1,
            maxLinesCount = 1,
            singleLine = true
        )
        lateinit var geminiSaveButton: Button
        geminiSaveButton = ui.pill(tr("API-Key speichern", "Save API Key"), PillStyle.SECONDARY) {
            saveGeminiApiKey(geminiKeyInput, geminiSaveButton)
        }
        val supportStatusView = ui.text("", 14f, palette.textMuted)

        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Assistent, Telegram & Support", "Assistant, Telegram & support")))
            addView(assistantStatusView, ui.blockParams(bottomMarginDp = 12))
            addView(ui.pill(tr("Bootstrap-Befehl kopieren", "Copy bootstrap command"), PillStyle.SECONDARY) {
                copyBootstrapCommand()
            }, ui.blockParams(bottomMarginDp = 10))
            addView(ui.pill(tr("Termux / agy öffnen", "Open Termux / agy"), PillStyle.SECONDARY) {
                if (!SetupCompanionHelper.launchPackage(this@MainActivity, SetupCompanionHelper.PKG_TERMUX)) {
                    toast(tr("Termux ist noch nicht installiert.", "Termux is not installed yet."))
                }
            }, ui.blockParams(bottomMarginDp = 14))

            addView(ui.sectionLabel(tr("KI-Backend (ohne agy)", "AI backend (no agy)")))
            addView(geminiKeyInput, ui.blockParams(bottomMarginDp = 10))
            addView(geminiSaveButton, ui.blockParams(bottomMarginDp = 14))

            addView(ui.sectionLabel("Telegram Bot"))
            addView(telegramStatusView, ui.blockParams(bottomMarginDp = 10))
            addView(telegramCopyLinkButton, ui.blockParams(bottomMarginDp = 10))
            addView(telegramTokenInput, ui.blockParams(bottomMarginDp = 10))
            addView(telegramSaveButton, ui.blockParams(bottomMarginDp = 14))

            addView(ui.sectionLabel(tr("Fernwartung (Support-Tunnel)", "Remote support (Support tunnel)")))
            addView(supportStatusView, ui.blockParams(bottomMarginDp = 10))
            addView(ui.pill(tr("Support-Tunnel starten", "Start support tunnel"), PillStyle.SECONDARY) {
                if (!SetupCompanionHelper.startSupportTunnel(this@MainActivity)) {
                    toast(tr("Support-Tunnel (ch.heuscher.adbtunnel) ist nicht installiert.", "Support tunnel (ch.heuscher.adbtunnel) is not installed."))
                }
            })
        })

        return {
            val snap = readSnapshot()
            ownerStatus.update(
                if (snap.isDeviceOwner) {
                    tr("Aktiv — PAILA verwaltet dieses Telefon.", "Active — PAILA manages this phone.")
                } else {
                    tr("Nicht eingerichtet. Lock-Task und Richtlinien brauchen die QR-Einrichtung.",
                        "Not provisioned. Lock-Task and policies need QR setup.")
                }
            )
            kioskButton.update(
                if (snap.kioskRequested) tr("Live-Vollbild (Lock-Task) beenden", "Exit Live-Face Lock-Task")
                else tr("Live-Vollbild (Lock-Task) starten", "Enter Live-Face Lock-Task")
            )
            ui.setPillEnabled(kioskButton, snap.isDeviceOwner)
            ui.setPillEnabled(policyButton, snap.isDeviceOwner)
            ui.setPillEnabled(releaseButton, snap.isDeviceOwner)
            if (!snap.isDeviceOwner) {
                releaseArmed = false
                releaseButton.update(tr("Device Owner freigeben", "Release Device Owner"))
            }

            val on = tr("verbunden", "connected")
            val off = tr("nicht aktiv", "not enabled")
            senseStatus.update(
                tr("Benachrichtigungen: ", "Notifications: ") + (if (isNotificationAccessGranted()) on else off) + "\n" +
                    tr("Bedienhilfe: ", "Accessibility: ") + (if (isAccessibilityEnabled()) on else off)
            )
            endpoint.update(
                "Endpoint: " + if (snap.port > 0) "http://127.0.0.1:${snap.port}/mcp" else tr("startet …", "starting …")
            )

            val hasTts = SetupCompanionHelper.hasTtsEngine(this)
            val hasTermux = SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_TERMUX)
            val hasTermuxBoot = SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_TERMUX_BOOT)
            val hasSupportTunnel = SetupCompanionHelper.isPackageInstalled(this, SetupCompanionHelper.PKG_ADB_TUNNEL)
            val setup = cachedSetupStatus
            val yes = "✓"
            val no = "✗"
            val brainOk = setup?.reachable == true
            assistantStatusView.update(
                listOf(
                    tr("Offline-Stimme (TTS): ", "Offline voice (TTS): ") + (if (hasTts) yes else no),
                    "Termux: " + (if (hasTermux) yes else no) + "  ·  Termux:Boot: " + (if (hasTermuxBoot) yes else no),
                    tr("Brain-API (127.0.0.1:8780): ", "Brain API (127.0.0.1:8780): ") + when {
                        setup == null -> tr("prüfe …", "checking …")
                        brainOk -> yes
                        else -> no
                    },
                    "agy CLI: " + (if (setup?.agyInstalled == true) yes else no) +
                        "  ·  Login: " + (if (setup?.agyLoggedIn == true) yes else no),
                    tr("API-Fallback (Gemini): ", "API fallback (Gemini): ") +
                        (if (setup?.llmConfigured == true) yes else no) +
                        if (!setup?.runnerActive.isNullOrBlank()) tr("  ·  Aktiv: ", "  ·  Active: ") + setup?.runnerActive else ""
                ).joinToString("\n")
            )
            val pairingUrl = setup?.telegramPairingUrl.orEmpty()
            telegramCopyLinkButton.visibility = if (pairingUrl.isNotBlank() && setup?.telegramPaired != true) {
                View.VISIBLE
            } else {
                View.GONE
            }
            telegramStatusView.update(
                when {
                    setup == null -> tr("Status wird geprüft…", "Checking status…")
                    !setup.reachable -> tr("Nicht erreichbar (Brain-API starten).", "Unreachable (start Brain API).")
                    setup.telegramPaired -> tr("Verbunden ✓", "Connected ✓")
                    setup.telegramConfigured && pairingUrl.isNotBlank() ->
                        tr("Link: $pairingUrl\nCode: ${setup.telegramPairingCode}", "Link: $pairingUrl\nCode: ${setup.telegramPairingCode}")
                    setup.telegramConfigured && setup.telegramPairingCode.isNotBlank() ->
                        tr("Kopplungscode: ${setup.telegramPairingCode}", "Pairing code: ${setup.telegramPairingCode}")
                    setup.telegramConfigured -> tr("Eingerichtet (warte auf Kopplung).", "Configured (waiting for pairing).")
                    else -> tr("Nicht eingerichtet.", "Not configured.")
                }
            )
            supportStatusView.update(
                if (hasSupportTunnel) {
                    tr("Support-Tunnel installiert ✓ (ch.heuscher.adbtunnel)", "Support tunnel installed ✓ (ch.heuscher.adbtunnel)")
                } else {
                    tr("Nicht installiert (optional: ch.heuscher.adbtunnel).", "Not installed (optional: ch.heuscher.adbtunnel).")
                }
            )
        }
    }

    private fun themeChoiceRow(longLabels: Boolean): LinearLayout {
        val options = listOf(
            PailaTheme.THEME_AUTO to "Auto",
            PailaTheme.THEME_PAPER to if (longLabels) tr("Papier-Modus", "Paper mode") else tr("Papier", "Paper"),
            PailaTheme.THEME_NIGHT to if (longLabels) tr("Nacht-Modus", "Night mode") else tr("Nacht", "Night")
        )
        return ui.choiceRow(options, PailaTheme.themePreference(this)) {
            PailaTheme.setThemePreference(this, it)
            render()
        }
    }

    // ---------------------------------------------------------------------------------------
    // State & actions
    // ---------------------------------------------------------------------------------------

    private fun isPaused(): Boolean =
        PailaBridgeService.activePolicyGate?.paused ?: prefs.getBoolean(PailaBridgeService.KEY_PAUSED, false)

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
        gate?.paused = nextPaused
        prefs.edit().putBoolean(PailaBridgeService.KEY_PAUSED, nextPaused).apply()
        toast(
            if (nextPaused) tr("Pausiert — ich führe nichts aus.", "Paused — I won't act on anything.")
            else tr("Ich bin wieder für dich da.", "I'm back for you.")
        )
        refreshCurrentScreen()
    }

    private fun applyDeviceOwnerPolicies() {
        val res = deviceOwnerController.applyManagedPolicies()
        toast(
            if (res.optBoolean("ok")) {
                tr("Richtlinien angewendet (${res.optInt("grantedPermissionsCount")} Berechtigungen).",
                    "Policies applied (${res.optInt("grantedPermissionsCount")} permissions granted).")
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
            toast(tr("Tippe nochmal, um Device Owner auf diesem Gerät zu entfernen.",
                "Tap again to remove Device Owner on this device."))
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
            toast(tr("Lock-Task braucht die Device-Owner-QR-Einrichtung.", "Lock-Task requires Device-Owner QR setup."))
            return
        }
        val current = prefs.getBoolean(DeviceOwnerController.KEY_KIOSK_REQUESTED, PailaBridgeService.kioskModeRequested)
        val next = !current
        if (next) {
            deviceOwnerController.applyManagedPolicies()
        }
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
            if (requested && !inLockTask) {
                startLockTask()
            } else if (!requested && inLockTask) {
                stopLockTask()
            }
        } catch (_: Exception) {
        }
    }

    private fun copyPrefToken(key: String, label: String) {
        val token = PailaBridgeService.getOrCreateToken(prefs, key)
        copySensitiveClip(label, token)
        toast(tr("$label kopiert.", "$label copied to clipboard."))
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
    // Mode 4 — Order Detail & Companion Orders / Setup helpers
    // ---------------------------------------------------------------------------------------

    private fun buildOrderDetail(column: LinearLayout): () -> Unit {
        val back = ui.pill(tr("← Zurück", "← Back"), PillStyle.SECONDARY) { navigateBack() }
        val headerChip = ui.chip("")
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 16)
            addView(back)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(headerChip)
        }
        column.addView(topBar)

        val titleView = ui.text("", 21f, bold = true)
        val summaryView = ui.text("", 15f, palette.textPrimary)
        val promptView = ui.text("", 13f, palette.textMuted)
        column.addView(ui.card().apply {
            addView(titleView, ui.blockParams(bottomMarginDp = 10))
            addView(ui.sectionLabel(tr("Zusammenfassung", "Summary")))
            addView(summaryView, ui.blockParams(bottomMarginDp = 8))
            addView(promptView)
        })

        val stepsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Was PAILA gemacht hat", "What PAILA did")))
            addView(stepsContainer)
        })

        val messagesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val replyInput = styledInput(
            tr("Rückfrage oder Ergänzung…", "Follow-up question or note…"),
            minLinesCount = 2,
            maxLinesCount = 4
        )
        lateinit var replyButton: Button
        replyButton = ui.pill(tr("Nachfragen", "Send follow-up"), PillStyle.PRIMARY) {
            submitOrderReply(replyInput, replyButton)
        }
        column.addView(ui.card().apply {
            addView(ui.sectionLabel(tr("Verlauf & Rückfrage", "History & follow-up")))
            addView(messagesContainer, ui.blockParams(bottomMarginDp = 12))
            addView(replyInput, ui.blockParams(bottomMarginDp = 10))
            addView(replyButton)
        })

        return {
            val order = selectedOrderDetail?.takeIf { it.id == selectedOrderId }
                ?: cachedOrders.firstOrNull { it.id == selectedOrderId }
            if (order == null) {
                headerChip.update(tr("Lädt…", "Loading…"))
                titleView.update(tr("Auftrag wird geladen…", "Loading order…"))
                summaryView.update(tr("Verbinde mit PAILA Brain…", "Connecting to PAILA Brain…"))
                promptView.visibility = View.GONE
            } else {
                val (statusLabel, statusColor) = formatOrderStatus(order.status)
                val sourceLabel = formatOrderSource(order.source)
                headerChip.update("$sourceLabel · $statusLabel")
                headerChip.setTextColor(statusColor)
                titleView.update(order.title.ifBlank { tr("Auftrag", "Order") })
                summaryView.update(
                    order.summary.ifBlank { tr("Wird bearbeitet…", "In progress…") }
                )
                if (order.prompt.isNotBlank() && order.prompt != order.summary) {
                    promptView.visibility = View.VISIBLE
                    promptView.update("${tr("Auftrag", "Request")}: ${order.prompt}")
                } else {
                    promptView.visibility = View.GONE
                }
                renderOrderSteps(stepsContainer, order.steps)
                renderOrderMessages(messagesContainer, order.messages)
            }
        }
    }

    private fun renderOrdersSummary(container: LinearLayout, toggleLabel: TextView) {
        val visibleOrders = if (showAllOrders) cachedOrders else cachedOrders.take(MAX_VISIBLE_ORDERS)
        val toggleText = when {
            cachedOrders.size <= MAX_VISIBLE_ORDERS && !showAllOrders -> tr("Alle anzeigen", "Show all")
            showAllOrders -> tr("Nur 3 zeigen", "Show 3")
            else -> tr("Alle anzeigen (${cachedOrders.size})", "Show all (${cachedOrders.size})")
        }
        toggleLabel.update(toggleText)
        val signature = buildString {
            append(locale.name).append('|').append(showAllOrders).append('|')
            visibleOrders.forEach { o ->
                append(o.id).append(':').append(o.status).append(':').append(o.updatedAt)
                    .append(':').append(o.title).append(':').append(o.summary).append(':').append(o.source).append('|')
            }
        }
        renderIfChanged("orders", signature) {
            container.removeAllViews()
            if (visibleOrders.isEmpty()) {
                container.addView(
                    ui.text(
                        tr("Noch keine Aufträge — schreib PAILA oben etwas.", "No orders yet — write something to PAILA above."),
                        15f,
                        palette.textMuted
                    )
                )
                return@renderIfChanged
            }
            visibleOrders.forEachIndexed { index, order ->
                val bottomGap = if (index == visibleOrders.lastIndex) 0 else 10
                container.addView(buildOrderSummaryRow(order, bottomGap))
            }
        }
    }

    private fun buildOrderSummaryRow(order: PailaOrder, bottomMarginDp: Int): LinearLayout {
        val strokePx = ui.dp(if (palette.animate) 1 else 2)
        val rowCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PailaTheme.roundedBox(palette.bg, palette.cardBorder, strokePx, ui.dp(14).toFloat())
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
            layoutParams = ui.blockParams(bottomMarginDp = bottomMarginDp)
            isClickable = true
            isFocusable = true
            setOnClickListener {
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
        val titleView = ui.text(order.title.ifBlank { tr("Auftrag", "Order") }, 16f, bold = true).apply {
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

        val sourceLabel = formatOrderSource(order.source)
        val timeText = if (order.updatedAt > 0L) " · ${formatShortTime(order.updatedAt)}" else ""
        rowCard.addView(ui.text("$sourceLabel$timeText", 12f, palette.textMuted), ui.blockParams(bottomMarginDp = 4))

        val preview = order.summary.ifBlank { order.prompt }
        if (preview.isNotBlank()) {
            rowCard.addView(ui.text(preview, 14f, palette.textMuted).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        return rowCard
    }

    private fun renderOrderSteps(container: LinearLayout, steps: List<OrderStep>) {
        val signature = buildString {
            append(locale.name).append('|')
            steps.forEach { append(it.ts).append(':').append(it.ok).append(':').append(it.label).append('|') }
        }
        renderIfChanged("detail_steps", signature) {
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
                val icon = if (step.ok) "✓" else "✗"
                val iconColor = if (step.ok) palette.live else coralColor()
                val timeStr = if (step.ts > 0L) formatShortTime(step.ts) else "—"
                line.addView(ui.text(icon, 15f, iconColor, bold = true).apply { minWidth = ui.dp(24) })
                line.addView(ui.text(timeStr, 13f, palette.textMuted).apply {
                    minWidth = ui.dp(54)
                    setPadding(0, 0, ui.dp(8), 0)
                })
                line.addView(
                    ui.text(step.label, 14f, palette.textPrimary),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                container.addView(line)
            }
        }
    }

    private fun renderOrderMessages(container: LinearLayout, messages: List<OrderMessage>) {
        val signature = buildString {
            append(locale.name).append('|')
            messages.forEach { append(it.ts).append(':').append(it.role).append(':').append(it.text).append('|') }
        }
        renderIfChanged("detail_messages", signature) {
            container.removeAllViews()
            if (messages.isEmpty()) {
                container.addView(ui.text(tr("Noch keine Rückfragen.", "No follow-up messages yet."), 14f, palette.textMuted))
                return@renderIfChanged
            }
            val strokePx = ui.dp(if (palette.animate) 1 else 2)
            messages.forEachIndexed { index, msg ->
                val isUser = msg.role.equals("user", ignoreCase = true)
                val border = if (isUser) palette.accent else palette.cardBorder
                val bubble = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = PailaTheme.roundedBox(palette.bg, border, strokePx, ui.dp(12).toFloat())
                    setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                    layoutParams = ui.blockParams(bottomMarginDp = if (index == messages.lastIndex) 0 else 8)
                }
                val who = if (isUser) tr("Du", "You") else "PAILA"
                val timeStr = if (msg.ts > 0L) " · ${formatShortTime(msg.ts)}" else ""
                bubble.addView(ui.text("$who$timeStr", 12f, if (isUser) palette.accent else palette.textMuted, bold = true), ui.blockParams(bottomMarginDp = 4))
                bubble.addView(ui.text(msg.text, 14f, palette.textPrimary))
                container.addView(bubble)
            }
        }
    }

    private fun styledInput(
        hintText: String,
        minLinesCount: Int = 1,
        maxLinesCount: Int = 4,
        singleLine: Boolean = false
    ): EditText = EditText(this).apply {
        val strokePx = ui.dp(if (palette.animate) 1 else 2)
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

    private fun submitOrder(rawText: String, source: String, inputToClear: EditText?, sendButton: Button?) {
        val text = rawText.trim()
        if (text.isEmpty()) {
            toast(tr("Bitte zuerst etwas eingeben.", "Please enter a request first."))
            return
        }
        sendButton?.let { ui.setPillEnabled(it, false) }
        orderApiClient.createOrderAsync(text, source) { created ->
            sendButton?.let { ui.setPillEnabled(it, true) }
            if (isFinishing || isDestroyed) return@createOrderAsync
            if (created != null) {
                inputToClear?.setText("")
                upsertCachedOrder(created)
                toast(tr("Auftrag an PAILA gesendet.", "Order sent to PAILA."))
                refreshCurrentScreen()
                fetchOrders(force = true)
            } else {
                toast(tr("PAILA Brain nicht erreichbar (127.0.0.1:8780).", "PAILA Brain not reachable (127.0.0.1:8780)."))
            }
        }
    }

    private fun submitOrderReply(input: EditText, replyButton: Button) {
        val id = selectedOrderId ?: return
        val text = input.text.toString().trim()
        if (text.isEmpty()) {
            toast(tr("Bitte zuerst eine Rückfrage eingeben.", "Please enter a follow-up first."))
            return
        }
        ui.setPillEnabled(replyButton, false)
        orderApiClient.replyOrderAsync(id, text) { updated ->
            ui.setPillEnabled(replyButton, true)
            if (isFinishing || isDestroyed) return@replyOrderAsync
            if (updated != null) {
                input.setText("")
                upsertCachedOrder(updated)
                if (updated.id == selectedOrderId) selectedOrderDetail = updated
                toast(tr("Nachfrage gesendet.", "Follow-up sent."))
                refreshCurrentScreen()
            } else {
                toast(tr("Antwort konnte nicht gesendet werden.", "Couldn't send follow-up."))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun launchVoiceOrder() {
        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (locale == UiLocale.DE) "de-DE" else "en-US")
            putExtra(RecognizerIntent.EXTRA_PROMPT, tr("Sprich mit PAILA…", "Speak to PAILA…"))
        }
        try {
            startActivityForResult(speechIntent, REQUEST_SPEECH_RECOGNITION)
        } catch (_: ActivityNotFoundException) {
            toast(tr("Spracherkennung ist auf diesem Gerät nicht verfügbar.", "Voice recognition is not available on this device."))
        } catch (_: Exception) {
            toast(tr("Spracherkennung konnte nicht gestartet werden.", "Couldn't start voice recognition."))
        }
    }

    private fun saveTelegramToken(input: EditText, saveButton: Button) {
        val token = input.text.toString().trim()
        if (token.isEmpty()) {
            toast(tr("Bitte zuerst einen BotFather-Token eingeben.", "Please enter a BotFather token first."))
            return
        }
        ui.setPillEnabled(saveButton, false)
        orderApiClient.configureTelegramAsync(token) { status ->
            ui.setPillEnabled(saveButton, true)
            if (isFinishing || isDestroyed) return@configureTelegramAsync
            if (status != null) {
                input.setText("")
                toast(tr("Telegram-Konfiguration gespeichert.", "Telegram configuration saved."))
                fetchSetupStatus()
            } else {
                toast(tr("Telegram konnte nicht gespeichert werden (Brain-API prüfen).", "Couldn't save Telegram (check Brain API)."))
            }
        }
    }

    private fun saveGeminiApiKey(input: EditText, saveButton: Button) {
        val key = input.text.toString().trim()
        if (key.isEmpty()) {
            toast(tr("Bitte zuerst einen Gemini API-Key eingeben.", "Please enter a Gemini API key first."))
            return
        }
        ui.setPillEnabled(saveButton, false)
        orderApiClient.configureLlmAsync(key, "gemini") { status ->
            ui.setPillEnabled(saveButton, true)
            if (isFinishing || isDestroyed) return@configureLlmAsync
            if (status != null) {
                input.setText("")
                toast(tr("API-Key gespeichert.", "API key saved."))
                fetchSetupStatus()
            } else {
                toast(tr("API-Key konnte nicht gespeichert werden (Brain-API prüfen).", "Couldn't save API key (check Brain API)."))
            }
        }
    }

    private fun copyBootstrapCommand() {
        val token = getSharedPreferences(PailaBridgeService.PREFS_NAME, MODE_PRIVATE)
            .getString(PailaBridgeService.KEY_BRIDGE_TOKEN, "")
            .orEmpty()
            .trim()
        if (token.isEmpty()) {
            toast(tr("Bridge-Token ist noch nicht bereit.", "Bridge token is not ready yet."))
            return
        }
        val escaped = token.replace("'", "'\\''")
        val cmd = "curl -fsSL https://raw.githubusercontent.com/paila-ch/paila/main/brain/scripts/bootstrap.sh | bash -s -- --bridge-token '$escaped' --start"
        copySensitiveClip("PAILA bootstrap", cmd)
        toast(tr("Bootstrap-Befehl kopiert — in Termux einfügen.", "Bootstrap command copied — paste in Termux."))
    }

    private fun startPolling() {
        pollHandler.removeCallbacks(pollRunnable)
        if (isActivityStarted && (screen == Screen.FACE || screen == Screen.ORDER_DETAIL)) {
            pollHandler.postDelayed(pollRunnable, ORDER_POLL_INTERVAL_MS)
        }
    }

    private fun stopPolling() {
        pollHandler.removeCallbacks(pollRunnable)
    }

    private fun refreshRemoteDataForScreen() {
        when (screen) {
            Screen.FACE -> fetchOrders(force = false)
            Screen.ORDER_DETAIL -> fetchSelectedOrderDetail()
            Screen.SETTINGS -> fetchSetupStatus()
            Screen.WIZARD -> {}
        }
    }

    private fun fetchOrders(force: Boolean = false) {
        if (orderPollInFlight && !force) return
        orderPollInFlight = true
        orderApiClient.listOrdersAsync(limit = 20) { orders ->
            orderPollInFlight = false
            if (isFinishing || isDestroyed) return@listOrdersAsync
            if (orders != null) {
                cachedOrders = orders
                if (screen == Screen.FACE) {
                    refreshCurrentScreen()
                }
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
                upsertCachedOrder(order)
                if (order.id == selectedOrderId) {
                    selectedOrderDetail = order
                }
                if (screen == Screen.ORDER_DETAIL) {
                    refreshCurrentScreen()
                }
            }
        }
    }

    private fun fetchSetupStatus() {
        if (setupPollInFlight) return
        setupPollInFlight = true
        orderApiClient.getSetupStatusAsync { status ->
            setupPollInFlight = false
            if (isFinishing || isDestroyed) return@getSetupStatusAsync
            cachedSetupStatus = status
            if (screen == Screen.SETTINGS) {
                refreshCurrentScreen()
            }
        }
    }

    private fun upsertCachedOrder(order: PailaOrder) {
        val next = cachedOrders.toMutableList()
        val idx = next.indexOfFirst { it.id == order.id }
        if (idx >= 0) {
            next[idx] = order
        } else {
            next.add(0, order)
        }
        cachedOrders = next
    }

    private fun coralColor(): Int =
        if (palette.isDark) Color.parseColor("#F87171") else Color.parseColor("#DC2626")

    private fun formatOrderStatus(status: String): Pair<String, Int> = when (status.trim().lowercase()) {
        "done", "completed", "ok", "success" ->
            tr("Erledigt ✓", "Done ✓") to palette.live
        "running", "in_progress", "processing", "pending", "queued" ->
            tr("Läuft…", "Running…") to palette.accent
        "waiting_approval", "awaiting_approval", "waiting", "needs_input" ->
            tr("Wartet auf OK ⏳", "Waiting for OK ⏳") to palette.amber
        "error", "failed", "denied", "cancelled" ->
            tr("Fehler", "Error") to coralColor()
        else -> status.ifBlank { tr("Offen", "Open") } to palette.textMuted
    }

    private fun formatOrderSource(source: String): String = when (source.trim().lowercase()) {
        "voice" -> tr("Sprache", "Voice")
        "telegram" -> "Telegram"
        else -> "App"
    }

    private fun formatShortTime(tsMs: Long): String =
        DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault()).format(Date(tsMs))

    private companion object {
        const val WIZARD_STEPS = 3
        const val MAX_ACTIVITY_LINES = 5
        const val MAX_VISIBLE_ORDERS = 3
        const val ORDER_POLL_INTERVAL_MS = 4000L
        const val REQUEST_RUNTIME_PERMISSIONS = 4201
        const val REQUEST_SPEECH_RECOGNITION = 4202
        const val STATE_SCREEN = "paila_screen"
        const val STATE_WIZARD_STEP = "paila_wizard_step"
        const val STATE_WIZARD_FROM_SETTINGS = "paila_wizard_from_settings"
        const val STATE_SELECTED_ORDER_ID = "paila_selected_order_id"
        const val STATE_SHOW_ALL_ORDERS = "paila_show_all_orders"
    }
}
