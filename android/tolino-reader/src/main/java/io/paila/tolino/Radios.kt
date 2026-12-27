package io.paila.tolino

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager

/**
 * Wi-Fi and Bluetooth state. Android keeps its own flight mode away from apps, so flight mode here
 * switches off both radios; the reader has no others.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class Radios(private val context: Context, private val prefs: Prefs) {
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val bluetooth: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()

    private val wifiOn: Boolean
        get() = wifi?.wifiState == WifiManager.WIFI_STATE_ENABLED || wifi?.wifiState == WifiManager.WIFI_STATE_ENABLING
    private val bluetoothOn: Boolean
        get() = bluetooth?.state == BluetoothAdapter.STATE_ON || bluetooth?.state == BluetoothAdapter.STATE_TURNING_ON

    val flightMode: Boolean get() = !wifiOn && !bluetoothOn

    fun toggleFlightMode() {
        if (flightMode) {
            wifi?.isWifiEnabled = true
            if (prefs.bluetoothBeforeFlight) bluetooth?.enable()
        } else {
            prefs.bluetoothBeforeFlight = bluetoothOn
            wifi?.isWifiEnabled = false
            if (bluetoothOn) bluetooth?.disable()
        }
    }

    fun describeWifi(): String {
        if (!wifiOn) return "WLAN ist ausgeschaltet"
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val info = cm?.activeNetworkInfo
        if (info?.isConnected != true || info.type != ConnectivityManager.TYPE_WIFI) return "Kein WLAN verbunden"
        // Android may hide the name from apps without location access.
        val name = listOf(info.extraInfo, wifi?.connectionInfo?.ssid)
            .mapNotNull { it?.trim('"') }
            .firstOrNull { it.isNotBlank() && !it.startsWith("<") }
        return if (name != null) "WLAN: $name" else "WLAN verbunden"
    }
}
