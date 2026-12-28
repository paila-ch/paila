package io.paila.tolino.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class DiscoveryProtocolTest {

    private val token = "t".repeat(40)
    private val nonce = "0123456789abcdef0123456789abcdef"

    @Test
    fun generatesValidHexNonceAndProbe() {
        val generated = DiscoveryProtocol.generateNonce()
        assertEquals(32, generated.length)
        assertTrue(generated.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(
            "PAILA_TOLINO_DISCOVER:$nonce",
            String(DiscoveryProtocol.buildProbe(nonce), StandardCharsets.UTF_8)
        )
    }

    @Test
    fun verifiesAuthenticReplyAndNormalizesUrl() {
        val proof = DiscoveryProtocol.expectedProof(token, nonce)
        val payload = """{"v":1,"port":8782,"nonce":"$nonce","proof":"$proof"}"""
            .toByteArray(StandardCharsets.UTF_8)

        assertEquals(
            "http://192.168.0.193:8782",
            DiscoveryProtocol.verifyReply(payload, "192.168.0.193", nonce, token)
        )
    }

    @Test
    fun rejectsWrongTokenWrongNonceTamperedProofOrPublicIp() {
        val proof = DiscoveryProtocol.expectedProof(token, nonce)
        val validPayload = """{"v":1,"port":8782,"nonce":"$nonce","proof":"$proof"}"""
            .toByteArray(StandardCharsets.UTF_8)

        // Wrong token
        assertNull(DiscoveryProtocol.verifyReply(validPayload, "192.168.0.193", nonce, "x".repeat(40)))
        // Wrong nonce
        assertNull(DiscoveryProtocol.verifyReply(validPayload, "192.168.0.193", "f".repeat(32), token))
        // Public IP (not RFC1918)
        assertNull(DiscoveryProtocol.verifyReply(validPayload, "8.8.8.8", nonce, token))
        // Wrong version
        val badVer = """{"v":2,"port":8782,"nonce":"$nonce","proof":"$proof"}"""
            .toByteArray(StandardCharsets.UTF_8)
        assertNull(DiscoveryProtocol.verifyReply(badVer, "192.168.0.193", nonce, token))
        // Invalid port
        val badPort = """{"v":1,"port":0,"nonce":"$nonce","proof":"$proof"}"""
            .toByteArray(StandardCharsets.UTF_8)
        assertNull(DiscoveryProtocol.verifyReply(badPort, "192.168.0.193", nonce, token))
        // Tampered proof
        val tampered = """{"v":1,"port":8782,"nonce":"$nonce","proof":"${"0".repeat(64)}"}"""
            .toByteArray(StandardCharsets.UTF_8)
        assertNull(DiscoveryProtocol.verifyReply(tampered, "192.168.0.193", nonce, token))
        // Malformed JSON
        assertNull(DiscoveryProtocol.verifyReply("{bad".toByteArray(StandardCharsets.UTF_8), "192.168.0.193", nonce, token))
    }
}
