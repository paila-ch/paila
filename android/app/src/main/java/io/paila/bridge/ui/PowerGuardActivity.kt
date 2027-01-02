package io.paila.bridge.ui

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * On-screen power-guard prompt launched by the root battery-limit daemon on Tab S2 (1C + 2B + 3A).
 * Reads power_guard_state.json from filesDir, shows what will happen, when, and what the user can do,
 * writes the user's choice to power_guard_action.txt, and auto-dismisses when power returns.
 */
class PowerGuardActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var palette: PailaPalette = PailaPalette.NIGHT

    private lateinit var titleView: TextView
    private lateinit var statusPill: TextView
    private lateinit var whatHappensView: TextView
    private lateinit var whatUserCanDoView: TextView
    private lateinit var primaryBtn: Button
    private lateinit var secondaryBtn: Button

    private var currentStage: String = "unplugged"
    private var localDelayAck: Boolean = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshFromStateFile()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        palette = PailaTheme.palette(this)
        currentStage = intent?.getStringExtra("stage") ?: "unplugged"

        setContentView(buildContentView())
        refreshFromStateFile()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    private fun isGerman(): Boolean = PailaTheme.locale(this) == UiLocale.DE

    private fun tr(de: String, en: String): String = if (isGerman()) de else en

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(strokeDp), stroke)
        }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(palette.bg)
            isFillViewport = true
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(28), dp(24), dp(28))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(palette.card, palette.cardBorder, 20, palette.borderWidthDp)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        titleView = TextView(this).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f * palette.fontScale)
            setTypeface(typeface, Typeface.BOLD)
        }
        card.addView(titleView)

        statusPill = TextView(this).apply {
            setTextColor(palette.amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * palette.fontScale)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(palette.bg, palette.amber, 12, palette.borderWidthDp)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
            }
        }
        card.addView(statusPill)

        whatHappensView = TextView(this).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * palette.fontScale)
            setLineSpacing(dp(4).toFloat(), 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18)
            }
        }
        card.addView(whatHappensView)

        whatUserCanDoView = TextView(this).apply {
            setTextColor(palette.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * palette.fontScale)
            setLineSpacing(dp(5).toFloat(), 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
            }
        }
        card.addView(whatUserCanDoView)

        primaryBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(palette.btnPrimaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * palette.fontScale)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(palette.minButtonHeightDp)
            background = roundedBg(palette.btnPrimaryBg, palette.btnPrimaryBg, 14, 1)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(24)
            }
        }
        card.addView(primaryBtn)

        secondaryBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * palette.fontScale)
            minHeight = dp(palette.minButtonHeightDp)
            background = roundedBg(palette.bg, palette.cardBorder, 14, palette.borderWidthDp)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }
        card.addView(secondaryBtn)

        outer.addView(card)
        scroll.addView(outer)
        return scroll
    }

    private fun writeAction(action: String) {
        try {
            val tmp = File(filesDir, "power_guard_action.txt.tmp")
            val dst = File(filesDir, "power_guard_action.txt")
            tmp.writeText("$action\n")
            tmp.renameTo(dst)
        } catch (_: Exception) {
            // Best-effort; daemon polls on next tick.
        }
    }

    private fun formatMmSs(totalSec: Int): String {
        val s = if (totalSec < 0) 0 else totalSec
        val m = s / 60
        val rem = s % 60
        return String.format(Locale.US, "%d:%02d", m, rem)
    }

    private fun refreshFromStateFile() {
        val stateFile = File(filesDir, "power_guard_state.json")
        if (!stateFile.exists()) return
        val json = try {
            JSONObject(stateFile.readText())
        } catch (_: Exception) {
            return
        }

        val stage = json.optString("stage", "none")
        if (stage == "none") {
            finish()
            return
        }
        currentStage = stage

        val cap = json.optInt("cap", 0)
        val mv = json.optInt("mv", 0)
        val remainingSec = json.optInt("remainingSec", 0)
        val lowRemainingSec = json.optInt("lowRemainingSec", 120)
        val userDelay = json.optInt("userDelay", 0) == 1 || localDelayAck
        val shutdownCapPct = json.optInt("unplugShutdownCapPct", 40)
        val lowFloorPct = json.optInt("lowFloorPct", 15)
        val brownoutPct = json.optInt("brownoutPct", 5)
        val brownoutMv = json.optInt("brownoutMv", 3450)
        val voltStr = String.format(Locale.US, "%.2f V", mv / 1000.0)
        val brownoutVoltStr = String.format(Locale.US, "%.2f V", brownoutMv / 1000.0)

        statusPill.text = tr("Akku: $cap% • $voltStr", "Battery: $cap% • $voltStr")

        when (stage) {
            "unplugged" -> {
                titleView.text = tr("Stromkabel getrennt", "Power cable unplugged")
                whatHappensView.text = formatUnpluggedWhatHappens(remainingSec, shutdownCapPct, isGerman())
                whatUserCanDoView.text = tr(
                    "Was du tun kannst:\n" +
                        "• Stromkabel wieder einstecken → läuft dauerhaft weiter\n" +
                        "• «Mobil weiterverwenden» → bleibt im Akkubetrieb bis $lowFloorPct% (dann 2 Min. Warnung vor dem Ausschalten)\n" +
                        "• «Jetzt ausschalten» → fährt das Tablet sofort sauber herunter",
                    "What you can do:\n" +
                        "• Plug the cable back in → stays on permanently\n" +
                        "• «Keep on (portable)» → runs on battery down to $lowFloorPct% (then 2-min warning before shutdown)\n" +
                        "• «Shut down now» → powers off cleanly right now"
                )
                primaryBtn.text = tr("Mobil weiterverwenden (Akku)", "Keep on (portable)")
                primaryBtn.isEnabled = true
                primaryBtn.setOnClickListener {
                    writeAction("portable")
                    finish()
                }
                secondaryBtn.text = tr("Jetzt ausschalten", "Shut down now")
                secondaryBtn.isEnabled = true
                secondaryBtn.setOnClickListener {
                    writeAction("shutdown")
                    primaryBtn.isEnabled = false
                    secondaryBtn.isEnabled = false
                    whatHappensView.text = tr("Fahre sauber herunter…", "Shutting down cleanly…")
                }
            }

            "low_battery" -> {
                if (userDelay) {
                    titleView.text = tr("Akku fast leer — bitte einstecken", "Battery low — please plug in")
                    whatHappensView.text = tr(
                        "Du hast gewählt, noch weiterzulaufen. Das Tablet schaltet spätestens bei kritischer Spannung ($brownoutVoltStr / $brownoutPct%) sofort automatisch aus, um eine Tiefentladung zu verhindern.",
                        "Continuing on battery. The tablet will shut down immediately at critical voltage ($brownoutVoltStr / $brownoutPct%) to prevent brownout."
                    )
                    whatUserCanDoView.text = tr(
                        "• Stromkabel jetzt einstecken → bricht das Ausschalten ab\n" +
                            "• «Jetzt ausschalten» → fährt das Tablet sofort sauber herunter",
                        "• Plug in now → cancels shutdown\n" +
                            "• «Shut down now» → powers off cleanly right now"
                    )
                    primaryBtn.text = tr("Fenster ausblenden (läuft weiter)", "Hide notice (keep running)")
                    primaryBtn.isEnabled = true
                    primaryBtn.setOnClickListener { finish() }
                } else {
                    val mmss = formatMmSs(lowRemainingSec)
                    titleView.text = tr(
                        "Akku fast leer — Ausschalten in $mmss",
                        "Battery low — shutting down in $mmss"
                    )
                    whatHappensView.text = tr(
                        "Um eine Tiefentladung zu verhindern, schaltet das Tablet nach 2 Minuten (in $mmss) automatisch aus — spätestens jedoch sofort bei kritischer Spannung ($brownoutVoltStr / $brownoutPct%).",
                        "To prevent deep discharge, this tablet will shut down automatically after 2 minutes (in $mmss) — or immediately if battery reaches critical voltage ($brownoutVoltStr / $brownoutPct%)."
                    )
                    whatUserCanDoView.text = tr(
                        "Was du tun kannst:\n" +
                            "• Stromkabel jetzt einstecken → bricht das Ausschalten ab\n" +
                            "• «Noch weiterlaufen» → wartet über die 2 Min. hinaus bis zur Schutzgrenze ($brownoutVoltStr / $brownoutPct%)\n" +
                            "• «Jetzt ausschalten» → fährt das Tablet sofort sauber herunter",
                        "What you can do:\n" +
                            "• Plug the cable in now → cancels shutdown\n" +
                            "• «Keep running a bit longer» → waits past 2 min until the brownout guard ($brownoutVoltStr / $brownoutPct%)\n" +
                            "• «Shut down now» → powers off cleanly right now"
                    )
                    primaryBtn.text = tr("Noch weiterlaufen (bis Akku kritisch)", "Keep running (until critical)")
                    primaryBtn.isEnabled = true
                    primaryBtn.setOnClickListener {
                        localDelayAck = true
                        writeAction("delay")
                        refreshFromStateFile()
                    }
                }
                secondaryBtn.text = tr("Jetzt ausschalten", "Shut down now")
                secondaryBtn.isEnabled = true
                secondaryBtn.setOnClickListener {
                    writeAction("shutdown")
                    primaryBtn.isEnabled = false
                    secondaryBtn.isEnabled = false
                    whatHappensView.text = tr("Fahre sauber herunter…", "Shutting down cleanly…")
                }
            }

            "shutting_down" -> {
                titleView.text = tr("Tablet schaltet aus…", "Shutting down…")
                whatHappensView.text = tr(
                    "Das Tablet wird jetzt sauber heruntergefahren, um den Akku zu schützen.",
                    "Powering off cleanly to protect the battery."
                )
                whatUserCanDoView.text = ""
                primaryBtn.isEnabled = false
                secondaryBtn.isEnabled = false
            }
        }
    }

    companion object {
        internal fun formatUnpluggedWhatHappens(
            remainingSec: Int,
            shutdownCapPct: Int,
            german: Boolean
        ): String {
            if (remainingSec > 0) {
                val remMin = ((remainingSec + 59) / 60).coerceAtLeast(1)
                return if (german) {
                    "Ohne Strom schaltet das Tablet in ca. $remMin Min. (oder bei $shutdownCapPct% Akku) automatisch aus, um den Akku zu schonen."
                } else {
                    "Without power, this tablet will shut down automatically in about $remMin min (or at $shutdownCapPct% battery) to protect the battery."
                }
            }
            return if (german) {
                "Ohne Strom schaltet das Tablet bei $shutdownCapPct% Akku automatisch aus, um den Akku zu schonen."
            } else {
                "Without power, this tablet will shut down automatically at $shutdownCapPct% battery to protect the battery."
            }
        }
    }
}
