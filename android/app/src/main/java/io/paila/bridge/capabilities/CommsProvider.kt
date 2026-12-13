package io.paila.bridge.capabilities

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Telephony & SMS provider using PAILA's own dedicated SIM.
 */
class CommsProvider(private val context: Context) {

    fun sendSms(to: String, body: String): JSONObject {
        val cleanTo = to.trim()
        if (cleanTo.isEmpty() || body.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Both 'to' and 'body' are required")
        }
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.SEND_SMS)
        }
        val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        } ?: return JSONObject().put("ok", false).put("error", "SmsManager unavailable")

        val parts = smsManager.divideMessage(body)
        if (parts.size > 1) {
            smsManager.sendMultipartTextMessage(cleanTo, null, parts, null, null)
        } else {
            smsManager.sendTextMessage(cleanTo, null, body, null, null)
        }
        return JSONObject()
            .put("ok", true)
            .put("to", cleanTo)
            .put("parts", parts.size)
    }

    fun listRecentSms(limit: Int = 10): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.READ_SMS)
        }
        val safeLimit = limit.coerceIn(1, 50)
        val items = JSONArray()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE
        )
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            var count = 0
            while (cursor.moveToNext() && count < safeLimit) {
                val typeInt = cursor.getInt(4)
                val direction = if (typeInt == Telephony.Sms.MESSAGE_TYPE_INBOX) "incoming" else "outgoing"
                items.put(
                    JSONObject()
                        .put("id", cursor.getLong(0))
                        .put("address", cursor.getString(1) ?: "")
                        .put("body", cursor.getString(2) ?: "")
                        .put("timestampMs", cursor.getLong(3))
                        .put("direction", direction)
                )
                count++
            }
        }
        return JSONObject().put("ok", true).put("messages", items)
    }

    @SuppressLint("MissingPermission")
    fun placeCall(number: String, mode: String = "sip"): JSONObject {
        val clean = number.trim()
        if (clean.isEmpty() || !clean.matches(Regex("^[+0-9*#\\-() ]{3,32}$"))) {
            return JSONObject().put("ok", false).put("error", "Invalid phone number format")
        }
        val resolvedMode = mode.trim().ifEmpty { "sip" }.lowercase()
        if (resolvedMode == "sip") {
            return JSONObject()
                .put("ok", true)
                .put("mode", "sip_handoff")
                .put("number", clean)
                .put("note", "Stock Android blocks cellular audio uplink injection; handle voice PCM via PAILA Brain SIP client.")
        }
        if (resolvedMode != "cellular") {
            return JSONObject().put("ok", false).put("error", "Unsupported call mode '$mode' (expected 'sip' or 'cellular')")
        }
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.CALL_PHONE)
        }
        val telUri = Uri.fromParts("tel", clean, null)
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        if (tm != null) {
            tm.placeCall(telUri, Bundle())
        } else {
            val intent = Intent(Intent.ACTION_CALL, telUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
        return JSONObject().put("ok", true).put("mode", "cellular").put("number", clean)
    }

    @SuppressLint("MissingPermission")
    fun callStatus(): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.READ_PHONE_STATE)
        }
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        return JSONObject()
            .put("ok", true)
            .put("inCall", tm?.isInCall ?: false)
    }
}
