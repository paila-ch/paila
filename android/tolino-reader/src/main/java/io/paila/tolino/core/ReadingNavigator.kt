package io.paila.tolino.core

class ReadingNavigator(
    private val paginator: Paginator,
    private var paper: Paper,
    fontSizeSp: Int = Paginator.DEFAULT_FONT_SP,
    private var widthPx: Int = 1000,
    private var heightPx: Int = 1400,
    private var paragraphGapPx: Int = 24,
    private var titleGapPx: Int = 36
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

    val currentArticle: Article?
        get() = paper.articles.getOrNull(articleIndex)

    val currentPaper: Paper
        get() = paper

    val cachedArticleCount: Int
        get() = cache.size

    val totalPagesInArticle: Int
        get() = currentPagination()?.pages?.size ?: 0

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

    fun endPageText(): String = "Das war «${paper.label}»."

    fun setPaper(newPaper: Paper, startArticleIndex: Int = 0, startPageIndex: Int = 0) {
        paper = newPaper
        targetParagraph = null
        cache.clear()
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
            articleIndex++
            pageIndex = 0
            isEndPage = false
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
        if (pageIndex > 0) {
            pageIndex--
            return true
        }
        if (articleIndex > 0) {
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

    fun setLayout(widthPx: Int, heightPx: Int, paragraphGapPx: Int, titleGapPx: Int) {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        if (this.widthPx == safeW && this.heightPx == safeH &&
            this.paragraphGapPx == paragraphGapPx && this.titleGapPx == titleGapPx
        ) {
            return
        }
        val previousAnchor = currentAnchor()
        this.widthPx = safeW
        this.heightPx = safeH
        this.paragraphGapPx = paragraphGapPx
        this.titleGapPx = titleGapPx
        cache.clear()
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

    private fun getOrPaginate(index: Int, article: Article): ArticlePagination {
        val existing = cache[article.id]
        if (existing != null &&
            existing.fontSizeSp == fontSizeSp &&
            existing.widthPx == widthPx &&
            existing.heightPx == heightPx
        ) {
            return existing
        }
        val built = paginator.paginate(
            article = article,
            fontSizeSp = fontSizeSp,
            widthPx = widthPx,
            heightPx = heightPx,
            paragraphGapPx = paragraphGapPx,
            titleGapPx = titleGapPx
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
}
