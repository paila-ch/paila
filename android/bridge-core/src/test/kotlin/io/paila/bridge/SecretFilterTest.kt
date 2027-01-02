package io.paila.bridge

import io.paila.bridge.policy.SecretFilter
import io.paila.bridge.policy.containsSecret
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretFilterTest {

    @Test
    fun containsSecretDetectsNonEmptySecretsAndIgnoresEmpty() {
        val secrets = listOf("bridge_secret_abc", "owner_secret_xyz", "")
        assertTrue(SecretFilter.containsSecret("bridge_secret_abc", secrets))
        assertTrue(containsSecret("copied token: owner_secret_xyz!", secrets))
        assertFalse(SecretFilter.containsSecret("hello world", secrets))
        assertFalse(SecretFilter.containsSecret("", secrets))
        assertFalse(SecretFilter.containsSecret("anything", emptyList()))
    }
}
