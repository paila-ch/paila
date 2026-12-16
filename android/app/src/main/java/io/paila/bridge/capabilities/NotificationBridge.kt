package io.paila.bridge.capabilities

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Tier-1 messaging superpower: reads notifications and sends direct replies to WhatsApp,
 * Threema, Signal, Telegram, and SMS without waking or opening any app UI.
 */
class NotificationBridge : NotificationListenerService() {

    data class TrackedNotification(
        val key: String,
        val packageName: String,
        val title: String,
        val text: String,
        val postTimeMs: Long,
        val replyAction: Notification.Action?,
        val remoteInput: RemoteInput?
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        items.clear()
        try {
            activeNotifications?.forEach { handleNotification(it) }
        } catch (_: Exception) {
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        items.clear()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handleNotification(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) items.remove(sbn.key)
    }

    private fun handleNotification(sbn: StatusBarNotification) {
        if (shouldSuppressSystemAlert(sbn.packageName, sbn.notification?.channelId, sbn.tag)) {
            try {
                cancelNotification(sbn.key)
            } catch (_: Exception) {
            }
            items.remove(sbn.key)
            return
        }
        track(sbn)
    }

    private fun track(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""

        var replyAction: Notification.Action? = null
        var replyInput: RemoteInput? = null
        sbn.notification.actions?.forEach { action ->
            val ri = action.remoteInputs?.firstOrNull()
            if (ri != null && replyAction == null) {
                replyAction = action
                replyInput = ri
            }
        }

        items[sbn.key] = TrackedNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            title = title,
            text = text,
            postTimeMs = sbn.postTime,
            replyAction = replyAction,
            remoteInput = replyInput
        )
    }

    companion object {
        private const val CHANNEL_DEVICE_ADMIN_ALERTS = "DEVICE_ADMIN_ALERTS"

        @Volatile var connected: Boolean = false
            private set

        private val items = ConcurrentHashMap<String, TrackedNotification>()

        /**
         * Suppresses redundant Android Device-Owner install/update alerts posted when PAILA
         * switches offline TTS voice APKs (`com.k2fsa.sherpa.onnx.tts.engine`).
         */
        fun shouldSuppressSystemAlert(packageName: String?, channelId: String?, tag: String?): Boolean =
            packageName == "android" &&
                channelId == CHANNEL_DEVICE_ADMIN_ALERTS &&
                tag == SherpaVoiceManager.SHERPA_PACKAGE

        fun listNotifications(limit: Int = 30): JSONObject {
            val safeLimit = limit.coerceIn(1, 100)
            val arr = JSONArray()
            items.values
                .sortedByDescending { it.postTimeMs }
                .take(safeLimit)
                .forEach { n ->
                    arr.put(
                        JSONObject()
                            .put("key", n.key)
                            .put("packageName", n.packageName)
                            .put("title", n.title)
                            .put("text", n.text)
                            .put("postTimeMs", n.postTimeMs)
                            .put("canReply", n.replyAction != null && n.remoteInput != null)
                    )
                }
            return JSONObject()
                .put("ok", true)
                .put("listenerConnected", connected)
                .put("notifications", arr)
        }

        fun getPackageForKey(key: String): String? = items[key]?.packageName

        fun directReply(
            context: Context,
            key: String,
            replyText: String,
            expectedPackage: String? = null
        ): JSONObject {
            if (!connected) {
                return JSONObject().put("ok", false).put("error", "NotificationListenerService is not connected")
            }
            if (key.isBlank() || replyText.isBlank()) {
                return JSONObject().put("ok", false).put("error", "Both 'key' and 'text' are required")
            }
            val item = items[key]
                ?: return JSONObject().put("ok", false).put("error", "Notification key not found")
            if (!expectedPackage.isNullOrBlank() && item.packageName != expectedPackage) {
                return JSONObject().put("ok", false).put("error", "Notification package changed before reply")
            }
            val action = item.replyAction
            val ri = item.remoteInput
            if (action == null || ri == null || action.actionIntent == null) {
                return JSONObject().put("ok", false).put("error", "Notification does not support direct reply")
            }
            val fillIn = Intent()
            val bundle = Bundle().apply { putCharSequence(ri.resultKey, replyText) }
            RemoteInput.addResultsToIntent(arrayOf(ri), fillIn, bundle)
            return try {
                action.actionIntent.send(context, 0, fillIn)
                JSONObject()
                    .put("ok", true)
                    .put("key", key)
                    .put("packageName", item.packageName)
            } catch (_: PendingIntent.CanceledException) {
                items.remove(key)
                JSONObject().put("ok", false).put("error", "Notification reply intent was already canceled")
            }
        }
    }
}
