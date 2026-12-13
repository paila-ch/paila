package io.paila.bridge.provisioning

import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

data class WifiConfig(
    val ssid: String,
    val securityType: String = "WPA",
    val password: String? = null,
    val hidden: Boolean = false
)

data class ProvisioningConfig(
    val downloadUrl: String,
    val packageChecksum: String,
    val locale: String = "de_CH",
    val timeZone: String = "Europe/Zurich",
    val leaveAllSystemAppsEnabled: Boolean = true,
    val skipEncryption: Boolean = false,
    val wifi: WifiConfig? = null,
    val ownerDisplayName: String? = null,
    val allowedRecipients: List<String> = emptyList()
)

/**
 * Pure-JVM builder & validator for Android Enterprise Zero-Root Device-Owner
 * QR Provisioning payloads (used by both the Android app and host/CI tooling).
 */
object ProvisioningPayload {
    const val ADMIN_COMPONENT = "io.paila.bridge/io.paila.bridge.admin.PailaDeviceAdminReceiver"

    private val ALLOWED_WIFI_SECURITY = setOf("NONE", "WPA", "WEP", "EAP")
    private val CHECKSUM_REGEX = Regex("^[A-Za-z0-9_-]{43}$")

    fun sha256UrlSafeBase64(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun build(config: ProvisioningConfig): JSONObject {
        validateHttpsUrl(config.downloadUrl)
        val checksum = config.packageChecksum.trim()
        require(CHECKSUM_REGEX.matches(checksum)) {
            "packageChecksum must be a 43-char URL-safe unpadded Base64 SHA-256 digest"
        }
        require(config.locale.isNotBlank()) { "locale must be non-blank" }
        require(config.timeZone.isNotBlank()) { "timeZone must be non-blank" }

        val json = JSONObject()
            .put("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME", ADMIN_COMPONENT)
            .put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION", config.downloadUrl.trim())
            .put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM", checksum)
            .put("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED", config.leaveAllSystemAppsEnabled)
            .put("android.app.extra.PROVISIONING_SKIP_ENCRYPTION", config.skipEncryption)
            .put("android.app.extra.PROVISIONING_LOCALE", config.locale.trim())
            .put("android.app.extra.PROVISIONING_TIME_ZONE", config.timeZone.trim())

        config.wifi?.let { wifi ->
            val ssid = wifi.ssid.trim()
            val sec = wifi.securityType.trim().uppercase()
            require(ssid.isNotEmpty()) { "wifi.ssid must be non-empty" }
            require(sec in ALLOWED_WIFI_SECURITY) { "Unsupported wifi.securityType: $sec" }
            if (sec != "NONE") {
                require(!wifi.password.isNullOrEmpty()) { "wifi.password is required for securityType $sec" }
            } else {
                require(wifi.password.isNullOrEmpty()) { "wifi.password must not be set for securityType NONE" }
            }
            json.put("android.app.extra.PROVISIONING_WIFI_SSID", ssid)
            json.put("android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE", sec)
            if (sec != "NONE" && !wifi.password.isNullOrEmpty()) {
                json.put("android.app.extra.PROVISIONING_WIFI_PASSWORD", wifi.password)
            }
            if (wifi.hidden) {
                json.put("android.app.extra.PROVISIONING_WIFI_HIDDEN", true)
            }
        }

        val extras = JSONObject()
        if (!config.ownerDisplayName.isNullOrBlank()) {
            extras.put("ownerDisplayName", config.ownerDisplayName.trim())
        }
        val cleanRecipients = config.allowedRecipients
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (cleanRecipients.isNotEmpty()) {
            extras.put("allowedRecipientsCsv", cleanRecipients.joinToString(","))
        }
        if (extras.length() > 0) {
            json.put("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE", extras)
        }

        return json
    }

    private fun validateHttpsUrl(raw: String) {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "downloadUrl must be non-empty" }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw IllegalArgumentException("downloadUrl is not a valid URI")
        }
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
            "downloadUrl must use https:// with a valid host"
        }
        require(uri.rawUserInfo == null && uri.userInfo.isNullOrEmpty()) {
            "downloadUrl must not contain embedded user credentials"
        }
    }
}
