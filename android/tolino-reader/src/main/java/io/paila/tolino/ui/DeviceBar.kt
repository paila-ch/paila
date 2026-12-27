package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Always-visible top line: light − / +, Wi-Fi (held for 3 s: connection menu) and battery. */
class DeviceBar(
    context: Context,
    onWifiHold: () -> Unit,
    private val onLightStep: (Int) -> Unit
) : LinearLayout(context) {
    private val lightLevel = LightLevelView(context)
    private val wifi = WifiView(context)
    private val battery = BatteryView(context)
    private val batteryText: TextView = UiStyle.plainLabel(context, "", textSizeSp = 26f, bold = true)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.WHITE)
        val padH = UiStyle.dp(context, 12)
        setPadding(padH, UiStyle.dp(context, 8), padH, 0)

        addView(lightButton("−", "Dunkler", -1))
        addView(
            lightLevel,
            LayoutParams(UiStyle.dp(context, 176), UiStyle.dp(context, 40)).apply {
                marginStart = UiStyle.dp(context, 10)
                marginEnd = UiStyle.dp(context, 10)
            }
        )
        addView(lightButton("+", "Heller", 1))
        addView(View(context), LayoutParams(0, 1, 1f))
        // The touch area is larger than the symbol.
        val wifiArea = FrameLayout(context).apply {
            addView(
                wifi,
                FrameLayout.LayoutParams(UiStyle.dp(context, 46), UiStyle.dp(context, 36), Gravity.END or Gravity.CENTER_VERTICAL)
                    .apply { marginEnd = UiStyle.dp(context, 18) }
            )
            onHold(onWifiHold)
        }
        addView(wifiArea, LayoutParams(UiStyle.dp(context, 96), UiStyle.dp(context, UiStyle.MIN_TOUCH_DP)))
        addView(battery, LayoutParams(UiStyle.dp(context, 58), UiStyle.dp(context, 30)))
        addView(
            batteryText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = UiStyle.dp(context, 8)
            }
        )
    }

    private fun lightButton(label: String, description: String, step: Int): View =
        UiStyle.plainButton(context, label, textSizeSp = 40f).apply {
            contentDescription = description
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            setOnClickListener { onLightStep(step) }
            layoutParams = LayoutParams(UiStyle.dp(context, 92), UiStyle.dp(context, UiStyle.MIN_TOUCH_DP))
        }

    fun setLight(level: Int) {
        lightLevel.level = level
    }

    fun setWifi(connected: Boolean, bars: Int) = wifi.set(connected, bars)

    fun setBattery(percent: Int, charging: Boolean) {
        battery.set(percent, charging)
        val label = "$percent %"
        if (batteryText.text.toString() != label) batteryText.text = label
    }
}
