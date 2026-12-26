package io.paila.tolino.core

import java.time.Instant

enum class HandoffAction {
    IGNORE,
    OPEN_NOW,
    SHOW_CARD
}

object HandoffPolicy {
    fun decide(
        handoff: Handoff?,
        lastHandledId: String?,
        articleAvailableLocally: Boolean,
        onHomeOrNoInputSinceResume: Boolean,
        nowEpochMs: Long
    ): HandoffAction {
        if (handoff == null) return HandoffAction.IGNORE
        if (handoff.id == lastHandledId) return HandoffAction.IGNORE
        if (isExpired(handoff, nowEpochMs)) return HandoffAction.IGNORE
        if (!articleAvailableLocally) return HandoffAction.IGNORE
        return if (onHomeOrNoInputSinceResume) HandoffAction.OPEN_NOW else HandoffAction.SHOW_CARD
    }

    fun isExpired(handoff: Handoff, nowEpochMs: Long): Boolean {
        val expiresMs = try {
            Instant.parse(handoff.expiresAt).toEpochMilli()
        } catch (_: Exception) {
            return true
        }
        return expiresMs <= nowEpochMs
    }
}
