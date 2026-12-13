package io.paila.bridge.ui

data class ActivityEntry(
    val timestampMs: Long,
    val toolName: String,
    val ok: Boolean
)

/**
 * Thread-safe, bounded, newest-first in-memory log of executed tools for the
 * "Heute erledigt" / "Today's moments" timeline.
 *
 * Repeats of the same tool and outcome (e.g. the Brain's cyclic heartbeat polling
 * `phone.device_status`, `phone.notifications_list`, etc.) are coalesced into the newest
 * entry so background polling cycles cannot flood the timeline or evict user-facing actions.
 */
class ActivityLog(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val entries = ArrayDeque<ActivityEntry>(capacity)

    fun record(toolName: String, ok: Boolean): ActivityEntry = synchronized(entries) {
        val entry = ActivityEntry(timestampMs = clockMs(), toolName = toolName, ok = ok)
        entries.removeIf { it.toolName == toolName && it.ok == ok }
        entries.addFirst(entry)
        while (entries.size > capacity) {
            entries.removeLast()
        }
        entry
    }

    /** Newest-first copy of up to [limit] entries. */
    fun snapshot(limit: Int = capacity): List<ActivityEntry> = synchronized(entries) {
        entries.take(limit.coerceAtLeast(0))
    }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }

    companion object {
        const val DEFAULT_CAPACITY = 10
    }
}
