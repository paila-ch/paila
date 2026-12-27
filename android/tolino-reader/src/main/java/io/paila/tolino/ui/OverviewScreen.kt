package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.paila.tolino.core.Paginator
import io.paila.tolino.core.Paper
import io.paila.tolino.core.StaleBanner
import io.paila.tolino.core.PageGesture

class OverviewScreen(
    context: Context,
    private val onBackHome: () -> Unit,
    private val onArticleSelected: (Int) -> Unit,
    private val onPageChanged: () -> Unit,
    private val onFontSmaller: () -> Unit,
    private val onFontLarger: () -> Unit
) : LinearLayout(context) {

    private var paper: Paper? = null
    private var listPage = 0
    private var fontSizeSp: Int = Paginator.DEFAULT_FONT_SP
    private var downX = 0f
    private var downY = 0f

    private val titleView: TextView
    private val listContainer: LinearLayout
    private val progressBar: ProgressBarView
    private val prevBtn: TextView
    private val nextBtn: TextView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER

        val backBtn = UiStyle.arrowButton(context, pointsRight = false, arrowDp = 46, label = "Zurück").apply {
            setOnClickListener { onBackHome() }
        }
        val topBar = UiStyle.topBarWithFontButtons(
            context = context,
            leftView = backBtn,
            leftFillWeight = false,
            onFontSmaller = onFontSmaller,
            onFontLarger = onFontLarger
        )
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            val padH = UiStyle.dp(context, 16)
            val padB = UiStyle.dp(context, 16)
            setPadding(padH, UiStyle.dp(context, 4), padH, padB)
        }

        titleView = UiStyle.plainLabel(context, "", textSizeSp = 30f, bold = true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        body.addView(
            titleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiStyle.dp(context, 10)
            }
        )

        listContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        body.addView(
            listContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = UiStyle.dp(context, 14)
            }
        )

        val footerBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        prevBtn = UiStyle.arrowButton(context, pointsRight = false, arrowDp = 68).apply {
            setOnClickListener { prevPage() }
        }
        progressBar = ProgressBarView(context)
        nextBtn = UiStyle.arrowButton(context, pointsRight = true, arrowDp = 68).apply {
            setOnClickListener { nextPage() }
        }
        val arrowWidth = UiStyle.dp(context, 160)
        val arrowHeight = UiStyle.dp(context, 92)
        footerBar.addView(prevBtn, LayoutParams(arrowWidth, arrowHeight))
        footerBar.addView(
            progressBar,
            LayoutParams(0, UiStyle.dp(context, 24), 1f).apply {
                marginStart = UiStyle.dp(context, 16)
                marginEnd = UiStyle.dp(context, 16)
            }
        )
        footerBar.addView(nextBtn, LayoutParams(arrowWidth, arrowHeight))
        body.addView(footerBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun showPaper(p: Paper, fontSizeSp: Int = this.fontSizeSp, startPage: Int = 0) {
        paper = p
        this.fontSizeSp = fontSizeSp
        val totalPages = totalListPages(p)
        listPage = startPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
        render()
    }

    fun setFontSize(newSizeSp: Int) {
        val oldItemsPerPage = itemsPerPageFor(fontSizeSp)
        val firstVisibleArticle = listPage * oldItemsPerPage
        fontSizeSp = newSizeSp
        val p = paper ?: return
        val newItemsPerPage = itemsPerPageFor(fontSizeSp)
        val totalPages = totalListPages(p)
        listPage = (firstVisibleArticle / newItemsPerPage).coerceIn(0, (totalPages - 1).coerceAtLeast(0))
        render()
    }

    fun nextPage(): Boolean {
        val p = paper ?: return false
        val total = totalListPages(p)
        if (listPage + 1 < total) {
            listPage++
            render()
            onPageChanged()
            return true
        }
        return false
    }

    fun prevPage(): Boolean {
        if (listPage > 0) {
            listPage--
            render()
            onPageChanged()
            return true
        }
        return false
    }

    /** Takes over swipes that start on a headline, which would otherwise keep the touch for itself. */
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_MOVE ->
                return PageGesture.isSwipe(event.x - downX, event.y - downY, swipeThreshold())
        }
        return false
    }

    private fun swipeThreshold(): Float = UiStyle.dp(context, 60).toFloat()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                val step = PageGesture.step(downX, downY, event.x, event.y, width, swipeThreshold())
                if (step > 0) nextPage() else prevPage()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun render() {
        val p = paper ?: return
        val itemsPerPage = itemsPerPageFor(fontSizeSp)
        val headlineSp = (fontSizeSp * 0.82f).coerceIn(22f, 58f)
        val titleSp = (fontSizeSp * 0.80f).coerceIn(28f, 44f)
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp)
        titleView.text = p.label
        listContainer.removeAllViews()

        val totalPages = totalListPages(p)
        val start = listPage * itemsPerPage
        val end = (start + itemsPerPage).coerceAtMost(p.articles.size)

        if (p.articles.isEmpty()) {
            val empty = UiStyle.plainLabel(context, "Keine Artikel in dieser Ausgabe.", textSizeSp = headlineSp).apply {
                gravity = Gravity.CENTER
            }
            listContainer.addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        } else {
            for (i in start until end) {
                val article = p.articles[i]
                val dateLabel = StaleBanner.articleDateLabel(article.publishedAt)
                val row = LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiStyle.borderedBox(context)
                    minimumHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
                    val padH = UiStyle.dp(context, 14)
                    val padV = UiStyle.dp(context, if (itemsPerPage >= 4) 4 else 8)
                    setPadding(padH, padV, padH, padV)
                    setOnClickListener { onArticleSelected(i) }
                }
                if (dateLabel != null) {
                    val dateSp = (headlineSp * 0.62f).coerceIn(18f, 28f)
                    val dateView = TextView(context).apply {
                        text = dateLabel
                        setTextColor(Color.DKGRAY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, dateSp)
                        setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    row.addView(
                        dateView,
                        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = UiStyle.dp(context, 2)
                        }
                    )
                }
                val headlineView = TextView(context).apply {
                    text = "${i + 1}. ${article.title}"
                    setTextColor(Color.BLACK)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, headlineSp)
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    setLineSpacing(0f, 1.05f)
                    includeFontPadding = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = if (fontSizeSp <= 28 || (itemsPerPage == 2 && fontSizeSp < 80)) 3 else 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                row.addView(headlineView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                val lp = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    if (i > start) topMargin = UiStyle.dp(context, 10)
                }
                listContainer.addView(row, lp)
            }
            val missing = itemsPerPage - (end - start)
            for (k in 0 until missing) {
                val fillerLp = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    if (end > start || k > 0) topMargin = UiStyle.dp(context, 10)
                }
                listContainer.addView(View(context), fillerLp)
            }
        }

        progressBar.setProgress(listPage + 1, totalPages)
        prevBtn.alpha = if (listPage > 0) 1f else 0.3f
        nextBtn.alpha = if (listPage + 1 < totalPages) 1f else 0.3f
    }

    private fun totalListPages(p: Paper): Int {
        if (p.articles.isEmpty()) return 1
        val itemsPerPage = itemsPerPageFor(fontSizeSp)
        return (p.articles.size + itemsPerPage - 1) / itemsPerPage
    }

    companion object {
        fun itemsPerPageFor(fontSizeSp: Int): Int = when {
            fontSizeSp <= 28 -> 5
            fontSizeSp <= 40 -> 4
            fontSizeSp <= 54 -> 3
            else -> 2
        }
    }
}
