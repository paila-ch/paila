package io.paila.bridge

import io.paila.bridge.mcp.ToolDefinition
import io.paila.bridge.mcp.ToolRegistry
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyGate
import io.paila.bridge.ui.ActivityLog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ActivityTimelineTest {

    private data class Observed(val toolName: String, val ok: Boolean, val approvalRequired: Boolean)

    @Test
    fun activityLogIsBoundedAndNewestFirst() {
        var now = 0L
        val log = ActivityLog(capacity = 10, clockMs = { ++now })
        repeat(15) { i -> log.record("tool.$i", ok = true) }

        val snap = log.snapshot()
        assertEquals(10, snap.size)
        assertEquals("tool.14", snap.first().toolName)
        assertEquals("tool.5", snap.last().toolName)
        assertEquals(listOf("tool.14", "tool.13"), log.snapshot(limit = 2).map { it.toolName })
        assertTrue(snap.zipWithNext().all { (a, b) -> a.timestampMs > b.timestampMs })
    }

    @Test
    fun consecutiveRepeatsAreCoalescedIntoNewestEntry() {
        var now = 100L
        val log = ActivityLog(clockMs = { now })
        log.record("phone.sms_send", ok = true)
        now = 200L
        log.record("phone.device_status", ok = true)
        now = 300L
        log.record("phone.device_status", ok = true)
        now = 400L
        log.record("phone.device_status", ok = false)

        val snap = log.snapshot()
        assertEquals(listOf("phone.device_status", "phone.device_status", "phone.sms_send"), snap.map { it.toolName })
        assertEquals(listOf(false, true, true), snap.map { it.ok })
        assertEquals(300L, snap[1].timestampMs)
    }

    @Test
    fun activityLogIsThreadSafe() {
        val log = ActivityLog(capacity = 10)
        val pool = Executors.newFixedThreadPool(8)
        val done = CountDownLatch(8)
        repeat(8) { t ->
            pool.execute {
                repeat(500) { i -> log.record("tool.$t.$i", ok = i % 2 == 0) }
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(10, log.snapshot().size)
    }

    @Test
    fun toolRegistryReportsExecutionsApprovalsAndDenials() {
        val observed = Collections.synchronizedList(mutableListOf<Observed>())
        val gate = PolicyGate()
        val registry = ToolRegistry(
            policyGate = gate,
            onToolExecuted = { name, ok, approvalRequired -> observed.add(Observed(name, ok, approvalRequired)) }
        )
        registry.register(
            ToolDefinition("phone.device_status", "status", CapabilityTier.TIER_0_AUTONOMOUS, JSONObject()) {
                JSONObject().put("ok", true)
            }
        )
        registry.register(
            ToolDefinition("phone.call_place", "call", CapabilityTier.TIER_2_APPROVAL, JSONObject()) {
                JSONObject().put("ok", true)
            }
        )
        registry.register(
            ToolDefinition("phone.audio_speak", "speak", CapabilityTier.TIER_1_BOUNDED, JSONObject()) {
                throw IllegalStateException("tts down")
            }
        )

        registry.execute("phone.device_status", JSONObject(), null)
        registry.execute("phone.call_place", JSONObject().put("number", "+41790000000"), null)
        registry.execute("phone.audio_speak", JSONObject().put("text", "Hallo"), null)
        gate.paused = true
        registry.execute("phone.audio_speak", JSONObject().put("text", "Hallo"), null)
        registry.execute("phone.unknown_tool", JSONObject(), null)

        assertEquals(
            listOf(
                Observed("phone.device_status", ok = true, approvalRequired = false),
                Observed("phone.call_place", ok = false, approvalRequired = true),
                Observed("phone.audio_speak", ok = false, approvalRequired = false),
                Observed("phone.audio_speak", ok = false, approvalRequired = false)
            ),
            observed.toList()
        )
    }

    @Test
    fun throwingObserverNeverBreaksToolExecution() {
        val registry = ToolRegistry(
            policyGate = PolicyGate(),
            onToolExecuted = { _, _, _ -> throw IllegalStateException("ui gone") }
        )
        registry.register(
            ToolDefinition("phone.device_status", "status", CapabilityTier.TIER_0_AUTONOMOUS, JSONObject()) {
                JSONObject().put("ok", true).put("batteryPct", 78)
            }
        )
        val res = registry.execute("phone.device_status", JSONObject(), null)
        assertTrue(res.ok)
        assertEquals(78, res.payload.getInt("batteryPct"))
    }
}
