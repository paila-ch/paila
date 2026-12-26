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
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import io.paila.tolino.core.Edition
import io.paila.tolino.core.Handoff
import io.paila.tolino.core.Paper
import io.paila.tolino.core.StaleBanner
import java.time.LocalDate
import kotlin.math.abs

class HomeScreen(
    context: Context,
    private val onPaperSelected: (Paper) -> Unit,
    private val onOpenHandoff: (Handoff) -> Unit,
    private val onOpenCaregiver: () -> Unit
) : LinearLayout(context) {

    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var longPressRunnable: Runnable? = null

    private val dateHeader: TextView
    private val bannerView: TextView
    private val handoffCard: LinearLayout
    private val handoffTitle: TextView
    private val tilesContainer: LinearLayout
    private val emptyView: TextView

    private var currentHandoff: Handoff? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER
        val pad = UiStyle.dp(context, 24)
        setPadding(pad, pad, pad, pad)

        dateHeader = UiStyle.plainLabel(context, "", textSizeSp = 28f, bold = true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
            setOnTouchListener { _, event -> handleHeaderTouch(event) }
        }
        addView(dateHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        bannerView = UiStyle.plainLabel(context, "", textSizeSp = 24f, bold = true).apply {
            background = UiStyle.borderedBox(context)
            val bPad = UiStyle.dp(context, 14)
            setPadding(bPad, bPad, bPad, bPad)
            visibility = View.GONE
        }
        addView(
            bannerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 12)
            }
        )

        handoffCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = UiStyle.borderedBox(context)
            val cPad = UiStyle.dp(context, 20)
            setPadding(cPad, cPad, cPad, cPad)
            minimumHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
            visibility = View.GONE
            setOnClickListener {
                currentHandoff?.let(onOpenHandoff)
            }
        }
        handoffTitle = UiStyle.plainLabel(context, "Von PAILA", textSizeSp = 32f, bold = true)
        handoffCard.addView(handoffTitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        handoffCard.addView(
            UiStyle.plainLabel(context, "Tippen zum Lesen", textSizeSp = 22f),
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 6)
            }
        )
        addView(
            handoffCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 20)
            }
        )

        tilesContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        addView(
            tilesContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = UiStyle.dp(context, 24)
            }
        )

        emptyView = UiStyle.plainLabel(context, "Die Zeitung kommt bald.", textSizeSp = 30f, bold = false).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun render(edition: Edition?, pendingHandoff: Handoff?, today: LocalDate = LocalDate.now()) {
        dateHeader.text = StaleBanner.todayHeader(today)

        currentHandoff = pendingHandoff
        handoffCard.visibility = if (pendingHandoff != null) View.VISIBLE else View.GONE

        if (edition == null || edition.papers.isEmpty()) {
            bannerView.visibility = View.GONE
            tilesContainer.visibility = View.GONE
            tilesContainer.removeAllViews()
            emptyView.visibility = View.VISIBLE
            return
        }

        val editionDate = edition.parsedDate()
        val stale = StaleBanner.editionBanner(editionDate, today)
        if (stale != null) {
            bannerView.text = stale
            bannerView.visibility = View.VISIBLE
        } else {
            bannerView.visibility = View.GONE
        }

        emptyView.visibility = View.GONE
        tilesContainer.visibility = View.VISIBLE
        tilesContainer.removeAllViews()

        for ((index, paper) in edition.papers.withIndex()) {
            val tile = buildPaperTile(paper, editionDate)
            val lp = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (index > 0) topMargin = UiStyle.dp(context, 20)
            }
            tilesContainer.addView(tile, lp)
        }
    }

    private fun buildPaperTile(paper: Paper, editionDate: LocalDate): View {
        val tile = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = UiStyle.borderedBox(context)
            minimumHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
            val tPad = UiStyle.dp(context, 24)
            setPadding(tPad, tPad, tPad, tPad)
            setOnClickListener { onPaperSelected(paper) }
        }
        tile.addView(
            buildPaperLogo(paper),
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )

        val paperDate = paper.parsedDate()
        val subtitleText = if (paperDate.isBefore(editionDate)) {
            "${StaleBanner.paperDateLabel(paperDate)} · ${paper.articles.size} Artikel"
        } else {
            "${paper.articles.size} Artikel"
        }
        val subtitle = UiStyle.plainLabel(context, subtitleText, textSizeSp = 26f).apply {
            gravity = Gravity.CENTER
        }
        tile.addView(
            subtitle,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 18)
            }
        )
        return tile
    }

    private fun buildPaperLogo(paper: Paper): View {
        return when (paper.id) {
            "derbund" -> {
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    val ruleWidth = UiStyle.dp(context, 340)
                    addView(
                        View(context).apply { setBackgroundColor(Color.BLACK) },
                        LayoutParams(ruleWidth, UiStyle.dp(context, 4))
                    )
                    addView(
                        View(context).apply { setBackgroundColor(Color.BLACK) },
                        LayoutParams(ruleWidth, UiStyle.dp(context, 1)).apply {
                            topMargin = UiStyle.dp(context, 3)
                        }
                    )
                    addView(
                        TextView(context).apply {
                            text = "DER BUND"
                            setTextColor(Color.BLACK)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 48f)
                            setTypeface(Typeface.SERIF, Typeface.BOLD)
                            letterSpacing = 0.08f
                            gravity = Gravity.CENTER
                            val vPad = UiStyle.dp(context, 10)
                            setPadding(0, vPad, 0, vPad)
                        },
                        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                    )
                    addView(
                        View(context).apply { setBackgroundColor(Color.BLACK) },
                        LayoutParams(ruleWidth, UiStyle.dp(context, 1))
                    )
                    addView(
                        View(context).apply { setBackgroundColor(Color.BLACK) },
                        LayoutParams(ruleWidth, UiStyle.dp(context, 4)).apply {
                            topMargin = UiStyle.dp(context, 3)
                        }
                    )
                }
            }
            "20min" -> {
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val badgeSize = UiStyle.dp(context, 84)
                    val badge = TextView(context).apply {
                        text = "20"
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 46f)
                        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply {
                            setColor(Color.BLACK)
                            cornerRadius = UiStyle.dp(context, 10).toFloat()
                        }
                    }
                    addView(badge, LayoutParams(badgeSize, badgeSize))
                    val wordmark = TextView(context).apply {
                        text = "minuten"
                        setTextColor(Color.BLACK)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 46f)
                        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    addView(
                        wordmark,
                        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                            marginStart = UiStyle.dp(context, 14)
                        }
                    )
                }
            }
            else -> TextView(context).apply {
                text = paper.label
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
            }
        }
    }

    private fun handleHeaderTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                cancelLongPressTimer()
                val r = Runnable {
                    longPressRunnable = null
                    onOpenCaregiver()
                }
                longPressRunnable = r
                handler.postDelayed(r, CAREGIVER_HOLD_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                    cancelLongPressTimer()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTimer()
                return true
            }
        }
        return false
    }

    private fun cancelLongPressTimer() {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
    }

    override fun onDetachedFromWindow() {
        cancelLongPressTimer()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val CAREGIVER_HOLD_MS = 3_000L
    }
}
