package io.paila.tolino

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.provider.Settings
import android.util.Log
import io.paila.tolino.core.FrontLight
import io.paila.tolino.ui.DeviceBar

/** Feeds the [DeviceBar] with battery, Wi-Fi and light, and applies light changes. */
class DeviceStatus(private val activity: Activity, private val bar: DeviceBar) {

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = showBattery(intent)
    }

    fun start() {
        activity.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::showBattery)
        bar.setLight(FrontLight.levelFor(currentBrightness()))
        refreshWifi()
    }

    fun stop() {
        try { activity.unregisterReceiver(batteryReceiver) } catch (_: IllegalArgumentException) {}
    }

    private fun showBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        bar.setBattery(level * 100 / scale, intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }

    fun refreshWifi() {
        val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val connected = cm?.activeNetwork?.let(cm::getNetworkCapabilities)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val wm = activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val bars = if (connected && wm != null) WifiManager.calculateSignalLevel(wm.connectionInfo.rssi, 4) else 0
        bar.setWifi(connected, bars.coerceAtLeast(if (connected) 1 else 0))
    }

    fun stepLight(step: Int) {
        val level = (FrontLight.levelFor(currentBrightness()) + step).coerceIn(0, FrontLight.MAX_LEVEL)
        val value = FrontLight.valueFor(level)
        if (Settings.System.canWrite(activity)) {
            Settings.System.putInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            switchLightOn()
        } else {
            // Without the settings permission the light still changes while the reader is open.
            activity.window.attributes = activity.window.attributes.apply { screenBrightness = value / 255f }
        }
        bar.setLight(level)
    }

    /** The light button in the Tolino's own panel turns the light off regardless of the brightness; undo that. */
    private fun switchLightOn() {
        try {
            Settings.System.putInt(activity.contentResolver, FRONT_LIGHT_MODE, 1)
        } catch (e: IllegalArgumentException) {
            // Stock Android rejects unknown system settings; the Tolino firmware only logs a warning.
            Log.w("DeviceStatus", "Front light switch not available", e)
        }
    }

    private fun currentBrightness(): Int {
        val override = activity.window.attributes.screenBrightness
        if (override >= 0f) return Math.round(override * 255f)
        return Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 0)
    }

    private companion object {
        /** Tolino firmware setting: 0 = front light off, 1 = on. */
        const val FRONT_LIGHT_MODE = "front_light_mode"
    }
}
