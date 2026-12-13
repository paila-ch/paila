package io.paila.bridge.capabilities

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.nfc.Tag
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * Provides GPS/location, Bluetooth paired/nearby visibility, NFC last-tag state,
 * and ambient light / proximity readings used for Pocket vs Docked detection.
 */
class SensorRadioProvider(private val context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    @Volatile var ambientLux: Float? = null
        private set
    @Volatile var nearProximity: Boolean? = null
        private set

    private var proximityMaxRange: Float = 5f

    fun startSensors() {
        val sm = sensorManager ?: return
        sm.getDefaultSensor(Sensor.TYPE_LIGHT)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let {
            proximityMaxRange = it.maximumRange
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun stopSensors() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val ev = event ?: return
        when (ev.sensor.type) {
            Sensor.TYPE_LIGHT -> ambientLux = ev.values.firstOrNull()
            Sensor.TYPE_PROXIMITY -> {
                val dist = ev.values.firstOrNull() ?: return
                nearProximity = dist < proximityMaxRange
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @SuppressLint("MissingPermission")
    fun getLastLocation(): JSONObject {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return JSONObject().put("ok", false).put("error", "LocationManager unavailable")

        val providers = lm.getProviders(true)
        var best: Location? = null
        for (p in providers) {
            val loc = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        if (best == null) {
            return JSONObject().put("ok", true).put("available", false)
        }
        return JSONObject()
            .put("ok", true)
            .put("available", true)
            .put("lat", best.latitude)
            .put("lon", best.longitude)
            .put("accuracyM", best.accuracy)
            .put("provider", best.provider ?: "unknown")
            .put("timestampMs", best.time)
    }

    @SuppressLint("MissingPermission")
    fun getBluetoothSummary(): JSONObject {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return JSONObject().put("ok", false).put("error", "BluetoothManager unavailable")
        val adapter = bm.adapter
            ?: return JSONObject().put("ok", false).put("error", "Bluetooth adapter unavailable")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.BLUETOOTH_CONNECT)
        }
        val bonded = JSONArray()
        adapter.bondedDevices?.forEach { dev ->
            bonded.put(
                JSONObject()
                    .put("name", dev.name ?: "unknown")
                    .put("address", dev.address ?: "")
                    .put("type", dev.type)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("enabled", adapter.isEnabled)
            .put("bondedDevices", bonded)
    }

    fun getLastNfcTag(): JSONObject {
        val tag = lastNfcTag.get()
        return if (tag == null) {
            JSONObject().put("ok", true).put("available", false)
        } else {
            JSONObject(tag.toString()).put("ok", true).put("available", true)
        }
    }

    companion object {
        private val lastNfcTag = AtomicReference<JSONObject?>(null)

        fun recordNfcTag(tag: Tag) {
            val uidHex = tag.id?.joinToString(":") { "%02X".format(it) } ?: ""
            val techs = JSONArray()
            tag.techList.forEach { techs.put(it.substringAfterLast('.')) }
            lastNfcTag.set(
                JSONObject()
                    .put("uid", uidHex)
                    .put("techs", techs)
                    .put("timestampMs", System.currentTimeMillis())
            )
        }
    }
}
