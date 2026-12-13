package io.paila.bridge.policy

import io.paila.bridge.mcp.optNonNullString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

enum class CapabilityTier(val level: Int) {
    TIER_0_AUTONOMOUS(0),
    TIER_1_BOUNDED(1),
    TIER_2_APPROVAL(2)
}

enum class ApprovalStatus {
    PENDING,
    APPROVED,
    DENIED,
    EXPIRED,
    CONSUMED
}

data class CallContext(
    val source: String = "trusted",
    val approvalId: String? = null,
    val approvalToken: String? = null,
    val activePackage: String? = null
) {
    val isUntrusted: Boolean
        get() = !source.equals("trusted", ignoreCase = true)
}

data class ApprovalRequest(
    val id: String,
    val toolName: String,
    val argsHash: String,
    val argsSummary: String,
    val reason: String,
    val source: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    @Volatile var status: ApprovalStatus = ApprovalStatus.PENDING,
    @Volatile var tokenHash: ByteArray? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("toolName", toolName)
        .put("argsHash", argsHash)
        .put("argsSummary", argsSummary)
        .put("reason", reason)
        .put("source", source)
        .put("createdAtMs", createdAtMs)
        .put("expiresAtMs", expiresAtMs)
        .put("status", status.name.lowercase())
}

sealed class PolicyDecision {
    object Allow : PolicyDecision()
    data class RequireApproval(val request: ApprovalRequest) : PolicyDecision()
    data class Deny(val reason: String) : PolicyDecision()
}

/**
 * Deterministic capability firewall enforced in native Kotlin code, never in LLM prompts.
 *
 * - Tier 0: Autonomous read-only observation.
 * - Tier 1: Bounded actions (allowed for trusted callers within allowlists/safe packages).
 * - Tier 2: Sensitive actions or any non-Tier-0 action triggered by untrusted input;
 *   requires a single-use, TTL-bound owner approval tied to exact tool + canonical args hash.
 */
class PolicyGate(
    private val approvalTtlMs: Long = 5 * 60 * 1000L,
    private val maxPendingApprovals: Int = 50,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    allowedRecipients: Set<String> = emptySet(),
    sensitivePackages: Set<String> = DEFAULT_SENSITIVE_PACKAGES,
    private val onApprovalDecided: ((ApprovalRequest) -> Unit)? = null
) {
    private val secureRandom = SecureRandom()
    private val approvals = ConcurrentHashMap<String, ApprovalRequest>()
    private val allowedRecipients = ConcurrentHashMap.newKeySet<String>().apply {
        allowedRecipients.forEach { add(normalizeRecipient(it)) }
    }
    private val sensitivePackages = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(sensitivePackages)
    }

    /** Physical mute/pause kill-switch controlled from the dedicated phone UI. */
    @Volatile
    var paused: Boolean = false

    fun setAllowedRecipients(recipients: Collection<String>) {
        allowedRecipients.clear()
        recipients.forEach { allowedRecipients.add(normalizeRecipient(it)) }
    }

    fun evaluate(
        toolName: String,
        defaultTier: CapabilityTier,
        arguments: JSONObject,
        context: CallContext
    ): PolicyDecision {
        purgeExpired()

        if (defaultTier == CapabilityTier.TIER_0_AUTONOMOUS) {
            return PolicyDecision.Allow
        }

        if (paused) {
            return PolicyDecision.Deny("PAILA is paused via physical mute switch on the dedicated phone")
        }

        val escalationReason = computeEscalationReason(toolName, defaultTier, arguments, context)
        if (escalationReason == null) {
            return PolicyDecision.Allow
        }

        val argsHash = sha256Hex(canonicalizeJson(arguments))
        val hasApprovalId = !context.approvalId.isNullOrBlank()
        val hasApprovalToken = !context.approvalToken.isNullOrBlank()
        if (hasApprovalId != hasApprovalToken) {
            return PolicyDecision.Deny("Both approvalId and approvalToken are required")
        }
        if (hasApprovalId && hasApprovalToken) {
            return verifyAndConsumeApproval(
                approvalId = context.approvalId!!,
                approvalToken = context.approvalToken!!,
                toolName = toolName,
                argsHash = argsHash
            )
        }

        val pendingCount = approvals.values.count { it.status == ApprovalStatus.PENDING }
        if (pendingCount >= maxPendingApprovals) {
            return PolicyDecision.Deny("Too many pending owner approvals ($maxPendingApprovals limit reached)")
        }

        val now = clockMs()
        val request = ApprovalRequest(
            id = "apr_${randomUrlToken(12)}",
            toolName = toolName,
            argsHash = argsHash,
            argsSummary = summarizeArgs(arguments),
            reason = escalationReason,
            source = context.source,
            createdAtMs = now,
            expiresAtMs = now + approvalTtlMs
        )
        approvals[request.id] = request
        return PolicyDecision.RequireApproval(request)
    }

    /**
     * Owner decision endpoint (invoked by local UI or authenticated with the separate owner token).
     * Returns the single-use approval token when approved, or null when denied/invalid.
     */
    fun decide(approvalId: String, approve: Boolean): Pair<ApprovalRequest?, String?> {
        purgeExpired()
        val req = approvals[approvalId] ?: return null to null
        var changed = false
        val outcome = synchronized(req) {
            if (req.status != ApprovalStatus.PENDING) {
                req to null
            } else if (clockMs() > req.expiresAtMs) {
                req.status = ApprovalStatus.EXPIRED
                changed = true
                req to null
            } else if (approve) {
                val rawToken = "pat_${randomUrlToken(24)}"
                req.tokenHash = sha256Bytes(rawToken)
                req.status = ApprovalStatus.APPROVED
                changed = true
                req to rawToken
            } else {
                req.status = ApprovalStatus.DENIED
                changed = true
                req to null
            }
        }
        if (changed) {
            try {
                onApprovalDecided?.invoke(req)
            } catch (_: Exception) {
            }
        }
        return outcome
    }

    fun listApprovals(onlyPending: Boolean = false): List<ApprovalRequest> {
        purgeExpired()
        return approvals.values
            .filter { !onlyPending || it.status == ApprovalStatus.PENDING }
            .sortedByDescending { it.createdAtMs }
    }

    private fun verifyAndConsumeApproval(
        approvalId: String,
        approvalToken: String,
        toolName: String,
        argsHash: String
    ): PolicyDecision {
        val req = approvals[approvalId] ?: return PolicyDecision.Deny("Unknown approvalId")
        synchronized(req) {
            if (clockMs() > req.expiresAtMs) {
                req.status = ApprovalStatus.EXPIRED
                return PolicyDecision.Deny("Approval expired")
            }
            if (req.status != ApprovalStatus.APPROVED) {
                return PolicyDecision.Deny("Approval is not in APPROVED state (${req.status.name.lowercase()})")
            }
            if (req.toolName != toolName || req.argsHash != argsHash) {
                return PolicyDecision.Deny("Approval scope mismatch (tool or arguments changed)")
            }
            val expectedHash = req.tokenHash ?: return PolicyDecision.Deny("Approval token missing")
            val providedHash = sha256Bytes(approvalToken)
            if (!MessageDigest.isEqual(expectedHash, providedHash)) {
                return PolicyDecision.Deny("Invalid approvalToken")
            }
            req.status = ApprovalStatus.CONSUMED
            req.tokenHash = null
            return PolicyDecision.Allow
        }
    }

    private fun computeEscalationReason(
        toolName: String,
        defaultTier: CapabilityTier,
        arguments: JSONObject,
        context: CallContext
    ): String? {
        if (context.isUntrusted) {
            return "Untrusted input source '${context.source}' cannot invoke $toolName without owner approval"
        }
        if (defaultTier == CapabilityTier.TIER_2_APPROVAL) {
            return "Tool $toolName is Tier 2 and requires explicit owner approval"
        }
        when (toolName) {
            "phone.sms_send" -> {
                val recipient = normalizeRecipient(arguments.optNonNullString("to", ""))
                if (recipient.isEmpty() || !allowedRecipients.contains(recipient)) {
                    return "SMS recipient '$recipient' is not in PAILA's own-contact allowlist"
                }
            }
            "phone.ui_act" -> {
                val activePkg = context.activePackage?.trim().orEmpty()
                val argPkg = arguments.optNonNullString("packageName", "").trim()
                if (activePkg.isBlank()) {
                    return "UI automation on '${argPkg.ifBlank { "unknown package" }}' without verified active window requires owner approval"
                }
                if (isSensitivePackage(activePkg)) {
                    return "UI automation on '$activePkg' requires owner approval"
                }
                if (argPkg.isNotBlank() && (!argPkg.equals(activePkg, ignoreCase = true) || isSensitivePackage(argPkg))) {
                    return "UI automation package mismatch ('$argPkg' vs active '$activePkg') requires owner approval"
                }
            }
            "phone.notify_reply" -> {
                val pkg = arguments.optNonNullString("packageName", "").trim()
                if (pkg.isBlank() || isSensitivePackage(pkg)) {
                    return "Replying to notification from '${pkg.ifBlank { "unknown package" }}' requires owner approval"
                }
            }
        }
        return null
    }

    private fun isSensitivePackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return sensitivePackages.any { lower == it || lower.startsWith("$it.") } ||
            lower.contains("permissioncontroller") ||
            lower.contains("bank") ||
            lower.contains("wallet") ||
            lower.contains("twint") ||
            lower.contains("postfinance") ||
            lower.contains("revolut") ||
            lower.contains("paypal") ||
            lower.contains("authenticator") ||
            lower.contains("bitwarden") ||
            lower.contains("1password") ||
            lower.contains("keepass")
    }

    private fun purgeExpired() {
        val now = clockMs()
        val iterator = approvals.entries.iterator()
        while (iterator.hasNext()) {
            val req = iterator.next().value
            synchronized(req) {
                if ((req.status == ApprovalStatus.PENDING || req.status == ApprovalStatus.APPROVED) && now > req.expiresAtMs) {
                    req.status = ApprovalStatus.EXPIRED
                    req.tokenHash = null
                }
                if (now - req.createdAtMs > approvalTtlMs * 6) {
                    iterator.remove()
                }
            }
        }
    }

    private fun randomUrlToken(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Display-only summary for the owner's approval card (the binding check uses [ApprovalRequest.argsHash]).
     * Long string values are shortened first so short identifying fields such as an SMS recipient
     * survive even when another value (e.g. a long message body) sorts before them.
     */
    private fun summarizeArgs(arguments: JSONObject): String {
        val raw = canonicalizeJson(arguments)
        if (raw.length <= MAX_SUMMARY_CHARS) return raw
        val compact = canonicalizeJson(shortenStrings(arguments))
        return if (compact.length <= MAX_SUMMARY_CHARS) compact else compact.substring(0, MAX_SUMMARY_CHARS - 3) + "..."
    }

    private fun shortenStrings(value: Any?): Any? = when (value) {
        is JSONObject -> JSONObject().also { out ->
            value.keys().forEach { key -> out.put(key, shortenStrings(value.opt(key))) }
        }
        is JSONArray -> JSONArray().also { out ->
            for (i in 0 until value.length()) out.put(shortenStrings(value.opt(i)))
        }
        is String -> if (value.length <= MAX_SUMMARY_VALUE_CHARS) value else value.take(MAX_SUMMARY_VALUE_CHARS - 3) + "..."
        else -> value
    }

    companion object {
        private const val MAX_SUMMARY_CHARS = 200
        private const val MAX_SUMMARY_VALUE_CHARS = 60

        val DEFAULT_SENSITIVE_PACKAGES = setOf(
            "com.android.settings",
            "com.android.systemui",
            "com.android.vending",
            "com.google.android.gms",
            "com.google.android.apps.walletnfcrel",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller",
            "io.paila.bridge"
        )

        fun normalizeRecipient(raw: String): String =
            raw.trim().replace(Regex("[\\s\\-().]"), "")

        fun canonicalizeJson(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> {
                val keys = value.keys().asSequence().toList().sorted()
                keys.joinToString(prefix = "{", postfix = "}") { k ->
                    "${JSONObject.quote(k)}:${canonicalizeJson(value.opt(k))}"
                }
            }
            is JSONArray -> {
                (0 until value.length()).joinToString(prefix = "[", postfix = "]") { i ->
                    canonicalizeJson(value.opt(i))
                }
            }
            is String -> JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> JSONObject.quote(value.toString())
        }

        fun sha256Bytes(input: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))

        fun sha256Hex(input: String): String =
            sha256Bytes(input).joinToString("") { "%02x".format(it) }
    }
}
