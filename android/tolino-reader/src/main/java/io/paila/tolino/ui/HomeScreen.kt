package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.paila.tolino.core.Edition
import io.paila.tolino.core.Handoff
import io.paila.tolino.core.Paginator
import io.paila.tolino.core.Paper
import io.paila.tolino.core.Slot
import io.paila.tolino.core.StaleBanner
import java.time.LocalDate

class HomeScreen(
    context: Context,
    private val onSlotSelected: (Slot) -> Unit,
    private val onPaperSelected: (Paper) -> Unit,
    private val onResumeReading: () -> Unit,
    private val onOpenHandoff: (Handoff) -> Unit,
    private val onOpenCaregiver: () -> Unit,
    private val onDateTap: () -> Unit,
    private val onFontSmaller: () -> Unit,
    private val onFontLarger: () -> Unit
) : LinearLayout(context) {

    private val dateHeader: TextView
    private val slotButtons: Map<Slot, TextView>
    private val resumeCard: LinearLayout
    private val resumeTitle: TextView
    private val resumeSubtitle: TextView
    private val bannerView: TextView
    private val handoffCard: LinearLayout
    private val handoffTitle: TextView
    private val handoffSubtitle: TextView
    private val tilesContainer: LinearLayout
    private val emptyView: TextView

    private var currentHandoff: Handoff? = null
    private var fontSizeSp: Int = Paginator.DEFAULT_FONT_SP

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        overScrollMode = View.OVER_SCROLL_NEVER

        dateHeader = UiStyle.plainLabel(context, "", textSizeSp = 30f, bold = true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
            onHold(onTap = onDateTap, action = onOpenCaregiver)
        }
        val topBar = UiStyle.topBarWithFontButtons(
            context = context,
            leftView = dateHeader,
            leftFillWeight = true,
            onFontSmaller = onFontSmaller,
            onFontLarger = onFontLarger
        )
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            val padH = UiStyle.dp(context, 24)
            val padB = UiStyle.dp(context, 24)
            setPadding(padH, UiStyle.dp(context, 8), padH, padB)
        }

        val slotRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        slotButtons = Slot.values().associateWith { slot ->
            UiStyle.plainButton(context, slot.label, textSizeSp = 30f).apply {
                setOnClickListener { onSlotSelected(slot) }
            }
        }
        slotButtons.values.forEachIndexed { index, button ->
            slotRow.addView(
                button,
                LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    if (index > 0) marginStart = UiStyle.dp(context, 12)
                }
            )
        }
        body.addView(slotRow, LayoutParams(LayoutParams.MATCH_PARENT, UiStyle.dp(context, UiStyle.MIN_TOUCH_DP + 8)))

        bannerView = UiStyle.plainLabel(context, "", textSizeSp = 24f, bold = true).apply {
            background = UiStyle.borderedBox(context)
            val bPad = UiStyle.dp(context, 14)
            setPadding(bPad, bPad, bPad, bPad)
            visibility = View.GONE
        }
        body.addView(
            bannerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 16)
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
        handoffSubtitle = UiStyle.plainLabel(context, "Tippen zum Lesen", textSizeSp = 22f)
        handoffCard.addView(
            handoffSubtitle,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 6)
            }
        )
        body.addView(
            handoffCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 16)
            }
        )

        resumeCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = UiStyle.borderedBox(context)
            val cPad = UiStyle.dp(context, 20)
            setPadding(cPad, cPad, cPad, cPad)
            minimumHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
            visibility = View.GONE
            setOnClickListener { onResumeReading() }
        }
        resumeTitle = UiStyle.plainLabel(context, "Weiterlesen", textSizeSp = 32f, bold = true)
        resumeCard.addView(resumeTitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        resumeSubtitle = UiStyle.plainLabel(context, "", textSizeSp = 22f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        resumeCard.addView(resumeSubtitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        body.addView(
            resumeCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, 16)
            }
        )

        tilesContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        body.addView(
            tilesContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = UiStyle.dp(context, 16)
            }
        )

        emptyView = UiStyle.plainLabel(context, "Die Zeitung kommt bald.", textSizeSp = 30f, bold = false).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        body.addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun render(
        edition: Edition?,
        pendingHandoff: Handoff?,
        resumeArticleTitle: String?,
        availableSlots: Set<Slot>,
        selectedSlot: Slot?,
        fontSizeSp: Int = this.fontSizeSp,
        today: LocalDate = LocalDate.now()
    ) {
        this.fontSizeSp = fontSizeSp
        val scale = (fontSizeSp.toFloat() / Paginator.DEFAULT_FONT_SP.toFloat()).coerceIn(0.75f, 1.45f)
        dateHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, (30f * scale).coerceIn(24f, 36f))
        bannerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, (30f * scale).coerceIn(24f, 40f))
        handoffTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, (38f * scale).coerceIn(28f, 50f))
        handoffSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, (28f * scale).coerceIn(22f, 38f))
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, (36f * scale).coerceIn(28f, 50f))

        resumeTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, (38f * scale).coerceIn(28f, 50f))
        resumeSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, (28f * scale).coerceIn(22f, 38f))
        resumeSubtitle.text = resumeArticleTitle.orEmpty()
        // One card at a time keeps the paper tiles at a readable size.
        resumeCard.visibility = if (resumeArticleTitle != null && pendingHandoff == null) View.VISIBLE else View.GONE
        showSlots(availableSlots, selectedSlot)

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

        // Three papers share the height that two have.
        val compact = edition.papers.size > 2
        for ((index, paper) in edition.papers.withIndex()) {
            val tile = buildPaperTile(paper, editionDate, compact)
            val lp = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (index > 0) topMargin = UiStyle.dp(context, if (compact) 12 else 20)
            }
            tilesContainer.addView(tile, lp)
        }
    }

    /** Only colours change, so an edition arriving while Home is open moves nothing. */
    fun showSlots(available: Set<Slot>, selected: Slot?) {
        for ((slot, button) in slotButtons) {
            val present = slot in available
            val chosen = present && slot == selected
            button.isEnabled = present
            button.setTextColor(
                when {
                    chosen -> Color.WHITE
                    present -> Color.BLACK
                    else -> UiStyle.DISABLED_GRAY
                }
            )
            button.background = UiStyle.borderedBox(
                context,
                bgColor = if (chosen) Color.BLACK else Color.WHITE,
                borderColor = if (present) Color.BLACK else UiStyle.DISABLED_GRAY
            )
        }
    }

    private fun buildPaperTile(paper: Paper, editionDate: LocalDate, compact: Boolean): View {
        val tile = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = UiStyle.borderedBox(context)
            minimumHeight = UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)
            val tPad = UiStyle.dp(context, if (compact) 10 else 24)
            setPadding(tPad, tPad, tPad, tPad)
            setOnClickListener { onPaperSelected(paper) }
        }
        tile.addView(
            buildPaperLogo(paper, compact),
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )

        val paperDate = paper.parsedDate()
        val subtitleText = if (paperDate.isBefore(editionDate)) {
            "${StaleBanner.paperDateLabel(paperDate)} · ${paper.articles.size} Artikel"
        } else {
            "${paper.articles.size} Artikel"
        }
        val scale = (fontSizeSp.toFloat() / Paginator.DEFAULT_FONT_SP.toFloat()).coerceIn(0.75f, 1.45f)
        val subtitle = UiStyle.plainLabel(
            context,
            subtitleText,
            textSizeSp = if (compact) (26f * scale).coerceIn(22f, 34f) else (32f * scale).coerceIn(24f, 46f)
        ).apply {
            gravity = Gravity.CENTER
        }
        tile.addView(
            subtitle,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiStyle.dp(context, if (compact) 6 else 18)
            }
        )
        return tile
    }

    private fun buildPaperLogo(paper: Paper, compact: Boolean): View {
        val scale = (fontSizeSp.toFloat() / Paginator.DEFAULT_FONT_SP.toFloat()).coerceIn(0.75f, 1.30f) *
            (if (compact) 0.8f else 1f)
        return when (paper.id) {
            "derbund" -> {
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    val ruleWidth = UiStyle.dp(context, (340 * scale).toInt().coerceAtMost(440))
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
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, (48f * scale).coerceIn(36f, 62f))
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
            "20min" -> badgeLogo("20", "minuten", scale)
            "linkedin" -> badgeLogo("in", paper.label.removeSuffix(" auf LinkedIn"), scale)
            else -> TextView(context).apply {
                text = paper.label
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, (44f * scale).coerceIn(32f, 56f))
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
            }
        }
    }

    private fun badgeLogo(badgeText: String, wordmarkText: String, scale: Float): View =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val badgeSize = UiStyle.dp(context, (84 * scale).toInt().coerceIn(66, 108))
            val textSize = (46f * scale).coerceIn(34f, 58f)
            val badge = TextView(context).apply {
                text = badgeText
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize)
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.BLACK)
                    cornerRadius = UiStyle.dp(context, 10).toFloat()
                }
            }
            addView(badge, LayoutParams(badgeSize, badgeSize))
            val wordmark = TextView(context).apply {
                text = wordmarkText
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize)
                setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
            }
            addView(
                wordmark,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = UiStyle.dp(context, 14)
                }
            )
        }
}
