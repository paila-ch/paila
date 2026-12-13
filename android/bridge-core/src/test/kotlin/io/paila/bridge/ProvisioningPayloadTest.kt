package io.paila.bridge

import io.paila.bridge.mcp.ToolDefinition
import io.paila.bridge.mcp.ToolRegistry
import io.paila.bridge.policy.CallContext
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyDecision
import io.paila.bridge.policy.PolicyGate
import io.paila.bridge.provisioning.ProvisioningConfig
import io.paila.bridge.provisioning.ProvisioningPayload
import io.paila.bridge.provisioning.WifiConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisioningPayloadTest {

    @Test
    fun buildsValidAndroidEnterpriseQrPayloadWithChecksumAndWifi() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("paila-apk-bytes".toByteArray())
        assertEquals(43, checksum.length)

        val payload = ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://github.com/paila-ch/paila/releases/latest/download/paila-bridge.apk",
                packageChecksum = checksum,
                wifi = WifiConfig(ssid = "PailaHome", securityType = "wpa", password = "secret-pass"),
                ownerDisplayName = "Stephan",
                allowedRecipients = listOf("+41791234567", "  +41790001122 ")
            )
        )

        assertEquals(
            ProvisioningPayload.ADMIN_COMPONENT,
            payload.getString("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME")
        )
        assertEquals(checksum, payload.getString("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"))
        assertEquals("PailaHome", payload.getString("android.app.extra.PROVISIONING_WIFI_SSID"))
        assertEquals("WPA", payload.getString("android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE"))
        assertEquals("Europe/Zurich", payload.getString("android.app.extra.PROVISIONING_TIME_ZONE"))
        assertTrue(payload.getBoolean("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"))
        val extras = payload.getJSONObject("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE")
        assertEquals("Stephan", extras.getString("ownerDisplayName"))
        assertEquals("+41791234567,+41790001122", extras.getString("allowedRecipientsCsv"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonHttpsDownloadUrl() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "http://example.com/paila.apk",
                packageChecksum = checksum
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidChecksumFormat() {
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://paila.io/paila.apk",
                packageChecksum = "not-a-sha256-base64url"
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWpaWifiWithoutPassword() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://paila.io/paila.apk",
                packageChecksum = checksum,
                wifi = WifiConfig(ssid = "Home", securityType = "WPA", password = "")
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDownloadUrlWithEmbeddedCredentials() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://user:secret@paila.io/paila.apk",
                packageChecksum = checksum
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedWifiSecurityType() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://paila.io/paila.apk",
                packageChecksum = checksum,
                wifi = WifiConfig(ssid = "Home", securityType = "WPA3", password = "pw")
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDownloadUrlWithEmptyUserInfoAtSign() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://@paila.io/paila.apk",
                packageChecksum = checksum
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOpenWifiWithPassword() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://paila.io/paila.apk",
                packageChecksum = checksum,
                wifi = WifiConfig(ssid = "GuestOpen", securityType = "NONE", password = "accidental-secret")
            )
        )
    }

    @Test
    fun supportsOpenWifiWithoutPassword() {
        val checksum = ProvisioningPayload.sha256UrlSafeBase64("abc".toByteArray())
        val payload = ProvisioningPayload.build(
            ProvisioningConfig(
                downloadUrl = "https://paila.io/paila.apk",
                packageChecksum = checksum,
                wifi = WifiConfig(ssid = "GuestOpen", securityType = "none"),
                allowedRecipients = listOf("+41791234567, +41790001122 ")
            )
        )
        assertEquals("NONE", payload.getString("android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE"))
        assertFalse(payload.has("android.app.extra.PROVISIONING_WIFI_PASSWORD"))
        assertEquals(
            "+41791234567,+41790001122",
            payload.getJSONObject("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE")
                .getString("allowedRecipientsCsv")
        )
    }

    @Test
    fun physicalPauseSwitchBlocksTier1AndTier2WhileAllowingTier0() {
        val gate = PolicyGate(allowedRecipients = setOf("+41791234567"))
        val callArgs = JSONObject().put("number", "+41310000000").put("mode", "sip")
        val pending = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = callArgs,
            context = CallContext(source = "trusted")
        ) as PolicyDecision.RequireApproval
        val (_, approvedToken) = gate.decide(pending.request.id, approve = true)

        gate.paused = true

        val tier0 = gate.evaluate(
            toolName = "phone.device_status",
            defaultTier = CapabilityTier.TIER_0_AUTONOMOUS,
            arguments = JSONObject(),
            context = CallContext(source = "trusted")
        )
        assertTrue(tier0 is PolicyDecision.Allow)

        val tier1 = gate.evaluate(
            toolName = "phone.sms_send",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("to", "+41791234567").put("body", "Hi"),
            context = CallContext(source = "trusted")
        )
        assertTrue(tier1 is PolicyDecision.Deny)

        val tier2 = gate.evaluate(
            toolName = "phone.kiosk_mode",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = JSONObject().put("enable", true),
            context = CallContext(source = "trusted")
        )
        assertTrue(tier2 is PolicyDecision.Deny)

        // Pre-approved token must also be denied (without consuming it) while paused
        val preApprovedWhilePaused = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = callArgs,
            context = CallContext(
                source = "trusted",
                approvalId = pending.request.id,
                approvalToken = approvedToken
            )
        )
        assertTrue(preApprovedWhilePaused is PolicyDecision.Deny)

        gate.paused = false
        val resumed = gate.evaluate(
            toolName = "phone.sms_send",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("to", "+41791234567").put("body", "Hi"),
            context = CallContext(source = "trusted")
        )
        assertTrue(resumed is PolicyDecision.Allow)
        assertFalse(gate.paused)

        // Pre-approved token was not consumed while paused and succeeds after resume
        val preApprovedAfterResume = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = callArgs,
            context = CallContext(
                source = "trusted",
                approvalId = pending.request.id,
                approvalToken = approvedToken
            )
        )
        assertTrue(preApprovedAfterResume is PolicyDecision.Allow)
    }

    @Test
    fun toolRegistryExecutesPhase3ToolsWithPauseAndTier2KioskApproval() {
        val gate = PolicyGate()
        var kioskEnabled = false
        val registry = ToolRegistry(policyGate = gate)
        registry.register(
            ToolDefinition(
                name = "phone.device_owner_status",
                description = "Device owner status",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = JSONObject().put("type", "object"),
                handler = {
                    JSONObject()
                        .put("ok", true)
                        .put("isDeviceOwner", true)
                        .put("paused", gate.paused)
                        .put("kioskModeRequested", kioskEnabled)
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.kiosk_mode",
                description = "Toggle kiosk mode",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = JSONObject().put("type", "object"),
                handler = { args ->
                    kioskEnabled = args.getBoolean("enable")
                    JSONObject().put("ok", true).put("kioskModeRequested", kioskEnabled)
                }
            )
        )

        gate.paused = true
        val statusWhilePaused = registry.execute("phone.device_owner_status", JSONObject(), null)
        assertTrue(statusWhilePaused.ok)
        assertTrue(statusWhilePaused.payload.getBoolean("paused"))

        val kioskWhilePaused = registry.execute("phone.kiosk_mode", JSONObject().put("enable", true), null)
        assertFalse(kioskWhilePaused.ok)
        assertTrue(kioskWhilePaused.isError)
        assertEquals("denied", kioskWhilePaused.payload.getString("status"))

        gate.paused = false
        val kioskNeedsApproval = registry.execute("phone.kiosk_mode", JSONObject().put("enable", true), null)
        assertFalse(kioskNeedsApproval.ok)
        assertEquals("approval_required", kioskNeedsApproval.payload.getString("status"))
        val approvalId = kioskNeedsApproval.payload.getJSONObject("approval").getString("id")
        val (_, token) = gate.decide(approvalId, approve = true)

        val kioskApproved = registry.execute(
            "phone.kiosk_mode",
            JSONObject().put("enable", true),
            JSONObject().put("approvalId", approvalId).put("approvalToken", token)
        )
        assertTrue(kioskApproved.ok)
        assertTrue(kioskApproved.payload.getBoolean("kioskModeRequested"))
    }
}
