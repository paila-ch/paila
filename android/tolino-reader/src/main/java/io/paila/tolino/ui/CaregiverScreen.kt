package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.paila.tolino.Prefs
import io.paila.tolino.core.ServerUrl
import io.paila.tolino.eink.EinkRefresher

class CaregiverScreen(
    context: Context,
    private val prefs: Prefs,
    private val onBack: () -> Unit,
    private val onSyncNow: () -> Unit,
    private val onEinkModeChanged: (String) -> Unit,
    private val onOpenStockTolino: () -> Unit,
    private val onOpenAndroidSettings: () -> Unit,
    private val onOpenBluetooth: () -> Unit,
    private val savedAudioCount: () -> Int
) : LinearLayout(context) {

    enum class LearnTarget { NONE, NEXT, PREV }

    private val urlInput: EditText
    private val tokenInput: EditText
    private val statusLabel: TextView
    private val syncStatusLabel: TextView
    private val einkBtn: TextView
    private val keyLogLabel: TextView
    private val learnStatusLabel: TextView

    private val recentKeys = ArrayDeque<String>()
    var learnTarget: LearnTarget = LearnTarget.NONE
        private set

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER
        val pad = UiStyle.dp(context, 16)
        setPadding(pad, pad, pad, pad)

        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = UiStyle.arrowButton(context, pointsRight = false, arrowDp = 36, label = "Zurück", textSizeSp = 24f).apply {
            setOnClickListener {
                learnTarget = LearnTarget.NONE
                onBack()
            }
        }
        topBar.addView(backBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        topBar.addView(
            UiStyle.plainLabel(context, "Einstellungen", textSizeSp = 22f, bold = true).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Server URL row
        val urlRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        urlInput = EditText(context).apply {
            hint = "Automatisch im WLAN (oder http://…)"
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = UiStyle.borderedBox(context)
            val ePad = UiStyle.dp(context, 10)
            setPadding(ePad, ePad, ePad, ePad)
            setSingleLine(true)
            minHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
        }
        val saveUrlBtn = UiStyle.plainButton(context, "URL speichern", textSizeSp = 16f).apply {
            setOnClickListener { saveUrl() }
        }
        urlRow.addView(urlInput, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        urlRow.addView(
            saveUrlBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = UiStyle.dp(context, 8)
            }
        )
        addView(
            urlRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 10)
            }
        )

        // Token row (masked, replace-only)
        val tokenRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tokenInput = EditText(context).apply {
            hint = "Neues Token (ersetzen)"
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = UiStyle.borderedBox(context)
            val ePad = UiStyle.dp(context, 10)
            setPadding(ePad, ePad, ePad, ePad)
            setSingleLine(true)
            minHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
        }
        val saveTokenBtn = UiStyle.plainButton(context, "Token setzen", textSizeSp = 16f).apply {
            setOnClickListener { saveToken() }
        }
        tokenRow.addView(tokenInput, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        tokenRow.addView(
            saveTokenBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = UiStyle.dp(context, 8)
            }
        )
        addView(
            tokenRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 8)
            }
        )

        statusLabel = UiStyle.plainLabel(context, "", textSizeSp = 15f)
        addView(
            statusLabel,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 6)
            }
        )

        // Sync row
        val syncBtn = UiStyle.plainButton(context, "Jetzt synchronisieren", textSizeSp = 18f).apply {
            setOnClickListener { onSyncNow() }
        }
        addView(
            syncBtn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 8)
            }
        )
        syncStatusLabel = UiStyle.plainLabel(context, "", textSizeSp = 15f)
        addView(
            syncStatusLabel,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 4)
            }
        )

        // E-Ink mode row
        einkBtn = UiStyle.plainButton(context, "", textSizeSp = 18f).apply {
            setOnClickListener {
                val nextMode = if (prefs.einkMode == EinkRefresher.MODE_NTX) {
                    EinkRefresher.MODE_OFF
                } else {
                    EinkRefresher.MODE_NTX
                }
                prefs.einkMode = nextMode
                onEinkModeChanged(nextMode)
                refresh()
            }
        }
        addView(
            einkBtn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 8)
            }
        )

        // Key learning row
        val keyBtnRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
        }
        val learnNextBtn = UiStyle.plainButton(context, "Vorwärts lernen", textSizeSp = 16f).apply {
            setOnClickListener {
                learnTarget = LearnTarget.NEXT
                learnStatusLabel.text = "Bitte Taste für Vorwärts drücken …"
            }
        }
        val learnPrevBtn = UiStyle.plainButton(context, "Zurück lernen", textSizeSp = 16f).apply {
            setOnClickListener {
                learnTarget = LearnTarget.PREV
                learnStatusLabel.text = "Bitte Taste für Zurück drücken …"
            }
        }
        keyBtnRow.addView(learnNextBtn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        keyBtnRow.addView(
            learnPrevBtn,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiStyle.dp(context, 8)
            }
        )
        addView(
            keyBtnRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 8)
            }
        )

        learnStatusLabel = UiStyle.plainLabel(context, "", textSizeSp = 14f)
        addView(learnStatusLabel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        keyLogLabel = UiStyle.plainLabel(context, "Tasten: (noch keine)", textSizeSp = 13f).apply {
            maxLines = 4
        }
        addView(
            keyLogLabel,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 4)
            }
        )

        // External launchers
        val appsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
        }
        val stockBtn = UiStyle.plainButton(context, "Tolino App", textSizeSp = 16f).apply {
            setOnClickListener { onOpenStockTolino() }
        }
        val settingsBtn = UiStyle.plainButton(context, "Android", textSizeSp = 16f).apply {
            setOnClickListener { onOpenAndroidSettings() }
        }
        val bluetoothBtn = UiStyle.plainButton(context, "Bluetooth", textSizeSp = 16f).apply {
            setOnClickListener { onOpenBluetooth() }
        }
        appsRow.addView(stockBtn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        appsRow.addView(
            bluetoothBtn,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiStyle.dp(context, 8)
            }
        )
        appsRow.addView(
            settingsBtn,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiStyle.dp(context, 8)
            }
        )
        addView(
            appsRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 12)
            }
        )
    }

    fun refresh() {
        urlInput.setText(prefs.baseUrl)
        tokenInput.setText("")
        val tokenState = if (prefs.hasToken()) "Token gesetzt" else "Kein Token"
        statusLabel.text = tokenState
        updateSyncStatus(prefs.lastSyncStatus)
        einkBtn.text = "E-Ink Modus: ${prefs.einkMode}"
    }

    fun updateSyncStatus(message: String) {
        syncStatusLabel.text = "Sync: $message · ${savedAudioCount()} Artikel mit Ton gespeichert"
    }

    fun recordKey(keyCode: Int, scanCode: Int): Boolean {
        val entry = "k=$keyCode s=$scanCode"
        recentKeys.addFirst(entry)
        while (recentKeys.size > 10) recentKeys.removeLast()
        keyLogLabel.text = "Tasten: ${recentKeys.joinToString(" | ")}"

        return when (learnTarget) {
            LearnTarget.NEXT -> {
                prefs.setNextKey(keyCode, scanCode)
                learnTarget = LearnTarget.NONE
                learnStatusLabel.text = "Vorwärts gespeichert ($entry)"
                true
            }
            LearnTarget.PREV -> {
                prefs.setPrevKey(keyCode, scanCode)
                learnTarget = LearnTarget.NONE
                learnStatusLabel.text = "Zurück gespeichert ($entry)"
                true
            }
            LearnTarget.NONE -> false
        }
    }

    private fun saveUrl() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) {
            prefs.baseUrl = ""
            statusLabel.text = "URL gelöscht (automatische Suche aktiv)"
            return
        }
        when (val res = ServerUrl.validate(raw)) {
            is ServerUrl.ValidationResult.Ok -> {
                prefs.baseUrl = res.normalized
                urlInput.setText(res.normalized)
                statusLabel.text = "URL gespeichert"
            }
            is ServerUrl.ValidationResult.Error -> {
                statusLabel.text = "Ungültige URL: ${res.reason}"
            }
        }
    }

    private fun saveToken() {
        val raw = tokenInput.text.toString().trim()
        tokenInput.setText("")
        if (raw.length < 32 || !raw.all { it in '\u0021'..'\u007E' }) {
            statusLabel.text = "Token ungültig (min. 32 Zeichen)"
            return
        }
        prefs.token = raw
        statusLabel.text = "Token gespeichert"
    }
}
