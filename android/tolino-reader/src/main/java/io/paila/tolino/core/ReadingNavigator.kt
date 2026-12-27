package io.paila.tolino.core

/** What fills the space below the end of an article: the next article, or the closing caption. */
data class PageTail(val article: Article?, val page: Page?, val caption: String?)

class ReadingNavigator(
    private val paginator: Paginator,
    private var paper: Paper,
    fontSizeSp: Int = Paginator.DEFAULT_FONT_SP,
    private var widthPx: Int = 1000,
    private var heightPx: Int = 1400,
    private var paragraphGapPx: Int = 24,
    private var titleGapPx: Int = 36,
    private var flowGapPx: Int = 60
) {
    var fontSizeSp: Int = Paginator.normalizeFontSize(fontSizeSp)
        private set

    var articleIndex: Int = 0
        private set

    var pageIndex: Int = 0
        private set

    var isEndPage: Boolean = false
        private set

    // Paragraph requested by a handoff, kept until the reader moves so the first real
    // layout pass can re-resolve it instead of the estimated page's first line.
    private var targetParagraph: Int? = null

    private val cache = LinkedHashMap<String, ArticlePagination>()

    // First-page height of articles entered by reading on from the previous one. Their page 0 is
    // the lower part of the previous article's last page, so it is never shown on its own.
    private val leadHeights = HashMap<Int, Int>()

    val currentArticle: Article?
        get() = paper.articles.getOrNull(articleIndex)

    val currentPaper: Paper
        get() = paper

    val cachedArticleCount: Int
        get() = cache.size

    val totalPagesInArticle: Int
        get() = currentPagination()?.pages?.size ?: 0

    /** How far through the whole paper the reader is, 0..1; pages count within their article's share. */
    val overallProgress: Float
        get() {
            if (paper.articles.isEmpty()) return 0f
            if (isEndPage) return 1f
            val withinArticle = (pageIndex + 1f) / totalPagesInArticle.coerceAtLeast(1)
            return ((articleIndex + withinArticle) / paper.articles.size).coerceIn(0f, 1f)
        }

    fun currentPagination(): ArticlePagination? {
        val article = currentArticle ?: return null
        return getOrPaginate(articleIndex, article)
    }

    fun currentPage(): Page? {
        if (isEndPage) return null
        val pagination = currentPagination() ?: return null
        return pagination.pages.getOrNull(pageIndex)
    }

    fun currentAnchor(): Anchor? {
        if (isEndPage) return null
        return currentPage()?.anchor
    }

    /** Next article (or closing caption) shown below the end of the current one, if it fits. */
    fun currentTail(): PageTail? {
        if (isEndPage) return null
        val pagination = currentPagination() ?: return null
        if (pageIndex != pagination.pages.lastIndex) return null
        val free = freeHeightBelow(pagination)
        val nextArticle = paper.articles.getOrNull(articleIndex + 1)
        if (nextArticle == null) {
            val caption = endPageText()
            val fits = paginator.measureTitle(caption, fontSizeSp, widthPx) <= free
            return if (fits) PageTail(null, null, caption) else null
        }
        val flowed = flowInto(nextArticle, free) ?: return null
        return PageTail(nextArticle, flowed.pages.first(), null)
    }

    private fun freeHeightBelow(pagination: ArticlePagination): Int {
        // A lone page 0 of a flowed article is never current, so the full height always applies.
        val used = paginator.usedHeightPx(pagination, pagination.pages.last(), paragraphGapPx, titleGapPx)
        return heightPx - used - flowGapPx
    }

    /** Paginates [article] to start in [freePx], or null unless its headline and two lines fit there. */
    private fun flowInto(article: Article, freePx: Int): ArticlePagination? {
        if (freePx <= 0) return null
        val lines = getOrPaginate(articleIndex + 1, article)
        val body = lines.paragraphLines.firstOrNull().orEmpty().take(MIN_FLOW_LINES).sumOf { it.heightPx }
        if (lines.titleLines.sumOf { it.heightPx } + titleGapPx + body > freePx) return null
        return getOrPaginate(articleIndex + 1, article, freePx)
    }

    fun endPageText(): String = "Das war «${paper.label}»."

    fun setPaper(newPaper: Paper, startArticleIndex: Int = 0, startPageIndex: Int = 0) {
        paper = newPaper
        targetParagraph = null
        cache.clear()
        leadHeights.clear()
        isEndPage = false
        articleIndex = startArticleIndex.coerceIn(0, (paper.articles.size - 1).coerceAtLeast(0))
        val pagination = currentPagination()
        pageIndex = if (pagination != null) {
            startPageIndex.coerceIn(0, (pagination.pages.size - 1).coerceAtLeast(0))
        } else {
            0
        }
        trimCache()
    }

    fun openArticle(index: Int, startPage: Int = 0) {
        targetParagraph = null
        leadHeights.clear()
        if (paper.articles.isEmpty()) {
            articleIndex = 0
            pageIndex = 0
            isEndPage = false
            return
        }
        articleIndex = index.coerceIn(0, paper.articles.lastIndex)
        isEndPage = false
        val pagination = getOrPaginate(articleIndex, paper.articles[articleIndex])
        pageIndex = startPage.coerceIn(0, (pagination.pages.size - 1).coerceAtLeast(0))
        trimCache()
    }

    fun openArticleAtParagraph(articleId: String, paragraph: Int): Boolean {
        val idx = paper.articles.indexOfFirst { it.id == articleId }
        if (idx < 0) return false
        leadHeights.clear()
        articleIndex = idx
        isEndPage = false
        val pagination = getOrPaginate(idx, paper.articles[idx])
        pageIndex = paginator.pageIndexForParagraph(pagination, paragraph)
        targetParagraph = paragraph
        trimCache()
        return true
    }

    /**
     * Advances to the next page, next article's first page, or the end page after the last article.
     * Returns true if the visible position changed.
     */
    fun next(): Boolean {
        targetParagraph = null
        if (paper.articles.isEmpty() || isEndPage) return false
        val pagination = getOrPaginate(articleIndex, paper.articles[articleIndex])
        if (pageIndex + 1 < pagination.pages.size) {
            pageIndex++
            return true
        }
        if (articleIndex + 1 < paper.articles.size) {
            val flowed = flowInto(paper.articles[articleIndex + 1], freeHeightBelow(pagination))
            when {
                flowed == null -> {
                    articleIndex++
                    pageIndex = 0
                }
                flowed.pages.size > 1 -> {
                    // Its first page was already visible below the previous article.
                    articleIndex++
                    pageIndex = 1
                    leadHeights[articleIndex] = flowed.firstPageHeightPx
                }
                articleIndex + 2 < paper.articles.size -> {
                    // The whole next article was already visible.
                    articleIndex += 2
                    pageIndex = 0
                }
                else -> {
                    isEndPage = true
                    return true
                }
            }
            getOrPaginate(articleIndex, paper.articles[articleIndex])
            trimCache()
            return true
        }
        isEndPage = true
        return true
    }

    /**
     * Goes back to the previous page, or the previous article's last page.
     * Returns true if the visible position changed.
     */
    fun prev(): Boolean {
        targetParagraph = null
        if (paper.articles.isEmpty()) return false
        if (isEndPage) {
            isEndPage = false
            articleIndex = paper.articles.lastIndex
            val pagination = getOrPaginate(articleIndex, paper.articles[articleIndex])
            pageIndex = (pagination.pages.size - 1).coerceAtLeast(0)
            trimCache()
            return true
        }
        val firstOwnPage = if (articleIndex in leadHeights) 1 else 0
        if (pageIndex > firstOwnPage) {
            pageIndex--
            return true
        }
        if (articleIndex > 0) {
            leadHeights.remove(articleIndex)
            articleIndex--
            val pagination = getOrPaginate(articleIndex, paper.articles[articleIndex])
            pageIndex = (pagination.pages.size - 1).coerceAtLeast(0)
            trimCache()
            return true
        }
        return false
    }

    fun setFontSize(newFontSizeSp: Int): Anchor? {
        val normalized = Paginator.normalizeFontSize(newFontSizeSp)
        if (normalized == fontSizeSp) return currentAnchor()
        targetParagraph = null
        val previousAnchor = currentAnchor()
        fontSizeSp = normalized
        cache.clear()
        leadHeights.clear()
        val article = currentArticle ?: return null
        val pagination = getOrPaginate(articleIndex, article)
        pageIndex = if (previousAnchor != null && !isEndPage) {
            paginator.pageIndexForAnchor(pagination, previousAnchor)
        } else {
            0
        }
        trimCache()
        return currentAnchor()
    }

    fun setLayout(
        widthPx: Int,
        heightPx: Int,
        paragraphGapPx: Int,
        titleGapPx: Int,
        flowGapPx: Int = this.flowGapPx
    ) {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        if (this.widthPx == safeW && this.heightPx == safeH &&
            this.paragraphGapPx == paragraphGapPx && this.titleGapPx == titleGapPx &&
            this.flowGapPx == flowGapPx
        ) {
            return
        }
        val previousAnchor = currentAnchor()
        this.widthPx = safeW
        this.heightPx = safeH
        this.paragraphGapPx = paragraphGapPx
        this.titleGapPx = titleGapPx
        this.flowGapPx = flowGapPx
        cache.clear()
        leadHeights.clear()
        val article = currentArticle ?: return
        val pagination = getOrPaginate(articleIndex, article)
        val target = targetParagraph
        if (target != null) {
            pageIndex = paginator.pageIndexForParagraph(pagination, target)
        } else if (previousAnchor != null && !isEndPage) {
            pageIndex = paginator.pageIndexForAnchor(pagination, previousAnchor)
        } else {
            pageIndex = pageIndex.coerceIn(0, (pagination.pages.size - 1).coerceAtLeast(0))
        }
        trimCache()
    }

    /** Pre-paginates only the current article's immediate neighbours. */
    fun warmNeighbours() {
        if (paper.articles.isEmpty()) return
        if (articleIndex - 1 >= 0) {
            getOrPaginate(articleIndex - 1, paper.articles[articleIndex - 1])
        }
        if (articleIndex + 1 < paper.articles.size) {
            getOrPaginate(articleIndex + 1, paper.articles[articleIndex + 1])
        }
        trimCache()
    }

    private fun getOrPaginate(
        index: Int,
        article: Article,
        firstPageHeightPx: Int = leadHeights[index] ?: heightPx
    ): ArticlePagination {
        val existing = cache[article.id]
        if (existing != null &&
            existing.fontSizeSp == fontSizeSp &&
            existing.widthPx == widthPx &&
            existing.heightPx == heightPx &&
            existing.firstPageHeightPx == firstPageHeightPx
        ) {
            return existing
        }
        val built = paginator.paginate(
            article = article,
            fontSizeSp = fontSizeSp,
            widthPx = widthPx,
            heightPx = heightPx,
            paragraphGapPx = paragraphGapPx,
            titleGapPx = titleGapPx,
            firstPageHeightPx = firstPageHeightPx,
            reuseLines = existing
        )
        cache[article.id] = built
        return built
    }

    private fun trimCache() {
        val keepIds = HashSet<String>(3)
        for (i in (articleIndex - 1)..(articleIndex + 1)) {
            paper.articles.getOrNull(i)?.id?.let { keepIds.add(it) }
        }
        val it = cache.keys.iterator()
        while (it.hasNext()) {
            if (it.next() !in keepIds) {
                it.remove()
            }
        }
    }

    companion object {
        private const val MIN_FLOW_LINES = 2
    }
}
