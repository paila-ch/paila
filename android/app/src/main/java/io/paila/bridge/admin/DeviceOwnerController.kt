package io.paila.bridge.admin

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import io.paila.bridge.PailaBridgeService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 3 Android Enterprise Device-Owner controller.
 *
 * When provisioned via QR code (zero-root factory-reset provisioning) or `dpm set-device-owner`,
 * grants PAILA's dedicated phone persistent permissions, lock-task allowlisting for the Live Face,
 * and stay-awake-when-docked settings without requiring root or unlocked bootloaders.
 */
class DeviceOwnerController(private val context: Context) {

    private val dpm: DevicePolicyManager? =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager

    val adminComponent: ComponentName =
        ComponentName(context.packageName, PailaDeviceAdminReceiver::class.java.name)

    fun isDeviceOwner(): Boolean =
        try {
            dpm?.isDeviceOwnerApp(context.packageName) == true
        } catch (_: Exception) {
            false
        }

    fun isLockTaskPermitted(): Boolean =
        try {
            dpm?.isLockTaskPermitted(context.packageName) == true
        } catch (_: Exception) {
            false
        }

    /**
     * Apply PAILA's managed dedicated-phone baseline policies idempotently.
     */
    fun applyManagedPolicies(): JSONObject {
        val manager = dpm ?: return JSONObject().put("ok", false).put("error", "DevicePolicyManager unavailable")
        if (!isDeviceOwner()) {
            return JSONObject()
                .put("ok", false)
                .put("isDeviceOwner", false)
                .put("error", "App is not provisioned as Device Owner (use QR setup or dpm set-device-owner)")
        }

        val granted = JSONArray()
        for (perm in applicableRuntimePermissions()) {
            val ok = try {
                manager.setPermissionGrantState(
                    adminComponent,
                    context.packageName,
                    perm,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            } catch (_: Exception) {
                false
            }
            if (ok) granted.put(perm)
        }

        val lockTaskPkgs = buildLockTaskPackageList()
        var lockTaskConfigured = false
        try {
            manager.setLockTaskPackages(adminComponent, lockTaskPkgs.toTypedArray())
            lockTaskConfigured = true
        } catch (_: Exception) {
        }

        var stayAwakeConfigured = false
        try {
            val pluggedMask = BatteryManager.BATTERY_PLUGGED_AC or
                BatteryManager.BATTERY_PLUGGED_USB or
                BatteryManager.BATTERY_PLUGGED_WIRELESS
            manager.setGlobalSetting(
                adminComponent,
                Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                pluggedMask.toString()
            )
            stayAwakeConfigured = true
        } catch (_: Exception) {
        }

        val prefs = context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_POLICY_APPLY_MS, System.currentTimeMillis()).apply()

        return JSONObject()
            .put("ok", true)
            .put("isDeviceOwner", true)
            .put("grantedPermissionsCount", granted.length())
            .put("grantedPermissions", granted)
            .put("lockTaskConfigured", lockTaskConfigured)
            .put("lockTaskPackages", JSONArray(lockTaskPkgs))
            .put("stayAwakeWhileDocked", stayAwakeConfigured)
    }

    /**
     * Reboots the dedicated device cleanly via Android Enterprise DevicePolicyManager.reboot().
     * Waits [delayMs] on a daemon thread so the MCP caller can receive its JSON-RPC reply first.
     */
    fun rebootDevice(delayMs: Long = 2500L): JSONObject {
        val manager = dpm ?: return JSONObject().put("ok", false).put("error", "DevicePolicyManager unavailable")
        if (!isDeviceOwner()) {
            return JSONObject()
                .put("ok", false)
                .put("isDeviceOwner", false)
                .put("error", "Reboot requires Device Owner provisioning")
        }
        val safeDelay = delayMs.coerceIn(500L, 15_000L)
        Thread({
            try {
                Thread.sleep(safeDelay)
                manager.reboot(adminComponent)
            } catch (_: Exception) {
            }
        }, "paila-do-reboot").apply {
            isDaemon = true
            start()
        }
        return JSONObject()
            .put("ok", true)
            .put("isDeviceOwner", true)
            .put("rebootingInMs", safeDelay)
    }

    /**
     * Cleanly clears PAILA's managed policies and releases Android Device Owner so the device
     * can be handed back or switched to another DPC/signing key without a factory reset.
     */
    @Suppress("DEPRECATION")
    fun clearDeviceOwner(): JSONObject {
        val manager = dpm ?: return JSONObject().put("ok", false).put("error", "DevicePolicyManager unavailable")
        if (!isDeviceOwner()) {
            return JSONObject()
                .put("ok", false)
                .put("isDeviceOwner", false)
                .put("error", "App is not currently Device Owner")
        }
        try {
            manager.setLockTaskPackages(adminComponent, emptyArray())
        } catch (_: Exception) {
        }
        try {
            manager.setGlobalSetting(adminComponent, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, null)
        } catch (_: Exception) {
        }
        context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_KIOSK_REQUESTED, false)
            .apply()

        return try {
            manager.clearDeviceOwnerApp(context.packageName)
            JSONObject()
                .put("ok", true)
                .put("isDeviceOwner", isDeviceOwner())
                .put("note", "Device Owner cleared cleanly.")
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("isDeviceOwner", isDeviceOwner())
                .put("error", e.message ?: "Failed to clear Device Owner")
        }
    }

    fun getStatus(policyGatePaused: Boolean, kioskRequested: Boolean): JSONObject {
        val prefs = context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
        val applicablePerms = applicableRuntimePermissions()
        val grantedCount = applicablePerms.count { perm ->
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        }
        val ownerName = prefs.getString(KEY_OWNER_DISPLAY_NAME, null)
        return JSONObject()
            .put("ok", true)
            .put("isDeviceOwner", isDeviceOwner())
            .put("provisioningMode", if (isDeviceOwner()) "device_owner" else "standard")
            .put("lockTaskPermitted", isLockTaskPermitted())
            .put("kioskModeRequested", kioskRequested)
            .put("paused", policyGatePaused)
            .put("runtimePermissionsGranted", grantedCount)
            .put("runtimePermissionsTotal", applicablePerms.size)
            .put("ownerDisplayName", ownerName ?: JSONObject.NULL)
            .put("lastPolicyApplyMs", prefs.getLong(KEY_LAST_POLICY_APPLY_MS, 0L))
    }

    /** Runtime permissions PAILA relies on that are still not granted on this phone. */
    fun missingRuntimePermissions(): List<String> =
        applicableRuntimePermissions().filter { perm ->
            context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
        }

    fun applicableRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        MANAGED_RUNTIME_PERMISSIONS.filter { perm ->
            when (perm) {
                Manifest.permission.POST_NOTIFICATIONS -> sdkInt >= Build.VERSION_CODES.TIRAMISU
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT -> sdkInt >= Build.VERSION_CODES.S
                else -> true
            }
        }

    private fun buildLockTaskPackageList(): List<String> {
        val pkgs = mutableListOf(context.packageName)
        val optional = listOf("com.termux", "ch.heuscher.adbtunnel")
        for (pkg in optional) {
            try {
                context.packageManager.getPackageInfo(pkg, 0)
                pkgs.add(pkg)
            } catch (_: Exception) {
            }
        }
        return pkgs
    }

    companion object {
        const val KEY_LAST_POLICY_APPLY_MS = "dpm_last_policy_apply_ms"
        const val KEY_OWNER_DISPLAY_NAME = "owner_display_name"
        const val KEY_KIOSK_REQUESTED = "kiosk_mode_requested"

        val MANAGED_RUNTIME_PERMISSIONS = listOf(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
    }
}
