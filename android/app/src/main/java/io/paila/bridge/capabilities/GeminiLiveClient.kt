package io.paila.bridge.capabilities

import io.paila.bridge.voice.CancelTaskRequest
import io.paila.bridge.voice.GeminiLiveProtocol
import io.paila.bridge.voice.GeminiLiveServerEvent
import io.paila.bridge.voice.HandOffRequest
import io.paila.bridge.voice.SteerTaskRequest
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Lightweight zero-dependency RFC 6455 WebSocket client for Direct Gemini Live 4
 * (`BidiGenerateContent` / `BidiGenerateContentConstrained`) with `hand_off_to_brain` support.
 *
 * Never embeds or hardcodes any API key: callers pass either a Brain-minted ephemeral token
 * (`POST /voice/live/token`) or an optional caregiver-stored restricted key.
 */
class GeminiLiveClient(
    private val listener: Listener
) {
    sealed class AuthMode {
        /** Preferred: short-lived token minted by Brain (`POST /voice/live/token`). */
        data class EphemeralToken(
            val token: String,
            val wsUrl: String = DEFAULT_CONSTRAINED_WS_URL
        ) : AuthMode()

        /** Optional fallback: caregiver-entered restricted Gemini key stored on device. */
        data class RestrictedApiKey(
            val apiKey: String,
            val wsUrl: String = DEFAULT_API_KEY_WS_URL
        ) : AuthMode()
    }

    interface Listener {
        fun onReady() {}
        fun onInputTranscript(delta: String) {}
        fun onOutputTranscript(delta: String) {}
        fun onAudioChunk(pcmBytes: ByteArray, sampleRateHz: Int) {}
        fun onHandOffToBrain(request: HandOffRequest) {}
        fun onCancelTask(request: CancelTaskRequest) {}
        fun onSteerTask(request: SteerTaskRequest) {}
        fun onToolCallCancellation(ids: List<String>) {}
        fun onInterrupted() {}
        fun onTurnComplete() {}
        fun onClosed(fallbackNeeded: Boolean, reason: String = "") {}
    }

    companion object {
        const val DEFAULT_CONSTRAINED_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained"
        const val DEFAULT_API_KEY_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_FRAME_BYTES = 4 * 1024 * 1024

        fun parseToolCall(rawJson: String): List<HandOffRequest> =
            GeminiLiveProtocol.parseToolCall(rawJson)

        fun parseToolCall(json: JSONObject): List<HandOffRequest> =
            GeminiLiveProtocol.parseToolCall(json)
    }

    private val random = SecureRandom()
    private val writeLock = Any()
    // Callers live on the UI thread, where Android forbids socket writes: send and close off-thread, in order.
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "paila-gemini-live-writer").apply { isDaemon = true }
    }
    private val started = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val closedNotified = AtomicBoolean(false)

    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var workerThread: Thread? = null
    @Volatile private var activeSecret: String = ""

    fun isConnected(): Boolean = started.get() && !closed.get() && socket?.isClosed == false

    fun isReady(): Boolean = ready.get() && !closed.get()

    /**
     * Connects asynchronously on a daemon thread and sends the initial `BidiGenerateContent` setup frame.
     */
    fun connect(
        auth: AuthMode,
        model: String = GeminiLiveProtocol.DEFAULT_MODEL,
        systemInstruction: String = "",
        voiceName: String = "Aoede",
        includeBrainHandoff: Boolean = true,
        customToolDeclaration: JSONObject? = null
    ) {
        if (!started.compareAndSet(false, true)) return
        val setupPayload = GeminiLiveProtocol.buildSetupMessage(
            model = model,
            systemInstruction = systemInstruction,
            voiceName = voiceName,
            includeBrainHandoff = includeBrainHandoff,
            customToolDeclaration = customToolDeclaration
        ).toString()

        val thread = Thread({
            runSession(auth, setupPayload)
        }, "paila-gemini-live").apply { isDaemon = true }
        workerThread = thread
        thread.start()
    }

    fun sendAudioPcm(pcm16Bytes: ByteArray, sampleRateHz: Int = GeminiLiveProtocol.DEFAULT_INPUT_SAMPLE_RATE_HZ): Boolean {
        if (!isReady() || pcm16Bytes.isEmpty()) return false
        return sendTextFrame(GeminiLiveProtocol.buildAudioChunkMessage(pcm16Bytes, sampleRateHz).toString())
    }

    fun sendAudioStreamEnd(): Boolean {
        if (!isReady()) return false
        return sendTextFrame(GeminiLiveProtocol.buildAudioStreamEndMessage().toString())
    }

    fun sendTextTurn(text: String): Boolean {
        val clean = text.trim()
        if (!isReady() || clean.isEmpty()) return false
        return sendTextFrame(GeminiLiveProtocol.buildTextTurnMessage(clean).toString())
    }

    fun sendToolResponse(callId: String, responseText: String, ok: Boolean = true): Boolean {
        if (!isReady()) return false
        return sendTextFrame(GeminiLiveProtocol.buildToolResponseMessage(callId, responseText, ok).toString())
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready.set(false)
        val out = output
        val sock = socket
        try {
            writer.execute {
                if (out != null) {
                    try {
                        synchronized(writeLock) {
                            writeClientFrame(out, opcode = 0x08, payload = byteArrayOf(0x03, 0xE8.toByte()))
                        }
                    } catch (_: Exception) {
                    }
                }
                closeQuietly(sock)
            }
        } catch (_: RejectedExecutionException) {
            // Session already ended and closed its socket.
        }
        writer.shutdown()
        socket = null
        output = null
        notifyClosedOnce(fallbackNeeded = false, reason = "closed")
    }

    private fun runSession(auth: AuthMode, setupPayload: String) {
        var fallbackNeeded = true
        var closeReason = "Connection closed"
        try {
            val wsUrl: String
            val authHeaderName: String
            val authHeaderValue: String
            when (auth) {
                is AuthMode.EphemeralToken -> {
                    wsUrl = auth.wsUrl.trim()
                    val tok = auth.token.trim()
                    if (tok.isEmpty()) {
                        closeReason = "Empty ephemeral token"
                        return
                    }
                    if (containsCrLf(tok)) {
                        closeReason = "Invalid ephemeral token"
                        return
                    }
                    activeSecret = tok
                    authHeaderName = "Authorization"
                    authHeaderValue = "Token $tok"
                }
                is AuthMode.RestrictedApiKey -> {
                    wsUrl = auth.wsUrl.trim()
                    val key = auth.apiKey.trim()
                    if (key.isEmpty()) {
                        closeReason = "Empty restricted key"
                        return
                    }
                    if (containsCrLf(key)) {
                        closeReason = "Invalid restricted key"
                        return
                    }
                    activeSecret = key
                    authHeaderName = "x-goog-api-key"
                    authHeaderValue = key
                }
            }

            val uri = URI(wsUrl)
            val scheme = uri.scheme?.lowercase().orEmpty()
            val isTls = when (scheme) {
                "wss", "https" -> true
                "ws", "http" -> false
                else -> throw IllegalArgumentException("Unsupported WebSocket scheme")
            }
            val host = uri.host?.takeIf { it.isNotBlank() && !containsCrLf(it) }
                ?: throw IllegalArgumentException("Missing WebSocket host")
            val port = if (uri.port > 0) uri.port else if (isTls) 443 else 80
            val pathAndQuery = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) {
                    append('?').append(uri.rawQuery)
                }
            }
            if (containsCrLf(pathAndQuery)) {
                throw IllegalArgumentException("Invalid WebSocket request target")
            }

            val sock = openSocket(host, port, isTls)
            if (closed.get()) {
                sock.close()
                return
            }
            socket = sock
            val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
            val out = sock.getOutputStream()
            output = out

            performHandshake(input, out, host, port, isTls, pathAndQuery, authHeaderName, authHeaderValue)

            synchronized(writeLock) {
                writeClientFrame(out, opcode = 0x01, payload = setupPayload.toByteArray(StandardCharsets.UTF_8))
            }

            readLoop(input, out)
            fallbackNeeded = !ready.get() && !closed.get()
            closeReason = if (ready.get()) "Remote closed" else "Closed before setupComplete"
        } catch (e: Exception) {
            if (!closed.get()) {
                fallbackNeeded = !ready.get()
                closeReason = scrubSecret(e.message ?: e.javaClass.simpleName)
            } else {
                fallbackNeeded = false
                closeReason = "closed"
            }
        } finally {
            ready.set(false)
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = null
            output = null
            writer.shutdown()
            notifyClosedOnce(fallbackNeeded = if (closed.get()) false else fallbackNeeded, reason = closeReason)
        }
    }

    private fun containsCrLf(value: String): Boolean = value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0

    private fun openSocket(host: String, port: Int, isTls: Boolean): Socket {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            raw.tcpNoDelay = true
            // Stays armed until setupComplete so a silent server still triggers the fallback.
            raw.soTimeout = CONNECT_TIMEOUT_MS
            if (!isTls) return raw
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
            ssl.soTimeout = CONNECT_TIMEOUT_MS
            ssl.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                throw IllegalStateException("TLS hostname verification failed")
            }
            return ssl
        } catch (e: Exception) {
            closeQuietly(raw)
            throw e
        }
    }

    private fun closeQuietly(sock: Socket?) {
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }

    private fun performHandshake(
        input: InputStream,
        out: OutputStream,
        host: String,
        port: Int,
        isTls: Boolean,
        pathAndQuery: String,
        authHeaderName: String,
        authHeaderValue: String
    ) {
        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val wsKey = Base64.getEncoder().encodeToString(keyBytes)
        val expectedAccept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest("$wsKey$WS_GUID".toByteArray(StandardCharsets.UTF_8))
        )
        val defaultPort = if (isTls) 443 else 80
        val hostHeader = if (port == defaultPort) host else "$host:$port"

        val request = buildString {
            append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append(authHeaderName).append(": ").append(authHeaderValue).append("\r\n")
            append("\r\n")
        }
        out.write(request.toByteArray(StandardCharsets.UTF_8))
        out.flush()

        val statusLine = readAsciiLine(input) ?: throw EOFException("Empty WebSocket handshake response")
        if (!statusLine.startsWith("HTTP/1.1 101") && !statusLine.startsWith("HTTP/1.0 101")) {
            throw IllegalStateException("WebSocket upgrade rejected: $statusLine")
        }
        var acceptHeader = ""
        while (true) {
            val line = readAsciiLine(input) ?: throw EOFException("Truncated WebSocket handshake headers")
            if (line.isEmpty()) break
            val sep = line.indexOf(':')
            if (sep > 0) {
                val name = line.substring(0, sep).trim().lowercase()
                if (name == "sec-websocket-accept") {
                    acceptHeader = line.substring(sep + 1).trim()
                }
            }
        }
        if (acceptHeader != expectedAccept) {
            throw IllegalStateException("Invalid Sec-WebSocket-Accept header")
        }
    }

    private fun readLoop(input: InputStream, out: OutputStream) {
        var fragmentOpcode = -1
        val fragmentBuf = ByteArrayOutputStream()

        while (!closed.get()) {
            val b0 = input.read()
            if (b0 == -1) break
            val b1 = input.read()
            if (b1 == -1) break

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()

            if (length == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi == -1 || lo == -1) break
                length = ((hi shl 8) or lo).toLong()
            } else if (length == 127L) {
                var acc = 0L
                for (i in 0 until 8) {
                    val v = input.read()
                    if (v == -1) return
                    acc = (acc shl 8) or (v.toLong() and 0xFFL)
                }
                length = acc
            }

            if (length < 0L || length > MAX_FRAME_BYTES.toLong()) {
                throw IllegalStateException("WebSocket frame exceeds limit")
            }

            val maskKey = if (masked) {
                val m = ByteArray(4)
                readFully(input, m)
                m
            } else {
                null
            }

            val payload = ByteArray(length.toInt())
            if (payload.isNotEmpty()) {
                readFully(input, payload)
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }
            }

            when (opcode) {
                0x08 -> break // Close frame
                0x09 -> { // Ping -> Pong
                    try {
                        synchronized(writeLock) {
                            writeClientFrame(out, opcode = 0x0A, payload = payload)
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
                0x0A -> { /* Pong */ }
                0x01, 0x02 -> {
                    if (fin) {
                        handlePayload(payload)
                    } else {
                        fragmentOpcode = opcode
                        fragmentBuf.reset()
                        fragmentBuf.write(payload)
                    }
                }
                0x00 -> {
                    if (fragmentOpcode == -1) continue
                    if (fragmentBuf.size() + payload.size > MAX_FRAME_BYTES) {
                        throw IllegalStateException("Fragmented WebSocket message exceeds limit")
                    }
                    fragmentBuf.write(payload)
                    if (fin) {
                        val assembled = fragmentBuf.toByteArray()
                        fragmentBuf.reset()
                        fragmentOpcode = -1
                        handlePayload(assembled)
                    }
                }
            }
        }
    }

    private fun handlePayload(payload: ByteArray) {
        if (payload.isEmpty() || closed.get()) return
        val text = String(payload, StandardCharsets.UTF_8)
        val events = GeminiLiveProtocol.parseServerMessage(text)
        for (ev in events) {
            if (closed.get()) return
            when (ev) {
                is GeminiLiveServerEvent.SetupComplete -> {
                    if (ready.compareAndSet(false, true)) {
                        socket?.soTimeout = 0
                        safeCallback { listener.onReady() }
                    }
                }
                is GeminiLiveServerEvent.InputTranscript -> safeCallback { listener.onInputTranscript(ev.text) }
                is GeminiLiveServerEvent.OutputTranscript -> safeCallback { listener.onOutputTranscript(ev.text) }
                is GeminiLiveServerEvent.AudioChunk -> safeCallback { listener.onAudioChunk(ev.pcmBytes, ev.sampleRateHz) }
                is GeminiLiveServerEvent.HandOff -> safeCallback { listener.onHandOffToBrain(ev.request) }
                is GeminiLiveServerEvent.CancelTask -> safeCallback { listener.onCancelTask(ev.request) }
                is GeminiLiveServerEvent.SteerTask -> safeCallback { listener.onSteerTask(ev.request) }
                is GeminiLiveServerEvent.ToolCallCancellation -> safeCallback { listener.onToolCallCancellation(ev.ids) }
                is GeminiLiveServerEvent.Interrupted -> safeCallback { listener.onInterrupted() }
                is GeminiLiveServerEvent.TurnComplete -> safeCallback { listener.onTurnComplete() }
            }
        }
    }

    /** Queues a frame; returns false when the session is gone. A failed write ends the session via the read loop. */
    private fun sendTextFrame(text: String): Boolean {
        val out = output ?: return false
        val sock = socket
        if (closed.get()) return false
        return try {
            writer.execute {
                if (closed.get()) return@execute
                try {
                    synchronized(writeLock) {
                        writeClientFrame(out, opcode = 0x01, payload = text.toByteArray(StandardCharsets.UTF_8))
                    }
                } catch (_: Exception) {
                    closeQuietly(sock)
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private fun writeClientFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4)
        random.nextBytes(mask)
        val len = payload.size
        val header = when {
            len < 126 -> byteArrayOf((0x80 or (opcode and 0x0F)).toByte(), (0x80 or len).toByte())
            len <= 0xFFFF -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                (0x80 or 126).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> {
                val l = len.toLong()
                byteArrayOf(
                    (0x80 or (opcode and 0x0F)).toByte(),
                    (0x80 or 127).toByte(),
                    ((l ushr 56) and 0xFF).toByte(),
                    ((l ushr 48) and 0xFF).toByte(),
                    ((l ushr 40) and 0xFF).toByte(),
                    ((l ushr 32) and 0xFF).toByte(),
                    ((l ushr 24) and 0xFF).toByte(),
                    ((l ushr 16) and 0xFF).toByte(),
                    ((l ushr 8) and 0xFF).toByte(),
                    (l and 0xFF).toByte()
                )
            }
        }
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        out.write(header)
        out.write(mask)
        if (masked.isNotEmpty()) out.write(masked)
        out.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val c = input.read()
            if (c == -1) {
                return if (buf.size() == 0) null else buf.toString(StandardCharsets.ISO_8859_1.name())
            }
            if (c == '\n'.code) {
                val bytes = buf.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, StandardCharsets.ISO_8859_1)
            }
            if (buf.size() > 8192) throw IllegalStateException("Handshake header line too long")
            buf.write(c)
        }
    }

    private fun readFully(input: InputStream, dst: ByteArray) {
        var offset = 0
        while (offset < dst.size) {
            val n = input.read(dst, offset, dst.size - offset)
            if (n == -1) throw EOFException("Unexpected end of WebSocket stream")
            offset += n
        }
    }

    private fun scrubSecret(text: String): String {
        val secret = activeSecret
        if (secret.isEmpty()) return text
        return text.replace(secret, "[REDACTED]")
    }

    private fun safeCallback(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    private fun notifyClosedOnce(fallbackNeeded: Boolean, reason: String) {
        if (closedNotified.compareAndSet(false, true)) {
            safeCallback { listener.onClosed(fallbackNeeded, scrubSecret(reason)) }
        }
    }
}
