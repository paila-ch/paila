package io.paila.tolino.net

import io.paila.tolino.core.EditionParser
import io.paila.tolino.core.HttpResponse
import io.paila.tolino.core.HttpTransport
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class UrlConnectionTransport(
    private val connectTimeoutMs: Int = 3_000,
    private val readTimeoutMs: Int = 10_000,
    private val maxResponseBytes: Int = EditionParser.MAX_EDITION_BYTES + 1
) : HttpTransport {

    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        val conn = openConnection(url, "GET", headers)
        return try {
            readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    override fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse {
        val conn = openConnection(url, "POST", headers)
        return try {
            conn.doOutput = true
            val payload = body.toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { os ->
                os.write(payload)
                os.flush()
            }
            readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: String, method: String, headers: Map<String, String>): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        for ((k, v) in headers) {
            conn.setRequestProperty(k, v)
        }
        return conn
    }

    private fun readResponse(conn: HttpURLConnection): HttpResponse {
        val status = conn.responseCode
        val stream: InputStream? = if (status in 200..299) {
            conn.inputStream
        } else {
            conn.errorStream
        }
        val body = if (stream != null) {
            stream.use { readLimited(it, maxResponseBytes) }
        } else {
            ByteArray(0)
        }
        val respHeaders = HashMap<String, String>()
        conn.headerFields?.forEach { (key, values) ->
            if (key != null && !values.isNullOrEmpty()) {
                respHeaders[key.lowercase()] = values.first()
            }
        }
        return HttpResponse(status, body, respHeaders)
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > limit) {
                throw IOException("Response exceeds maximum allowed size")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
