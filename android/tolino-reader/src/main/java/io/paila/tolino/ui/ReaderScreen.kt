package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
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
import io.paila.tolino.core.PageGesture
import io.paila.tolino.core.PageTail

enum class ReadAloudState(val label: String) {
    READY("Vorlesen"),
    WAITING("Ton wird geladen"),
    UNAVAILABLE("Noch kein Ton"),
    INACTIVE("Vorlesen nicht aktiv"),
    PLAYING("Stopp")
}

class ReaderScreen(
    context: Context,
    private val onBackOverview: () -> Unit,
    private val onFontSmaller: () -> Unit,
    private val onFontLarger: () -> Unit,
    private val onReadAloud: () -> Unit,
    private val onPagePrev: () -> Unit,
    private val onPageNext: () -> Unit,
    private val onLayoutReady: (widthPx: Int, heightPx: Int, paragraphGapPx: Int, titleGapPx: Int, flowGapPx: Int) -> Unit
) : LinearLayout(context) {

    private val pageView: PageView
    private val endOverviewBtn: TextView
    private val progressBar: ProgressBarView
    private val bottomBar: LinearLayout
    private val overallProgress: OverallProgressView
    private val prevBtn: TextView
    private val nextBtn: TextView
    private val readAloudBtn: LinearLayout
    private val readAloudLabel: TextView
    private val speakerIcon: ImageView
    private var readAloudState: ReadAloudState? = null
    private var downX = 0f
    private var downY = 0f

    val lineBreaker: LineBreaker
        get() = pageView.lineBreaker

    val contentView: View
        get() = pageView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER

        val overviewBtn = UiStyle.arrowButton(context, pointsRight = false, arrowDp = 46, label = "Zurück").apply {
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
            setPadding(pPadH, UiStyle.dp(context, 8), pPadH, UiStyle.dp(context, 8))
            setOnTouchListener { _, event -> handlePageTouch(event) }
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val w = (v.width - v.paddingLeft - v.paddingRight).coerceAtLeast(0)
                val h = (v.height - v.paddingTop - v.paddingBottom).coerceAtLeast(0)
                if (w > 0 && h > 0) {
                    onLayoutReady(w, h, paragraphGapPx(), titleGapPx(), flowGapPx())
                }
            }
        }
        addView(pageView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        endOverviewBtn = UiStyle.arrowButton(context, pointsRight = false, arrowDp = 60, label = "Zurück", textSizeSp = 40f).apply {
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

        progressBar = ProgressBarView(context)
        addView(
            progressBar,
            LayoutParams(LayoutParams.MATCH_PARENT, UiStyle.dp(context, 20)).apply {
                val m = UiStyle.dp(context, 12)
                setMargins(m, UiStyle.dp(context, 4), m, 0)
            }
        )

        readAloudBtn = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            background = UiStyle.borderedBox(context)
            val padH = UiStyle.dp(context, 14)
            val padV = UiStyle.dp(context, 10)
            setPadding(padH, padV, padH, padV)
            setOnClickListener { onReadAloud() }
        }
        speakerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_speaker)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val iconSize = UiStyle.dp(context, 36)
        readAloudBtn.addView(speakerIcon, LayoutParams(iconSize, iconSize))
        readAloudLabel = TextView(context).apply {
            text = "Vorlesen"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        readAloudBtn.addView(
            readAloudLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = UiStyle.dp(context, 12)
            }
        )
        prevBtn = UiStyle.arrowButton(context, pointsRight = false, arrowDp = 68).apply {
            setOnClickListener { onPagePrev() }
        }
        nextBtn = UiStyle.arrowButton(context, pointsRight = true, arrowDp = 68).apply {
            setOnClickListener { onPageNext() }
        }
        bottomBar = LinearLayout(context).apply { orientation = HORIZONTAL }
        val arrowWidth = UiStyle.dp(context, 160)
        bottomBar.addView(prevBtn, LayoutParams(arrowWidth, LayoutParams.MATCH_PARENT))
        bottomBar.addView(
            readAloudBtn,
            LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = UiStyle.dp(context, 10)
                marginEnd = UiStyle.dp(context, 10)
            }
        )
        bottomBar.addView(nextBtn, LayoutParams(arrowWidth, LayoutParams.MATCH_PARENT))
        addView(
            bottomBar,
            LayoutParams(LayoutParams.MATCH_PARENT, UiStyle.dp(context, 92)).apply {
                val m = UiStyle.dp(context, 12)
                setMargins(m, UiStyle.dp(context, 10), m, m)
            }
        )

        overallProgress = OverallProgressView(context)
        addView(
            overallProgress,
            LayoutParams(LayoutParams.MATCH_PARENT, UiStyle.dp(context, 5)).apply {
                val m = UiStyle.dp(context, 12)
                setMargins(m, 0, m, m)
            }
        )
        setReadAloudState(ReadAloudState.WAITING)
    }

    fun showPage(
        article: Article,
        page: Page,
        fontSizeSp: Int,
        pageNumber: Int,
        totalPages: Int,
        tail: PageTail?,
        canGoBack: Boolean,
        paperProgress: Float
    ) {
        endOverviewBtn.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        progressBar.setProgress(pageNumber, totalPages)
        overallProgress.setFraction(paperProgress)
        prevBtn.alpha = if (canGoBack) 1f else 0.3f
        pageView.showPage(article, page, fontSizeSp, tail)
    }

    fun showEndPage(message: String) {
        endOverviewBtn.visibility = View.VISIBLE
        progressBar.visibility = View.GONE
        bottomBar.visibility = View.GONE
        overallProgress.setFraction(1f)
        pageView.showEndMessage(message)
    }

    fun setReadAloudState(state: ReadAloudState) {
        if (state == readAloudState) return
        readAloudState = state
        val enabled = state == ReadAloudState.READY || state == ReadAloudState.PLAYING
        readAloudLabel.text = state.label
        readAloudLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (enabled) 34f else 24f)
        readAloudLabel.setTextColor(if (enabled) Color.BLACK else Color.DKGRAY)
        speakerIcon.alpha = if (enabled) 1f else 0.45f
    }

    private fun handlePageTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                val threshold = UiStyle.dp(context, 60).toFloat()
                val step = PageGesture.step(downX, downY, event.x, event.y, pageView.width, threshold)
                if (step > 0) onPageNext() else onPagePrev()
                return true
            }
        }
        return false
    }
}
