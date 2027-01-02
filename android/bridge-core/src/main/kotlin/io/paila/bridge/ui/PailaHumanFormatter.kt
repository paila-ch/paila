package io.paila.bridge.ui

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** UI language of PAILA's on-phone companion face. */
enum class UiLocale {
    DE,
    EN;

    companion object {
        /** Maps an ISO language code (e.g. `Locale.getDefault().language`) to a supported UI locale. */
        fun fromLanguage(language: String?): UiLocale =
            if (language?.trim()?.lowercase()?.startsWith("de") == true) DE else EN
    }
}

/** Companion Face layout profile: full hub ([STANDARD]) vs calm senior/docked face ([SIMPLE]). */
enum class UiProfile(val wireValue: String) {
    STANDARD("standard"),
    SIMPLE("simple");

    companion object {
        fun fromWireValue(raw: String?): UiProfile =
            if (raw?.trim()?.lowercase(Locale.ROOT) == SIMPLE.wireValue) SIMPLE else STANDARD
    }
}

/** One caregiver-pinned one-tap action displayed on the Simple Face. */
data class PinnedAction(val label: String, val prompt: String)

/** Visual and emotional state of the companion face (halo + headline). */
enum class CompanionState {
    LIVE,
    WORKING,
    WAITING_APPROVAL,
    PAUSED,
    OFFLINE
}

data class FormattedApproval(
    val title: String,
    val detail: String,
    val approveLabel: String,
    val denyLabel: String,
    val isUntrustedWarning: Boolean
)

data class CompanionHeadline(val headline: String, val subtext: String)

data class FormattedUserMessage(
    val text: String,
    val attachments: List<String>,
    val isSyntheticPrompt: Boolean = false
)

/**
 * Pure-JVM human copy for PAILA's companion UI: turns tool names and canonical argument
 * summaries into warm, readable German / English sentences.
 *
 * Argument values may originate from untrusted content (messages, web pages), so every value
 * shown to the owner is flattened to one line, stripped of control / bidi-override characters
 * and length-capped before it is embedded in a sentence.
 */
object PailaHumanFormatter {

    const val THEME_AUTO = "auto"
    const val THEME_PAPER = "paper"
    const val THEME_NIGHT = "night"
    const val THEME_WARM_DAY = "warm_day"
    const val THEME_AMBER_NIGHT = "amber_night"

    const val PROFILE_STANDARD = "standard"
    const val PROFILE_SIMPLE = "simple"

    const val AUTO_DAY_START_HOUR = 7
    const val AUTO_NIGHT_START_HOUR = 21
    const val AUTO_DARK_LUX_THRESHOLD = 8f

    const val MAX_PINNED_ACTIONS = 3
    const val MAX_PINNED_LABEL_CHARS = 28
    const val MAX_PINNED_PROMPT_CHARS = 240

    val SUPPORTED_THEMES: Set<String> = setOf(
        THEME_AUTO,
        THEME_PAPER,
        THEME_NIGHT,
        THEME_WARM_DAY,
        THEME_AMBER_NIGHT
    )

    private const val MAX_VALUE_CHARS = 48
    private const val MAX_PREVIEW_CHARS = 90
    private const val MAX_FALLBACK_FIELDS = 4

    private val EINK_MARKERS = listOf("onyx", "boox", "kobo", "remarkable", "pocketbook")

    /** Control chars, Unicode line/paragraph separators, and bidi controls that could spoof the prompt. */
    private val UNSAFE_CHARS = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
    private val WHITESPACE_RUN = Regex("\\s+")
    private val PRIMITIVE_TOKEN = Regex("^(?:true|false|null|-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)$")

    private data class ActivityCopy(
        val deDone: String,
        val deVerb: String,
        val enDone: String,
        val enVerb: String
    )

    private val ACTIVITY_COPY = mapOf(
        "phone.device_status" to ActivityCopy("Akku & Modus geprüft", "Akku & Modus prüfen", "Checked battery & mode", "check battery & mode"),
        "phone.notifications_list" to ActivityCopy("Benachrichtigungen gelesen", "Benachrichtigungen lesen", "Checked notifications", "check notifications"),
        "phone.notify_reply" to ActivityCopy("Auf eine Nachricht geantwortet", "Auf eine Nachricht antworten", "Replied to a message", "reply to a message"),
        "phone.sms_list" to ActivityCopy("SMS gelesen", "SMS lesen", "Read text messages", "read text messages"),
        "phone.sms_send" to ActivityCopy("SMS gesendet", "SMS senden", "Sent a text message", "send a text message"),
        "phone.call_status" to ActivityCopy("Anrufstatus geprüft", "Anrufstatus prüfen", "Checked call status", "check call status"),
        "phone.call_place" to ActivityCopy("Anruf gestartet", "Anruf starten", "Placed a call", "place a call"),
        "phone.location_get" to ActivityCopy("Standort abgefragt", "Standort abfragen", "Checked location", "check location"),
        "phone.ble_scan" to ActivityCopy("Bluetooth-Geräte geprüft", "Bluetooth-Geräte prüfen", "Checked Bluetooth devices", "check Bluetooth devices"),
        "phone.nfc_last" to ActivityCopy("NFC-Tag gelesen", "NFC-Tag lesen", "Read NFC tag", "read NFC tag"),
        "phone.ui_dump" to ActivityCopy("Bildschirm angeschaut", "Bildschirm anschauen", "Looked at the screen", "look at the screen"),
        "phone.ui_act" to ActivityCopy("In einer App geholfen", "In einer App helfen", "Helped inside an app", "help inside an app"),
        "phone.media_status" to ActivityCopy("Kamera & Mikrofon geprüft", "Kamera & Mikrofon prüfen", "Checked camera & mic", "check camera & mic"),
        "phone.camera_snap" to ActivityCopy("Foto aufgenommen", "Foto aufnehmen", "Took a photo", "take a photo"),
        "phone.audio_speak" to ActivityCopy("Etwas laut gesagt", "Etwas laut sagen", "Said something out loud", "say something out loud"),
        "phone.audio_synthesize" to ActivityCopy("Artikel vertont", "Artikel vertonen", "Recorded an article", "record an article"),
        "phone.audio_stop" to ActivityCopy("Sprachausgabe gestoppt", "Sprachausgabe stoppen", "Stopped speaking", "stop speaking"),
        "phone.audio_record" to ActivityCopy("Audio aufgenommen", "Audio aufnehmen", "Recorded audio", "record audio"),
        "phone.audio_level" to ActivityCopy("Lautstärke gemessen", "Lautstärke messen", "Measured room noise", "measure room noise"),
        "phone.audio_play" to ActivityCopy("Ton abgespielt", "Ton abspielen", "Played sound", "play sound"),
        "phone.audio_control" to ActivityCopy("Audio eingestellt", "Audio einstellen", "Adjusted audio", "adjust audio"),
        "phone.torch_set" to ActivityCopy("Taschenlampe geschaltet", "Taschenlampe schalten", "Toggled flashlight", "toggle flashlight"),
        "phone.vibrate" to ActivityCopy("Vibriert", "Vibrieren", "Vibrated device", "vibrate device"),
        "phone.display_control" to ActivityCopy("Display geprüft", "Display einstellen", "Checked display", "adjust display"),
        "phone.screen_capture" to ActivityCopy("Screenshot gemacht", "Screenshot machen", "Captured screen", "capture screen"),
        "phone.clipboard" to ActivityCopy("Zwischenablage genutzt", "Zwischenablage nutzen", "Used clipboard", "use clipboard"),
        "phone.sensors_read" to ActivityCopy("Sensoren ausgelesen", "Sensoren auslesen", "Read hardware sensors", "read hardware sensors"),
        "phone.network_info" to ActivityCopy("Netzwerk geprüft", "Netzwerk prüfen", "Checked network", "check network"),
        "phone.app_list" to ActivityCopy("Apps aufgelistet", "Apps auflisten", "Listed apps", "list apps"),
        "phone.app_launch" to ActivityCopy("App geöffnet", "App öffnen", "Opened an app", "open an app"),
        "phone.media_list" to ActivityCopy("Medien geprüft", "Medien prüfen", "Listed media files", "list media files"),
        "phone.alarm_set" to ActivityCopy("Wecker / Timer gestellt", "Wecker / Timer stellen", "Set alarm or timer", "set alarm or timer"),
        "phone.capabilities" to ActivityCopy("Gerätefähigkeiten geprüft", "Gerätefähigkeiten prüfen", "Inspected device capabilities", "inspect device capabilities"),
        "phone.observe" to ActivityCopy("Umgebung erfasst", "Umgebung erfassen", "Observed surroundings", "observe surroundings"),
        "phone.batch" to ActivityCopy("Mehrere Aktionen ausgeführt", "Mehrere Aktionen ausführen", "Ran multi-step action", "run multi-step action"),
        "phone.intent_dispatch" to ActivityCopy("Android-Intent gesendet", "Android-Intent senden", "Dispatched Android intent", "dispatch Android intent"),
        "phone.content_query" to ActivityCopy("Gerätedaten abgefragt", "Gerätedaten abfragen", "Queried device data", "query device data"),
        "phone.approvals_list" to ActivityCopy("Freigaben angeschaut", "Freigaben anschauen", "Checked approvals", "check approvals"),
        "phone.device_owner_status" to ActivityCopy("Einrichtung geprüft", "Einrichtung prüfen", "Checked setup", "check setup"),
        "phone.device_reboot" to ActivityCopy("Gerät neu gestartet", "Gerät neu starten", "Rebooted device", "reboot the device"),
        "phone.kiosk_mode" to ActivityCopy("Vollbild-Modus umgeschaltet", "Vollbild-Modus umschalten", "Switched kiosk mode", "switch kiosk mode"),
        "phone.device_owner_clear" to ActivityCopy("Device Owner freigegeben", "Device Owner freigeben", "Released Device Owner", "release Device Owner"),
        "paila.gmail_send" to ActivityCopy("E-Mail gesendet", "E-Mail senden", "Sent an email", "send an email"),
        "paila.google_api" to ActivityCopy("Google-Anfrage ausgeführt", "Google-Anfrage ausführen", "Ran Google request", "run Google request"),
        "paila.telegram_send" to ActivityCopy("Telegram-Nachricht gesendet", "Telegram-Nachricht senden", "Sent Telegram message", "send Telegram message")
    )

    fun untrustedCautionNote(locale: UiLocale): String = pick(
        locale,
        de = "Ausgelöst durch externe Nachricht — bitte genau prüfen.",
        en = "Triggered by external content — please review carefully."
    )

    fun formatApprovalPrompt(
        toolName: String,
        argsSummaryJson: String,
        source: String,
        locale: UiLocale
    ): FormattedApproval {
        val args = parseArgs(argsSummaryJson)
        val unknown = pick(locale, de = "unbekannt", en = "unknown")
        val (title, detail) = when (toolName) {
            "phone.call_place" -> {
                val number = args.fullValue("number") ?: unknown
                val mode = args.value("mode")?.lowercase()
                val via = when {
                    mode == "sip" || (mode == null && (!args.truncated || "mode" in args.fields)) ->
                        pick(locale, de = "Über die Internet-Telefonie (SIP).", en = "Via internet calling (SIP).")
                    mode != null ->
                        pick(locale, de = "Über PAILAs eigene SIM.", en = "Via PAILA's own SIM.")
                    else -> ""
                }
                pick(locale, de = "Darf ich $number anrufen?", en = "May I call $number?") to via
            }
            "phone.sms_send" -> {
                val to = args.fullValue("to") ?: unknown
                pick(locale, de = "Darf ich eine SMS an $to senden?", en = "May I send an SMS to $to?") to
                    messagePreview(args.preview("body"), locale)
            }
            "phone.notify_reply" -> {
                val app = args.value("packageName")
                val detail = listOfNotNull(
                    app?.let { pick(locale, de = "App: $it", en = "App: $it") },
                    messagePreview(args.preview("text"), locale).ifBlank { null }
                ).joinToString("\n")
                pick(locale, de = "Darf ich auf eine Nachricht antworten?", en = "May I reply to a notification?") to detail
            }
            "phone.ui_act" -> {
                val app = args.value("packageName") ?: pick(locale, de = "einer App", en = "an app")
                pick(locale, de = "Darf ich eine Aktion in $app ausführen?", en = "May I act inside $app?") to
                    describeUiAction(args, locale)
            }
            "phone.kiosk_mode" -> {
                val detail = when (args.value("enable")) {
                    "true" -> pick(locale, de = "Live-Ansicht im Vollbild sperren.", en = "Lock the live face in full screen.")
                    "false" -> pick(locale, de = "Vollbild-Sperre aufheben.", en = "Leave the full-screen lock.")
                    else -> ""
                }
                pick(locale, de = "Vollbild-Status-Modus umschalten?", en = "Switch Live-Face kiosk mode?") to detail
            }
            "phone.device_reboot" ->
                pick(locale, de = "Darf ich dieses Gerät neu starten?", en = "May I reboot this device?") to
                    pick(locale, de = "Startet PAILAs eigenes Gerät sauber neu.", en = "Cleanly restarts PAILA's dedicated device.")
            "phone.device_owner_clear" ->
                pick(locale, de = "Device-Owner-Verwaltung auf diesem Gerät beenden?", en = "Release Device Owner on this device?") to
                    pick(locale, de = "Entfernt Richtlinien und Lock-Task ohne Zurücksetzen.", en = "Clears policies and Lock-Task without a factory reset.")
            "phone.audio_speak" ->
                pick(locale, de = "Darf ich etwas laut sagen?", en = "May I say something out loud?") to
                    messagePreview(args.preview("text"), locale)
            "phone.camera_snap" -> {
                val rawLens = args.value("lens")
                val detail = when {
                    rawLens.equals("both", ignoreCase = true) ->
                        pick(locale, de = "Objektiv: Front- & Rückkamera", en = "Lens: front & back cameras")
                    rawLens.equals("front", ignoreCase = true) ->
                        pick(locale, de = "Objektiv: Frontkamera", en = "Lens: front camera")
                    rawLens != null || !args.truncated || "lens" in args.fields ->
                        pick(locale, de = "Objektiv: Rückkamera", en = "Lens: back camera")
                    else -> ""
                }
                pick(locale, de = "Darf ich die Kamera verwenden?", en = "May I use the camera?") to detail
            }
            "paila.gmail_send" -> {
                val to = args.fullValue("to") ?: unknown
                val subject = args.preview("subject")
                val body = args.preview("body")
                val attachments = args.preview("attachments")
                val detail = listOfNotNull(
                    subject?.let { pick(locale, de = "Betreff: $it", en = "Subject: $it") },
                    attachments?.let { pick(locale, de = "Anhänge: $it", en = "Attachments: $it") },
                    messagePreview(body, locale).ifBlank { null }
                ).joinToString("\n")
                pick(locale, de = "Darf ich eine E-Mail an $to senden?", en = "May I send an email to $to?") to detail
            }
            "paila.telegram_send" -> {
                val recipient = args.fullValue("recipient")
                val title = if (recipient != null) {
                    pick(
                        locale,
                        de = "Darf ich eine Telegram-Nachricht an $recipient senden?",
                        en = "May I send a Telegram message to $recipient?"
                    )
                } else {
                    pick(
                        locale,
                        de = "Darf ich dir eine Telegram-Nachricht senden?",
                        en = "May I send you a Telegram message?"
                    )
                }
                val text = args.preview("text") ?: args.preview("caption")
                title to messagePreview(text, locale)
            }
            "paila.google_api" -> {
                val method = (args.value("method") ?: "GET").uppercase(Locale.ROOT)
                val hostAndPath = formatHostAndPath(args.raw("url"))
                val detail = if (hostAndPath.isNotBlank()) "$method $hostAndPath" else method
                pick(
                    locale,
                    de = "Darf ich eine Google-Anfrage ausführen?",
                    en = "May I run a Google request?"
                ) to detail
            }
            else -> {
                val name = humanToolName(toolName)
                pick(locale, de = "Darf ich „$name“ ausführen?", en = "May I run “$name”?") to fallbackSummary(args, argsSummaryJson)
            }
        }

        val untrusted = !source.equals("trusted", ignoreCase = true)
        val fullDetail = if (untrusted) {
            listOf(untrustedCautionNote(locale), detail).filter { it.isNotBlank() }.joinToString("\n")
        } else {
            detail
        }
        return FormattedApproval(
            title = title,
            detail = fullDetail,
            approveLabel = pick(locale, de = "Ja, ausführen", en = "Yes, go ahead"),
            denyLabel = pick(locale, de = "Ablehnen", en = "Decline"),
            isUntrustedWarning = untrusted
        )
    }

    fun formatActivityLabel(toolName: String, ok: Boolean, locale: UiLocale): String {
        val copy = ACTIVITY_COPY[toolName]
        if (copy != null) {
            return when {
                ok && locale == UiLocale.DE -> copy.deDone
                ok -> copy.enDone
                locale == UiLocale.DE -> "${copy.deVerb} hat nicht geklappt"
                else -> "Couldn't ${copy.enVerb}"
            }
        }
        val name = humanToolName(toolName)
        return when {
            ok && locale == UiLocale.DE -> "„$name“ erledigt"
            ok -> "Done: “$name”"
            locale == UiLocale.DE -> "„$name“ hat nicht geklappt"
            else -> "Couldn't finish “$name”"
        }
    }

    fun isEInkDevice(manufacturer: String, brand: String, model: String): Boolean {
        val fingerprint = listOf(manufacturer, brand, model).joinToString(" ").lowercase(Locale.ROOT)
        return EINK_MARKERS.any { fingerprint.contains(it) }
    }

    fun selectDefaultThemeMode(manufacturer: String, brand: String, model: String): String =
        if (isEInkDevice(manufacturer, brand, model)) THEME_PAPER else THEME_NIGHT

    fun normalizeThemePreference(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (clean in SUPPORTED_THEMES) clean else THEME_AUTO
    }

    /**
     * Resolves an effective skin mode (`paper`, `night`, `warm_day`, `amber_night`):
     * - Explicit themes (`paper`, `night`, `warm_day`, `amber_night`) always win.
     * - In `auto` mode:
     *   - E-Ink devices (Onyx/Boox, Kobo, reMarkable, PocketBook) remain locked to `paper`.
     *   - Non-E-Ink devices select `amber_night` in low light (`ambientLux` in `0..<8` lux) or
     *     night hours (`21:00–06:59`), and `warm_day` during daytime (`07:00–20:59`).
     */
    fun resolveThemeMode(
        preference: String?,
        manufacturer: String,
        brand: String,
        model: String,
        hourOfDay: Int,
        ambientLux: Float? = null
    ): String {
        val pref = normalizeThemePreference(preference)
        if (pref != THEME_AUTO) return pref
        if (isEInkDevice(manufacturer, brand, model)) return THEME_PAPER
        val normalizedHour = ((hourOfDay % 24) + 24) % 24
        val isNightHour = normalizedHour !in AUTO_DAY_START_HOUR until AUTO_NIGHT_START_HOUR
        val isDarkLux = ambientLux != null && ambientLux.isFinite() && ambientLux >= 0f && ambientLux < AUTO_DARK_LUX_THRESHOLD
        return if (isDarkLux || isNightHour) THEME_AMBER_NIGHT else THEME_WARM_DAY
    }

    fun normalizeUiProfile(raw: String?): UiProfile = UiProfile.fromWireValue(raw)

    /**
     * Sanitizes caregiver-pinned actions: strips control/bidi characters, collapses whitespace,
     * caps lengths (label <= 28, prompt <= 240), drops blank entries, and keeps at most 3 items.
     */
    fun sanitizePinnedActions(raw: List<PinnedAction>): List<PinnedAction> {
        val out = ArrayList<PinnedAction>(MAX_PINNED_ACTIONS)
        for (item in raw) {
            if (out.size >= MAX_PINNED_ACTIONS) break
            val label = sanitizePlain(item.label, MAX_PINNED_LABEL_CHARS)
            val prompt = sanitizePlain(item.prompt, MAX_PINNED_PROMPT_CHARS)
            if (label.isNotEmpty() && prompt.isNotEmpty()) {
                out.add(PinnedAction(label = label, prompt = prompt))
            }
        }
        return out
    }

    fun parsePinnedActionsJson(rawJson: String?): List<PinnedAction> {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(trimmed)
            val raw = ArrayList<PinnedAction>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val label = if (obj.isNull("label")) "" else obj.optString("label", "")
                val prompt = if (obj.isNull("prompt")) "" else obj.optString("prompt", "")
                raw.add(PinnedAction(label = label, prompt = prompt))
            }
            sanitizePinnedActions(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializePinnedActionsJson(actions: List<PinnedAction>): String {
        val arr = JSONArray()
        for (action in sanitizePinnedActions(actions)) {
            arr.put(JSONObject().put("label", action.label).put("prompt", action.prompt))
        }
        return arr.toString()
    }

    private val BOTFATHER_TOKEN_RE = Regex("^\\d{6,15}:[A-Za-z0-9_-]{30,64}$")
    private val BACKGROUND_POLL_TOOLS = setOf(
        "phone.approvals_list",
        "phone.device_status",
        "phone.notifications_list",
        "phone.sms_list",
        "phone.nfc_last",
        "phone.call_status",
        // One call per paragraph while articles are prepared for the Tolino.
        "phone.audio_synthesize"
    )
    private val MD_LINK_RE = Regex("""\[([^\]]+)\]\([^)]+\)""")
    private val MD_HEADING_RE = Regex("(?m)^#{1,6}\\s+")
    private val MD_BULLET_RE = Regex("(?m)^\\s*[-*]\\s+")
    private val MD_EMPH_RE = Regex("\\*\\*([^*]+)\\*\\*|`([^`]+)`")

    /** Returns true for periodic read-only heartbeat polls that shouldn't crowd the Face's Today list. */
    fun isBackgroundPollTool(toolName: String): Boolean = toolName in BACKGROUND_POLL_TOOLS

    /** Flattens basic Markdown (`###`, `**bold**`, `` `code` ``, `- bullets`, `[label](url)`) for single-line previews. */
    fun stripMarkdownForPreview(raw: String): String {
        val noLinks = MD_LINK_RE.replace(raw, "$1")
        val noHeadings = MD_HEADING_RE.replace(noLinks, "")
        val noBullets = MD_BULLET_RE.replace(noHeadings, "• ")
        val noEmph = MD_EMPH_RE.replace(noBullets) { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
        return WHITESPACE_RUN.replace(noEmph, " ").trim()
    }

    private val SPEECH_WORD_RE = Regex("\\p{L}+")
    private val GERMAN_CUES = setOf(
        "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem", "einer", "und", "oder", "aber",
        "ist", "sind", "wird", "werden", "wurde", "hat", "haben", "nicht", "auch", "auf", "aus", "bei", "mit",
        "nach", "von", "vom", "zu", "zum", "zur", "für", "über", "im", "ich", "du", "sie", "wir", "dir", "dich",
        "mir", "es", "sich", "wie", "wenn", "dass", "noch", "heute", "guten", "kein", "keine"
    )
    private val ENGLISH_CUES = setOf(
        "the", "a", "an", "and", "or", "but", "is", "are", "be", "been", "has", "have", "had", "not", "of", "to",
        "for", "with", "from", "on", "at", "by", "it", "its", "this", "that", "these", "you", "your", "i", "my",
        "me", "we", "our", "they", "he", "she", "will", "would", "can", "could", "do", "does", "what", "there", "today"
    )

    /**
     * Language to read [text] aloud in. The content decides, not the UI language: an English UI still
     * reads a German newspaper with a German voice. Returns null when the text gives no clear signal.
     */
    fun detectSpeechLanguage(text: String): UiLocale? {
        var de = 0
        var en = 0
        for (m in SPEECH_WORD_RE.findAll(text.take(4_000))) {
            val word = m.value.lowercase(Locale.ROOT)
            if (word in GERMAN_CUES) de += 1
            if (word in ENGLISH_CUES) en += 1
        }
        return when {
            de > en -> UiLocale.DE
            en > de -> UiLocale.EN
            else -> null
        }
    }

    /**
     * Converts a Markdown/chat reply into clean, natural-sounding text for TTS:
     * strips formatting symbols, URLs, and emojis, and inserts pauses at headings,
     * bullet points, and paragraph breaks so the engine does not read punctuation
     * or run items together.
     */
    fun formatForSpeech(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw.replace("\r\n", "\n").replace('\r', '\n')
        // Remove fenced code block delimiters while keeping readable content.
        s = Regex("```[a-zA-Z0-9_-]*\\n?([\\s\\S]*?)```").replace(s) { m ->
            val inner = m.groupValues[1].trim()
            if (inner.isEmpty()) " " else "\n$inner\n"
        }
        // Replace markdown links [label](url) with just label, and drop image syntax ![alt](url).
        s = Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)").replace(s) { m -> m.groupValues[1] }
        // Drop bare URLs while preserving sentence-ending punctuation and removing empty wrappers.
        s = Regex("https?://\\S+?(?=[.,;!?)\\]>\"']*(?:\\s|$))").replace(s, "")
        s = Regex("\\(\\s*\\)").replace(s, "")
        // Strip blockquote markers and heading hashes.
        s = Regex("(?m)^\\s*>+\\s?").replace(s, "")
        s = MD_HEADING_RE.replace(s, "")
        // Strip bullet/numbered list prefixes and convert to line breaks with a pause.
        // A leading German date ("15. Dezember") is content, not a list number.
        s = Regex("(?m)^\\s*(?:[-*•·–—]|\\d+[.)](?!\\s+(?:Jan|Feb|Mär|Apr|Mai|Jun|Jul|Aug|Sep|Okt|Nov|Dez)))\\s+").replace(s, "")
        // Strip inline bold/italic/strikethrough/code markers (including unmatched asterisks).
        s = Regex("`([^`]*)`").replace(s) { m -> m.groupValues[1] }
        s = Regex("~~([^~]*)~~").replace(s) { m -> m.groupValues[1] }
        s = MD_EMPH_RE.replace(s) { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
        s = Regex("\\*([^*\\n]+)\\*").replace(s) { m -> m.groupValues[1] }
        s = Regex("(?<!\\w)_([^_\\n]+)_(?!\\w)").replace(s) { m -> m.groupValues[1] }
        s = s.replace("*", "").replace("`", "").replace("~", "").replace("_", " ")
        // Turn inline separators / dashes into gentle pauses.
        s = Regex("\\s+[•·|]\\s+").replace(s, ". ")
        s = Regex("\\s+[–—]\\s+").replace(s, ", ")
        s = s.replace("•", ". ").replace("·", " ")
        // Strip emojis, pictographs, skin-tone modifiers, variation selectors, and zero-width joiners
        // while keeping degree signs (°, ℃, ℉) intact for spoken temperatures.
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp)
            val isDegree = cp == 0x00B0 || cp == 0x2103 || cp == 0x2109
            val isSkinTone = cp in 0x1F3FB..0x1F3FF
            val drop = cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D || cp == 0x20E3 ||
                isSkinTone || (!isDegree && type == Character.OTHER_SYMBOL.toInt())
            if (!drop) sb.appendCodePoint(cp)
            i += charCount
        }
        // Add a period at line endings that lack terminal punctuation so TTS pauses at headings/bullets.
        val lines = sb.toString().split('\n')
            .map { WHITESPACE_RUN.replace(it, " ").trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                val last = line.last()
                if (last == '.' || last == '!' || last == '?' || last == ':' || last == ';') line
                else "$line."
            }
        var out = lines.joinToString(" ")
        out = Regex("([.!?])\\s*[.,;]+").replace(out) { m -> m.groupValues[1] }
        out = Regex(",\\s*[,.]+").replace(out, ",")
        return WHITESPACE_RUN.replace(out, " ").trim()
    }

    /**
     * Splits speech text into chunks of at most [maxChars] characters, preferring sentence
     * boundaries, then clause/word boundaries, so Android/Piper TTS reads arbitrarily long
     * replies completely and can stop promptly between sentences.
     */
    fun chunkForSpeech(text: String, maxChars: Int = 350): List<String> {
        val clean = WHITESPACE_RUN.replace(text, " ").trim()
        if (clean.isEmpty()) return emptyList()
        val limit = maxChars.coerceAtLeast(40)
        if (clean.length <= limit) return listOf(clean)
        val sentences = clean.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flushCurrent() {
            if (current.isNotEmpty()) {
                chunks.add(current.toString().trim())
                current.setLength(0)
            }
        }

        for (sentence in sentences) {
            val s = sentence.trim()
            if (s.length <= limit) {
                if (current.isEmpty()) {
                    current.append(s)
                } else if (current.length + 1 + s.length <= limit) {
                    current.append(' ').append(s)
                } else {
                    flushCurrent()
                    current.append(s)
                }
            } else {
                flushCurrent()
                var rest = s
                while (rest.length > limit) {
                    val window = rest.substring(0, limit)
                    val clauseCut = maxOf(
                        window.lastIndexOf("; "),
                        window.lastIndexOf(": "),
                        window.lastIndexOf(", ")
                    )
                    val cut = if (clauseCut >= limit / 3) clauseCut else window.lastIndexOf(' ')
                    if (cut >= limit / 3) {
                        val end = if (window[cut] == ' ') cut else cut + 1
                        chunks.add(rest.substring(0, end).trim())
                        rest = rest.substring(end).trimStart()
                    } else {
                        chunks.add(window.trim())
                        rest = rest.substring(limit).trimStart()
                    }
                }
                if (rest.isNotEmpty()) current.append(rest)
            }
        }
        flushCurrent()
        return chunks
    }

    /** Returns a trimmed Telegram @BotFather token if [raw] looks like one, else null. */
    fun extractBotFatherToken(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        return if (BOTFATHER_TOKEN_RE.matches(trimmed)) trimmed else null
    }

    /** A paused bridge always wins: pending approvals cannot execute until the owner resumes. */
    fun resolveCompanionState(paused: Boolean, pendingApprovals: Int): CompanionState =
        resolveCompanionState(
            paused = paused,
            pendingApprovals = pendingApprovals,
            runningOrderTitle = null,
            brainReachable = true,
            internetReachable = true
        )

    fun resolveCompanionState(
        paused: Boolean,
        pendingApprovals: Int,
        runningOrderTitle: String? = null,
        brainReachable: Boolean = true,
        internetReachable: Boolean = true
    ): CompanionState = when {
        paused -> CompanionState.PAUSED
        pendingApprovals > 0 -> CompanionState.WAITING_APPROVAL
        !brainReachable || !internetReachable -> CompanionState.OFFLINE
        !runningOrderTitle.isNullOrBlank() -> CompanionState.WORKING
        else -> CompanionState.LIVE
    }

    fun formatHeadline(
        state: CompanionState,
        locale: UiLocale,
        runningOrderTitle: String? = null,
        runningStepLabel: String? = null,
        brainReachable: Boolean = true,
        internetReachable: Boolean = true
    ): CompanionHeadline = when (state) {
        CompanionState.LIVE -> CompanionHeadline(
            pick(locale, de = "Ich bin wach und für dich da.", en = "I'm awake and here for you."),
            pick(
                locale,
                de = "Ich kümmere mich still im Hintergrund und frage dich, bevor ich etwas Heikles tue.",
                en = "I'm quietly taking care of things. I'll ask before anything sensitive."
            )
        )
        CompanionState.WORKING -> {
            val cleanTitle = runningOrderTitle
                ?.let { formatOrderTitle(it, "", locale) }
                ?.let { sanitize(it, 44) }
                .orEmpty()
            val head = if (cleanTitle.isNotBlank()) {
                pick(locale, de = "Ich arbeite an „$cleanTitle“…", en = "Working on “$cleanTitle”…")
            } else {
                pick(locale, de = "Ich bin gerade dran…", en = "I'm working on it…")
            }
            val cleanStep = runningStepLabel?.let { sanitize(it, 80) }.orEmpty()
            CompanionHeadline(
                head,
                cleanStep.ifBlank {
                    pick(
                        locale,
                        de = "Sobald ich fertig bin, melde ich mich.",
                        en = "I'll let you know as soon as it's done."
                    )
                }
            )
        }
        CompanionState.WAITING_APPROVAL -> CompanionHeadline(
            pick(locale, de = "Ich brauche kurz dein OK.", en = "I need your OK for a moment."),
            pick(
                locale,
                de = "Schau kurz drüber — ohne dein Ja passiert nichts.",
                en = "Take a quick look — nothing happens without your yes."
            )
        )
        CompanionState.PAUSED -> CompanionHeadline(
            pick(locale, de = "Kurze Pause — alles stumm.", en = "Taking a break — all quiet."),
            pick(
                locale,
                de = "Ich führe nichts aus, bis du auf „Weiter“ tippst.",
                en = "I won't act on anything until you tap “Resume”."
            )
        )
        CompanionState.OFFLINE -> if (brainReachable && !internetReachable) {
            CompanionHeadline(
                pick(locale, de = "Gerade kein Internet", en = "No internet right now"),
                pick(
                    locale,
                    de = "Uhrzeit, Termine und Wecker laufen weiter. Sobald die Verbindung wieder da ist, bin ich wieder für dich da.",
                    en = "Clock, schedule, and alarms keep working. As soon as the connection returns, I'll be right back."
                )
            )
        } else {
            CompanionHeadline(
                pick(locale, de = "Mein Gehirn schläft gerade.", en = "My brain is asleep."),
                pick(
                    locale,
                    de = "Tippe auf „Aufwecken“, damit ich wieder antworten kann.",
                    en = "Tap “Wake up” so I can answer again."
                )
            )
        }
    }

    /** Calm, jargon-free spoken response when the user taps Talk while internet is unavailable. */
    fun offlineSpeechPrompt(locale: UiLocale): String = pick(
        locale,
        de = "Ich habe gerade kein Internet und kann dir im Moment leider nicht helfen. Sobald die Verbindung wieder da ist, bin ich wieder für dich da.",
        en = "I don't have internet right now and can't help at the moment. As soon as the connection returns, I'll be here for you again."
    )

    /** Calm local whisper shown when an accidental tap or silent recording is rejected on-device. */
    fun silentRecordingWhisper(locale: UiLocale): String = pick(
        locale,
        de = "Ich habe nichts gehört — versuch es gerne nochmal.",
        en = "I didn't hear anything — feel free to try again."
    )

    /** Once-per-outage calm preface when temporarily falling back to the local on-device voice. */
    fun localVoiceFallbackPreface(locale: UiLocale): String = pick(
        locale,
        de = "Meine Stimme klingt heute kurz etwas anders — ich bin aber wie immer für dich da.",
        en = "My voice sounds a little different for a moment today — I'm still right here for you as always."
    )

    /** Top-bar chip label: power saver wins over the docked / pocket hint. */
    fun formatModeLabel(modeHint: String, powerSave: Boolean, locale: UiLocale): String = when {
        powerSave -> pick(locale, de = "Sparmodus", en = "Power saver")
        modeHint.equals("docked", ignoreCase = true) -> pick(locale, de = "Auf dem Pult", en = "On the desk")
        else -> pick(locale, de = "Unterwegs", en = "On the go")
    }

    fun formatBattery(batteryPct: Int, charging: Boolean, locale: UiLocale): String {
        if (batteryPct !in 0..100) return "—"
        val pct = if (locale == UiLocale.DE) "$batteryPct %" else "$batteryPct%"
        return if (charging) "$pct ⚡" else pct
    }

    private fun pick(locale: UiLocale, de: String, en: String): String = if (locale == UiLocale.DE) de else en

    private fun humanToolName(toolName: String): String =
        sanitize(toolName.removePrefix("phone.").replace('_', ' ').replace('.', ' '), MAX_VALUE_CHARS)
            .ifBlank { "?" }

    private fun messagePreview(preview: String?, locale: UiLocale): String {
        if (preview.isNullOrBlank()) return ""
        return if (locale == UiLocale.DE) "„$preview“" else "“$preview”"
    }

    private fun describeUiAction(args: ParsedArgs, locale: UiLocale): String {
        val rawAction = args.value("action")?.lowercase()
        if (rawAction == "tap") {
            val label = pick(locale, de = "Tippen", en = "Tap")
            val x = args.value("x")
            val y = args.value("y")
            return if (x != null && y != null) "$label ($x, $y)" else label
        }
        val target = args.preview("text") ?: args.preview("target")
        val action = when (rawAction) {
            "click_text" -> pick(locale, de = "Antippen", en = "Tap")
            "set_text" -> pick(locale, de = "Text eingeben", en = "Type text")
            "scroll_forward" -> pick(locale, de = "Weiterscrollen", en = "Scroll forward")
            "scroll_backward" -> pick(locale, de = "Zurückscrollen", en = "Scroll back")
            "global_back" -> pick(locale, de = "Zurück-Taste", en = "Back button")
            "global_home" -> pick(locale, de = "Zum Startbildschirm", en = "Go to home screen")
            "global_recents" -> pick(locale, de = "Letzte Apps öffnen", en = "Open recent apps")
            null -> null
            else -> args.value("action")
        } ?: return messagePreview(target, locale)
        return if (target.isNullOrBlank()) action else "$action: ${messagePreview(target, locale)}"
    }

    private fun fallbackSummary(args: ParsedArgs, raw: String): String {
        if (args.fields.isEmpty()) return sanitize(raw, MAX_PREVIEW_CHARS).takeUnless { it == "{}" }.orEmpty()
        return args.fields.entries
            .take(MAX_FALLBACK_FIELDS)
            .joinToString(" · ") { (k, v) -> "${sanitize(k.replace('_', ' '), MAX_VALUE_CHARS)}: ${sanitize(v, MAX_VALUE_CHARS)}" }
    }

    private class ParsedArgs(val fields: Map<String, String>, val truncated: Boolean = false) {
        fun raw(key: String): String? = fields[key]
        fun value(key: String): String? = fields[key]?.let { sanitize(it, MAX_VALUE_CHARS) }?.ifBlank { null }
        fun fullValue(key: String): String? = fields[key]?.let { sanitize(it, 512) }?.ifBlank { null }
        fun preview(key: String): String? = fields[key]?.let { sanitize(it, MAX_PREVIEW_CHARS) }?.ifBlank { null }
    }

    private fun formatHostAndPath(rawUrl: String?): String {
        val clean = rawUrl?.trim().orEmpty()
        if (clean.isEmpty()) return ""
        val parsed = try {
            val uri = URI(clean)
            val host = uri.host?.trim().orEmpty()
            val path = uri.rawPath?.trim().orEmpty()
            if (host.isNotEmpty()) "$host$path" else ""
        } catch (_: Exception) {
            ""
        }
        val target = parsed.ifEmpty {
            clean.removePrefix("https://").removePrefix("http://").substringBefore('?').substringBefore('#')
        }
        return sanitize(target, MAX_PREVIEW_CHARS)
    }

    private fun parseArgs(raw: String): ParsedArgs {
        val trimmed = raw.trim()
        val strict = try {
            val obj = JSONObject(trimmed)
            obj.keys().asSequence().associateWith { key ->
                val v = obj.opt(key)
                if (v == null || v == JSONObject.NULL) "" else v.toString()
            }
        } catch (_: Exception) {
            null
        }
        if (strict != null) return ParsedArgs(strict.toSortedMap(), truncated = false)

        // PolicyGate truncates long summaries to 200 chars, which breaks JSON; recover top-level fields only
        // so nested objects/arrays can never spoof top-level keys such as `to`, `number`, or `packageName`.
        return ParsedArgs(parseTruncatedTopLevel(trimmed), truncated = true)
    }

    private fun parseTruncatedTopLevel(raw: String): Map<String, String> {
        if (!raw.startsWith("{")) return emptyMap()
        val len = raw.length
        var i = 1
        val out = linkedMapOf<String, String>()

        fun skipWs() {
            while (i < len && raw[i].isWhitespace()) i++
        }

        fun readJsonString(): Pair<String, Boolean> {
            i++ // opening quote
            val start = i
            while (i < len) {
                when (raw[i]) {
                    '\\' -> {
                        i += 2
                        if (i > len) i = len
                    }
                    '"' -> {
                        val content = raw.substring(start, i)
                        i++
                        return content to true
                    }
                    else -> i++
                }
            }
            return raw.substring(start, len) to false
        }

        fun skipNested() {
            var depth = 0
            while (i < len) {
                when (raw[i]) {
                    '"' -> readJsonString()
                    '{', '[' -> {
                        depth++
                        i++
                    }
                    '}', ']' -> {
                        depth--
                        i++
                        if (depth == 0) return
                    }
                    else -> i++
                }
            }
        }

        while (i < len) {
            skipWs()
            if (i >= len || raw[i] == '}') break
            if (raw[i] == ',') {
                i++
                continue
            }
            if (raw[i] != '"') break
            val (rawKey, keyClosed) = readJsonString()
            if (!keyClosed) break
            val key = unescapeJsonString(rawKey)
            skipWs()
            if (i >= len || raw[i] != ':') break
            i++
            skipWs()
            if (i >= len) break
            when (raw[i]) {
                '"' -> {
                    val (rawVal, valClosed) = readJsonString()
                    out.putIfAbsent(key, unescapeJsonString(rawVal))
                    if (!valClosed) break
                }
                '{', '[' -> skipNested()
                else -> {
                    val start = i
                    while (i < len && raw[i] != ',' && raw[i] != '}' && !raw[i].isWhitespace()) i++
                    val token = raw.substring(start, i)
                    if (PRIMITIVE_TOKEN.matches(token)) {
                        out.putIfAbsent(key, if (token == "null") "" else token)
                    } else {
                        break
                    }
                }
            }
        }
        return out
    }

    private fun unescapeJsonString(escaped: String): String {
        if (!escaped.contains('\\')) return escaped
        val sb = StringBuilder(escaped.length)
        var i = 0
        val len = escaped.length
        while (i < len) {
            val c = escaped[i++]
            if (c != '\\') {
                sb.append(c)
                continue
            }
            if (i >= len) break
            when (val esc = escaped[i++]) {
                '"', '\\', '/' -> sb.append(esc)
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'u' -> {
                    if (i + 4 <= len) {
                        val code = escaped.substring(i, i + 4).toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 4
                            continue
                        }
                    }
                    while (i < len && escaped[i].let { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                        i++
                    }
                }
                else -> sb.append(esc)
            }
        }
        return sb.toString()
    }

    private val ATTACHED_FILES_BLOCK_RE = Regex("(?:\\r?\\n)?\\[Attached files:\\s*([^\\]]+)\\]\\s*$")
    private val ATTACHMENT_ENTRY_RE = Regex("^(.+?)\\s*\\(([^,)]+),\\s*([^)]+)\\)$")
    private val SYNTHETIC_VOICE_PROMPTS = listOf(
        "Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.",
        "Please listen to this voice message and handle my request directly."
    )
    private val SYNTHETIC_FILE_PROMPTS = listOf(
        "Please inspect the attached file(s).",
        "Bitte schau dir die angehängte(n) Datei(en) an."
    )

    /**
     * Strips internal `[Attached files: /data/data/... (name, mime)]` metadata and synthetic
     * voice/attachment wrapper instructions from a user message so the UI stays human-friendly.
     */
    fun formatUserMessageForDisplay(rawText: String, locale: UiLocale): FormattedUserMessage {
        val trimmed = rawText.trim()
        val match = ATTACHED_FILES_BLOCK_RE.find(trimmed)
        val bodyWithoutAttachments = if (match != null) {
            trimmed.substring(0, match.range.first).trim()
        } else {
            trimmed
        }
        val attachments = if (match != null) {
            parseAttachmentLabels(match.groupValues[1], locale)
        } else {
            emptyList()
        }

        val isSyntheticVoice = isSyntheticPrompt(bodyWithoutAttachments, SYNTHETIC_VOICE_PROMPTS)
        val isSyntheticFile = isSyntheticPrompt(bodyWithoutAttachments, SYNTHETIC_FILE_PROMPTS)
        val isSynthetic = isSyntheticVoice || isSyntheticFile

        val displayText = when {
            isSynthetic && attachments.isNotEmpty() -> ""
            isSyntheticVoice -> pick(locale, de = "🎙 Sprachnachricht", en = "🎙 Voice message")
            isSyntheticFile -> pick(locale, de = "📎 Anhang", en = "📎 Attachment")
            else -> bodyWithoutAttachments
        }
        return FormattedUserMessage(
            text = displayText,
            attachments = attachments,
            isSyntheticPrompt = isSynthetic
        )
    }

    /**
     * Turns a stored order title into a clean human heading — replacing synthetic voice/file
     * wrapper prompts (including older mid-word truncated ones) and stripping raw attachment tags.
     */
    fun formatOrderTitle(rawTitle: String, source: String, locale: UiLocale): String {
        val stripped = ATTACHED_FILES_BLOCK_RE.replace(rawTitle.trim(), "").trim()
        if (stripped.isEmpty()) {
            return if (source.equals("voice", ignoreCase = true)) {
                pick(locale, de = "🎙 Sprachnachricht", en = "🎙 Voice message")
            } else {
                pick(locale, de = "Chat", en = "Chat")
            }
        }
        if (isSyntheticPrompt(stripped, SYNTHETIC_VOICE_PROMPTS)) {
            return pick(locale, de = "🎙 Sprachnachricht", en = "🎙 Voice message")
        }
        if (isSyntheticPrompt(stripped, SYNTHETIC_FILE_PROMPTS)) {
            return pick(locale, de = "📎 Anhang", en = "📎 Attachment")
        }
        return stripped
    }

    private fun isSyntheticPrompt(text: String, candidates: List<String>): Boolean {
        val norm = text.trim()
        if (norm.length < 16) return false
        return candidates.any { full ->
            full.equals(norm, ignoreCase = true) ||
                (norm.length <= full.length && full.startsWith(norm, ignoreCase = true))
        }
    }

    private fun parseAttachmentLabels(rawList: String, locale: UiLocale): List<String> {
        // Entries are separated by ", " after a closing ")" or between bare paths.
        val parts = rawList.split(Regex("(?<=\\)),\\s*"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return parts.map { entry ->
            val m = ATTACHMENT_ENTRY_RE.matchEntire(entry)
            val fileName = if (m != null) {
                m.groupValues[2].trim()
            } else {
                entry.substringAfterLast('/').substringAfterLast('\\').trim().ifEmpty { entry }
            }
            val mime = m?.groupValues?.get(3)?.trim()?.lowercase().orEmpty()
            val isVoiceClip = fileName.equals("voice-input.wav", ignoreCase = true) ||
                (mime.startsWith("audio/") && fileName.contains("voice", ignoreCase = true))
            when {
                isVoiceClip -> pick(locale, de = "🎙 Sprachnachricht", en = "🎙 Voice message")
                mime.startsWith("audio/") -> "🎙 $fileName"
                mime.startsWith("image/") -> "🖼 $fileName"
                else -> "📎 $fileName"
            }
        }
    }

    private fun sanitize(value: String, maxChars: Int): String {
        val flat = UNSAFE_CHARS.replace(value, " ").replace(WHITESPACE_RUN, " ").trim()
        return if (flat.length <= maxChars) flat else flat.take(maxChars - 1).trimEnd() + "…"
    }

    private fun sanitizePlain(value: String, maxChars: Int): String =
        UNSAFE_CHARS.replace(value, " ").replace(WHITESPACE_RUN, " ").trim().take(maxChars)
            .trimEnd { it.isHighSurrogate() } // never keep half an emoji at the cut
            .trim()
}
