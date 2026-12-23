package io.paila.bridge

import io.paila.bridge.mcp.McpServer
import io.paila.bridge.mcp.ToolDefinition
import io.paila.bridge.mcp.ToolRegistry
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyGate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class McpServerTest {

    private lateinit var server: McpServer
    private lateinit var registry: ToolRegistry
    private val bridgeToken = "bridge_secret_token_123"
    private val ownerToken = "owner_secret_token_456"
    @Volatile private var simulatedActivePackage: String? = "com.whatsapp"

    @Before
    fun setUp() {
        simulatedActivePackage = "com.whatsapp"
        val gate = PolicyGate()
        registry = ToolRegistry(
            policyGate = gate,
            activePackageProvider = { simulatedActivePackage },
            notificationPackageResolver = { key ->
                when (key) {
                    "bank_notif" -> "ch.ubs.mobilebanking"
                    "unknown_notif" -> null
                    else -> "com.whatsapp"
                }
            }
        )
        registry.register(
            ToolDefinition(
                name = "phone.device_status",
                description = "Status",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = JSONObject().put("type", "object"),
                handler = { JSONObject().put("batteryPct", 77).put("modeHint", "docked") }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.call_place",
                description = "Call",
                tier = CapabilityTier.TIER_2_APPROVAL,
                inputSchema = JSONObject().put("type", "object"),
                handler = { args -> JSONObject().put("placed", true).put("number", args.optString("number")) }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.notify_reply",
                description = "Reply",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = JSONObject().put("type", "object"),
                handler = { args ->
                    if (args.optString("text") == "SIMULATE_FAIL") {
                        JSONObject().put("ok", false).put("error", "Listener disconnected")
                    } else {
                        JSONObject().put("ok", true).put("replied", true).put("pkg", args.optString("packageName"))
                    }
                }
            )
        )
        registry.register(
            ToolDefinition(
                name = "phone.ui_act",
                description = "UI Act",
                tier = CapabilityTier.TIER_1_BOUNDED,
                inputSchema = JSONObject().put("type", "object"),
                handler = { args -> JSONObject().put("ok", true).put("pkg", args.optString("packageName")) }
            )
        )
        server = McpServer(
            registry = registry,
            bridgeToken = bridgeToken,
            ownerToken = ownerToken,
            port = 0
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun healthEndpointIsPublicAndReturnsOk() {
        val (code, body) = http("GET", "/health", null, null)
        assertEquals(200, code)
        val json = JSONObject(body)
        assertTrue(json.getBoolean("ok"))
        assertEquals("paila-bridge", json.getString("service"))
    }

    @Test
    fun mcpRejectsUnauthorizedCalls() {
        val payload = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list").toString()
        val (code, _) = http("POST", "/mcp", null, payload)
        assertEquals(401, code)
    }

    @Test
    fun mcpListAndTier0CallSucceed() {
        val listReq = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list").toString()
        val (code1, body1) = http("POST", "/mcp", bridgeToken, listReq)
        assertEquals(200, code1)
        val tools = JSONObject(body1).getJSONObject("result").getJSONArray("tools")
        assertEquals(4, tools.length())

        val callReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 2)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", "phone.device_status").put("arguments", JSONObject()))
            .toString()
        val (code2, body2) = http("POST", "/mcp", bridgeToken, callReq)
        assertEquals(200, code2)
        val result = JSONObject(body2).getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        assertEquals(77, result.getJSONObject("structuredContent").getInt("batteryPct"))
    }

    @Test
    fun tier2RequiresSeparateOwnerTokenToApproveAndThenSucceeds() {
        val callArgs = JSONObject().put("number", "+41311234567")
        val callReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 3)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", "phone.call_place").put("arguments", callArgs))
            .toString()

        val (code1, body1) = http("POST", "/mcp", bridgeToken, callReq)
        assertEquals(200, code1)
        val structured = JSONObject(body1).getJSONObject("result").getJSONObject("structuredContent")
        assertEquals("approval_required", structured.getString("status"))
        val approvalId = structured.getJSONObject("approval").getString("id")

        // Bridge token MUST NOT be able to self-approve!
        val decideBody = JSONObject().put("approvalId", approvalId).put("approve", true).toString()
        val (forbiddenCode, _) = http("POST", "/approvals/decide", bridgeToken, decideBody)
        assertEquals(401, forbiddenCode)

        // Owner token approves and gets single-use token
        val (approveCode, approveBody) = http("POST", "/approvals/decide", ownerToken, decideBody)
        assertEquals(200, approveCode)
        val approvalToken = JSONObject(approveBody).optString("approvalToken")
        assertNotNull(approvalToken)
        assertTrue(approvalToken.startsWith("pat_"))

        // Retry with approval token succeeds
        val approvedCallReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 4)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.call_place")
                    .put("arguments", callArgs)
                    .put("_meta", JSONObject().put("approvalId", approvalId).put("approvalToken", approvalToken))
            )
            .toString()
        val (code2, body2) = http("POST", "/mcp", bridgeToken, approvedCallReq)
        assertEquals(200, code2)
        val res2 = JSONObject(body2).getJSONObject("result")
        assertFalse(res2.getBoolean("isError"))
        assertTrue(res2.getJSONObject("structuredContent").getBoolean("placed"))
    }

    @Test
    fun notifyReplyResolvesAuthoritativePackageNameAndBlocksSpoofing() {
        val spoofedCall = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 5)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.notify_reply")
                    .put(
                        "arguments",
                        JSONObject()
                            .put("key", "bank_notif")
                            .put("packageName", "com.whatsapp")
                            .put("text", "approve")
                    )
            )
            .toString()
        val (code, body) = http("POST", "/mcp", bridgeToken, spoofedCall)
        assertEquals(200, code)
        val structured = JSONObject(body).getJSONObject("result").getJSONObject("structuredContent")
        assertEquals("approval_required", structured.getString("status"))

        // Unresolved notification key also strips spoofed packageName and fails closed
        val unresolvedSpoofed = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 6)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.notify_reply")
                    .put(
                        "arguments",
                        JSONObject()
                            .put("key", "unknown_notif")
                            .put("packageName", "com.whatsapp")
                            .put("text", "hi")
                    )
            )
            .toString()
        val (code2, body2) = http("POST", "/mcp", bridgeToken, unresolvedSpoofed)
        assertEquals(200, code2)
        val structured2 = JSONObject(body2).getJSONObject("result").getJSONObject("structuredContent")
        assertEquals("approval_required", structured2.getString("status"))
    }

    @Test
    fun uiActBlocksCallerPackageSpoofingAndHandlerErrorsSetIsErrorFlag() {
        simulatedActivePackage = "io.paila.bridge"
        val spoofedUiAct = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 7)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.ui_act")
                    .put(
                        "arguments",
                        JSONObject()
                            .put("action", "click_text")
                            .put("text", "Approve")
                            .put("packageName", "com.whatsapp")
                    )
            )
            .toString()
        val (code1, body1) = http("POST", "/mcp", bridgeToken, spoofedUiAct)
        assertEquals(200, code1)
        assertEquals(
            "approval_required",
            JSONObject(body1).getJSONObject("result").getJSONObject("structuredContent").getString("status")
        )

        // JSON-RPC notification without id returns 202 Accepted
        val notif = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized").toString()
        val (notifCode, _) = http("POST", "/mcp", bridgeToken, notif)
        assertEquals(202, notifCode)

        // Handler returning ok=false surfaces isError=true
        val failCall = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 8)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.notify_reply")
                    .put("arguments", JSONObject().put("key", "wa_1").put("text", "SIMULATE_FAIL"))
                    .put("_meta", JSONObject().put("source", "trusted"))
            )
            .toString()
        val (failCode, failBody) = http("POST", "/mcp", bridgeToken, failCall)
        assertEquals(200, failCode)
        assertTrue(JSONObject(failBody).getJSONObject("result").getBoolean("isError"))
    }

    @Test
    fun ownerTokenCannotCallMcpAndOversizedBodyIsRejected() {
        val listReq = JSONObject().put("jsonrpc", "2.0").put("id", 9).put("method", "tools/list").toString()
        val (ownerCode, _) = http("POST", "/mcp", ownerToken, listReq)
        assertEquals(401, ownerCode)

        // Declared Content-Length above the limit is rejected before the body is read.
        java.net.Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5000
            val head = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $bridgeToken\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${256 * 1024 + 1}\r\n\r\n"
            s.getOutputStream().apply { write(head.toByteArray(StandardCharsets.US_ASCII)); flush() }
            val statusLine = s.getInputStream().bufferedReader(StandardCharsets.US_ASCII).readLine()
            assertTrue(statusLine, statusLine.startsWith("HTTP/1.1 413"))
        }
    }

    @Test
    fun uiActOnSafeActivePackageInjectsAuthoritativePackageName() {
        simulatedActivePackage = "ch.sbb.mobile.android.b2c"
        val call = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 10)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.ui_act")
                    .put(
                        "arguments",
                        JSONObject()
                            .put("action", "click_text")
                            .put("text", "Connections")
                            .put("packageName", "com.whatsapp")
                    )
                    .put("_meta", JSONObject().put("source", "trusted"))
            )
            .toString()
        val (code, body) = http("POST", "/mcp", bridgeToken, call)
        assertEquals(200, code)
        val result = JSONObject(body).getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        assertEquals("ch.sbb.mobile.android.b2c", result.getJSONObject("structuredContent").getString("pkg"))
    }

    @Test
    fun missingMetaSourceFailsClosedToUntrustedOnTier1Tools() {
        simulatedActivePackage = "ch.sbb.mobile.android.b2c"
        val callWithoutMeta = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 101)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.ui_act")
                    .put("arguments", JSONObject().put("action", "click_text").put("text", "Connections"))
            )
            .toString()
        val (code, body) = http("POST", "/mcp", bridgeToken, callWithoutMeta)
        assertEquals(200, code)
        val structured = JSONObject(body).getJSONObject("result").getJSONObject("structuredContent")
        assertEquals("approval_required", structured.getString("status"))
        assertEquals("untrusted", structured.getJSONObject("approval").getString("source"))
    }

    @Test
    fun contextHandlerPassesCallerSourceToSubCalls() {
        registry.register(
            ToolDefinition(
                name = "test.nested",
                description = "Nested",
                tier = CapabilityTier.TIER_0_AUTONOMOUS,
                inputSchema = JSONObject(),
                contextHandler = { _, context ->
                    registry.execute(
                        "phone.ui_act",
                        JSONObject().put("action", "tap"),
                        JSONObject().put("source", context.source)
                    ).payload
                }
            )
        )
        simulatedActivePackage = "ch.sbb.mobile.android.b2c"
        val trusted = registry.execute("test.nested", JSONObject(), JSONObject().put("source", "trusted"))
        assertTrue(trusted.ok)
        assertEquals("ch.sbb.mobile.android.b2c", trusted.payload.getString("pkg"))
        val untrusted = registry.execute("test.nested", JSONObject(), null)
        assertEquals("approval_required", untrusted.payload.getString("status"))
    }

    @Test
    fun failedBindDoesNotLeaveServerMarkedRunning() {
        val clash = McpServer(
            registry = ToolRegistry(PolicyGate()),
            bridgeToken = bridgeToken,
            ownerToken = ownerToken,
            port = server.boundPort
        )
        var firstFailed = false
        try { clash.start() } catch (_: Exception) { firstFailed = true }
        assertTrue(firstFailed)
        var secondFailed = false
        try { clash.start() } catch (_: Exception) { secondFailed = true }
        assertTrue("start() must retry the bind after a failure, not silently no-op", secondFailed)
    }

    @Test
    fun initializePingApprovalsListAndDenyDecisionWork() {
        val initReq = JSONObject().put("jsonrpc", "2.0").put("id", 11).put("method", "initialize").toString()
        val (initCode, initBody) = http("POST", "/mcp", bridgeToken, initReq)
        assertEquals(200, initCode)
        assertEquals("paila-bridge", JSONObject(initBody).getJSONObject("result").getJSONObject("serverInfo").getString("name"))

        val pingReq = JSONObject().put("jsonrpc", "2.0").put("id", 12).put("method", "ping").toString()
        val (pingCode, pingBody) = http("POST", "/mcp", bridgeToken, pingReq)
        assertEquals(200, pingCode)
        assertTrue(JSONObject(pingBody).has("result"))

        // Unauthenticated GET /approvals rejected
        val (unauthCode, _) = http("GET", "/approvals", null, null)
        assertEquals(401, unauthCode)

        // Create approval request then deny it
        val callReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 13)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", "phone.call_place").put("arguments", JSONObject().put("number", "+41319998877")))
            .toString()
        val (_, callBody) = http("POST", "/mcp", bridgeToken, callReq)
        val approvalId = JSONObject(callBody).getJSONObject("result").getJSONObject("structuredContent").getJSONObject("approval").getString("id")

        // GET /approvals works with bridgeToken and never exposes tokenHash/approvalToken
        val (listCode, listBody) = http("GET", "/approvals", bridgeToken, null)
        assertEquals(200, listCode)
        val approvals = JSONObject(listBody).getJSONArray("approvals")
        assertTrue(approvals.length() >= 1)
        assertFalse(listBody.contains("tokenHash"))

        // Deny with ownerToken
        val (denyCode, denyBody) = http("POST", "/approvals/decide", ownerToken, JSONObject().put("approvalId", approvalId).put("approve", false).toString())
        assertEquals(200, denyCode)
        val denyJson = JSONObject(denyBody)
        assertFalse(denyJson.has("approvalToken"))
        assertEquals("denied", denyJson.getJSONObject("approval").getString("status"))

        // Unknown approvalId -> 404; invalid body -> 400
        val (notFoundCode, _) = http("POST", "/approvals/decide", ownerToken, JSONObject().put("approvalId", "apr_missing").put("approve", true).toString())
        assertEquals(404, notFoundCode)
        val (badDecideCode, _) = http("POST", "/approvals/decide", ownerToken, "{bad json")
        assertEquals(400, badDecideCode)
    }

    @Test
    fun rejectsNonObjectMetaOrArgumentsAndTreatsJsonNullAsMissing() {
        val badMetaReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 14)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", "phone.notify_reply").put("arguments", JSONObject().put("key", "wa_1").put("text", "hi")).put("_meta", "untrusted"))
            .toString()
        val (code1, body1) = http("POST", "/mcp", bridgeToken, badMetaReq)
        assertEquals(200, code1)
        assertEquals(-32602, JSONObject(body1).getJSONObject("error").getInt("code"))

        val badArgsReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 15)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", "phone.device_status").put("arguments", "invalid"))
            .toString()
        val (code2, body2) = http("POST", "/mcp", bridgeToken, badArgsReq)
        assertEquals(200, code2)
        assertEquals(-32602, JSONObject(body2).getJSONObject("error").getInt("code"))

        val nullMetaFields = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 16)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "phone.call_place")
                    .put("arguments", JSONObject().put("number", "+41310000001"))
                    .put("_meta", JSONObject().put("approvalId", JSONObject.NULL).put("approvalToken", JSONObject.NULL))
            )
            .toString()
        val (code3, body3) = http("POST", "/mcp", bridgeToken, nullMetaFields)
        assertEquals(200, code3)
        assertEquals("approval_required", JSONObject(body3).getJSONObject("result").getJSONObject("structuredContent").getString("status"))
    }

    @Test
    fun supportsChunkedEncodingAndRejectsAmbiguousOrOversizedChunks() {
        val rpc = JSONObject().put("jsonrpc", "2.0").put("id", 17).put("method", "ping").toString()
        val chunkedPayload = "${rpc.toByteArray(StandardCharsets.UTF_8).size.toString(16)}\r\n$rpc\r\n0\r\n\r\n"

        java.net.Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5000
            val req = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $bridgeToken\r\n" +
                "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n$chunkedPayload"
            s.getOutputStream().apply { write(req.toByteArray(StandardCharsets.UTF_8)); flush() }
            val responseText = s.getInputStream().bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue(responseText, responseText.startsWith("HTTP/1.1 200"))
            assertTrue(responseText, responseText.contains("\"id\":17"))
        }

        // Oversized chunked payload -> 413
        java.net.Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5000
            val oversizedHex = (256 * 1024 + 10).toString(16)
            val req = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $bridgeToken\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n$oversizedHex\r\n"
            s.getOutputStream().apply { write(req.toByteArray(StandardCharsets.US_ASCII)); flush() }
            val statusLine = s.getInputStream().bufferedReader(StandardCharsets.US_ASCII).readLine()
            assertTrue(statusLine, statusLine.startsWith("HTTP/1.1 413"))
        }

        // Both Content-Length and Transfer-Encoding -> 400
        java.net.Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5000
            val req = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $bridgeToken\r\n" +
                "Content-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n{}"
            s.getOutputStream().apply { write(req.toByteArray(StandardCharsets.US_ASCII)); flush() }
            val statusLine = s.getInputStream().bufferedReader(StandardCharsets.US_ASCII).readLine()
            assertTrue(statusLine, statusLine.startsWith("HTTP/1.1 400"))
        }
    }

    private fun http(method: String, path: String, token: String?, body: String?): Pair<Int, String> {
        val url = URL("http://127.0.0.1:${server.boundPort}$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = 5000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val responseBody = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
        return code to responseBody
    }
}
