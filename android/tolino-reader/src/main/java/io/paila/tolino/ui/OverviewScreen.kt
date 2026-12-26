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
import io.paila.tolino.core.Paper
import kotlin.math.abs

class OverviewScreen(
    context: Context,
    private val onBackHome: () -> Unit,
    private val onArticleSelected: (Int) -> Unit,
    private val onPageChanged: () -> Unit
) : LinearLayout(context) {

    private var paper: Paper? = null
    private var listPage = 0
    private var downX = 0f

    private val titleView: TextView
    private val listContainer: LinearLayout
    private val footerLabel: TextView
    private val prevBtn: TextView
    private val nextBtn: TextView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER
        val pad = UiStyle.dp(context, 16)
        setPadding(pad, pad, pad, pad)

        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = UiStyle.plainButton(context, "← Startseite", textSizeSp = 24f).apply {
            setOnClickListener { onBackHome() }
        }
        topBar.addView(backBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        titleView = UiStyle.plainLabel(context, "", textSizeSp = 28f, bold = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(
            titleView,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiStyle.dp(context, 12)
            }
        )
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        listContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        addView(
            listContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = UiStyle.dp(context, 16)
                bottomMargin = UiStyle.dp(context, 16)
            }
        )

        val footerBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        prevBtn = UiStyle.plainButton(context, "←", textSizeSp = 28f).apply {
            minWidth = UiStyle.dp(context, 92)
            setOnClickListener { prevPage() }
        }
        footerLabel = UiStyle.plainLabel(context, "", textSizeSp = 24f).apply {
            gravity = Gravity.CENTER
        }
        nextBtn = UiStyle.plainButton(context, "→", textSizeSp = 28f).apply {
            minWidth = UiStyle.dp(context, 92)
            setOnClickListener { nextPage() }
        }
        footerBar.addView(prevBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        footerBar.addView(footerLabel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        footerBar.addView(nextBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(footerBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun showPaper(p: Paper, startPage: Int = 0) {
        paper = p
        val totalPages = totalListPages(p)
        listPage = startPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val swipeThreshold = UiStyle.dp(context, 60)
                if (abs(dx) > swipeThreshold) {
                    if (dx < 0) nextPage() else prevPage()
                } else if (width > 0) {
                    if (event.x < width * 0.35f) prevPage() else nextPage()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun render() {
        val p = paper ?: return
        titleView.text = p.label
        listContainer.removeAllViews()

        val totalPages = totalListPages(p)
        val start = listPage * ITEMS_PER_PAGE
        val end = (start + ITEMS_PER_PAGE).coerceAtMost(p.articles.size)

        if (p.articles.isEmpty()) {
            val empty = UiStyle.plainLabel(context, "Keine Artikel in dieser Ausgabe.", textSizeSp = 26f).apply {
                gravity = Gravity.CENTER
            }
            listContainer.addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        } else {
            for (i in start until end) {
                val article = p.articles[i]
                val row = TextView(context).apply {
                    text = "${i + 1}. ${article.title}"
                    setTextColor(Color.BLACK)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    background = UiStyle.borderedBox(context)
                    minHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
                    val rPad = UiStyle.dp(context, 16)
                    setPadding(rPad, rPad, rPad, rPad)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener { onArticleSelected(i) }
                }
                val lp = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    if (i > start) topMargin = UiStyle.dp(context, 12)
                }
                listContainer.addView(row, lp)
            }
            val missing = ITEMS_PER_PAGE - (end - start)
            for (k in 0 until missing) {
                listContainer.addView(View(context), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }

        footerLabel.text = "Seite ${listPage + 1} von $totalPages"
        prevBtn.alpha = if (listPage > 0) 1f else 0.3f
        nextBtn.alpha = if (listPage + 1 < totalPages) 1f else 0.3f
    }

    private fun totalListPages(p: Paper): Int {
        if (p.articles.isEmpty()) return 1
        return (p.articles.size + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE
    }

    companion object {
        const val ITEMS_PER_PAGE = 4
    }
}
