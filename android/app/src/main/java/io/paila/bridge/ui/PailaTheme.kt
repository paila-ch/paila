package io.paila.bridge.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import io.paila.bridge.PailaBridgeService
import java.util.Locale

/** Curated colour set for one look of the companion UI. All colours are ARGB ints. */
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
    /** False for E-Ink: no animation, ripples or translucency, to avoid ghosting and flicker. */
    val animate: Boolean
) {
    val isDark: Boolean get() = mode == PailaHumanFormatter.THEME_NIGHT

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
            animate = true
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
            animate = false
        )
    }
}

/** Persisted look & language preferences (`paila_bridge_prefs`) plus small drawing helpers. */
object PailaTheme {
    const val KEY_THEME = "ui_theme"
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

    const val THEME_AUTO = "auto"
    const val THEME_PAPER = PailaHumanFormatter.THEME_PAPER
    const val THEME_NIGHT = PailaHumanFormatter.THEME_NIGHT

    const val LANG_AUTO = "auto"
    const val LANG_DE = "de"
    const val LANG_EN = "en"

    const val VOICE_SYSTEM = "system"
    const val VOICE_DII = "dii"
    const val VOICE_KERSTIN = "kerstin"
    const val VOICE_THORSTEN = "thorsten"
    const val DEFAULT_TTS_RATE = 1.0f
    const val MIN_TTS_RATE = 0.5f
    const val MAX_TTS_RATE = 1.5f

    const val STT_SYSTEM = "system"
    const val STT_IN_APP = "in_app"

    private val THEME_VALUES = setOf(THEME_AUTO, THEME_PAPER, THEME_NIGHT)
    private val LANG_VALUES = setOf(LANG_AUTO, LANG_DE, LANG_EN)
    private val VOICE_VALUES = setOf(VOICE_SYSTEM, VOICE_DII, VOICE_KERSTIN, VOICE_THORSTEN)
    private val DYNAMIC_VOICE_ID_RE = Regex("^[A-Za-z0-9._-]{2,80}$")
    private val STT_VALUES = setOf(STT_SYSTEM, STT_IN_APP)

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)

    fun themePreference(context: Context): String =
        prefs(context).getString(KEY_THEME, THEME_AUTO)?.takeIf { it in THEME_VALUES } ?: THEME_AUTO

    fun setThemePreference(context: Context, value: String) {
        require(value in THEME_VALUES) { "Unknown theme '$value'" }
        prefs(context).edit().putString(KEY_THEME, value).apply()
    }

    fun languagePreference(context: Context): String =
        prefs(context).getString(KEY_LANG, LANG_AUTO)?.takeIf { it in LANG_VALUES } ?: LANG_AUTO

    fun setLanguagePreference(context: Context, value: String) {
        require(value in LANG_VALUES) { "Unknown language '$value'" }
        prefs(context).edit().putString(KEY_LANG, value).apply()
    }

    fun ttsRate(context: Context): Float =
        sanitizeTtsRate(prefs(context).getFloat(KEY_TTS_RATE, DEFAULT_TTS_RATE))

    fun setTtsRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_TTS_RATE, sanitizeTtsRate(rate)).apply()
    }

    fun sanitizeTtsRate(rate: Float): Float =
        (if (rate.isFinite()) rate else DEFAULT_TTS_RATE).coerceIn(MIN_TTS_RATE, MAX_TTS_RATE)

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

    /** Effective `"paper"` / `"night"` mode, resolving `"auto"` from the device's E-Ink fingerprint. */
    fun resolvedThemeMode(context: Context): String = when (val pref = themePreference(context)) {
        THEME_AUTO -> PailaHumanFormatter.selectDefaultThemeMode(Build.MANUFACTURER, Build.BRAND, Build.MODEL)
        else -> pref
    }

    fun palette(context: Context): PailaPalette =
        if (resolvedThemeMode(context) == THEME_PAPER) PailaPalette.PAPER else PailaPalette.NIGHT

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
