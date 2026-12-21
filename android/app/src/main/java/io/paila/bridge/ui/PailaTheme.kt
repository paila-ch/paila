package io.paila.bridge.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import io.paila.bridge.PailaBridgeService
import java.util.Calendar
import java.util.Locale

/** Curated colour and typography set for one look of the companion UI. All colours are ARGB ints. */
data class PailaPalette(
    val mode: String,
    val bg: Int,
    val card: Int,
    val cardBorder: Int,
    val textPrimary: Int,
    val textMuted: Int,
    val live: Int,
    val accent: Int,
    val amber: Int,
    val paused: Int,
    val btnPrimaryBg: Int,
    val btnPrimaryText: Int,
    /** False when continuous motion, ripples or fade timers must be avoided (e.g. E-Ink). */
    val animate: Boolean,
    /** True for E-Ink displays: crisp opaque strokes, no translucency, stepped Swiss-watch dial. */
    val isEInk: Boolean = !animate,
    /** True for dark backgrounds so system bars and alert tints adapt properly. */
    val isDark: Boolean = mode == PailaHumanFormatter.THEME_NIGHT || mode == PailaHumanFormatter.THEME_AMBER_NIGHT,
    /** Multiplier applied to base companion text sizes. */
    val fontScale: Float = if (isEInk) 1.35f else 1.15f,
    /** Minimum touch target height (dp) for primary/secondary pill buttons. */
    val minButtonHeightDp: Int = if (isEInk) 64 else 56,
    /** Card, chip, and input border width in dp. */
    val borderWidthDp: Int = if (isEInk) 2 else 1
) {
    companion object {
        /** OLED / LCD phones: true-black canvas prevents OLED glow and desk burn-in. */
        val NIGHT = PailaPalette(
            mode = PailaHumanFormatter.THEME_NIGHT,
            bg = Color.parseColor("#000000"),
            card = Color.parseColor("#0D1524"),
            cardBorder = Color.parseColor("#24344D"),
            textPrimary = Color.parseColor("#F8FAFC"),
            textMuted = Color.parseColor("#CBD5E1"),
            live = Color.parseColor("#34D399"),
            accent = Color.parseColor("#38BDF8"),
            amber = Color.parseColor("#FBBF24"),
            paused = Color.parseColor("#94A3B8"),
            btnPrimaryBg = Color.parseColor("#34D399"),
            btnPrimaryText = Color.parseColor("#06101C"),
            animate = true,
            isEInk = false,
            isDark = true,
            fontScale = 1.15f,
            minButtonHeightDp = 56,
            borderWidthDp = 1
        )

        /** Boox / E-Ink readers and daylight use: pure white canvas, true black ink, crisp borders (zero muddy dithering). */
        val PAPER = PailaPalette(
            mode = PailaHumanFormatter.THEME_PAPER,
            bg = Color.parseColor("#FFFFFF"),
            card = Color.parseColor("#FFFFFF"),
            cardBorder = Color.parseColor("#1E293B"),
            textPrimary = Color.parseColor("#000000"),
            textMuted = Color.parseColor("#1F2937"),
            live = Color.parseColor("#065F46"),
            accent = Color.parseColor("#075985"),
            amber = Color.parseColor("#92400E"),
            paused = Color.parseColor("#374151"),
            btnPrimaryBg = Color.parseColor("#000000"),
            btnPrimaryText = Color.parseColor("#FFFFFF"),
            animate = false,
            isEInk = true,
            isDark = false,
            fontScale = 1.35f,
            minButtonHeightDp = 64,
            borderWidthDp = 2
        )

        /** Warm, calm daytime palette for phones/tablets: soft cream canvas, charcoal ink, generous senior-friendly sizing. */
        val WARM_DAY = PailaPalette(
            mode = PailaHumanFormatter.THEME_WARM_DAY,
            bg = Color.parseColor("#FAF7F2"),
            card = Color.parseColor("#FFFFFF"),
            cardBorder = Color.parseColor("#C4B9A8"),
            textPrimary = Color.parseColor("#1C1917"),
            textMuted = Color.parseColor("#44403C"),
            live = Color.parseColor("#047857"),
            accent = Color.parseColor("#0369A1"),
            amber = Color.parseColor("#B45309"),
            paused = Color.parseColor("#57534E"),
            btnPrimaryBg = Color.parseColor("#047857"),
            btnPrimaryText = Color.parseColor("#FFFFFF"),
            animate = true,
            isEInk = false,
            isDark = false,
            fontScale = 1.25f,
            minButtonHeightDp = 62,
            borderWidthDp = 1
        )

        /** True-black low-blue evening/bedside palette: warm amber & soft parchment accents, zero OLED glow. */
        val AMBER_NIGHT = PailaPalette(
            mode = PailaHumanFormatter.THEME_AMBER_NIGHT,
            bg = Color.parseColor("#000000"),
            card = Color.parseColor("#120E09"),
            cardBorder = Color.parseColor("#3B2E1E"),
            textPrimary = Color.parseColor("#F5E6CC"),
            textMuted = Color.parseColor("#BFA98A"),
            live = Color.parseColor("#D4A359"),
            accent = Color.parseColor("#E08E45"),
            amber = Color.parseColor("#F59E0B"),
            paused = Color.parseColor("#8C7B6B"),
            btnPrimaryBg = Color.parseColor("#E5942B"),
            btnPrimaryText = Color.parseColor("#000000"),
            animate = true,
            isEInk = false,
            isDark = true,
            fontScale = 1.20f,
            minButtonHeightDp = 60,
            borderWidthDp = 1
        )
    }
}

/** Persisted look & language preferences (`paila_bridge_prefs`) plus small drawing helpers. */
object PailaTheme {
    const val KEY_THEME = "ui_theme"
    const val KEY_UI_PROFILE = "ui_profile"
    const val KEY_PINNED_ACTIONS = "ui_pinned_actions"
    const val KEY_PINNED_NOTE = "ui_pinned_note"
    const val KEY_PINNED_NOTE_ORDER_ID = "ui_pinned_note_order_id"
    const val KEY_UI_PROFILE_SYNCED_AT = "ui_profile_synced_at"
    const val KEY_LANG = "ui_lang"
    const val KEY_TTS_RATE = "tts_rate"
    const val KEY_TTS_VOICE = "tts_voice"
    const val KEY_TTS_VOICE_LABEL = "tts_voice_label"
    const val KEY_STT_MODE = "stt_mode"
    const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
    const val KEY_DEV_UNLOCKED = "dev_unlocked"
    const val KEY_SUPPORT_HUB_URL = "support_hub_url"
    const val KEY_SUPPORT_TOKEN = "support_token"
    const val DEFAULT_SUPPORT_HUB_URL = "https://hub.paila.io"

    const val THEME_AUTO = PailaHumanFormatter.THEME_AUTO
    const val THEME_PAPER = PailaHumanFormatter.THEME_PAPER
    const val THEME_NIGHT = PailaHumanFormatter.THEME_NIGHT
    const val THEME_WARM_DAY = PailaHumanFormatter.THEME_WARM_DAY
    const val THEME_AMBER_NIGHT = PailaHumanFormatter.THEME_AMBER_NIGHT

    const val PROFILE_STANDARD = PailaHumanFormatter.PROFILE_STANDARD
    const val PROFILE_SIMPLE = PailaHumanFormatter.PROFILE_SIMPLE

    const val LANG_AUTO = "auto"
    const val LANG_DE = "de"
    const val LANG_EN = "en"

    const val VOICE_SYSTEM = "system"
    const val VOICE_DII = "dii"
    const val VOICE_KERSTIN = "kerstin"
    const val VOICE_THORSTEN = "thorsten"
    const val DEFAULT_TTS_RATE = 1.0f
    const val SIMPLE_DEFAULT_TTS_RATE = 0.7f
    const val MIN_TTS_RATE = 0.5f
    const val MAX_TTS_RATE = 1.5f

    const val STT_SYSTEM = "system"
    const val STT_IN_APP = "in_app"

    private val THEME_VALUES = PailaHumanFormatter.SUPPORTED_THEMES
    private val LANG_VALUES = setOf(LANG_AUTO, LANG_DE, LANG_EN)
    private val VOICE_VALUES = setOf(VOICE_SYSTEM, VOICE_DII, VOICE_KERSTIN, VOICE_THORSTEN)
    private val DYNAMIC_VOICE_ID_RE = Regex("^[A-Za-z0-9._-]{2,80}$")
    private val STT_VALUES = setOf(STT_SYSTEM, STT_IN_APP)

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)

    fun themePreference(context: Context): String =
        PailaHumanFormatter.normalizeThemePreference(prefs(context).getString(KEY_THEME, THEME_AUTO))

    fun setThemePreference(context: Context, value: String) {
        val clean = value.trim().lowercase(Locale.ROOT)
        require(clean in THEME_VALUES) { "Unknown theme '$value'" }
        prefs(context).edit().putString(KEY_THEME, clean).apply()
    }

    fun uiProfile(context: Context): UiProfile =
        PailaHumanFormatter.normalizeUiProfile(prefs(context).getString(KEY_UI_PROFILE, PROFILE_STANDARD))

    fun setUiProfile(context: Context, profile: UiProfile) {
        prefs(context).edit().putString(KEY_UI_PROFILE, profile.wireValue).apply()
    }

    fun setUiProfile(context: Context, rawValue: String) {
        setUiProfile(context, PailaHumanFormatter.normalizeUiProfile(rawValue))
    }

    fun pinnedActions(context: Context): List<PinnedAction> =
        PailaHumanFormatter.parsePinnedActionsJson(prefs(context).getString(KEY_PINNED_ACTIONS, null))

    fun setPinnedActions(context: Context, actions: List<PinnedAction>) {
        val serialized = PailaHumanFormatter.serializePinnedActionsJson(actions)
        prefs(context).edit().putString(KEY_PINNED_ACTIONS, serialized).apply()
    }

    fun pinnedNote(context: Context): String =
        prefs(context).getString(KEY_PINNED_NOTE, "")?.trim().orEmpty()

    fun pinnedNoteOrderId(context: Context): String =
        prefs(context).getString(KEY_PINNED_NOTE_ORDER_ID, "")?.trim().orEmpty()

    fun setPinnedNote(context: Context, note: String, orderId: String? = null) {
        val trimmedNote = note.trim().take(500)
        val trimmedId = orderId?.trim().orEmpty()
        val editor = prefs(context).edit().putString(KEY_PINNED_NOTE, trimmedNote)
        if (trimmedNote.isEmpty() || trimmedId.isEmpty()) {
            editor.remove(KEY_PINNED_NOTE_ORDER_ID)
        } else {
            editor.putString(KEY_PINNED_NOTE_ORDER_ID, trimmedId)
        }
        editor.apply()
    }

    fun lastUiProfileSyncedAt(context: Context): Long =
        prefs(context).getLong(KEY_UI_PROFILE_SYNCED_AT, 0L)

    fun setLastUiProfileSyncedAt(context: Context, updatedAtMs: Long) {
        prefs(context).edit().putLong(KEY_UI_PROFILE_SYNCED_AT, updatedAtMs.coerceAtLeast(0L)).apply()
    }

    fun languagePreference(context: Context): String =
        prefs(context).getString(KEY_LANG, LANG_AUTO)?.takeIf { it in LANG_VALUES } ?: LANG_AUTO

    fun setLanguagePreference(context: Context, value: String) {
        require(value in LANG_VALUES) { "Unknown language '$value'" }
        prefs(context).edit().putString(KEY_LANG, value).apply()
    }

    fun defaultTtsRateForProfile(profile: UiProfile): Float =
        if (profile == UiProfile.SIMPLE) SIMPLE_DEFAULT_TTS_RATE else DEFAULT_TTS_RATE

    fun resolveTtsRate(storedRate: Float?, profile: UiProfile): Float {
        val fallback = defaultTtsRateForProfile(profile)
        return sanitizeTtsRate(storedRate ?: fallback, fallback)
    }

    fun hasExplicitTtsRate(context: Context): Boolean =
        prefs(context).contains(KEY_TTS_RATE)

    fun ttsRate(context: Context): Float {
        val sp = prefs(context)
        val profile = uiProfile(context)
        val stored = if (sp.contains(KEY_TTS_RATE)) sp.getFloat(KEY_TTS_RATE, Float.NaN) else null
        return resolveTtsRate(stored, profile)
    }

    fun setTtsRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_TTS_RATE, sanitizeTtsRate(rate)).apply()
    }

    fun clearTtsRateOverride(context: Context) {
        prefs(context).edit().remove(KEY_TTS_RATE).apply()
    }

    fun sanitizeTtsRate(rate: Float, fallback: Float = DEFAULT_TTS_RATE): Float {
        val safeFallback = (if (fallback.isFinite()) fallback else DEFAULT_TTS_RATE).coerceIn(MIN_TTS_RATE, MAX_TTS_RATE)
        return (if (rate.isFinite()) rate else safeFallback).coerceIn(MIN_TTS_RATE, MAX_TTS_RATE)
    }

    fun isValidTtsVoiceId(raw: String?): Boolean =
        raw != null && (raw in VOICE_VALUES || DYNAMIC_VOICE_ID_RE.matches(raw))

    fun isExplicitTtsVoice(raw: String?): Boolean = isValidTtsVoiceId(raw)

    fun resolveTtsVoice(raw: String?): String = raw?.takeIf { isValidTtsVoiceId(it) } ?: VOICE_SYSTEM

    fun resolveSttMode(raw: String?): String = raw?.takeIf { it in STT_VALUES } ?: STT_SYSTEM

    fun hasExplicitTtsVoice(context: Context): Boolean =
        isExplicitTtsVoice(prefs(context).getString(KEY_TTS_VOICE, null))

    fun ttsVoice(context: Context): String =
        resolveTtsVoice(prefs(context).getString(KEY_TTS_VOICE, null))

    fun setTtsVoice(context: Context, value: String) {
        require(isValidTtsVoiceId(value)) { "Unknown voice '$value'" }
        prefs(context).edit().putString(KEY_TTS_VOICE, value).apply()
    }

    fun ttsVoiceLabel(context: Context): String =
        prefs(context).getString(KEY_TTS_VOICE_LABEL, null)?.trim().orEmpty()

    fun setTtsVoiceLabel(context: Context, label: String) {
        prefs(context).edit().putString(KEY_TTS_VOICE_LABEL, label.trim().take(80)).apply()
    }

    fun sttMode(context: Context): String =
        resolveSttMode(prefs(context).getString(KEY_STT_MODE, null))

    fun setSttMode(context: Context, value: String) {
        require(value in STT_VALUES) { "Unknown STT mode '$value'" }
        prefs(context).edit().putString(KEY_STT_MODE, value).apply()
    }

    /**
     * Effective skin mode (`paper`, `night`, `warm_day`, `amber_night`), resolving `auto` from
     * the device's E-Ink fingerprint, local hour, and optional cached ambient light reading.
     */
    fun resolvedThemeMode(
        context: Context,
        ambientLux: Float? = null,
        hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    ): String = PailaHumanFormatter.resolveThemeMode(
        preference = themePreference(context),
        manufacturer = Build.MANUFACTURER,
        brand = Build.BRAND,
        model = Build.MODEL,
        hourOfDay = hourOfDay,
        ambientLux = ambientLux
    )

    fun paletteForMode(mode: String): PailaPalette = when (mode) {
        THEME_PAPER -> PailaPalette.PAPER
        THEME_WARM_DAY -> PailaPalette.WARM_DAY
        THEME_AMBER_NIGHT -> PailaPalette.AMBER_NIGHT
        else -> PailaPalette.NIGHT
    }

    fun palette(context: Context, ambientLux: Float? = null): PailaPalette =
        paletteForMode(resolvedThemeMode(context, ambientLux))

    fun locale(context: Context): UiLocale = when (languagePreference(context)) {
        LANG_DE -> UiLocale.DE
        LANG_EN -> UiLocale.EN
        else -> UiLocale.fromLanguage(Locale.getDefault().language)
    }

    fun isOnboardingCompleted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONBOARDING_COMPLETED, false)

    fun setOnboardingCompleted(context: Context) {
        prefs(context).edit().putBoolean(KEY_ONBOARDING_COMPLETED, true).apply()
    }

    fun isDeveloperUnlocked(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DEV_UNLOCKED, false)

    fun setDeveloperUnlocked(context: Context, unlocked: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEV_UNLOCKED, unlocked).apply()
    }

    fun supportHubUrl(context: Context): String =
        prefs(context).getString(KEY_SUPPORT_HUB_URL, DEFAULT_SUPPORT_HUB_URL)
            ?.trim()?.ifBlank { DEFAULT_SUPPORT_HUB_URL } ?: DEFAULT_SUPPORT_HUB_URL

    fun setSupportHubUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SUPPORT_HUB_URL, url.trim()).apply()
    }

    fun supportToken(context: Context): String =
        prefs(context).getString(KEY_SUPPORT_TOKEN, "")?.trim().orEmpty()

    fun setSupportToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_SUPPORT_TOKEN, token.trim()).apply()
    }

    fun roundedBox(fillColor: Int, strokeColor: Int, strokeWidthPx: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
        }

    fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))
}
