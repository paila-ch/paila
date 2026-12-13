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
 * Consecutive repeats of the same tool and outcome (e.g. the Brain's heartbeat polling
 * `phone.device_status`) are coalesced into the newest entry so they cannot flood the timeline.
 */
class ActivityLog(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val entries = ArrayDeque<ActivityEntry>(capacity)

    fun record(toolName: String, ok: Boolean): ActivityEntry {
        val entry = ActivityEntry(timestampMs = clockMs(), toolName = toolName, ok = ok)
        synchronized(entries) {
            val newest = entries.firstOrNull()
            if (newest != null && newest.toolName == toolName && newest.ok == ok) {
                entries.removeFirst()
            }
            entries.addFirst(entry)
            while (entries.size > capacity) {
                entries.removeLast()
            }
        }
        return entry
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
