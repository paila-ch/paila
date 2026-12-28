package io.paila.tolino.core

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

fun interface ServerDiscoverer {
    fun discover(token: String): String?
}

object DiscoveryProtocol {
    const val DEFAULT_PORT = 8782
    private const val PROBE_PREFIX = "PAILA_TOLINO_DISCOVER:"
    private const val PROOF_PREFIX = "paila-tolino-discover:"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun generateNonce(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return toHex(bytes)
    }

    fun buildProbe(nonce: String): ByteArray =
        (PROBE_PREFIX + nonce).toByteArray(StandardCharsets.UTF_8)

    fun expectedProof(token: String, nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal((PROOF_PREFIX + nonce).toByteArray(StandardCharsets.UTF_8))
        return toHex(digest)
    }

    /**
     * Verifies a UDP discovery reply against [expectedNonce] and [token].
     * Returns the normalized `http://<senderIp>:<port>` URL if authentic and valid, else null.
     */
    fun verifyReply(raw: ByteArray, senderIp: String, expectedNonce: String, token: String): String? {
        if (raw.isEmpty() || raw.size > 512 || token.isBlank() || expectedNonce.isBlank()) return null
        val obj = try {
            JSONObject(String(raw, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        if (obj.optInt("v", -1) != 1) return null
        val port = obj.optInt("port", -1)
        if (port !in 1..65535) return null
        val replyNonce = obj.optString("nonce", "")
        if (replyNonce != expectedNonce) return null
        val proof = obj.optString("proof", "").lowercase()
        if (proof.length != 64) return null

        val expected = expectedProof(token, expectedNonce)
        if (!MessageDigest.isEqual(
                proof.toByteArray(StandardCharsets.UTF_8),
                expected.toByteArray(StandardCharsets.UTF_8)
            )
        ) {
            return null
        }

        return when (val res = ServerUrl.validate("http://$senderIp:$port")) {
            is ServerUrl.ValidationResult.Ok -> res.normalized
            is ServerUrl.ValidationResult.Error -> null
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
