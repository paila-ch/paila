package io.paila.tolino

import android.content.Context
import android.content.SharedPreferences
import io.paila.tolino.core.KeyConfig
import io.paila.tolino.core.LearnedKey
import io.paila.tolino.core.Paginator
import io.paila.tolino.core.Slot
import io.paila.tolino.eink.EinkRefresher

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        // The default text grew; readers still on a smaller size move up to it once.
        if (sp.getInt(KEY_FONT_SCALE_VERSION, 1) < FONT_SCALE_VERSION) {
            val edit = sp.edit().putInt(KEY_FONT_SCALE_VERSION, FONT_SCALE_VERSION)
            if (fontSizeSp < Paginator.DEFAULT_FONT_SP) edit.remove(KEY_FONT_SIZE_SP)
            edit.apply()
        }
    }

    var baseUrl: String
        get() = sp.getString(KEY_BASE_URL, "").orEmpty()
        set(value) { sp.edit().putString(KEY_BASE_URL, value).apply() }

    var fallbackUrl: String
        get() = sp.getString(KEY_FALLBACK_URL, "").orEmpty()
        set(value) { sp.edit().putString(KEY_FALLBACK_URL, value).apply() }

    var token: String
        get() = sp.getString(KEY_TOKEN, "").orEmpty()
        set(value) { sp.edit().putString(KEY_TOKEN, value).apply() }

    var fontSizeSp: Int
        get() = Paginator.normalizeFontSize(sp.getInt(KEY_FONT_SIZE_SP, Paginator.DEFAULT_FONT_SP))
        set(value) { sp.edit().putInt(KEY_FONT_SIZE_SP, Paginator.normalizeFontSize(value)).apply() }

    /** The edition chosen on Home; null means the day's first one. */
    var selectedSlot: Slot?
        get() = Slot.fromId(sp.getString(KEY_SELECTED_SLOT, null))
        set(value) { sp.edit().putString(KEY_SELECTED_SLOT, value?.id).apply() }

    var lastHandoffId: String?
        get() = sp.getString(KEY_LAST_HANDOFF_ID, null)
        set(value) { sp.edit().putString(KEY_LAST_HANDOFF_ID, value).apply() }

    var einkMode: String
        get() = sp.getString(KEY_EINK_MODE, EinkRefresher.MODE_OFF) ?: EinkRefresher.MODE_OFF
        set(value) { sp.edit().putString(KEY_EINK_MODE, value).apply() }

    var lastSyncStatus: String
        get() = sp.getString(KEY_LAST_SYNC_STATUS, "Noch nie synchronisiert").orEmpty()
        set(value) { sp.edit().putString(KEY_LAST_SYNC_STATUS, value).apply() }

    var lastSyncTimeMs: Long
        get() = sp.getLong(KEY_LAST_SYNC_TIME_MS, 0L)
        set(value) { sp.edit().putLong(KEY_LAST_SYNC_TIME_MS, value).apply() }

    var returnButtonY: Int?
        get() = if (sp.contains(KEY_RETURN_BUTTON_Y)) sp.getInt(KEY_RETURN_BUTTON_Y, 0) else null
        set(value) { sp.edit().apply { if (value == null) remove(KEY_RETURN_BUTTON_Y) else putInt(KEY_RETURN_BUTTON_Y, value) }.apply() }

    var bluetoothBeforeFlight: Boolean
        get() = sp.getBoolean(KEY_BLUETOOTH_BEFORE_FLIGHT, false)
        set(value) { sp.edit().putBoolean(KEY_BLUETOOTH_BEFORE_FLIGHT, value).apply() }

    var lastInputTimeMs: Long
        get() = sp.getLong(KEY_LAST_INPUT_TIME_MS, 0L)
        set(value) { sp.edit().putLong(KEY_LAST_INPUT_TIME_MS, value).apply() }

    fun getKeyConfig(): KeyConfig {
        val next = if (sp.contains(KEY_NEXT_KEY_CODE) || sp.contains(KEY_NEXT_SCAN_CODE)) {
            LearnedKey(sp.getInt(KEY_NEXT_KEY_CODE, 0), sp.getInt(KEY_NEXT_SCAN_CODE, 0))
        } else {
            null
        }
        val prev = if (sp.contains(KEY_PREV_KEY_CODE) || sp.contains(KEY_PREV_SCAN_CODE)) {
            LearnedKey(sp.getInt(KEY_PREV_KEY_CODE, 0), sp.getInt(KEY_PREV_SCAN_CODE, 0))
        } else {
            null
        }
        return KeyConfig(nextKey = next, prevKey = prev)
    }

    fun setNextKey(keyCode: Int, scanCode: Int) {
        sp.edit()
            .putInt(KEY_NEXT_KEY_CODE, keyCode)
            .putInt(KEY_NEXT_SCAN_CODE, scanCode)
            .apply()
    }

    fun setPrevKey(keyCode: Int, scanCode: Int) {
        sp.edit()
            .putInt(KEY_PREV_KEY_CODE, keyCode)
            .putInt(KEY_PREV_SCAN_CODE, scanCode)
            .apply()
    }

    fun hasToken(): Boolean = token.isNotBlank()

    companion object {
        private const val PREFS_NAME = "paila_tolino"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_FALLBACK_URL = "fallback_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_FONT_SIZE_SP = "font_size_sp"
        private const val KEY_FONT_SCALE_VERSION = "font_scale_version"
        private const val FONT_SCALE_VERSION = 2
        private const val KEY_SELECTED_SLOT = "selected_slot"
        private const val KEY_LAST_HANDOFF_ID = "last_handoff_id"
        private const val KEY_EINK_MODE = "eink_mode"
        private const val KEY_LAST_SYNC_STATUS = "last_sync_status"
        private const val KEY_LAST_SYNC_TIME_MS = "last_sync_time_ms"
        private const val KEY_LAST_INPUT_TIME_MS = "last_input_time_ms"
        private const val KEY_RETURN_BUTTON_Y = "return_button_y"
        private const val KEY_BLUETOOTH_BEFORE_FLIGHT = "bluetooth_before_flight"
        private const val KEY_NEXT_KEY_CODE = "next_key_code"
        private const val KEY_NEXT_SCAN_CODE = "next_scan_code"
        private const val KEY_PREV_KEY_CODE = "prev_key_code"
        private const val KEY_PREV_SCAN_CODE = "prev_scan_code"
    }
}
