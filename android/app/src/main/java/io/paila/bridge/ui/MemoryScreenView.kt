package io.paila.bridge.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout

internal data class MemorySnapshot(
    val facts: List<PailaFact>?,
    val loading: Boolean,
    val busyIds: Set<String>
)

internal class MemoryCallbacks(
    val onDecide: (String, Boolean) -> Unit,
    val onDelete: (String) -> Unit
)

internal object MemoryScreenView {
    private const val DELETE_CONFIRM_MS = 5_000L

    fun build(
        column: LinearLayout,
        ui: PailaWidgets,
        tr: (String, String) -> String,
        snapshot: () -> MemorySnapshot,
        callbacks: MemoryCallbacks
    ): () -> Unit {
        val listContainer = LinearLayout(column.context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ui.blockParams()
        }
        column.addView(listContainer)

        val handler = Handler(Looper.getMainLooper())
        var armedDeleteId: String? = null
        var armedUntilMs = 0L
        var lastSignature: String? = null
        var refreshFn: () -> Unit = {}

        val resetArmedRunnable = Runnable {
            if (armedDeleteId != null) {
                armedDeleteId = null
                armedUntilMs = 0L
                refreshFn()
            }
        }

        listContainer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                handler.removeCallbacks(resetArmedRunnable)
            }
        })

        refreshFn = {
            val snap = snapshot()
            val nowMs = SystemClock.elapsedRealtime()
            val currentArmedId = if (armedDeleteId != null && nowMs <= armedUntilMs) {
                armedDeleteId
            } else {
                armedDeleteId = null
                armedUntilMs = 0L
                null
            }

            val facts = snap.facts
            val rows = if (facts != null) {
                FactListFormatter.rows(
                    facts.map { f ->
                        FactListFormatter.Row(
                            id = f.id,
                            text = f.text,
                            pending = f.status == "pending"
                        )
                    }
                )
            } else {
                emptyList()
            }

            val stateKind = when {
                facts == null && snap.loading -> "loading"
                facts == null -> "unreachable"
                rows.isEmpty() -> "empty"
                else -> "list"
            }

            val signature = buildString {
                append(tr("de", "en")).append('|')
                append(stateKind).append('|')
                if (stateKind == "list") {
                    append(FactListFormatter.signature(rows, snap.busyIds)).append('|')
                    append(currentArmedId ?: "")
                }
            }

            if (signature != lastSignature) {
                lastSignature = signature
                listContainer.removeAllViews()

                when (stateKind) {
                    "loading" -> {
                        listContainer.addView(ui.card().apply {
                            addView(ui.text(tr("Lade Erinnerungen…", "Loading memories…"), 16f, ui.palette.textMuted))
                        })
                    }
                    "unreachable" -> {
                        listContainer.addView(ui.card(borderColor = ui.palette.amber).apply {
                            addView(ui.text(
                                tr("Brain ist gerade nicht erreichbar.", "Brain is unreachable right now."),
                                16f,
                                ui.palette.textPrimary,
                                bold = true
                            ), ui.blockParams(bottomMarginDp = 6))
                            addView(ui.text(
                                tr("Erinnerungen können erst angezeigt werden, wenn die Verbindung steht.", "Memories can be shown once the connection is back."),
                                14f,
                                ui.palette.textMuted
                            ))
                        })
                    }
                    "empty" -> {
                        listContainer.addView(ui.card().apply {
                            addView(ui.text(
                                tr("Noch nichts gemerkt.", "Nothing remembered yet."),
                                17f,
                                ui.palette.textPrimary,
                                bold = true
                            ), ui.blockParams(bottomMarginDp = 6))
                            addView(ui.text(
                                tr(
                                    "Sage PAILA im Chat oder über /remember auf Telegram, was es sich merken soll.",
                                    "Tell PAILA in chat or via /remember on Telegram what to remember."
                                ),
                                14f,
                                ui.palette.textMuted
                            ))
                        })
                    }
                    else -> {
                        rows.forEach { row ->
                            val isBusy = row.id in snap.busyIds
                            val card = ui.card(
                                borderColor = if (row.pending) ui.palette.amber else ui.palette.cardBorder
                            )
                            if (row.pending) {
                                card.addView(ui.banner(
                                    "⚠  " + tr("Neuer Eintrag — soll ich mir das merken?", "New entry — should I remember this?")
                                ))
                            }
                            card.addView(
                                ui.text(row.text, 17f, ui.palette.textPrimary, bold = row.pending),
                                ui.blockParams(bottomMarginDp = 12)
                            )
                            if (row.pending) {
                                val yesBtn = ui.pill(tr("Ja", "Yes"), PillStyle.PRIMARY) {
                                    callbacks.onDecide(row.id, true)
                                }.apply {
                                    filterTouchesWhenObscured = true
                                }
                                val noBtn = ui.pill(tr("Nein", "No"), PillStyle.SECONDARY) {
                                    callbacks.onDecide(row.id, false)
                                }
                                ui.setPillEnabled(yesBtn, !isBusy)
                                ui.setPillEnabled(noBtn, !isBusy)
                                card.addView(ui.row(yesBtn, noBtn).apply {
                                    (layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
                                })
                            } else {
                                val isArmed = currentArmedId == row.id
                                val delBtn = ui.pill(
                                    if (isArmed) tr("Wirklich löschen?", "Really delete?") else tr("Löschen", "Delete"),
                                    if (isArmed) PillStyle.ACCENT else PillStyle.SECONDARY
                                ) {
                                    val tapNow = SystemClock.elapsedRealtime()
                                    if (armedDeleteId == row.id && tapNow <= armedUntilMs) {
                                        handler.removeCallbacks(resetArmedRunnable)
                                        armedDeleteId = null
                                        armedUntilMs = 0L
                                        callbacks.onDelete(row.id)
                                    } else {
                                        handler.removeCallbacks(resetArmedRunnable)
                                        armedDeleteId = row.id
                                        armedUntilMs = tapNow + DELETE_CONFIRM_MS
                                        handler.postDelayed(resetArmedRunnable, DELETE_CONFIRM_MS)
                                        refreshFn()
                                    }
                                }
                                ui.setPillEnabled(delBtn, !isBusy)
                                card.addView(delBtn)
                            }
                            listContainer.addView(card)
                        }
                    }
                }
            }
        }

        return refreshFn
    }
}
