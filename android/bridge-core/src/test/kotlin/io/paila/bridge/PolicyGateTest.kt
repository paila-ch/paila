package io.paila.bridge

import io.paila.bridge.mcp.optNonNullString
import io.paila.bridge.policy.CallContext
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyDecision
import io.paila.bridge.policy.PolicyGate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyGateTest {

    @Test
    fun tier0AlwaysAllowedEvenForUntrustedSource() {
        val gate = PolicyGate()
        val decision = gate.evaluate(
            toolName = "phone.device_status",
            defaultTier = CapabilityTier.TIER_0_AUTONOMOUS,
            arguments = JSONObject(),
            context = CallContext(source = "untrusted")
        )
        assertTrue(decision is PolicyDecision.Allow)
    }

    @Test
    fun tier1SmsAllowedForAllowlistedRecipientWhenTrusted() {
        val gate = PolicyGate(allowedRecipients = setOf("+41 79 123 45 67"))
        val decision = gate.evaluate(
            toolName = "phone.sms_send",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("to", "+41791234567").put("body", "On my way"),
            context = CallContext(source = "trusted")
        )
        assertTrue(decision is PolicyDecision.Allow)
    }

    @Test
    fun tier1SmsEscalatesForNonAllowlistedRecipientOrUntrustedSource() {
        val gate = PolicyGate(allowedRecipients = setOf("+41791234567"))

        val nonAllowlisted = gate.evaluate(
            toolName = "phone.sms_send",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("to", "+41790000000").put("body", "Hi"),
            context = CallContext(source = "trusted")
        )
        assertTrue(nonAllowlisted is PolicyDecision.RequireApproval)

        val untrusted = gate.evaluate(
            toolName = "phone.sms_send",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("to", "+41791234567").put("body", "Hi"),
            context = CallContext(source = "untrusted")
        )
        assertTrue(untrusted is PolicyDecision.RequireApproval)
    }

    @Test
    fun tier1UiActBlockedOnSensitivePackage() {
        val gate = PolicyGate()
        val banking = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("action", "click_text").put("text", "Confirm"),
            context = CallContext(source = "trusted", activePackage = "ch.ubs.mobilebanking")
        )
        assertTrue(banking is PolicyDecision.RequireApproval)

        val safeApp = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("action", "click_text").put("text", "Connections"),
            context = CallContext(source = "trusted", activePackage = "ch.sbb.mobile.android.b2c")
        )
        assertTrue(safeApp is PolicyDecision.Allow)

        // Caller-supplied packageName MUST NOT bypass sensitive or unknown activePackage
        val spoofedOnBridge = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject()
                .put("action", "click_text")
                .put("text", "Approve")
                .put("packageName", "ch.sbb.mobile.android.b2c"),
            context = CallContext(source = "trusted", activePackage = "io.paila.bridge")
        )
        assertTrue(spoofedOnBridge is PolicyDecision.RequireApproval)

        val permissionController = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("action", "click_text").put("text", "Allow"),
            context = CallContext(source = "trusted", activePackage = "com.google.android.permissioncontroller")
        )
        assertTrue(permissionController is PolicyDecision.RequireApproval)

        val spoofedWithoutActiveWindow = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject()
                .put("action", "click_text")
                .put("text", "OK")
                .put("packageName", "ch.sbb.mobile.android.b2c"),
            context = CallContext(source = "trusted", activePackage = null)
        )
        assertTrue(spoofedWithoutActiveWindow is PolicyDecision.RequireApproval)
    }

    @Test
    fun notifyReplyFailsClosedWhenPackageUnresolved() {
        val gate = PolicyGate()
        val unknownPkg = gate.evaluate(
            toolName = "phone.notify_reply",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("key", "missing_notif").put("text", "ok"),
            context = CallContext(source = "trusted")
        )
        assertTrue(unknownPkg is PolicyDecision.RequireApproval)
    }

    @Test
    fun tier2ApprovalIsSingleUseAndBoundToExactArgsAndTtl() {
        var now = 1_000_000L
        val gate = PolicyGate(approvalTtlMs = 60_000L, clockMs = { now })
        val args = JSONObject().put("number", "+41310000000").put("mode", "sip")

        val initial = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = args,
            context = CallContext(source = "trusted")
        )
        assertTrue(initial is PolicyDecision.RequireApproval)
        val req = (initial as PolicyDecision.RequireApproval).request

        val (approvedReq, token) = gate.decide(req.id, approve = true)
        assertNotNull(approvedReq)
        assertNotNull(token)

        // Mismatched arguments must be denied even with valid token
        val tampered = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = JSONObject().put("number", "+41999999999").put("mode", "sip"),
            context = CallContext(source = "trusted", approvalId = req.id, approvalToken = token)
        )
        assertTrue(tampered is PolicyDecision.Deny)

        // Canonical key-order-independent exact args succeed
        val reorderedArgs = JSONObject().put("mode", "sip").put("number", "+41310000000")
        val ok = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = reorderedArgs,
            context = CallContext(source = "trusted", approvalId = req.id, approvalToken = token)
        )
        assertTrue(ok is PolicyDecision.Allow)

        // Replay must be denied (single-use)
        val replay = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = args,
            context = CallContext(source = "trusted", approvalId = req.id, approvalToken = token)
        )
        assertTrue(replay is PolicyDecision.Deny)

        // Expired request cannot be approved
        val expInitial = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = args,
            context = CallContext(source = "trusted")
        ) as PolicyDecision.RequireApproval
        now += 120_000L
        val (_, expiredToken) = gate.decide(expInitial.request.id, approve = true)
        assertNull(expiredToken)
    }

    @Test
    fun canonicalJsonIsOrderIndependent() {
        val a = JSONObject().put("b", 2).put("a", JSONObject().put("y", true).put("x", "hi"))
        val b = JSONObject().put("a", JSONObject().put("x", "hi").put("y", true)).put("b", 2)
        assertEquals(PolicyGate.canonicalizeJson(a), PolicyGate.canonicalizeJson(b))
    }

    @Test
    fun notifyReplyAllowedForSafePackageAndEscalatedForSensitiveOrUntrusted() {
        val gate = PolicyGate()
        val safeTrusted = gate.evaluate(
            toolName = "phone.notify_reply",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("key", "wa_1").put("text", "ok").put("packageName", "com.whatsapp"),
            context = CallContext(source = "trusted")
        )
        assertTrue(safeTrusted is PolicyDecision.Allow)

        val safeUntrusted = gate.evaluate(
            toolName = "phone.notify_reply",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("key", "wa_1").put("text", "ok").put("packageName", "com.whatsapp"),
            context = CallContext(source = "untrusted")
        )
        assertTrue(safeUntrusted is PolicyDecision.RequireApproval)

        val sensitive = gate.evaluate(
            toolName = "phone.notify_reply",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("key", "b_1").put("text", "ok").put("packageName", "ch.ubs.mobilebanking"),
            context = CallContext(source = "trusted")
        )
        assertTrue(sensitive is PolicyDecision.RequireApproval)
    }

    @Test
    fun uiActEscalatesOnPackageMismatchEvenWhenActivePackageIsSafe() {
        val gate = PolicyGate()
        val mismatch = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("action", "click_text").put("text", "Go").put("packageName", "com.whatsapp"),
            context = CallContext(source = "trusted", activePackage = "ch.sbb.mobile.android.b2c")
        )
        assertTrue(mismatch is PolicyDecision.RequireApproval)
    }

    @Test
    fun partialApprovalExpiredApprovedTokenAndMaxPendingCapAreEnforced() {
        var now = 1_000_000L
        val gate = PolicyGate(approvalTtlMs = 60_000L, maxPendingApprovals = 2, clockMs = { now })
        val args = JSONObject().put("number", "+41310000000")

        val partial = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = args,
            context = CallContext(source = "trusted", approvalId = "apr_only")
        )
        assertTrue(partial is PolicyDecision.Deny)

        val r1 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext()) as PolicyDecision.RequireApproval
        val (_, tok1) = gate.decide(r1.request.id, approve = true)
        assertNotNull(tok1)

        // Approved token must fail once TTL expires
        now += 61_000L
        val expiredUse = gate.evaluate(
            "phone.call_place",
            CapabilityTier.TIER_2_APPROVAL,
            args,
            CallContext(approvalId = r1.request.id, approvalToken = tok1)
        )
        assertTrue(expiredUse is PolicyDecision.Deny)

        // Max pending approvals cap
        val p1 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
        val p2 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
        val p3 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
        assertTrue(p1 is PolicyDecision.RequireApproval)
        assertTrue(p2 is PolicyDecision.RequireApproval)
        assertTrue(p3 is PolicyDecision.Deny)

        // setAllowedRecipients dynamically updates allowlist with normalization
        gate.setAllowedRecipients(listOf(" +41 (79) 555-00-11 "))
        val smsOk = gate.evaluate(
            "phone.sms_send",
            CapabilityTier.TIER_1_BOUNDED,
            JSONObject().put("to", "+41795550011").put("body", "hi"),
            CallContext(source = "trusted")
        )
        assertTrue(smsOk is PolicyDecision.Allow)
    }

    @Test
    fun optNonNullStringTreatsJsonNullAsFallback() {
        val obj = JSONObject()
            .put("text", JSONObject.NULL)
            .put("valid", "hello")
        assertEquals("", obj.optNonNullString("text", ""))
        assertEquals("fallback", obj.optNonNullString("text", "fallback"))
        assertEquals("hello", obj.optNonNullString("valid", "fallback"))
        assertEquals("fallback", obj.optNonNullString("missing", "fallback"))
    }
}
