package io.paila.tolino.core

import io.paila.usage.UsageLog

/** Turns shown pages into counts of opened and finished articles and reading time. */
class ReadingUsage(private val log: UsageLog, private val clock: () -> Long) {
    // Only in memory, so that an article counts once however often it is opened again.
    private val opened = HashSet<String>()
    private val finished = HashSet<String>()
    private var pageSince: Long? = null
    private var openedAt = 0L

    fun articleOpened() {
        openedAt = clock()
    }

    fun pageShown(paperId: String, slot: Slot?, articleId: String, lastPage: Boolean) {
        pause()
        pageSince = clock()
        val paper = if (paperId in PAPERS) paperId else "other"
        if (opened.add(articleId)) {
            log.add("open.$paper")
            if (slot != null) log.add("edition.${slot.id}")
        }
        if (lastPage && finished.add(articleId)) log.add("finished.$paper")
    }

    /** Reading stops: another screen, another app or sleep. A page left open counts for [MAX_PAGE_MS] at most. */
    fun pause() {
        val since = pageSince ?: return
        pageSince = null
        log.add("read.seconds", ((clock() - since).coerceIn(0, MAX_PAGE_MS) / 1000).toInt())
    }

    fun backToOverview() {
        if (clock() - openedAt in 0 until BOUNCE_MS) log.add("quirk.bounce")
    }

    private companion object {
        val PAPERS = setOf("derbund", "20min", "linkedin")
        const val MAX_PAGE_MS = 5 * 60_000L
        const val BOUNCE_MS = 5_000L
    }
}
