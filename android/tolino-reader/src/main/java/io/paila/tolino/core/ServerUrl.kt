package io.paila.tolino.core

import java.net.URI

object ServerUrl {
    sealed class ValidationResult {
        data class Ok(val normalized: String) : ValidationResult()
        data class Error(val reason: String) : ValidationResult()
    }

    fun validate(raw: String?): ValidationResult {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ValidationResult.Error("URL is empty")
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ValidationResult.Error("Malformed URL")
        }

        val scheme = uri.scheme?.lowercase()
            ?: return ValidationResult.Error("Missing scheme")
        if (scheme != "http" && scheme != "https") {
            return ValidationResult.Error("Unsupported scheme: $scheme")
        }
        if (uri.rawUserInfo != null) {
            return ValidationResult.Error("User info is not allowed")
        }
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            return ValidationResult.Error("Path is not allowed")
        }
        if (uri.rawQuery != null) {
            return ValidationResult.Error("Query string is not allowed")
        }
        if (uri.rawFragment != null) {
            return ValidationResult.Error("Fragment is not allowed")
        }
        val host = uri.host?.lowercase()
            ?: return ValidationResult.Error("Missing host")
        if (host.isEmpty()) {
            return ValidationResult.Error("Empty host")
        }
        val port = uri.port
        if (port != -1 && (port < 1 || port > 65535)) {
            return ValidationResult.Error("Invalid port")
        }

        if (scheme == "http") {
            if (!isPrivateIpv4(host) && !host.endsWith(".local")) {
                return ValidationResult.Error("HTTP allowed only for private IPv4 or .local host")
            }
        }

        val portSuffix = if (port != -1) ":$port" else ""
        return ValidationResult.Ok("$scheme://$host$portSuffix")
    }

    internal fun isPrivateIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            if (!part.all { it in '0'..'9' }) return false
            val v = part.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val a = octets[0]
        val b = octets[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            a == 127
    }
}
