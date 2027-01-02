package io.paila.bridge.mcp

import io.paila.bridge.Compat
import io.paila.bridge.policy.ApprovalRequest
import io.paila.bridge.policy.DecisionOutcome
import io.paila.bridge.policy.PolicyDecision
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local-only HTTP + JSON-RPC 2.0 MCP server bound strictly to 127.0.0.1.
 *
 * Security invariants:
 * - Binds loopback only (127.0.0.1); remote access must tunnel over WireGuard/Tailscale/SSH.
 * - Distinct tokens for agent tool calls (`bridgeToken`) vs owner Tier-2 decisions (`ownerToken`).
 * - Constant-time bearer comparison, strict body size limit, socket timeouts.
 */
class McpServer(
    private val registry: ToolRegistry,
    private val bridgeToken: String,
    private val ownerToken: String,
    private val port: Int = 8765,
    private val maxBodyBytes: Int = 256 * 1024,
    private val serverVersion: String = "0.1.0",
    private val onApproved: ((ApprovalRequest) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val loopback = InetAddress.getByName("127.0.0.1")
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback, port), 32)
            }
        } catch (e: Exception) {
            // Reset so a later start() retries the bind instead of silently no-op'ing.
            running.set(false)
            throw e
        }
        serverSocket = socket
        val pool = Executors.newFixedThreadPool(8) { r ->
            Thread(r, "paila-mcp-worker").apply { isDaemon = true }
        }
        workers = pool
        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = socket.accept()
                    try {
                        pool.execute { handleClient(client) }
                    } catch (_: Exception) {
                        try { client.close() } catch (_: Exception) {}
                        if (!running.get()) break
                    }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "paila-mcp-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workers?.shutdownNow()
        workers = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 10_000
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()
                val req = readHttpRequest(input) ?: run {
                    writeJson(output, 400, JSONObject().put("error", "Malformed HTTP request"))
                    return
                }
                if (req.tooLarge) {
                    writeJson(output, 413, JSONObject().put("error", "Payload exceeds $maxBodyBytes bytes"))
                    return
                }
                routeRequest(req, output)
            }
        } catch (_: Exception) {
            // Swallow client socket timeouts/resets so worker threads never trigger Android UncaughtExceptionHandler.
        }
    }

    private fun routeRequest(req: HttpRequest, output: OutputStream) {
        val path = req.path.substringBefore('?')
        val authHeader = req.headers["authorization"]
        val isBridge = verifyBearer(authHeader, bridgeToken)
        val isOwner = verifyBearer(authHeader, ownerToken)

        when {
            req.method == "GET" && path == "/health" -> {
                writeJson(
                    output,
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("service", "paila-bridge")
                        .put("version", serverVersion)
                        .put("apiLevel", Compat.BRIDGE_API)
                )
            }
            req.method == "POST" && path == "/mcp" -> {
                if (!isBridge) {
                    writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                    return
                }
                val response = handleMcpJsonRpc(req.body)
                if (response == null) {
                    writeEmpty(output, 202)
                } else {
                    writeJson(output, 200, response)
                }
            }
            req.method == "POST" && path == "/approvals/request" -> {
                if (!isBridge) {
                    writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                    return
                }
                handleApprovalRequest(req.body, output)
            }
            req.method == "POST" && path == "/approvals/decide" -> {
                if (!isOwner) {
                    writeJson(output, 401, JSONObject().put("error", "Owner authorization required"))
                    return
                }
                handleApprovalDecision(req.body, output)
            }
            req.method == "GET" && path == "/approvals" -> {
                if (!isOwner && !isBridge) {
                    writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                    return
                }
                val arr = JSONArray()
                registry.policyGate.listApprovals().forEach { arr.put(it.toJson()) }
                writeJson(output, 200, JSONObject().put("approvals", arr))
            }
            req.method == "GET" && path.startsWith("/approvals/") -> {
                val rawId = path.removePrefix("/approvals/")
                if (rawId.isBlank() || rawId.contains('/')) {
                    writeJson(output, 404, JSONObject().put("error", "Not found"))
                    return
                }
                if (!isOwner && !isBridge) {
                    writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                    return
                }
                val approvalId = decodeSegment(rawId)
                val approval = registry.policyGate.getApproval(approvalId)
                if (approval == null) {
                    writeJson(output, 404, JSONObject().put("error", "Unknown approvalId"))
                    return
                }
                writeJson(output, 200, approval.toDetailJson())
            }
            req.method == "POST" && path.startsWith("/approvals/") -> {
                val rest = path.removePrefix("/approvals/")
                val slash = rest.indexOf('/')
                if (slash <= 0) {
                    writeJson(output, 404, JSONObject().put("error", "Not found"))
                    return
                }
                val approvalId = decodeSegment(rest.substring(0, slash))
                val action = rest.substring(slash + 1)
                if (approvalId.isBlank() || action.contains('/')) {
                    writeJson(output, 404, JSONObject().put("error", "Not found"))
                    return
                }
                when (action) {
                    "claim" -> {
                        if (!isBridge) {
                            writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                            return
                        }
                        if (registry.policyGate.paused) {
                            writeJson(output, 409, JSONObject().put("error", "PAILA is paused"))
                            return
                        }
                        val claimed = registry.policyGate.claimExternal(approvalId)
                        if (claimed == null) {
                            writeJson(output, 409, JSONObject().put("error", "Approval cannot be claimed"))
                        } else {
                            writeJson(output, 200, JSONObject().put("approval", claimed.toDetailJson()))
                        }
                    }
                    "complete" -> {
                        if (!isBridge) {
                            writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                            return
                        }
                        handleApprovalComplete(approvalId, req.body, output)
                    }
                    "cancel" -> {
                        if (!isBridge) {
                            writeJson(output, 401, JSONObject().put("error", "Unauthorized"))
                            return
                        }
                        if (registry.policyGate.cancel(approvalId)) {
                            writeJson(output, 200, JSONObject().put("ok", true))
                        } else {
                            writeJson(output, 409, JSONObject().put("error", "Approval cannot be cancelled"))
                        }
                    }
                    else -> writeJson(output, 404, JSONObject().put("error", "Not found"))
                }
            }
            else -> {
                writeJson(output, 404, JSONObject().put("error", "Not found"))
            }
        }
    }

    private fun handleApprovalRequest(body: String, output: OutputStream) {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            writeJson(output, 400, JSONObject().put("error", "Invalid JSON"))
            return
        }
        val toolName = json.optNonNullString("toolName", "").trim()
        if (toolName.isBlank()) {
            writeJson(output, 400, JSONObject().put("error", "toolName is required"))
            return
        }
        if (json.has("arguments") && !json.isNull("arguments") && json.optJSONObject("arguments") == null) {
            writeJson(output, 400, JSONObject().put("error", "arguments must be a JSON object"))
            return
        }
        val args = json.optJSONObject("arguments") ?: JSONObject()
        val source = json.optNonNullString("source", "untrusted").ifBlank { "untrusted" }
        when (val decision = registry.policyGate.requestExternal(toolName, args, source)) {
            is PolicyDecision.RequireApproval -> {
                writeJson(output, 202, JSONObject().put("approval", decision.request.toJson()))
            }
            is PolicyDecision.Deny -> {
                val status = if (registry.policyGate.paused) 409 else 400
                writeJson(output, status, JSONObject().put("error", decision.reason))
            }
            is PolicyDecision.Allow -> {
                writeJson(output, 409, JSONObject().put("error", "Unexpected allow for external request"))
            }
        }
    }

    private fun handleApprovalComplete(approvalId: String, body: String, output: OutputStream) {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            writeJson(output, 400, JSONObject().put("error", "Invalid JSON"))
            return
        }
        if (json.opt("ok") !is Boolean) {
            writeJson(output, 400, JSONObject().put("error", "ok boolean is required"))
            return
        }
        if (json.has("result") && !json.isNull("result") && json.optJSONObject("result") == null) {
            writeJson(output, 400, JSONObject().put("error", "result must be a JSON object"))
            return
        }
        val ok = json.getBoolean("ok")
        val result = json.optJSONObject("result") ?: JSONObject()
        if (registry.policyGate.complete(approvalId, ok, result)) {
            writeJson(output, 200, JSONObject().put("ok", true))
        } else {
            writeJson(output, 409, JSONObject().put("error", "Approval is not in EXECUTING state"))
        }
    }

    private fun handleApprovalDecision(body: String, output: OutputStream) {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            writeJson(output, 400, JSONObject().put("error", "Invalid JSON"))
            return
        }
        val approvalId = json.optNonNullString("approvalId", "")
        if (approvalId.isBlank() || json.opt("approve") !is Boolean) {
            writeJson(output, 400, JSONObject().put("error", "approvalId and approve boolean are required"))
            return
        }
        val approve = json.getBoolean("approve")
        when (val outcome = registry.policyGate.decide(approvalId, approve)) {
            is DecisionOutcome.NotFound -> {
                writeJson(output, 404, JSONObject().put("error", "Unknown approvalId"))
            }
            is DecisionOutcome.Paused -> {
                writeJson(output, 409, JSONObject().put("error", "PAILA is paused"))
            }
            is DecisionOutcome.AlreadyDecided -> {
                writeJson(
                    output,
                    409,
                    JSONObject()
                        .put("error", "Approval already decided")
                        .put("approval", outcome.request.toJson())
                )
            }
            is DecisionOutcome.Execute -> {
                try {
                    onApproved?.invoke(outcome.request)
                } catch (_: Exception) {
                }
                writeJson(output, 200, JSONObject().put("approval", outcome.request.toJson()))
            }
            is DecisionOutcome.AwaitingBrain -> {
                writeJson(output, 200, JSONObject().put("approval", outcome.request.toJson()))
            }
            is DecisionOutcome.Denied -> {
                writeJson(output, 200, JSONObject().put("approval", outcome.request.toJson()))
            }
        }
    }

    internal fun handleMcpJsonRpc(rawBody: String): JSONObject? {
        val req = try {
            JSONObject(rawBody)
        } catch (_: Exception) {
            return jsonRpcError(JSONObject.NULL, -32700, "Parse error")
        }
        val hasId = req.has("id")
        val id: Any = if (hasId) req.get("id") else JSONObject.NULL
        if (req.optNonNullString("jsonrpc", "") != "2.0") {
            return jsonRpcError(id, -32600, "Invalid Request: jsonrpc must be '2.0'")
        }
        val method = req.optNonNullString("method", "")
        if (!hasId && method.startsWith("notifications/")) {
            return null
        }
        if (req.has("params") && !req.isNull("params") && req.optJSONObject("params") == null) {
            return jsonRpcError(id, -32602, "Invalid params: expected JSON object")
        }
        val params = req.optJSONObject("params") ?: JSONObject()

        return when {
            method == "initialize" -> jsonRpcResult(
                id,
                JSONObject()
                    .put("protocolVersion", "2025-03-26")
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "paila-bridge")
                            .put("version", serverVersion)
                    )
            )
            method == "ping" || method.startsWith("notifications/") -> jsonRpcResult(id, JSONObject())
            method == "tools/list" -> jsonRpcResult(
                id,
                JSONObject().put("tools", registry.listToolsJson())
            )
            method == "tools/call" -> {
                val toolName = params.optNonNullString("name", "")
                if (toolName.isBlank()) {
                    return jsonRpcError(id, -32602, "Missing params.name")
                }
                if (params.has("arguments") && !params.isNull("arguments") && params.optJSONObject("arguments") == null) {
                    return jsonRpcError(id, -32602, "Invalid params.arguments: expected JSON object")
                }
                if (params.has("_meta") && !params.isNull("_meta") && params.optJSONObject("_meta") == null) {
                    return jsonRpcError(id, -32602, "Invalid params._meta: expected JSON object")
                }
                val args = params.optJSONObject("arguments") ?: JSONObject()
                val rawMeta = params.optJSONObject("_meta")
                val cleanMeta = rawMeta?.let {
                    JSONObject().apply {
                        if (it.has("source") && !it.isNull("source")) {
                            put("source", it.optNonNullString("source", ""))
                        }
                    }
                }
                val exec = registry.execute(toolName, args, cleanMeta)
                val content = JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", exec.payload.toString())
                )
                jsonRpcResult(
                    id,
                    JSONObject()
                        .put("content", content)
                        .put("structuredContent", exec.payload)
                        .put("isError", exec.isError)
                )
            }
            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }
    }

    private fun decodeSegment(raw: String): String = try {
        URLDecoder.decode(raw, StandardCharsets.UTF_8.name()).trim()
    } catch (_: Exception) {
        raw.trim()
    }

    private fun jsonRpcResult(id: Any, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("result", result)

    private fun jsonRpcError(id: Any, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("error", JSONObject().put("code", code).put("message", message))

    private fun verifyBearer(authHeader: String?, expectedToken: String): Boolean {
        if (authHeader.isNullOrBlank() || expectedToken.isBlank()) return false
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
        val provided = authHeader.substring(prefix.length).trim()
        if (provided.isEmpty()) return false
        val sha256 = MessageDigest.getInstance("SHA-256")
        val providedHash = sha256.digest(provided.toByteArray(StandardCharsets.UTF_8))
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(expectedToken.toByteArray(StandardCharsets.UTF_8))
        return MessageDigest.isEqual(providedHash, expectedHash)
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
        val tooLarge: Boolean = false
    )

    private fun readHttpRequest(input: InputStream): HttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (headerBytes.size() < 16 * 1024) {
            val b = input.read()
            if (b == -1) return null
            headerBytes.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null

        val headerText = headerBytes.toString(StandardCharsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n")
        if (lines.isEmpty()) return null
        val requestLine = lines[0].split(" ")
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val path = requestLine[1]

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                headers[key] = value
            }
        }

        val transferEncoding = headers["transfer-encoding"]?.lowercase()
        val rawContentLength = headers["content-length"]
        if (transferEncoding != null) {
            if (rawContentLength != null) return null
            if (!transferEncoding.split(',').map { it.trim() }.contains("chunked")) return null
            val chunkedResult = readChunkedBody(input) ?: return null
            return if (chunkedResult.tooLarge) {
                HttpRequest(method, path, headers, "", tooLarge = true)
            } else {
                HttpRequest(method, path, headers, chunkedResult.body)
            }
        }

        val contentLength = if (rawContentLength == null) {
            0
        } else {
            val parsed = rawContentLength.toLongOrNull() ?: return null
            if (parsed < 0L) return null
            if (parsed > maxBodyBytes.toLong()) {
                return HttpRequest(method, path, headers, "", tooLarge = true)
            }
            parsed.toInt()
        }
        val bodyBytes = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val n = input.read(bodyBytes, offset, contentLength - offset)
            if (n <= 0) return null
            offset += n
        }
        val body = String(bodyBytes, StandardCharsets.UTF_8)
        return HttpRequest(method, path, headers, body)
    }

    private data class ChunkedBodyResult(val body: String, val tooLarge: Boolean = false)

    private fun readChunkedBody(input: InputStream): ChunkedBodyResult? {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readCrLfLine(input, 256) ?: return null
            val hexLen = sizeLine.substringBefore(';').trim()
            val chunkSize = hexLen.toIntOrNull(16) ?: return null
            if (chunkSize < 0) return null
            if (chunkSize == 0) {
                // Consume trailing headers until empty line.
                while (true) {
                    val trailer = readCrLfLine(input, 4096) ?: return null
                    if (trailer.isEmpty()) break
                }
                return ChunkedBodyResult(out.toString(StandardCharsets.UTF_8.name()))
            }
            if (out.size().toLong() + chunkSize.toLong() > maxBodyBytes.toLong()) {
                return ChunkedBodyResult("", tooLarge = true)
            }
            val buf = ByteArray(chunkSize)
            var offset = 0
            while (offset < chunkSize) {
                val n = input.read(buf, offset, chunkSize - offset)
                if (n <= 0) return null
                offset += n
            }
            out.write(buf)
            if (input.read() != '\r'.code || input.read() != '\n'.code) return null
        }
    }

    private fun readCrLfLine(input: InputStream, maxLen: Int): String? {
        val buf = ByteArrayOutputStream()
        while (buf.size() < maxLen) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\r'.code) {
                val next = input.read()
                if (next != '\n'.code) return null
                return buf.toString(StandardCharsets.ISO_8859_1.name())
            }
            buf.write(b)
        }
        return null
    }

    private fun writeEmpty(output: OutputStream, status: Int) {
        val reason = if (status == 202) "Accepted" else "No Content"
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeJson(output: OutputStream, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }
}
