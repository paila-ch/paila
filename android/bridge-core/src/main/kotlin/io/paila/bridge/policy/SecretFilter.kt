package io.paila.bridge.policy

fun containsSecret(text: String, secrets: Collection<String>): Boolean {
    if (text.isEmpty()) return false
    return secrets.any { secret ->
        secret.isNotEmpty() && text.contains(secret)
    }
}

object SecretFilter {
    fun containsSecret(text: String, secrets: Collection<String>): Boolean =
        io.paila.bridge.policy.containsSecret(text, secrets)
}
