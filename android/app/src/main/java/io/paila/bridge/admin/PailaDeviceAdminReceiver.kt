package io.paila.bridge.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import io.paila.bridge.MainActivity
import io.paila.bridge.PailaBridgeService

/**
 * Android Enterprise Device Owner receiver for Zero-Root QR Provisioning.
 *
 * When a freshly factory-reset dedicated smartphone scans PAILA's provisioning QR code,
 * Android installs this APK, sets it as Device Owner, and invokes onProfileProvisioningComplete.
 * On Android 12+ the setup wizard additionally requires [PailaProvisioningActivity]
 * (GET_PROVISIONING_MODE / ADMIN_POLICY_COMPLIANCE) or QR provisioning fails.
 */
class PailaDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        applyAdminExtras(context, readAdminExtras(intent))
        DeviceOwnerController(context).applyManagedPolicies()

        try {
            context.startForegroundService(Intent(context, PailaBridgeService::class.java))
        } catch (_: Exception) {
        }

        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            context.startActivity(launch)
        } catch (_: Exception) {
            // If background launch is blocked during setup, user or boot launcher opens MainActivity.
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        DeviceOwnerController(context).applyManagedPolicies()
    }

    companion object {
        @Suppress("DEPRECATION")
        fun readAdminExtras(intent: Intent?): PersistableBundle? {
            if (intent == null) return null
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(
                    DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE,
                    PersistableBundle::class.java
                )
            } else {
                intent.getParcelableExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE)
            }
        }

        fun applyAdminExtras(context: Context, extras: PersistableBundle?) {
            if (extras == null) return
            val prefs = context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            extras.getString("ownerDisplayName")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                editor.putString(DeviceOwnerController.KEY_OWNER_DISPLAY_NAME, it)
            }
            extras.getString("allowedRecipientsCsv")?.let { csv ->
                val set = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                if (set.isNotEmpty()) {
                    editor.putStringSet(PailaBridgeService.KEY_ALLOWED_RECIPIENTS, set)
                    PailaBridgeService.activePolicyGate?.setAllowedRecipients(set)
                }
            }
            editor.commit()
        }
    }
}
