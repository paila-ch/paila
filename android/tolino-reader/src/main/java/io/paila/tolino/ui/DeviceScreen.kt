package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Connection menu for caregivers and technicians, opened by holding the Wi-Fi symbol. */
class DeviceScreen(
    context: Context,
    onBack: () -> Unit,
    onOpenWifi: () -> Unit,
    onToggleFlightMode: () -> Unit,
    onOpenBluetooth: () -> Unit,
    onTestConnection: () -> Unit,
    onOpenDeveloper: () -> Unit,
    onOpenAndroidSettings: () -> Unit,
    onOpenReaderSettings: () -> Unit
) : LinearLayout(context) {

    private val wifiLabel: TextView = UiStyle.plainLabel(context, "", textSizeSp = 24f, bold = true)
    private val pailaLabel: TextView = UiStyle.plainLabel(context, "", textSizeSp = 20f)
    private val flightBtn: TextView

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        val pad = UiStyle.dp(context, 16)
        setPadding(pad, pad, pad, pad)

        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topBar.addView(
            UiStyle.arrowButton(context, pointsRight = false, arrowDp = 36, label = "Zurück", textSizeSp = 24f).apply {
                setOnClickListener { onBack() }
            }
        )
        topBar.addView(
            UiStyle.plainLabel(context, "Verbindung", textSizeSp = 24f, bold = true).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addRow(wifiLabel, 20)
        addRow(pailaLabel, 6)

        addRow(button("WLAN wählen und anmelden", onOpenWifi), 20)
        flightBtn = button("", onToggleFlightMode)
        addRow(flightBtn, 12)
        addRow(button("Bluetooth-Kopfhörer", onOpenBluetooth), 12)
        addRow(button("Verbindung zu PAILA testen", onTestConnection), 12)

        addRow(UiStyle.plainLabel(context, "Für Technikerinnen und Techniker", textSizeSp = 20f, bold = true), 32)
        addRow(button("PAILA-Adresse, Token, Tasten", onOpenReaderSettings), 12)
        addRow(button("ADB und Entwickleroptionen", onOpenDeveloper), 12)
        addRow(button("Android-Einstellungen", onOpenAndroidSettings), 12)
    }

    private fun button(label: String, onClick: () -> Unit): TextView =
        UiStyle.plainButton(context, label, textSizeSp = 24f).apply { setOnClickListener { onClick() } }

    private fun addRow(view: View, topDp: Int) = addView(
        view,
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = UiStyle.dp(context, topDp)
        }
    )

    fun showConnection(wifi: String, flightMode: Boolean) {
        wifiLabel.text = wifi
        flightBtn.text = if (flightMode) "Flugmodus: Ein" else "Flugmodus: Aus"
    }

    fun showPaila(message: String) {
        pailaLabel.text = "PAILA: $message"
    }
}
