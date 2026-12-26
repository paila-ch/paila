package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.paila.tolino.R
import io.paila.tolino.core.Article
import io.paila.tolino.core.LineBreaker
import io.paila.tolino.core.Page
import kotlin.math.abs

class ReaderScreen(
    context: Context,
    private val onBackOverview: () -> Unit,
    private val onFontSmaller: () -> Unit,
    private val onFontLarger: () -> Unit,
    private val onReadAloud: () -> Unit,
    private val onPagePrev: () -> Unit,
    private val onPageNext: () -> Unit,
    private val onLayoutReady: (widthPx: Int, heightPx: Int, paragraphGapPx: Int, titleGapPx: Int) -> Unit
) : LinearLayout(context) {

    private val handler = Handler(Looper.getMainLooper())
    private var resetReadAloudRunnable: Runnable? = null

    private val pageView: PageView
    private val endOverviewBtn: TextView
    private val footerLabel: TextView
    private val readAloudBtn: LinearLayout
    private val readAloudLabel: TextView
    private var downX = 0f

    val lineBreaker: LineBreaker
        get() = pageView.lineBreaker

    val contentView: View
        get() = pageView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER

        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = UiStyle.dp(context, 12)
            val padV = UiStyle.dp(context, 10)
            setPadding(padH, padV, padH, padV)
        }

        val overviewBtn = UiStyle.plainButton(context, "← Übersicht", textSizeSp = 24f).apply {
            setOnClickListener { onBackOverview() }
        }
        val fontBtnWidth = UiStyle.dp(context, 92)
        val smallerBtn = UiStyle.plainButton(context, "A-", textSizeSp = 26f).apply {
            setOnClickListener { onFontSmaller() }
        }
        val largerBtn = UiStyle.plainButton(context, "A+", textSizeSp = 26f).apply {
            setOnClickListener { onFontLarger() }
        }

        val gap = UiStyle.dp(context, 10)
        // Pin A- and A+ to fixed right-aligned positions so they never shift.
        topBar.addView(overviewBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        topBar.addView(View(context), LayoutParams(0, 1, 1f))
        topBar.addView(smallerBtn, LayoutParams(fontBtnWidth, LayoutParams.WRAP_CONTENT))
        topBar.addView(
            largerBtn,
            LayoutParams(fontBtnWidth, LayoutParams.WRAP_CONTENT).apply { marginStart = gap }
        )
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        pageView = PageView(context).apply {
            val pPadH = UiStyle.dp(context, 24)
            val pPadV = UiStyle.dp(context, 16)
            setPadding(pPadH, pPadV, pPadH, pPadV)
            setOnTouchListener { _, event -> handlePageTouch(event) }
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val w = (v.width - v.paddingLeft - v.paddingRight).coerceAtLeast(0)
                val h = (v.height - v.paddingTop - v.paddingBottom).coerceAtLeast(0)
                if (w > 0 && h > 0) {
                    onLayoutReady(w, h, paragraphGapPx(), titleGapPx())
                }
            }
        }
        addView(pageView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        endOverviewBtn = UiStyle.plainButton(context, "← Übersicht", textSizeSp = 28f).apply {
            visibility = View.GONE
            setOnClickListener { onBackOverview() }
        }
        addView(
            endOverviewBtn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                val m = UiStyle.dp(context, 24)
                setMargins(m, 0, m, m)
            }
        )

        footerLabel = UiStyle.plainLabel(context, "", textSizeSp = 24f).apply {
            gravity = Gravity.CENTER
            val fPadH = UiStyle.dp(context, 12)
            val fPadV = UiStyle.dp(context, 6)
            setPadding(fPadH, fPadV, fPadH, fPadV)
        }
        addView(footerLabel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        readAloudBtn = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            background = UiStyle.borderedBox(context)
            minimumHeight = UiStyle.dp(context, 76)
            val bPad = UiStyle.dp(context, 12)
            setPadding(bPad, bPad, bPad, bPad)
            setOnClickListener { onReadAloud() }
        }
        val speakerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_speaker)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val iconSize = UiStyle.dp(context, 32)
        readAloudBtn.addView(speakerIcon, LayoutParams(iconSize, iconSize))
        readAloudLabel = TextView(context).apply {
            text = "Vorlesen"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        readAloudBtn.addView(
            readAloudLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = UiStyle.dp(context, 10)
            }
        )
        addView(
            readAloudBtn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                val mH = UiStyle.dp(context, 16)
                val mB = UiStyle.dp(context, 14)
                setMargins(mH, UiStyle.dp(context, 4), mH, mB)
            }
        )
    }

    fun showPage(article: Article, page: Page, fontSizeSp: Int, pageNumber: Int, totalPages: Int) {
        endOverviewBtn.visibility = View.GONE
        footerLabel.visibility = View.VISIBLE
        readAloudBtn.visibility = View.VISIBLE
        footerLabel.text = "Seite $pageNumber von $totalPages"
        pageView.showPage(article, page, fontSizeSp)
    }

    fun showEndPage(message: String) {
        endOverviewBtn.visibility = View.VISIBLE
        footerLabel.visibility = View.GONE
        readAloudBtn.visibility = View.GONE
        pageView.showEndMessage(message)
    }

    fun showReadAloudResult(success: Boolean) {
        cancelReadAloudReset()
        if (success) {
            readAloudLabel.text = "PAILA liest …"
            scheduleReadAloudReset(3_000L)
        } else {
            readAloudLabel.text = "Gleich nochmal versuchen"
            scheduleReadAloudReset(5_000L)
        }
    }

    private fun scheduleReadAloudReset(delayMs: Long) {
        val r = Runnable {
            resetReadAloudRunnable = null
            readAloudLabel.text = "Vorlesen"
        }
        resetReadAloudRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun cancelReadAloudReset() {
        resetReadAloudRunnable?.let { handler.removeCallbacks(it) }
        resetReadAloudRunnable = null
    }

    private fun handlePageTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val swipeThreshold = UiStyle.dp(context, 60)
                if (abs(dx) > swipeThreshold) {
                    if (dx < 0) onPageNext() else onPagePrev()
                } else if (pageView.width > 0) {
                    if (event.x < pageView.width * 0.35f) onPagePrev() else onPageNext()
                }
                return true
            }
        }
        return false
    }

    override fun onDetachedFromWindow() {
        cancelReadAloudReset()
        super.onDetachedFromWindow()
    }
}
