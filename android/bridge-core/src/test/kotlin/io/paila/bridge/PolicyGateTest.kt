package io.paila.bridge

import io.paila.bridge.mcp.optNonNullString
import io.paila.bridge.policy.ApprovalExecutor
import io.paila.bridge.policy.ApprovalStatus
import io.paila.bridge.policy.CallContext
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.DecisionOutcome
import io.paila.bridge.policy.PolicyDecision
import io.paila.bridge.policy.PolicyGate
import io.paila.bridge.policy.boundedResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    fun tier1UiActBlocksSensitiveAndBridgePackages() {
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

        // ui_act on io.paila.bridge is denied without creating an approval
        val bridgeDenied = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject()
                .put("action", "click_text")
                .put("text", "Approve")
                .put("packageName", "ch.sbb.mobile.android.b2c"),
            context = CallContext(source = "trusted", activePackage = "io.paila.bridge")
        )
        assertTrue(bridgeDenied is PolicyDecision.Deny)

        // Missing active window is also denied without creating an approval
        val missingActiveDenied = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject()
                .put("action", "click_text")
                .put("text", "OK")
                .put("packageName", "ch.sbb.mobile.android.b2c"),
            context = CallContext(source = "trusted", activePackage = null)
        )
        assertTrue(missingActiveDenied is PolicyDecision.Deny)
        assertEquals(1, gate.listApprovals(onlyPending = true).size)

        val permissionController = gate.evaluate(
            toolName = "phone.ui_act",
            defaultTier = CapabilityTier.TIER_1_BOUNDED,
            arguments = JSONObject().put("action", "click_text").put("text", "Allow"),
            context = CallContext(source = "trusted", activePackage = "com.google.android.permissioncontroller")
        )
        assertTrue(permissionController is PolicyDecision.RequireApproval)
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
    fun doubleYesFromTwoThreadsGivesOneExecuteAndMutatingCallerJsonDoesNotChangeStoredArgs() {
        val gate = PolicyGate()
        val args = JSONObject().put("number", "+41310000000").put("mode", "sip")
        val initial = gate.evaluate(
            toolName = "phone.call_place",
            defaultTier = CapabilityTier.TIER_2_APPROVAL,
            arguments = args,
            context = CallContext(source = "trusted")
        ) as PolicyDecision.RequireApproval
        val req = initial.request

        // Mutating the caller's JSONObject afterwards must not alter stored canonical args
        args.put("number", "+41999999999")
        assertEquals("+41310000000", req.argumentsCopy().getString("number"))
        assertFalse(req.toJson().has("arguments"))
        assertFalse(req.toJson().has("result"))

        // Concurrent Yes from two threads produces exactly one Execute and one AlreadyDecided
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val results = mutableListOf<DecisionOutcome>()
        val done = CountDownLatch(2)
        repeat(2) {
            pool.execute {
                start.await(5, TimeUnit.SECONDS)
                val outcome = gate.decide(req.id, approve = true)
                synchronized(results) { results.add(outcome) }
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertEquals(1, results.count { it is DecisionOutcome.Execute })
        assertEquals(1, results.count { it is DecisionOutcome.AlreadyDecided })
        assertEquals(ApprovalStatus.EXECUTING, req.status)
    }

    @Test
    fun pausedExpiredCancelledAndExternalClaimOnceAreEnforced() {
        var now = 1_000_000L
        val gate = PolicyGate(
            approvalTtlMs = 60_000L,
            approvedClaimTtlMs = 60_000L,
            finishedRetentionMs = 30 * 60 * 1000L,
            clockMs = { now }
        )
        val args = JSONObject().put("number", "+41310000000")

        // Paused: Yes returns Paused and leaves PENDING; No still works
        val rPaused = (gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
            as PolicyDecision.RequireApproval).request
        gate.paused = true
        assertTrue(gate.decide(rPaused.id, approve = true) is DecisionOutcome.Paused)
        assertEquals(ApprovalStatus.PENDING, rPaused.status)
        assertTrue(gate.decide(rPaused.id, approve = false) is DecisionOutcome.Denied)
        assertEquals(ApprovalStatus.DENIED, rPaused.status)
        gate.paused = false

        // Expired pending request
        val rExp = (gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
            as PolicyDecision.RequireApproval).request
        now += 61_000L
        val expOutcome = gate.decide(rExp.id, approve = true)
        assertTrue(expOutcome is DecisionOutcome.AlreadyDecided)
        assertEquals(ApprovalStatus.EXPIRED, (expOutcome as DecisionOutcome.AlreadyDecided).request.status)

        // Cancelled pending request
        val rCancel = (gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
            as PolicyDecision.RequireApproval).request
        assertTrue(gate.cancel(rCancel.id))
        assertEquals(ApprovalStatus.DENIED, rCancel.status)
        assertFalse(gate.cancel(rCancel.id))

        // External Brain action: requestExternal, approve -> AwaitingBrain, claimExternal once
        assertTrue(gate.requestExternal("phone.call_place", args, "untrusted") is PolicyDecision.Deny)
        val extArgs = JSONObject().put("to", "alice@example.com").put("subject", "Hi").put("body", "Hello")
        val extReq = (gate.requestExternal("paila.gmail_send", extArgs, "untrusted")
            as PolicyDecision.RequireApproval).request
        assertEquals(ApprovalExecutor.BRAIN, extReq.executor)

        val approveExt = gate.decide(extReq.id, approve = true)
        assertTrue(approveExt is DecisionOutcome.AwaitingBrain)
        assertEquals(ApprovalStatus.APPROVED, extReq.status)

        val claimed1 = gate.claimExternal(extReq.id)
        assertNotNull(claimed1)
        assertEquals(ApprovalStatus.EXECUTING, extReq.status)
        assertNull(gate.claimExternal(extReq.id))

        // EXECUTING requests are never purged even if time advances far past retention
        now += 120 * 60 * 1000L
        assertNotNull(gate.getApproval(extReq.id))
        assertEquals(ApprovalStatus.EXECUTING, extReq.status)

        // Complete transitions EXECUTING -> EXECUTED with bounded result
        val bigPayload = JSONObject().put("ok", true).put("blob", "a".repeat(700))
        assertTrue(gate.complete(extReq.id, ok = true, result = bigPayload))
        assertEquals(ApprovalStatus.EXECUTED, extReq.status)
        assertEquals("[omitted 700 chars]", extReq.toDetailJson().getJSONObject("result").getString("blob"))
        assertFalse(extReq.toJson().has("result"))

        // Unclaimed APPROVED expires after 60 s
        val ext2 = (gate.requestExternal("paila.telegram_send", JSONObject().put("text", "hi"), "untrusted")
            as PolicyDecision.RequireApproval).request
        assertTrue(gate.decide(ext2.id, approve = true) is DecisionOutcome.AwaitingBrain)
        now += 61_000L
        assertNull(gate.claimExternal(ext2.id))
        assertEquals(ApprovalStatus.EXPIRED, ext2.status)
    }

    @Test
    fun boundedResultCapsStringsAndTotalSize() {
        val payload = JSONObject()
            .put("ok", true)
            .put("imageBase64", "x".repeat(600))
            .put("longField", "y".repeat(600))
        val bounded = boundedResult(payload)
        assertEquals("[omitted 600 chars]", bounded.getString("imageBase64"))
        assertTrue(bounded.toString().length <= 4000)

        val hugeKeys = JSONObject().put("ok", true)
        for (i in 0 until 40) {
            hugeKeys.put("k$i", "v".repeat(400))
        }
        val capped = boundedResult(hugeKeys)
        assertTrue(capped.toString().length <= 4000)
    }

    @Test
    fun fullRecipientsArePreservedInApprovalSummary() {
        val gate = PolicyGate()
        val longRecipients = "very.long.recipient.one@subdomain.example.com, very.long.recipient.two@subdomain.example.com"
        val req = (gate.requestExternal(
            "paila.gmail_send",
            JSONObject().put("to", longRecipients).put("subject", "Sub").put("body", "x".repeat(300)),
            "untrusted"
        ) as PolicyDecision.RequireApproval).request
        val summaryObj = JSONObject(req.argsSummary)
        assertEquals(longRecipients, summaryObj.getString("to"))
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
    fun maxPendingCapAndAllowlistNormalizationAreEnforced() {
        val gate = PolicyGate(approvalTtlMs = 60_000L, maxPendingApprovals = 2)
        val args = JSONObject().put("number", "+41310000000")

        val p1 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
        val p2 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
        val p3 = gate.evaluate("phone.call_place", CapabilityTier.TIER_2_APPROVAL, args, CallContext())
        assertTrue(p1 is PolicyDecision.RequireApproval)
        assertTrue(p2 is PolicyDecision.RequireApproval)
        assertTrue(p3 is PolicyDecision.Deny)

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
