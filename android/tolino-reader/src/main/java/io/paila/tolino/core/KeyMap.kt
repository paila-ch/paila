package io.paila.tolino.core

enum class KeyAction {
    NONE,
    NEXT,
    PREV
}

data class LearnedKey(val keyCode: Int, val scanCode: Int)

data class KeyConfig(
    val nextKey: LearnedKey? = null,
    val prevKey: LearnedKey? = null
)

object KeyMap {
    const val KEYCODE_DPAD_UP = 19
    const val KEYCODE_DPAD_DOWN = 20
    const val KEYCODE_DPAD_LEFT = 21
    const val KEYCODE_DPAD_RIGHT = 22
    const val KEYCODE_VOLUME_UP = 24
    const val KEYCODE_VOLUME_DOWN = 25
    const val KEYCODE_PAGE_UP = 92
    const val KEYCODE_PAGE_DOWN = 93

    fun map(keyCode: Int, scanCode: Int, config: KeyConfig = KeyConfig()): KeyAction {
        if (matchesLearned(keyCode, scanCode, config.nextKey)) return KeyAction.NEXT
        if (matchesLearned(keyCode, scanCode, config.prevKey)) return KeyAction.PREV
        return when (keyCode) {
            KEYCODE_PAGE_DOWN, KEYCODE_VOLUME_DOWN, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_DOWN -> KeyAction.NEXT
            KEYCODE_PAGE_UP, KEYCODE_VOLUME_UP, KEYCODE_DPAD_LEFT, KEYCODE_DPAD_UP -> KeyAction.PREV
            else -> KeyAction.NONE
        }
    }

    private fun matchesLearned(keyCode: Int, scanCode: Int, learned: LearnedKey?): Boolean {
        if (learned == null) return false
        return if (keyCode == 0) {
            learned.keyCode == 0 && learned.scanCode > 0 && scanCode == learned.scanCode
        } else {
            learned.keyCode != 0 && keyCode == learned.keyCode
        }
    }
}

class PageTurnDebounce(private val minIntervalMs: Long = 120L) {
    private var lastAcceptedMs: Long = Long.MIN_VALUE

    fun allow(nowMs: Long): Boolean {
        if (lastAcceptedMs != Long.MIN_VALUE && (nowMs - lastAcceptedMs) < minIntervalMs) {
            return false
        }
        lastAcceptedMs = nowMs
        return true
    }

    fun reset() {
        lastAcceptedMs = Long.MIN_VALUE
    }
}
