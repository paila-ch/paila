package io.paila.bridge.ui

import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import io.paila.bridge.policy.ApprovalRequest

class ApprovalCards(
    private val ui: PailaWidgets,
    private val locale: () -> UiLocale,
    private val onDecideApproval: (String, Boolean) -> Unit,
    private val onDecideProposal: (String, Boolean) -> Unit
) {
    private fun tr(de: String, en: String): String =
        if (locale() == UiLocale.DE) de else en

    fun approval(req: ApprovalRequest): View {
        val currentLocale = locale()
        val formatted = PailaHumanFormatter.formatApprovalPrompt(
            req.toolName,
            req.argsSummary,
            req.source,
            currentLocale
        )
        val palette = ui.palette
        val card = ui.card(borderColor = if (formatted.isUntrustedWarning) palette.amber else palette.accent)
        var detail = formatted.detail
        if (formatted.isUntrustedWarning) {
            val caution = PailaHumanFormatter.untrustedCautionNote(currentLocale)
            card.addView(ui.banner("⚠  $caution"))
            detail = detail.removePrefix(caution).trim()
        }
        card.addView(ui.text(formatted.title, 20f, bold = true), ui.blockParams(bottomMarginDp = 8))
        if (detail.isNotBlank()) {
            card.addView(ui.text(detail, 16f, palette.textMuted), ui.blockParams(bottomMarginDp = 10))
        }

        val fullArgs = req.argumentsCopy()
        if (fullArgs.length() > 0) {
            val rawArgsText = fullArgs.toString(2)
            val fullArgsView = ui.text(rawArgsText, 13f, palette.textPrimary).apply {
                typeface = Typeface.MONOSPACE
                val strokePx = ui.dp(palette.borderWidthDp)
                background = PailaTheme.roundedBox(palette.bg, palette.cardBorder, strokePx, ui.dp(10).toFloat())
                setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
                setTextIsSelectable(true)
                visibility = View.GONE
            }
            var expanded = false
            lateinit var showAllBtn: Button
            showAllBtn = ui.pill(tr("Alles anzeigen", "Show everything"), PillStyle.QUIET) {
                expanded = !expanded
                fullArgsView.visibility = if (expanded) View.VISIBLE else View.GONE
                showAllBtn.text = if (expanded) {
                    tr("Weniger anzeigen", "Hide details")
                } else {
                    tr("Alles anzeigen", "Show everything")
                }
            }.apply {
                minHeight = ui.dp(40)
                minimumHeight = ui.dp(40)
            }
            card.addView(showAllBtn, ui.blockParams(bottomMarginDp = 8))
            card.addView(fullArgsView, ui.blockParams(bottomMarginDp = 12))
        } else {
            val spacer = View(card.context)
            card.addView(spacer, ui.blockParams(bottomMarginDp = 6))
        }

        lateinit var approveBtn: Button
        lateinit var denyBtn: Button
        var decided = false
        fun handleTap(approve: Boolean) {
            if (decided) return
            decided = true
            ui.setPillEnabled(approveBtn, false)
            ui.setPillEnabled(denyBtn, false)
            onDecideApproval(req.id, approve)
        }

        approveBtn = ui.pill(formatted.approveLabel, PillStyle.PRIMARY) {
            handleTap(true)
        }.apply {
            minHeight = ui.dp(64)
            minimumHeight = ui.dp(64)
            filterTouchesWhenObscured = true
        }
        denyBtn = ui.pill(formatted.denyLabel, PillStyle.SECONDARY) {
            handleTap(false)
        }.apply {
            minHeight = ui.dp(64)
            minimumHeight = ui.dp(64)
        }
        card.addView(ui.row(approveBtn, denyBtn).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
        })
        return card
    }

    fun proposal(prop: PailaProposal): View {
        val palette = ui.palette
        val card = ui.card(borderColor = palette.amber)
        val safeName = prop.helperName
            .replace(Regex("[\\r\\n\\t\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]+"), " ")
            .trim()
            .take(40)
            .ifBlank { tr("Helfer", "Helper") }
        val safeAction = prop.draftAction
            .replace(Regex("[\\r\\n\\t\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]+"), " ")
            .trim()
            .take(400)
            .trimEnd('.', '!', '?')
        val caution = tr(
            "Vorschlag von $safeName — nichts passiert ohne dein OK.",
            "Suggestion from $safeName — nothing runs without your OK."
        )
        val promptTitle = tr(
            "$safeName hat gesagt, ich würde $safeAction. Ist das okay?",
            "$safeName said, I would $safeAction. Is that ok?"
        )
        card.addView(ui.banner("⚠  $caution"))
        card.addView(ui.text(promptTitle, 20f, bold = true), ui.blockParams(bottomMarginDp = 16))

        lateinit var approveBtn: Button
        lateinit var denyBtn: Button
        var decided = false
        fun handleTap(approve: Boolean) {
            if (decided) return
            decided = true
            ui.setPillEnabled(approveBtn, false)
            ui.setPillEnabled(denyBtn, false)
            onDecideProposal(prop.id, approve)
        }

        approveBtn = ui.pill(tr("Ja", "Yes"), PillStyle.PRIMARY) {
            handleTap(true)
        }.apply {
            minHeight = ui.dp(64)
            minimumHeight = ui.dp(64)
            filterTouchesWhenObscured = true
        }
        denyBtn = ui.pill(tr("Nein", "No"), PillStyle.SECONDARY) {
            handleTap(false)
        }.apply {
            minHeight = ui.dp(64)
            minimumHeight = ui.dp(64)
        }
        card.addView(ui.row(approveBtn, denyBtn).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
        })
        return card
    }
}
