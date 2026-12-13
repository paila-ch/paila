package io.paila.bridge.admin

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import io.paila.bridge.PailaBridgeService

/**
 * Android 12+ fully managed QR provisioning handshake.
 *
 * The setup wizard first asks the DPC for its provisioning mode (GET_PROVISIONING_MODE), then
 * hands control back for policy setup (ADMIN_POLICY_COMPLIANCE). Without both handlers,
 * Device-Owner QR provisioning fails on Android 12+. Both are guarded by BIND_DEVICE_ADMIN.
 */
class PailaProvisioningActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            DevicePolicyManager.ACTION_GET_PROVISIONING_MODE -> {
                val allowedModes = intent.getIntegerArrayListExtra(
                    DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES
                )
                if (allowedModes != null &&
                    !allowedModes.contains(DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE)
                ) {
                    // PAILA runs strictly on its own dedicated phone, never as a personal-phone work profile.
                    setResult(RESULT_CANCELED)
                } else {
                    val extras = PailaDeviceAdminReceiver.readAdminExtras(intent)
                    PailaDeviceAdminReceiver.applyAdminExtras(this, extras)
                    val resultIntent = Intent().putExtra(
                        DevicePolicyManager.EXTRA_PROVISIONING_MODE,
                        DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
                    )
                    if (extras != null) {
                        resultIntent.putExtra(
                            DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE,
                            extras
                        )
                    }
                    setResult(RESULT_OK, resultIntent)
                }
            }
            DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE -> {
                PailaDeviceAdminReceiver.applyAdminExtras(this, PailaDeviceAdminReceiver.readAdminExtras(intent))
                DeviceOwnerController(this).applyManagedPolicies()
                try {
                    startForegroundService(Intent(this, PailaBridgeService::class.java))
                } catch (_: Exception) {
                }
                setResult(RESULT_OK)
            }
            else -> setResult(RESULT_CANCELED)
        }
        finish()
    }
}
