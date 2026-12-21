package io.paila.bridge.ui

import android.content.Context
import android.content.res.Configuration
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import io.paila.bridge.policy.ApprovalRequest
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Compact upcoming calendar event merged from own (primary) and shared calendars. */
data class UpcomingCalendarEvent(
    val id: String,
    val summary: String,
    val start: String,
    val end: String,
    val allDay: Boolean,
    val calendarName: String,
    val primary: Boolean
)

/** Immutable snapshot of live companion state consumed by [PailaFaceView]. */
data class FaceSnapshot(
    val state: CompanionState,
    val headline: String,
    val subtext: String,
    val modeLabel: String,
    val batteryLabel: String,
    val paused: Boolean,
    val bridgeReady: Boolean,
    val pendingApprovals: List<ApprovalRequest>,
    val pendingProposals: List<PailaProposal>,
    val isOrderBusy: Boolean,
    val voiceAvailable: Boolean,
    val isRecordingFace: Boolean,
    val isLiveVoiceActive: Boolean = false,
    val voiceUploadInFlight: Boolean,
    val isSpeakingTts: Boolean,
    val typeBoxExpanded: Boolean,
    val activeWhisper: String,
    val pinnedActions: List<PinnedAction>,
    val upcomingEvents: List<UpcomingCalendarEvent> = emptyList(),
    val lastReplyText: String = "",
    val recentCount: Int = 0,
    val pinnedNote: String = "",
    val brainReachable: Boolean = true,
    val internetReachable: Boolean = true
)

/** Callbacks connecting [PailaFaceView] back to Activity navigation, API calls, and shared builders. */
data class FaceCallbacks(
    val onOpenSettings: () -> Unit,
    val onOpenSupport: () -> Unit,
    val onWakeBrain: () -> Unit,
    val onTalk: () -> Unit,
    val onTypeTap: (EditText) -> Unit,
    val onSendText: (String, EditText, Button) -> Unit,
    val onAttachFile: () -> Unit,
    val onTogglePause: () -> Unit,
    val onSayHello: () -> Unit,
    val onStopSpeaking: () -> Unit,
    val onStopActiveOrder: () -> Unit = {},
    val onReplayLastAnswer: () -> Unit = {},
    val onSpeakPinnedNote: () -> Unit = {},
    val onOpenPinnedNote: () -> Unit = {},
    val onOpenAllToday: () -> Unit,
    val onPinnedActionTap: (PinnedAction) -> Unit,
    val onShowWhisper: (String) -> Unit,
    val onRenderAttachments: (LinearLayout, HorizontalScrollView) -> Unit,
    val onRenderToday: (LinearLayout, TextView) -> Unit,
    val onBuildApprovalCard: (ApprovalRequest) -> LinearLayout,
    val onBuildProposalCard: (PailaProposal) -> LinearLayout,
    val onStateColor: (CompanionState) -> Int,
    val onStyledChatInput: (String) -> EditText,
    val onCompactComposerButton: (String, String, Boolean, () -> Unit) -> Button,
    val onBindEnterToSend: (EditText, () -> Unit) -> Unit,
    val onHorizontalChipStrip: (LinearLayout, Int, Int) -> HorizontalScrollView,
    val onRenderIfChanged: (String, String, () -> Unit) -> Unit
)

/**
 * Builds the everyday PAILA Companion Face for either [UiProfile.STANDARD] (full companion hub)
 * or [UiProfile.SIMPLE] (calm senior / docked face with clock, halo, oversized Talk CTA,
 * up to 3 caregiver-pinned action pills, and long-press caregiver Settings gate).
 */
object PailaFaceView {

    fun build(
        context: Context,
        column: LinearLayout,
        ui: PailaWidgets,
        palette: PailaPalette,
        locale: UiLocale,
        profile: UiProfile,
        readSnapshot: () -> FaceSnapshot,
        callbacks: FaceCallbacks
    ): () -> Unit = when (profile) {
        UiProfile.SIMPLE -> buildSimple(context, column, ui, palette, locale, readSnapshot, callbacks)
        UiProfile.STANDARD -> buildStandard(context, column, ui, palette, locale, readSnapshot, callbacks)
    }

    private fun tr(locale: UiLocale, de: String, en: String): String =
        if (locale == UiLocale.DE) de else en

    private fun TextView.update(value: CharSequence) {
        if (text.toString() != value.toString()) text = value
    }

    private fun buildStandard(
        context: Context,
        column: LinearLayout,
        ui: PailaWidgets,
        palette: PailaPalette,
        locale: UiLocale,
        readSnapshot: () -> FaceSnapshot,
        callbacks: FaceCallbacks
    ): () -> Unit {
        val modeChip = ui.chip("")
        val settingsButton = ui.pill("⚙", PillStyle.QUIET) { callbacks.onOpenSettings() }.apply {
            contentDescription = tr(locale, "Einstellungen", "Settings")
            minWidth = ui.dp(56)
            minimumWidth = ui.dp(56)
            setPadding(ui.dp(10), 0, ui.dp(10), 0)
            textSize = 26f
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 14)
            addView(
                ui.text("PAILA", 24f, bold = true).apply { letterSpacing = 0.14f },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(modeChip)
            addView(settingsButton)
        }
        column.addView(topBar)

        // Full-screen Approval Takeover container (replaces hero + controls when approvals are pending)
        val approvalsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 14)
            visibility = View.GONE
        }
        column.addView(approvalsContainer)

        // Hero card
        val halo = PailaHaloView(context).apply { this.palette = palette }
        val headline = ui.text("", 22f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val subtext = ui.text("", 15f, palette.textMuted).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val whisperView = ui.text("", 14f, palette.accent).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        val wakeButton = ui.pill(tr(locale, "Aufwecken", "Wake up"), PillStyle.ACCENT) {
            callbacks.onWakeBrain()
        }.apply { visibility = View.GONE }

        val hero = ui.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(20), ui.dp(24), ui.dp(20), ui.dp(20))
            addView(
                halo,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = ui.dp(14)
                }
            )
            addView(headline, ui.blockParams(bottomMarginDp = 6))
            addView(subtext, ui.blockParams(bottomMarginDp = 8))
            addView(whisperView, ui.blockParams(bottomMarginDp = 6))
            addView(wakeButton, ui.blockParams(topMarginDp = 8, bottomMarginDp = 0))
        }
        column.addView(hero)

        // Everyday controls: Voice-first primary button + compact Type toggle + Pause
        val talkButton = ui.pill(tr(locale, "🎤  Sprich mit mir", "🎤  Talk to me"), PillStyle.PRIMARY) {
            callbacks.onTalk()
        }
        val orderInput = callbacks.onStyledChatInput(tr(locale, "Was soll ich für dich tun?", "What can I do for you?"))
        val faceAttachmentsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val faceAttachmentsScroll = callbacks.onHorizontalChipStrip(faceAttachmentsRow, 0, 8).apply {
            visibility = View.GONE
        }
        lateinit var sendOrderButton: Button
        val triggerFaceSend = {
            callbacks.onSendText(orderInput.text.toString(), orderInput, sendOrderButton)
        }
        callbacks.onBindEnterToSend(orderInput) { triggerFaceSend() }
        val facePlusBtn = callbacks.onCompactComposerButton("+", tr(locale, "Datei anhängen", "Attach file"), false) {
            callbacks.onAttachFile()
        }
        sendOrderButton = callbacks.onCompactComposerButton("↑", tr(locale, "Senden", "Send"), true) {
            triggerFaceSend()
        }
        val faceComposerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = ui.blockParams(bottomMarginDp = 8)
            addView(facePlusBtn, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { rightMargin = ui.dp(6) })
            addView(orderInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = ui.dp(6) })
            addView(sendOrderButton, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        }
        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        listOf(
            tr(locale, "📷 Foto", "📷 Photo") to tr(locale, "Mach ein Foto und beschreibe was du siehst.", "Take a photo and describe what you see."),
            tr(locale, "🎤 Zuhören", "🎤 Listen") to tr(locale, "Hör 5 Sekunden zu und sag mir was du hörst.", "Listen for 5 seconds and tell me what you hear."),
            tr(locale, "📧 Mails", "📧 Mail") to tr(locale, "Prüfe meine neuesten E-Mails.", "Check my latest emails."),
            tr(locale, "📅 Termine", "📅 Calendar") to tr(locale, "Was steht heute im Kalender?", "What is on my calendar today?")
        ).forEachIndexed { idx, (label, prompt) ->
            val chip = ui.chip(label).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
                isClickable = true
                setOnClickListener {
                    orderInput.setText(prompt)
                    orderInput.setSelection(prompt.length)
                }
            }
            quickRow.addView(
                chip,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = ui.dp(6)
                }
            )
        }
        val quickScroll = callbacks.onHorizontalChipStrip(quickRow, 0, 0)
        val typeCard = ui.card().apply {
            visibility = View.GONE
            addView(faceAttachmentsScroll)
            addView(faceComposerRow)
            addView(quickScroll)
        }
        val typeToggleButton = ui.pill(tr(locale, "⌨  Tippen", "⌨  Type"), PillStyle.SECONDARY) {
            callbacks.onTypeTap(orderInput)
        }
        val pauseButton = ui.pill("", PillStyle.QUIET) { callbacks.onTogglePause() }
        val faceStopSpeakingBtn = ui.pill(tr(locale, "⏹  Vorlesen stoppen", "⏹  Stop speaking"), PillStyle.ACCENT) {
            callbacks.onStopSpeaking()
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 10)
        }
        val controlsRow = ui.row(talkButton, typeToggleButton).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = ui.dp(10)
        }
        val everydayControls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(faceStopSpeakingBtn)
            layoutParams = ui.blockParams(bottomMarginDp = 12)
            addView(controlsRow)
        }
        everydayControls.addView(typeCard)
        val supportFrontButton = ui.pill(tr(locale, "Support", "Support"), PillStyle.QUIET) {
            callbacks.onOpenSupport()
        }
        everydayControls.addView(
            ui.row(
                ui.pill(tr(locale, "Sag Hallo", "Say Hi"), PillStyle.QUIET) { callbacks.onSayHello() },
                pauseButton,
                supportFrontButton
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
            }
        )
        column.addView(everydayControls)

        // Merged Today list (max 4 rows) + "All" paged screen
        val allLink = ui.text(tr(locale, "Alle →", "All →"), 14f, palette.accent, bold = true).apply {
            setPadding(ui.dp(10), ui.dp(4), ui.dp(4), ui.dp(6))
            setOnClickListener { callbacks.onOpenAllToday() }
        }
        val todayHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 6)
            addView(
                ui.sectionLabel(tr(locale, "Heute", "Today")),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(allLink)
        }
        val todayList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val todayCard = ui.card().apply {
            addView(todayHeader)
            addView(todayList)
        }
        column.addView(todayCard)

        return {
            val snap = readSnapshot()
            modeChip.update("${snap.modeLabel} · ${snap.batteryLabel}")

            val approvalTakeover = !snap.paused && (snap.pendingApprovals.isNotEmpty() || snap.pendingProposals.isNotEmpty())
            approvalsContainer.visibility = if (approvalTakeover) View.VISIBLE else View.GONE
            hero.visibility = if (approvalTakeover) View.GONE else View.VISIBLE
            everydayControls.visibility = if (approvalTakeover) View.GONE else View.VISIBLE
            todayCard.visibility = if (approvalTakeover) View.GONE else View.VISIBLE

            callbacks.onRenderAttachments(faceAttachmentsRow, faceAttachmentsScroll)
            sendOrderButton.isEnabled = !snap.isOrderBusy
            sendOrderButton.alpha = if (snap.isOrderBusy) 0.4f else 1f
            val talkActive = snap.isRecordingFace || snap.isLiveVoiceActive
            val talkVisible = snap.voiceAvailable || talkActive
            talkButton.visibility = if (talkVisible) View.VISIBLE else View.GONE
            (typeToggleButton.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                val expectedMargin = if (talkVisible) ui.dp(10) else 0
                if (lp.marginStart != expectedMargin) {
                    lp.marginStart = expectedMargin
                    typeToggleButton.layoutParams = lp
                }
            }
            talkButton.update(
                when {
                    snap.isLiveVoiceActive -> tr(locale, "🟢  Zurück zum Live-Gespräch", "🟢  Return to Live Chat")
                    snap.isRecordingFace -> tr(locale, "⏹  Aufnahme senden", "⏹  Send recording")
                    else -> tr(locale, "🎤  Sprich mit mir", "🎤  Talk to me")
                }
            )
            if (talkButton.tag != talkActive) {
                talkButton.tag = talkActive
                ui.stylePill(talkButton, if (talkActive) PillStyle.ACCENT else PillStyle.PRIMARY)
            }

            if (approvalTakeover) {
                renderApprovalTakeover(approvalsContainer, ui, palette, locale, snap, callbacks)
            } else {
                halo.state = snap.state
                halo.contentDescription = snap.headline
                headline.update(snap.headline)
                headline.setTextColor(if (snap.state == CompanionState.LIVE) palette.textPrimary else callbacks.onStateColor(snap.state))
                subtext.update(
                    if (!snap.bridgeReady && !snap.paused) tr(locale, "Ich wache gerade auf…", "Just waking up…")
                    else snap.subtext
                )
                wakeButton.visibility = if (snap.state == CompanionState.OFFLINE && !snap.brainReachable) View.VISIBLE else View.GONE

                if (snap.activeWhisper.isNotBlank()) {
                    whisperView.visibility = View.VISIBLE
                    whisperView.update(snap.activeWhisper)
                } else {
                    whisperView.visibility = View.GONE
                }

                typeCard.visibility = if (snap.typeBoxExpanded) View.VISIBLE else View.GONE
                typeToggleButton.update(if (snap.typeBoxExpanded) tr(locale, "⌨  Schliessen", "⌨  Close") else tr(locale, "⌨  Tippen", "⌨  Type"))
                pauseButton.update(if (snap.paused) tr(locale, "▶  Weiter", "▶  Resume") else tr(locale, "❚❚  Pause", "❚❚  Pause"))
                faceStopSpeakingBtn.visibility = if (snap.isSpeakingTts) View.VISIBLE else View.GONE
                ui.setPillEnabled(
                    talkButton,
                    (!snap.paused && !snap.voiceUploadInFlight && (snap.state != CompanionState.OFFLINE || (snap.brainReachable && !snap.internetReachable))) ||
                        talkActive
                )

                callbacks.onRenderToday(todayList, allLink)
            }
        }
    }

    private fun buildSimple(
        context: Context,
        column: LinearLayout,
        ui: PailaWidgets,
        palette: PailaPalette,
        locale: UiLocale,
        readSnapshot: () -> FaceSnapshot,
        callbacks: FaceCallbacks
    ): () -> Unit {
        val javaLocale = if (locale == UiLocale.DE) Locale.GERMAN else Locale.ENGLISH
        val timeFmt = DateFormat.getTimeInstance(DateFormat.SHORT, javaLocale)
        val dateFmt = SimpleDateFormat(if (locale == UiLocale.DE) "EEEE, d. MMMM" else "EEEE, MMMM d", javaLocale)
        val settingsHoldWhisper = tr(
            locale,
            "Einstellungen: ⚙ kurz gedrückt halten.",
            "Settings: press & hold ⚙ to open."
        )

        val titleView = ui.text("PAILA", 22f, bold = true).apply {
            letterSpacing = 0.14f
            isLongClickable = true
            setOnLongClickListener {
                callbacks.onOpenSettings()
                true
            }
        }
        val modeChip = ui.chip("")
        val caregiverSettingsBtn = ui.pill("⚙", PillStyle.QUIET) {
            callbacks.onShowWhisper(settingsHoldWhisper)
        }.apply {
            contentDescription = tr(locale, "Einstellungen (gedrückt halten)", "Settings (press and hold)")
            minWidth = ui.dp(56)
            minimumWidth = ui.dp(56)
            setPadding(ui.dp(10), 0, ui.dp(10), 0)
            textSize = 24f
            isLongClickable = true
            setOnLongClickListener {
                callbacks.onOpenSettings()
                true
            }
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 12)
            addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(modeChip)
            addView(caregiverSettingsBtn)
        }
        column.addView(topBar)

        // Pending approval / proposal Yes/No takeover card
        val approvalsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams(bottomMarginDp = 14)
            visibility = View.GONE
        }
        column.addView(approvalsContainer)

        // Calm bedside / senior hero card: readable clock + date + shape-encoded Halo + short status
        val clockView = ui.text("", 42f, palette.textPrimary, bold = true).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            letterSpacing = 0.04f
        }
        val dateView = ui.text("", 16f, palette.textMuted).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val halo = PailaHaloView(context).apply { this.palette = palette }
        val headline = ui.text("", 20f, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val whisperView = ui.text("", 14f, palette.accent).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        val wakeButton = ui.pill(tr(locale, "Aufwecken", "Wake up"), PillStyle.ACCENT) {
            callbacks.onWakeBrain()
        }.apply { visibility = View.GONE }

        val hero = ui.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(20), ui.dp(22), ui.dp(20), ui.dp(20))
            addView(clockView, ui.blockParams(bottomMarginDp = 2))
            addView(dateView, ui.blockParams(bottomMarginDp = 16))
            addView(
                halo,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = ui.dp(14)
                }
            )
            addView(headline, ui.blockParams(bottomMarginDp = 6))
            addView(whisperView, ui.blockParams(bottomMarginDp = 4))
            addView(wakeButton, ui.blockParams(topMarginDp = 10, bottomMarginDp = 0))
        }
        column.addView(hero)

        // Oversized primary voice button + stop-speaking + stop-order + resume-if-paused
        val stopSpeakingBtn = ui.pill(tr(locale, "⏹  Vorlesen stoppen", "⏹  Stop speaking"), PillStyle.ACCENT) {
            callbacks.onStopSpeaking()
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }
        val stopOrderBtn = ui.pill(tr(locale, "■  Anfrage stoppen", "■  Stop request"), PillStyle.ACCENT) {
            callbacks.onStopActiveOrder()
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }
        val talkButton = ui.pill(tr(locale, "🎤  Sprich mit mir", "🎤  Talk to me"), PillStyle.PRIMARY) {
            callbacks.onTalk()
        }.apply {
            val oversizedH = ui.dp(80)
            minHeight = oversizedH
            minimumHeight = oversizedH
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f * palette.fontScale)
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }
        val resumeButton = ui.pill(tr(locale, "▶  Weiter", "▶  Resume"), PillStyle.ACCENT) {
            callbacks.onTogglePause()
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }

        // #1 One-tap replay of the most recent reply
        val replayButton = ui.pill(tr(locale, "🔊  Nochmal vorlesen", "🔊  Read last answer again"), PillStyle.SECONDARY) {
            callbacks.onReplayLastAnswer()
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }

        // #5 Caregiver-pinned «Wichtig» fridge-magnet note card
        val pinnedNoteCard = ui.card().apply {
            visibility = View.GONE
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(12))
            layoutParams = ui.blockParams(bottomMarginDp = 12)
            isClickable = true
            isFocusable = true
            setOnClickListener { callbacks.onOpenPinnedNote() }
        }

        // #2 Quiet button to browse recent conversations
        val recentButton = ui.pill(tr(locale, "💬  Letzte Gespräche", "💬  Recent conversations"), PillStyle.SECONDARY) {
            callbacks.onOpenAllToday()
        }.apply {
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }

        // Up to 3 caregiver-pinned action pills
        val pinnedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = ui.blockParams(bottomMarginDp = 6)
        }

        // Calm Gentle-Connection-style upcoming appointments card (merged own + shared calendars)
        val upcomingContainer = ui.card().apply {
            visibility = View.GONE
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(12))
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }

        // Compact Type button + fallback inline composer (only shown if no prior order exists yet)
        val orderInput = callbacks.onStyledChatInput(tr(locale, "Was soll ich für dich tun?", "What can I do for you?"))
        val attachmentsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val attachmentsScroll = callbacks.onHorizontalChipStrip(attachmentsRow, 0, 8).apply {
            visibility = View.GONE
        }
        lateinit var sendOrderButton: Button
        val triggerSend = {
            callbacks.onSendText(orderInput.text.toString(), orderInput, sendOrderButton)
        }
        callbacks.onBindEnterToSend(orderInput) { triggerSend() }
        val plusBtn = callbacks.onCompactComposerButton("+", tr(locale, "Datei anhängen", "Attach file"), false) {
            callbacks.onAttachFile()
        }
        sendOrderButton = callbacks.onCompactComposerButton("↑", tr(locale, "Senden", "Send"), true) {
            triggerSend()
        }
        val composerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = ui.blockParams(bottomMarginDp = 0)
            addView(plusBtn, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { rightMargin = ui.dp(6) })
            addView(orderInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = ui.dp(6) })
            addView(sendOrderButton, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        }
        val typeCard = ui.card().apply {
            visibility = View.GONE
            addView(attachmentsScroll)
            addView(composerRow)
        }
        val typeButton = ui.pill(tr(locale, "⌨  Tippen", "⌨  Type"), PillStyle.SECONDARY) {
            callbacks.onTypeTap(orderInput)
        }.apply {
            layoutParams = ui.blockParams(bottomMarginDp = 12)
        }

        val caregiverHint = ui.text(
            tr(locale, "Einstellungen: ⚙ gedrückt halten", "Settings: press & hold ⚙"),
            12f,
            palette.textMuted
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = ui.blockParams(topMarginDp = 4, bottomMarginDp = 4)
        }

        val simpleControls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(stopSpeakingBtn)
            addView(stopOrderBtn)
            addView(resumeButton)
            addView(talkButton)
            addView(replayButton)
            addView(pinnedNoteCard)
            addView(upcomingContainer)
            addView(pinnedContainer)
            addView(typeButton)
            addView(typeCard)
            addView(recentButton)
            addView(caregiverHint)
        }
        val isWideLandscape =
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                context.resources.configuration.screenWidthDp >= 720
        val wideContentRow: LinearLayout? = if (isWideLandscape) {
            // Balanced 2-column bedside layout: info on the left (clock + halo + note + upcoming),
            // actions on the right (talk, replay, pinned actions, type, recent conversations).
            column.removeView(hero)
            simpleControls.removeView(pinnedNoteCard)
            simpleControls.removeView(upcomingContainer)
            val infoColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(hero)
                addView(pinnedNoteCard)
                addView(upcomingContainer)
            }
            val contentRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                addView(
                    infoColumn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = ui.dp(16)
                    }
                )
                addView(
                    simpleControls,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f)
                )
            }
            column.addView(contentRow)
            contentRow
        } else {
            column.addView(simpleControls)
            null
        }

        return {
            val snap = readSnapshot()
            val now = Date()
            clockView.update(timeFmt.format(now))
            dateView.update(dateFmt.format(now))
            modeChip.update(snap.batteryLabel)

            val approvalTakeover = !snap.paused && (snap.pendingApprovals.isNotEmpty() || snap.pendingProposals.isNotEmpty())
            approvalsContainer.visibility = if (approvalTakeover) View.VISIBLE else View.GONE
            if (wideContentRow != null) {
                wideContentRow.visibility = if (approvalTakeover) View.GONE else View.VISIBLE
            } else {
                hero.visibility = if (approvalTakeover) View.GONE else View.VISIBLE
                simpleControls.visibility = if (approvalTakeover) View.GONE else View.VISIBLE
            }

            callbacks.onRenderAttachments(attachmentsRow, attachmentsScroll)
            sendOrderButton.isEnabled = !snap.isOrderBusy
            sendOrderButton.alpha = if (snap.isOrderBusy) 0.4f else 1f

            if (approvalTakeover) {
                renderApprovalTakeover(approvalsContainer, ui, palette, locale, snap, callbacks)
            } else {
                halo.state = snap.state
                halo.contentDescription = snap.headline
                headline.update(
                    if (!snap.bridgeReady && !snap.paused) tr(locale, "Ich wache gerade auf…", "Just waking up…")
                    else snap.headline
                )
                headline.setTextColor(if (snap.state == CompanionState.LIVE) palette.textPrimary else callbacks.onStateColor(snap.state))
                wakeButton.visibility = if (snap.state == CompanionState.OFFLINE && !snap.brainReachable) View.VISIBLE else View.GONE

                if (snap.activeWhisper.isNotBlank()) {
                    whisperView.visibility = View.VISIBLE
                    whisperView.update(snap.activeWhisper)
                } else {
                    whisperView.visibility = View.GONE
                }

                stopSpeakingBtn.visibility = if (snap.isSpeakingTts) View.VISIBLE else View.GONE
                stopOrderBtn.visibility = if (snap.isOrderBusy) View.VISIBLE else View.GONE
                resumeButton.visibility = if (snap.paused) View.VISIBLE else View.GONE

                val talkActive = snap.isRecordingFace || snap.isLiveVoiceActive
                val talkVisible = snap.voiceAvailable || talkActive
                talkButton.visibility = if (talkVisible) View.VISIBLE else View.GONE
                talkButton.update(
                    when {
                        snap.isLiveVoiceActive -> tr(locale, "🟢  Zurück zum Live-Gespräch", "🟢  Return to Live Chat")
                        snap.isRecordingFace -> tr(locale, "⏹  Aufnahme senden", "⏹  Send recording")
                        else -> tr(locale, "🎤  Sprich mit mir", "🎤  Talk to me")
                    }
                )
                if (talkButton.tag != talkActive) {
                    talkButton.tag = talkActive
                    ui.stylePill(talkButton, if (talkActive) PillStyle.ACCENT else PillStyle.PRIMARY)
                }
                ui.setPillEnabled(
                    talkButton,
                    (!snap.paused && !snap.voiceUploadInFlight && (snap.state != CompanionState.OFFLINE || (snap.brainReachable && !snap.internetReachable))) ||
                        talkActive
                )

                typeCard.visibility = if (snap.typeBoxExpanded) View.VISIBLE else View.GONE
                typeButton.update(if (snap.typeBoxExpanded) tr(locale, "⌨  Schliessen", "⌨  Close") else tr(locale, "⌨  Tippen", "⌨  Type"))

                replayButton.visibility = if (snap.lastReplyText.isNotBlank() && !snap.isSpeakingTts) View.VISIBLE else View.GONE
                recentButton.visibility = if (snap.recentCount > 0) View.VISIBLE else View.GONE

                val noteText = snap.pinnedNote.trim()
                pinnedNoteCard.visibility = if (noteText.isNotBlank()) View.VISIBLE else View.GONE
                callbacks.onRenderIfChanged("simple_pinned_note", noteText) {
                    pinnedNoteCard.removeAllViews()
                    if (noteText.isNotBlank()) {
                        val headerRow = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = ui.blockParams(bottomMarginDp = 6)
                            addView(
                                ui.text(tr(locale, "📌 Wichtig", "📌 Note"), 13f, palette.accent, bold = true),
                                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            )
                            addView(
                                ui.pill("🔊", PillStyle.QUIET) { callbacks.onSpeakPinnedNote() }.apply {
                                    contentDescription = tr(locale, "Notiz vorlesen", "Read note aloud")
                                    minWidth = ui.dp(48)
                                    minimumWidth = ui.dp(48)
                                    minHeight = ui.dp(40)
                                    minimumHeight = ui.dp(40)
                                }
                            )
                        }
                        pinnedNoteCard.addView(headerRow)
                        pinnedNoteCard.addView(
                            ui.text(noteText, 15f, palette.textPrimary).apply {
                                maxLines = 4
                                ellipsize = TextUtils.TruncateAt.END
                            }
                        )
                    }
                }

                val upcoming = snap.upcomingEvents.take(3)
                upcomingContainer.visibility = if (upcoming.isNotEmpty()) View.VISIBLE else View.GONE
                val upcomingSig = upcoming.joinToString("|") { "${it.id}:${it.start}:${it.summary}:${it.calendarName}" }
                callbacks.onRenderIfChanged("simple_upcoming", upcomingSig) {
                    upcomingContainer.removeAllViews()
                    upcomingContainer.addView(
                        ui.text(tr(locale, "📅 Nächste Termine", "📅 Upcoming"), 13f, palette.textMuted, bold = true),
                        ui.blockParams(bottomMarginDp = 8)
                    )
                    val outDateFmt = SimpleDateFormat("EEE, d. MMM", if (locale == UiLocale.DE) Locale.GERMAN else Locale.ENGLISH)
                    val outTimeFmt = SimpleDateFormat("HH:mm", if (locale == UiLocale.DE) Locale.GERMAN else Locale.ENGLISH)
                    val isoDateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                    val isoDateTimeFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
                    upcoming.forEachIndexed { idx, ev ->
                        val dateLabel = try {
                            if (ev.allDay) {
                                isoDateFmt.parse(ev.start.take(10))?.let { outDateFmt.format(it) } ?: ev.start.take(10)
                            } else {
                                val parsed = try {
                                    Date.from(java.time.OffsetDateTime.parse(ev.start).toInstant())
                                } catch (_: Exception) {
                                    isoDateTimeFmt.parse(ev.start.take(19))
                                }
                                parsed?.let { "${outDateFmt.format(it)} · ${outTimeFmt.format(it)}" } ?: ev.start.take(16)
                            }
                        } catch (_: Exception) {
                            ev.start.take(10)
                        }
                        val row = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = ui.blockParams(topMarginDp = if (idx > 0) 6 else 0, bottomMarginDp = 0)
                        }
                        val metaText = if (ev.calendarName.isNotBlank()) "$dateLabel  ·  ${ev.calendarName}" else dateLabel
                        row.addView(ui.text(metaText, 12f, palette.accent, bold = true))
                        row.addView(ui.text(ev.summary, 15f, palette.textPrimary).apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        upcomingContainer.addView(row)
                    }
                }

                val actions = snap.pinnedActions.take(PailaHumanFormatter.MAX_PINNED_ACTIONS)
                val pinnedEnabled = !snap.paused && snap.state != CompanionState.OFFLINE && !snap.isOrderBusy
                pinnedContainer.visibility = if (actions.isNotEmpty()) View.VISIBLE else View.GONE
                val pinnedSig = "$pinnedEnabled|${PailaHumanFormatter.serializePinnedActionsJson(actions)}"
                callbacks.onRenderIfChanged("simple_pinned", pinnedSig) {
                    pinnedContainer.removeAllViews()
                    actions.forEach { action ->
                        val pill = ui.pill(action.label, PillStyle.SECONDARY) {
                            callbacks.onPinnedActionTap(action)
                        }.apply {
                            val h = ui.dp(62)
                            minHeight = h
                            minimumHeight = h
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = ui.blockParams(bottomMarginDp = 10)
                            ui.setPillEnabled(this, pinnedEnabled)
                        }
                        pinnedContainer.addView(pill)
                    }
                }
            }
        }
    }

    private fun renderApprovalTakeover(
        approvalsContainer: LinearLayout,
        ui: PailaWidgets,
        palette: PailaPalette,
        locale: UiLocale,
        snap: FaceSnapshot,
        callbacks: FaceCallbacks
    ) {
        val takeoverKey = locale.name + "|" +
            snap.pendingApprovals.joinToString(",") { it.id } + "|" +
            snap.pendingProposals.joinToString(",") { it.id }
        callbacks.onRenderIfChanged("approvals_takeover", takeoverKey) {
            approvalsContainer.removeAllViews()
            approvalsContainer.addView(
                ui.text(snap.headline, 22f, palette.amber, bold = true).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                },
                ui.blockParams(bottomMarginDp = 12)
            )
            snap.pendingApprovals.forEach { approvalsContainer.addView(callbacks.onBuildApprovalCard(it)) }
            snap.pendingProposals.forEach { approvalsContainer.addView(callbacks.onBuildProposalCard(it)) }
        }
    }
}
