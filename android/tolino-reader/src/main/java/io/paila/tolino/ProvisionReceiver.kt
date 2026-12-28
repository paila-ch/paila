package io.paila.tolino

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.paila.tolino.core.ServerUrl

class ProvisionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PROVISION) return

        val prefs = Prefs(context)
        val hasBaseUrl = intent.hasExtra(EXTRA_BASE_URL)
        val hasFallbackUrl = intent.hasExtra(EXTRA_FALLBACK_URL)
        val hasToken = intent.hasExtra(EXTRA_TOKEN)

        var validatedUrl: String? = null
        var clearBaseUrl = false
        if (hasBaseUrl) {
            val rawUrl = intent.getStringExtra(EXTRA_BASE_URL)?.trim().orEmpty()
            if (rawUrl.isEmpty()) {
                clearBaseUrl = true
            } else {
                when (val res = ServerUrl.validate(rawUrl)) {
                    is ServerUrl.ValidationResult.Ok -> {
                        validatedUrl = res.normalized
                    }
                    is ServerUrl.ValidationResult.Error -> {
                        resultCode = Activity.RESULT_CANCELED
                        resultData = "INVALID_URL"
                        return
                    }
                }
            }
        }

        var validatedFallbackUrl: String? = null
        var clearFallbackUrl = false
        if (hasFallbackUrl) {
            val rawFallback = intent.getStringExtra(EXTRA_FALLBACK_URL)?.trim().orEmpty()
            if (rawFallback.isEmpty()) {
                clearFallbackUrl = true
            } else {
                when (val res = ServerUrl.validate(rawFallback)) {
                    is ServerUrl.ValidationResult.Ok -> {
                        validatedFallbackUrl = res.normalized
                    }
                    is ServerUrl.ValidationResult.Error -> {
                        resultCode = Activity.RESULT_CANCELED
                        resultData = "INVALID_FALLBACK_URL"
                        return
                    }
                }
            }
        }

        var validatedToken: String? = null
        if (hasToken) {
            val rawToken = intent.getStringExtra(EXTRA_TOKEN)?.trim().orEmpty()
            if (!isValidToken(rawToken)) {
                resultCode = Activity.RESULT_CANCELED
                resultData = "INVALID_TOKEN"
                return
            }
            validatedToken = rawToken
        }

        if (clearBaseUrl) prefs.baseUrl = ""
        if (validatedUrl != null) prefs.baseUrl = validatedUrl
        if (clearFallbackUrl) prefs.fallbackUrl = ""
        if (validatedFallbackUrl != null) prefs.fallbackUrl = validatedFallbackUrl
        if (validatedToken != null) prefs.token = validatedToken

        resultCode = Activity.RESULT_OK
        resultData = "OK"
    }

    private fun isValidToken(token: String): Boolean {
        if (token.length < MIN_TOKEN_LENGTH) return false
        return token.all { it in '\u0021'..'\u007E' }
    }

    companion object {
        const val ACTION_PROVISION = "io.paila.tolino.PROVISION"
        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_FALLBACK_URL = "fallback_url"
        const val EXTRA_TOKEN = "token"
        private const val MIN_TOKEN_LENGTH = 32
    }
}
