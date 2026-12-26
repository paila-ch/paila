package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
    private val readAloudReason: TextView
    private val speakerIcon: ImageView
    private var readAloudAvailable: Boolean = false
    private var downX = 0f

    val lineBreaker: LineBreaker
        get() = pageView.lineBreaker

    val contentView: View
        get() = pageView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER

        val overviewBtn = UiStyle.plainButton(context, "← Übersicht", textSizeSp = 24f).apply {
            setOnClickListener { onBackOverview() }
        }
        val topBar = UiStyle.topBarWithFontButtons(
            context = context,
            leftView = overviewBtn,
            leftFillWeight = false,
            onFontSmaller = onFontSmaller,
            onFontLarger = onFontLarger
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
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = UiStyle.borderedBox(context)
            minimumHeight = UiStyle.dp(context, 76)
            val padH = UiStyle.dp(context, 14)
            val padV = UiStyle.dp(context, 10)
            setPadding(padH, padV, padH, padV)
            setOnClickListener { onReadAloud() }
        }
        val readAloudRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
        }
        speakerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_speaker)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val iconSize = UiStyle.dp(context, 30)
        readAloudRow.addView(speakerIcon, LayoutParams(iconSize, iconSize))
        readAloudLabel = TextView(context).apply {
            text = "Vorlesen"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        readAloudRow.addView(
            readAloudLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = UiStyle.dp(context, 10)
            }
        )
        readAloudBtn.addView(readAloudRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        readAloudReason = TextView(context).apply {
            text = ""
            setTextColor(Color.rgb(85, 85, 85))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        readAloudBtn.addView(
            readAloudReason,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 2)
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
        setReadAloudAvailable(false, "PAILA ist gerade nicht in der Nähe")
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

    fun setReadAloudAvailable(available: Boolean, reason: String? = null) {
        readAloudAvailable = available
        val strokeColor = if (available) Color.BLACK else Color.rgb(136, 136, 136)
        val textColor = if (available) Color.BLACK else Color.rgb(85, 85, 85)
        readAloudBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            setStroke(UiStyle.dp(context, UiStyle.BORDER_DP).coerceAtLeast(1), strokeColor)
        }
        readAloudBtn.alpha = if (available) 1.0f else 0.65f
        readAloudLabel.setTextColor(textColor)
        speakerIcon.alpha = if (available) 1.0f else 0.45f
        if (available) {
            readAloudReason.visibility = View.GONE
        } else {
            readAloudReason.text = reason ?: "PAILA ist gerade nicht in der Nähe"
            readAloudReason.visibility = View.VISIBLE
        }
    }

    fun showReadAloudPending() {
        cancelReadAloudReset()
        readAloudLabel.text = if (readAloudAvailable) "Wird gestartet …" else "Suche PAILA …"
        readAloudReason.visibility = View.GONE
    }

    fun showReadAloudResult(success: Boolean, reachable: Boolean, unreachableReason: String? = null) {
        cancelReadAloudReset()
        if (success) {
            setReadAloudAvailable(true)
            readAloudLabel.text = "PAILA liest …"
            scheduleReadAloudReset(3_000L)
        } else if (reachable) {
            setReadAloudAvailable(true)
            readAloudLabel.text = "PAILA spricht gerade"
            scheduleReadAloudReset(4_000L)
        } else {
            setReadAloudAvailable(false, unreachableReason)
            readAloudLabel.text = "Vorlesen"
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
