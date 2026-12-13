package io.paila.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts PAILA Hardware Bridge automatically when the dedicated smartphone boots.
 */
class PailaBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED ||
            intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            try {
                context.startForegroundService(Intent(context, PailaBridgeService::class.java))
            } catch (_: Exception) {
                // On Android 14+ restricted boot states, MainActivity starts the service on unlock.
            }
        }
    }
}
