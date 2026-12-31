package io.paila.tolino.core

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

/** Finds taps that do nothing and impatient tapping on one spot. */
class TapUsage(private val log: UsageLog, private val nearPx: Float) {
    private var lastX = 0f
    private var lastY = 0f
    private var lastMs = 0L
    private var run = 0

    fun tap(x: Float, y: Float, timeMs: Long, didSomething: Boolean) {
        if (!didSomething) log.add("quirk.dead")
        val sameSpot = run > 0 && timeMs - lastMs in 0..REPEAT_MS &&
            kotlin.math.abs(x - lastX) < nearPx && kotlin.math.abs(y - lastY) < nearPx
        run = if (sameSpot) run + 1 else 1
        if (run == REPEAT_TAPS) log.add("quirk.repeat")
        lastX = x
        lastY = y
        lastMs = timeMs
    }

    private companion object {
        const val REPEAT_MS = 700L
        const val REPEAT_TAPS = 3
    }
}
