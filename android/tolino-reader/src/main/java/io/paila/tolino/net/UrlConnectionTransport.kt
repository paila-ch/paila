package io.paila.tolino.net

import io.paila.tolino.core.EditionParser
import io.paila.tolino.core.FileTransport
import io.paila.tolino.core.HttpResponse
import io.paila.tolino.core.HttpTransport
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class UrlConnectionTransport(
    private val connectTimeoutMs: Int = 3_000,
    private val readTimeoutMs: Int = 10_000,
    private val maxResponseBytes: Int = EditionParser.MAX_EDITION_BYTES + 1
) : HttpTransport, FileTransport {

    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        val conn = openConnection(url, "GET", headers)
        return try {
            readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    override fun postJson(url: String, headers: Map<String, String>, json: String): HttpResponse {
        val conn = openConnection(url, "POST", headers + ("Content-Type" to "application/json"))
        return try {
            val body = json.toByteArray()
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    override fun download(url: String, headers: Map<String, String>, dest: File, maxBytes: Long): HttpResponse {
        val conn = openConnection(url, "GET", headers)
        try {
            if (conn.responseCode != 200) return readResponse(conn)
            val expected = conn.contentLengthLong
            if (expected > maxBytes) throw IOException("Download exceeds maximum allowed size")
            var total = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) throw IOException("Download exceeds maximum allowed size")
                        out.write(buf, 0, read)
                    }
                    out.fd.sync()
                }
            }
            if (total == 0L || (expected >= 0L && total != expected)) throw IOException("Truncated download")
            return HttpResponse(200, ByteArray(0), headerMap(conn))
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
        return HttpResponse(status, body, headerMap(conn))
    }

    private fun headerMap(conn: HttpURLConnection): Map<String, String> {
        val out = HashMap<String, String>()
        conn.headerFields?.forEach { (key, values) ->
            if (key != null && !values.isNullOrEmpty()) out[key.lowercase()] = values.first()
        }
        return out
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
