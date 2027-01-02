package io.paila.bridge.capabilities

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import io.paila.bridge.admin.DeviceOwnerController
import io.paila.bridge.policy.SecretFilter
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Exposes all additional Android hardware & OS interfaces plus Meta-Interfaces:
 * - Haptics (Vibrator), Display/Brightness, Clipboard, Full Sensor Suite, Wi-Fi/Network
 * - Installed Apps & Launcher, Native Alarms/Timers, MediaStore listing
 * - Meta-Interfaces: Hardware Capabilities Manifest, Universal Intent Dispatcher, Universal Read-Only Content Query
 */
class DeviceInterfaceProvider(private val context: Context) {

    fun vibrate(durationMs: Int = 200, patternMs: List<Long> = emptyList(), amplitude: Int = -1): JSONObject {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            return JSONObject().put("ok", false).put("error", "No vibrator hardware on this device")
        }
        return try {
            val safeAmp = if (amplitude in 1..255) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
            if (patternMs.isNotEmpty()) {
                val timings = patternMs.take(16).map { it.coerceIn(0L, 5000L) }.toLongArray()
                vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
                JSONObject().put("ok", true).put("patternMs", JSONArray(timings.toList()))
            } else {
                val safeDur = durationMs.coerceIn(20, 5000).toLong()
                vibrator.vibrate(VibrationEffect.createOneShot(safeDur, safeAmp))
                JSONObject().put("ok", true).put("durationMs", safeDur)
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    fun displayControl(brightnessPct: Int? = null, screenTimeoutSec: Int? = null): JSONObject {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val cr = context.contentResolver
        var brightnessUpdated = false
        var timeoutUpdated = false
        val canWrite = Settings.System.canWrite(context)
        if (brightnessPct != null && canWrite) {
            val raw = ((brightnessPct.coerceIn(1, 100) * 255) / 100)
            try {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, raw)
                brightnessUpdated = true
            } catch (_: Exception) {
            }
        }
        if (screenTimeoutSec != null && canWrite) {
            val ms = (screenTimeoutSec.coerceIn(15, 86_400) * 1000)
            try {
                Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, ms)
                timeoutUpdated = true
            } catch (_: Exception) {
            }
        }
        val curBrightness = try { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) } catch (_: Exception) { -1 }
        val curTimeoutMs = try { Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT) } catch (_: Exception) { -1 }
        val dm = context.resources.displayMetrics
        return JSONObject()
            .put("ok", true)
            .put("interactive", pm?.isInteractive ?: false)
            .put("widthPx", dm.widthPixels)
            .put("heightPx", dm.heightPixels)
            .put("densityDpi", dm.densityDpi)
            .put("brightnessPct", if (curBrightness >= 0) (curBrightness * 100 / 255) else -1)
            .put("screenTimeoutMs", curTimeoutMs)
            .put("canWriteSettings", canWrite)
            .put("brightnessUpdated", brightnessUpdated)
            .put("timeoutUpdated", timeoutUpdated)
    }

    fun clipboard(action: String = "get", text: String = "", secrets: Collection<String> = emptyList()): JSONObject {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return JSONObject().put("ok", false).put("error", "ClipboardManager unavailable")
        return if (action.equals("set", ignoreCase = true)) {
            cm.setPrimaryClip(ClipData.newPlainText("PAILA", text))
            JSONObject().put("ok", true).put("action", "set").put("length", text.length)
        } else {
            val clip = cm.primaryClip
            val content = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(context)?.toString() ?: ""
            } else {
                ""
            }
            if (SecretFilter.containsSecret(content, secrets)) {
                return JSONObject()
                    .put("ok", false)
                    .put("error", "clipboard holds a PAILA credential")
            }
            JSONObject().put("ok", true).put("action", "get").put("text", content)
        }
    }

    /**
     * Enumerates ALL hardware sensors on the device and samples live readings for active ones.
     */
    fun readAllSensors(sampleMs: Int = 400): JSONObject {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return JSONObject().put("ok", false).put("error", "SensorManager unavailable")
        val allSensors = sm.getSensorList(Sensor.TYPE_ALL) ?: emptyList()
        val safeMs = sampleMs.coerceIn(100, 2000).toLong()
        val sampledTypes = listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PROXIMITY,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_AMBIENT_TEMPERATURE,
            Sensor.TYPE_RELATIVE_HUMIDITY,
            Sensor.TYPE_GRAVITY,
            Sensor.TYPE_STEP_COUNTER,
            Sensor.TYPE_ROTATION_VECTOR
        )
        val readings = ConcurrentHashMap<Int, JSONArray>()
        val thread = HandlerThread("paila-sensors").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val ev = event ?: return
                val arr = JSONArray()
                ev.values.forEach { v ->
                    val safe = if (v.isFinite()) String.format(Locale.US, "%.4f", v).toDouble() else 0.0
                    arr.put(safe)
                }
                readings[ev.sensor.type] = arr
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        try {
            val registered = mutableListOf<Sensor>()
            for (t in sampledTypes) {
                sm.getDefaultSensor(t)?.let { s ->
                    if (sm.registerListener(listener, s, SensorManager.SENSOR_DELAY_UI, handler)) {
                        registered.add(s)
                    }
                }
            }
            if (registered.isNotEmpty()) {
                latch.await(safeMs, TimeUnit.MILLISECONDS)
            }
        } finally {
            sm.unregisterListener(listener)
            thread.quitSafely()
        }

        val inventory = JSONArray()
        allSensors.forEach { s ->
            val obj = JSONObject()
                .put("type", s.type)
                .put("name", s.name)
                .put("vendor", s.vendor)
                .put("maxRange", if (s.maximumRange.isFinite()) s.maximumRange.toDouble() else 0.0)
                .put("powerMa", if (s.power.isFinite()) s.power.toDouble() else 0.0)
            readings[s.type]?.let { obj.put("values", it) }
            inventory.put(obj)
        }
        val liveReadings = JSONObject()
        readings.forEach { (type, vals) ->
            liveReadings.put(sensorTypeName(type), vals)
        }
        return JSONObject()
            .put("ok", true)
            .put("sensorCount", allSensors.size)
            .put("readings", liveReadings)
            .put("sensors", inventory)
            .put("timestampMs", System.currentTimeMillis())
    }

    @SuppressLint("MissingPermission")
    fun getNetworkInfo(): JSONObject {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val transports = JSONArray()
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.put("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.put("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.put("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.put("vpn")
        }
        val localIps = JSONArray()
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { iface ->
                if (!iface.isLoopback && iface.isUp) {
                    iface.inetAddresses?.toList()?.filterIsInstance<Inet4Address>()?.forEach { addr ->
                        localIps.put(JSONObject().put("iface", iface.name).put("ip", addr.hostAddress ?: ""))
                    }
                }
            }
        } catch (_: Exception) {
        }
        val wifiObj = JSONObject().put("enabled", wm?.isWifiEnabled ?: false)
        try {
            @Suppress("DEPRECATION")
            val info = wm?.connectionInfo
            if (info != null) {
                wifiObj
                    .put("ssid", info.ssid?.trim('"') ?: "")
                    .put("rssiDbm", info.rssi)
                    .put("linkSpeedMbps", info.linkSpeed)
                    .put("frequencyMhz", info.frequency)
            }
        } catch (_: Exception) {
        }
        return JSONObject()
            .put("ok", true)
            .put("connected", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put("transports", transports)
            .put("wifi", wifiObj)
            .put("localIps", localIps)
    }

    fun listApps(limit: Int = 80): JSONObject {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(intent, 0)
        val apps = JSONArray()
        val seen = HashSet<String>()
        val safeLimit = limit.coerceIn(1, 200)
        for (ri in resolved.sortedBy { it.loadLabel(pm)?.toString()?.lowercase(Locale.ROOT) ?: "" }) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            apps.put(
                JSONObject()
                    .put("packageName", pkg)
                    .put("label", ri.loadLabel(pm)?.toString() ?: pkg)
            )
            if (apps.length() >= safeLimit) break
        }
        return JSONObject().put("ok", true).put("count", apps.length()).put("apps", apps)
    }

    fun launchApp(packageName: String = "", uri: String = ""): JSONObject {
        return try {
            val intent = when {
                uri.isNotBlank() -> Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                    if (packageName.isNotBlank()) setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                packageName.isNotBlank() -> context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } ?: return JSONObject().put("ok", false).put("error", "No launchable activity for $packageName")
                else -> return JSONObject().put("ok", false).put("error", "Provide packageName or uri")
            }
            context.startActivity(intent)
            JSONObject().put("ok", true).put("packageName", packageName).put("uri", uri)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    fun setAlarm(hour: Int? = null, minute: Int? = null, message: String = "", timerSeconds: Int? = null): JSONObject {
        return try {
            val intent = if (timerSeconds != null && timerSeconds > 0) {
                Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, timerSeconds.coerceIn(1, 86_400))
                    if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else if (hour != null && minute != null) {
                Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                    putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                    if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                return JSONObject().put("ok", false).put("error", "Provide timerSeconds or hour+minute")
            }
            context.startActivity(intent)
            JSONObject().put("ok", true).put("timerSeconds", timerSeconds ?: 0).put("hour", hour ?: -1).put("minute", minute ?: -1)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    fun listMedia(kind: String = "images", limit: Int = 20): JSONObject {
        val uri = when (kind.lowercase(Locale.ROOT)) {
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val safeLimit = limit.coerceIn(1, 50)
        val items = JSONArray()
        return try {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED
            )
            context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idIdx = c.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext() && items.length() < safeLimit) {
                    items.put(
                        JSONObject()
                            .put("id", if (idIdx >= 0) c.getLong(idIdx) else -1L)
                            .put("name", if (nameIdx >= 0) c.getString(nameIdx) ?: "" else "")
                            .put("mimeType", if (mimeIdx >= 0) c.getString(mimeIdx) ?: "" else "")
                            .put("size", if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L)
                            .put("dateModifiedSec", if (dateIdx >= 0) c.getLong(dateIdx) else 0L)
                    )
                }
            }
            JSONObject().put("ok", true).put("kind", kind).put("count", items.length()).put("items", items)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Universal Android Intent Meta-Interface (Tier 2 approval-gated).
     */
    fun dispatchIntent(args: JSONObject): JSONObject {
        val action = args.optString("action", "").trim()
        val uri = args.optString("uri", "").trim()
        val mimeType = args.optString("mimeType", "").trim()
        val pkg = args.optString("packageName", "").trim()
        val mode = args.optString("mode", "activity").trim().lowercase(Locale.ROOT)
        if (action.isEmpty() && uri.isEmpty() && pkg.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "Provide at least action, uri, or packageName")
        }
        return try {
            val intent = Intent()
            if (action.isNotEmpty()) intent.action = action
            when {
                uri.isNotEmpty() && mimeType.isNotEmpty() -> intent.setDataAndType(Uri.parse(uri), mimeType)
                uri.isNotEmpty() -> intent.data = Uri.parse(uri)
                mimeType.isNotEmpty() -> intent.type = mimeType
            }
            if (pkg.isNotEmpty()) intent.setPackage(pkg)
            val extras = args.optJSONObject("extras")
            if (extras != null) {
                val keys = extras.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    when (val v = extras.opt(k)) {
                        is Boolean -> intent.putExtra(k, v)
                        is Int -> intent.putExtra(k, v)
                        is Long -> intent.putExtra(k, v)
                        is Double -> intent.putExtra(k, v)
                        is String -> intent.putExtra(k, v)
                    }
                }
            }
            if (mode == "broadcast") {
                context.sendBroadcast(intent)
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            JSONObject().put("ok", true).put("mode", mode).put("action", action).put("uri", uri).put("packageName", pkg)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Universal Read-Only ContentProvider Meta-Interface (allowlisted safe Android authorities).
     */
    fun queryContent(args: JSONObject): JSONObject {
        val rawUri = args.optString("uri", "").trim()
        if (rawUri.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "Missing 'uri'")
        }
        val parsed = try { Uri.parse(rawUri) } catch (_: Exception) { null }
            ?: return JSONObject().put("ok", false).put("error", "Invalid URI")
        val authority = parsed.authority.orEmpty().lowercase(Locale.ROOT)
        val allowed = setOf(
            "com.android.contacts",
            "contacts",
            "com.android.calendar",
            "media",
            "sms",
            "call_log",
            "settings"
        )
        if (parsed.scheme != "content" || authority !in allowed) {
            return JSONObject()
                .put("ok", false)
                .put("error", "Authority '$authority' is not in the safe read-only allowlist ($allowed)")
        }
        val limit = args.optInt("limit", 25).coerceIn(1, 50)
        val projectionArr = args.optJSONArray("projection")
        val projection = if (projectionArr != null && projectionArr.length() > 0) {
            Array(projectionArr.length()) { i -> projectionArr.optString(i) }
        } else {
            null
        }
        val selection = args.optString("selection", "").takeIf { it.isNotBlank() }
        val sortOrder = args.optString("sortOrder", "").takeIf { it.isNotBlank() }
        val rows = JSONArray()
        return try {
            context.contentResolver.query(parsed, projection, selection, null, sortOrder)?.use { c ->
                val colCount = minOf(c.columnCount, 24)
                while (c.moveToNext() && rows.length() < limit) {
                    val row = JSONObject()
                    for (i in 0 until colCount) {
                        val name = c.getColumnName(i) ?: "col_$i"
                        val value: Any = when (c.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                            android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                            android.database.Cursor.FIELD_TYPE_STRING -> c.getString(i)?.take(300) ?: ""
                            android.database.Cursor.FIELD_TYPE_BLOB -> "<blob:${c.getBlob(i)?.size ?: 0}B>"
                            else -> JSONObject.NULL
                        }
                        row.put(name, value)
                    }
                    rows.put(row)
                }
            }
            JSONObject().put("ok", true).put("uri", rawUri).put("count", rows.length()).put("rows", rows)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Hardware & Software Interface Introspection Meta-Interface.
     */
    fun getCapabilities(
        deviceOwner: DeviceOwnerController,
        media: MediaProvider,
        policyGatePaused: Boolean,
        kioskRequested: Boolean
    ): JSONObject {
        val pm = context.packageManager
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensorTypes = JSONArray()
        sm?.getSensorList(Sensor.TYPE_ALL)?.map { sensorTypeName(it.type) }?.distinct()?.sorted()?.forEach {
            sensorTypes.put(it)
        }
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        return JSONObject()
            .put("ok", true)
            .put("device", JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("androidRelease", Build.VERSION.RELEASE)
                .put("sdkInt", Build.VERSION.SDK_INT))
            .put("features", JSONObject()
                .put("camera", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                .put("cameraFront", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT))
                .put("cameraFlash", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH))
                .put("microphone", pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE))
                .put("vibrator", vibrator?.hasVibrator() == true)
                .put("bluetooth", pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH))
                .put("ble", pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
                .put("nfc", pm.hasSystemFeature(PackageManager.FEATURE_NFC))
                .put("telephony", pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
                .put("wifi", pm.hasSystemFeature(PackageManager.FEATURE_WIFI))
                .put("gps", pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)))
            .put("services", JSONObject()
                .put("accessibilityConnected", UiAutomationBridge.isConnected)
                .put("screenCaptureSupported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && UiAutomationBridge.isConnected)
                .put("deviceOwner", deviceOwner.getStatus(policyGatePaused, kioskRequested)))
            .put("media", media.getMediaStatus())
            .put("sensors", sensorTypes)
            .put("metaInterfaces", JSONArray(listOf(
                "phone.capabilities",
                "phone.observe",
                "phone.batch",
                "phone.intent_dispatch",
                "phone.content_query",
                "paila_google_api",
                "paila_google_gmail_send",
                "paila_telegram_send",
                "paila_devops_check",
                "paila_skills_manage"
            )))
    }

    private fun sensorTypeName(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "accelerometer"
        Sensor.TYPE_GYROSCOPE -> "gyroscope"
        Sensor.TYPE_MAGNETIC_FIELD -> "magnetometer"
        Sensor.TYPE_LIGHT -> "light"
        Sensor.TYPE_PROXIMITY -> "proximity"
        Sensor.TYPE_PRESSURE -> "pressure"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "ambient_temperature"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "relative_humidity"
        Sensor.TYPE_GRAVITY -> "gravity"
        Sensor.TYPE_LINEAR_ACCELERATION -> "linear_acceleration"
        Sensor.TYPE_ROTATION_VECTOR -> "rotation_vector"
        Sensor.TYPE_STEP_COUNTER -> "step_counter"
        Sensor.TYPE_STEP_DETECTOR -> "step_detector"
        else -> "sensor_$type"
    }
}
