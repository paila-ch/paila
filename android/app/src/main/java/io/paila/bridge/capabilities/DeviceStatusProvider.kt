package io.paila.bridge.capabilities

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONObject

/**
 * Exposes phone power, thermal, connectivity, and Pocket vs Docked operating mode hints.
 */
class DeviceStatusProvider(private val context: Context) {

    fun getStatus(ambientLux: Float? = null, isNearProximity: Boolean? = null): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val chargeSource = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "none"
        }
        val tempTenthsC = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val batteryTempC = tempTenthsC / 10.0
        val rawVoltageMv = batteryIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val batteryVoltageMv = if (rawVoltageMv > 0) rawVoltageMv else null
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val rawCurrentUa = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        val batteryCurrentUa = if (rawCurrentUa != Int.MIN_VALUE) rawCurrentUa else null

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenInteractive = pm.isInteractive
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pm.currentThermalStatus
        } else {
            0
        }

        val networkType = detectNetworkType()
        val modeHint = when {
            charging && isNearProximity != true -> "docked"
            isNearProximity == true -> "pocket"
            else -> "pocket"
        }
        val chargeCapAlert = charging && batteryPct >= 80

        return JSONObject()
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("batteryPct", batteryPct)
            .put("charging", charging)
            .put("chargeSource", chargeSource)
            .put("batteryTempC", batteryTempC)
            .put("batteryVoltageMv", batteryVoltageMv ?: JSONObject.NULL)
            .put("batteryCurrentUa", batteryCurrentUa ?: JSONObject.NULL)
            .put("chargeCapAlert", chargeCapAlert)
            .put("screenInteractive", screenInteractive)
            .put("thermalStatus", thermalStatus)
            .put("networkType", networkType)
            .put("ambientLux", ambientLux ?: JSONObject.NULL)
            .put("nearProximity", isNearProximity ?: JSONObject.NULL)
            .put("modeHint", modeHint)
    }

    private fun detectNetworkType(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "unknown"
        val active = cm.activeNetwork ?: return "offline"
        val caps = cm.getNetworkCapabilities(active) ?: return "offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }
}
