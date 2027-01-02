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
    EXECUTING,
    EXECUTED,
    FAILED,
    DENIED,
    EXPIRED
}

enum class ApprovalExecutor {
    BRIDGE,
    BRAIN
}

data class CallContext(
    val source: String = "trusted",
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
    val executor: ApprovalExecutor = ApprovalExecutor.BRIDGE,
    private val canonicalArgsJson: String = "{}",
    @Volatile var status: ApprovalStatus = ApprovalStatus.PENDING,
    @Volatile var decidedAtMs: Long? = null,
    @Volatile var completedAtMs: Long? = null,
    @Volatile var result: JSONObject? = null
) {
    fun argumentsCopy(): JSONObject = JSONObject(canonicalArgsJson)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("toolName", toolName)
        .put("argsHash", argsHash)
        .put("argsSummary", argsSummary)
        .put("reason", reason)
        .put("source", source)
        .put("executor", executor.name.lowercase())
        .put("createdAtMs", createdAtMs)
        .put("expiresAtMs", expiresAtMs)
        .put("status", status.name.lowercase())
        .apply {
            if (decidedAtMs != null) put("decidedAtMs", decidedAtMs)
        }

    fun toDetailJson(): JSONObject = toJson().apply {
        if (result != null) put("result", JSONObject(result.toString()))
    }
}

sealed class DecisionOutcome {
    data class Execute(val request: ApprovalRequest) : DecisionOutcome()
    data class AwaitingBrain(val request: ApprovalRequest) : DecisionOutcome()
    data class Denied(val request: ApprovalRequest) : DecisionOutcome()
    data class AlreadyDecided(val request: ApprovalRequest) : DecisionOutcome()
    object Paused : DecisionOutcome()
    object NotFound : DecisionOutcome()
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
 *   requires owner approval bound to exact tool + canonical args stored in native memory.
 */
class PolicyGate(
    private val approvalTtlMs: Long = 5 * 60 * 1000L,
    private val approvedClaimTtlMs: Long = 60 * 1000L,
    private val finishedRetentionMs: Long = 30 * 60 * 1000L,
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

        if (toolName == "phone.ui_act") {
            val activePkg = context.activePackage?.trim().orEmpty()
            val argPkg = arguments.optNonNullString("packageName", "").trim()
            if (activePkg.isBlank() ||
                activePkg.equals(BRIDGE_PACKAGE, ignoreCase = true) ||
                argPkg.equals(BRIDGE_PACKAGE, ignoreCase = true)
            ) {
                return PolicyDecision.Deny("UI automation requires an active non-PAILA app window")
            }
        }

        val escalationReason = computeEscalationReason(toolName, defaultTier, arguments, context)
        if (escalationReason == null) {
            return PolicyDecision.Allow
        }

        val pendingCount = approvals.values.count { it.status == ApprovalStatus.PENDING }
        if (pendingCount >= maxPendingApprovals) {
            return PolicyDecision.Deny("Too many pending owner approvals ($maxPendingApprovals limit reached)")
        }

        val canonicalArgs = canonicalizeJson(arguments)
        val argsHash = sha256Hex(canonicalArgs)
        val now = clockMs()
        val request = ApprovalRequest(
            id = "apr_${randomUrlToken(12)}",
            toolName = toolName,
            argsHash = argsHash,
            argsSummary = summarizeArgs(arguments),
            reason = escalationReason,
            source = context.source,
            createdAtMs = now,
            expiresAtMs = now + approvalTtlMs,
            executor = ApprovalExecutor.BRIDGE,
            canonicalArgsJson = canonicalArgs
        )
        approvals[request.id] = request
        return PolicyDecision.RequireApproval(request)
    }

    fun requestExternal(toolName: String, arguments: JSONObject, source: String): PolicyDecision {
        purgeExpired()

        if (paused) {
            return PolicyDecision.Deny("PAILA is paused via physical mute switch on the dedicated phone")
        }
        if (toolName !in EXTERNAL_APPROVAL_TOOLS) {
            return PolicyDecision.Deny("Unsupported external approval tool: $toolName")
        }
        val pendingCount = approvals.values.count { it.status == ApprovalStatus.PENDING }
        if (pendingCount >= maxPendingApprovals) {
            return PolicyDecision.Deny("Too many pending owner approvals ($maxPendingApprovals limit reached)")
        }

        val cleanSource = source.trim().ifEmpty { "untrusted" }
        val canonicalArgs = canonicalizeJson(arguments)
        val argsHash = sha256Hex(canonicalArgs)
        val now = clockMs()
        val reason = if (!cleanSource.equals("trusted", ignoreCase = true)) {
            "Untrusted input source '$cleanSource' cannot invoke $toolName without owner approval"
        } else {
            "Action $toolName requires explicit owner approval"
        }
        val request = ApprovalRequest(
            id = "apr_${randomUrlToken(12)}",
            toolName = toolName,
            argsHash = argsHash,
            argsSummary = summarizeArgs(arguments),
            reason = reason,
            source = cleanSource,
            createdAtMs = now,
            expiresAtMs = now + approvalTtlMs,
            executor = ApprovalExecutor.BRAIN,
            canonicalArgsJson = canonicalArgs
        )
        approvals[request.id] = request
        return PolicyDecision.RequireApproval(request)
    }

    /**
     * Owner decision endpoint (invoked by local UI or authenticated with the separate owner token).
     * Never returns any approval token.
     */
    fun decide(approvalId: String, approve: Boolean): DecisionOutcome {
        purgeExpired()
        val req = approvals[approvalId] ?: return DecisionOutcome.NotFound
        var changed = false
        val outcome = synchronized(req) {
            val now = clockMs()
            when {
                req.status != ApprovalStatus.PENDING -> DecisionOutcome.AlreadyDecided(req)
                now > req.expiresAtMs -> {
                    req.status = ApprovalStatus.EXPIRED
                    req.completedAtMs = now
                    changed = true
                    DecisionOutcome.AlreadyDecided(req)
                }
                !approve -> {
                    req.status = ApprovalStatus.DENIED
                    req.decidedAtMs = now
                    req.completedAtMs = now
                    changed = true
                    DecisionOutcome.Denied(req)
                }
                paused -> DecisionOutcome.Paused
                req.executor == ApprovalExecutor.BRIDGE -> {
                    req.status = ApprovalStatus.EXECUTING
                    req.decidedAtMs = now
                    changed = true
                    DecisionOutcome.Execute(req)
                }
                else -> {
                    req.status = ApprovalStatus.APPROVED
                    req.decidedAtMs = now
                    changed = true
                    DecisionOutcome.AwaitingBrain(req)
                }
            }
        }
        if (changed) {
            notifyDecided(req)
        }
        return outcome
    }

    fun claimExternal(approvalId: String): ApprovalRequest? {
        purgeExpired()
        if (paused) return null
        val req = approvals[approvalId] ?: return null
        var changed = false
        val claimed = synchronized(req) {
            val now = clockMs()
            if (paused || req.executor != ApprovalExecutor.BRAIN || req.status != ApprovalStatus.APPROVED) {
                return@synchronized null
            }
            val decidedAt = req.decidedAtMs ?: req.createdAtMs
            if (now > decidedAt + approvedClaimTtlMs) {
                req.status = ApprovalStatus.EXPIRED
                req.completedAtMs = now
                changed = true
                return@synchronized null
            }
            req.status = ApprovalStatus.EXECUTING
            changed = true
            req
        }
        if (changed) {
            notifyDecided(req)
        }
        return claimed
    }

    fun complete(approvalId: String, ok: Boolean, result: JSONObject): Boolean {
        val req = approvals[approvalId] ?: return false
        val updated = synchronized(req) {
            if (req.status != ApprovalStatus.EXECUTING) return@synchronized false
            req.status = if (ok) ApprovalStatus.EXECUTED else ApprovalStatus.FAILED
            req.result = boundedResult(result)
            req.completedAtMs = clockMs()
            true
        }
        if (updated) {
            notifyDecided(req)
        }
        return updated
    }

    fun cancel(approvalId: String): Boolean {
        purgeExpired()
        val req = approvals[approvalId] ?: return false
        var changed = false
        val cancelled = synchronized(req) {
            val now = clockMs()
            if (req.status != ApprovalStatus.PENDING) return@synchronized false
            if (now > req.expiresAtMs) {
                req.status = ApprovalStatus.EXPIRED
                req.completedAtMs = now
                changed = true
                return@synchronized false
            }
            req.status = ApprovalStatus.DENIED
            req.decidedAtMs = now
            req.completedAtMs = now
            changed = true
            true
        }
        if (changed) {
            notifyDecided(req)
        }
        return cancelled
    }

    fun getApproval(approvalId: String): ApprovalRequest? {
        purgeExpired()
        return approvals[approvalId]
    }

    fun listApprovals(onlyPending: Boolean = false): List<ApprovalRequest> {
        purgeExpired()
        return approvals.values
            .filter { !onlyPending || it.status == ApprovalStatus.PENDING }
            .sortedByDescending { it.createdAtMs }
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
        val expiredNow = mutableListOf<ApprovalRequest>()
        val iterator = approvals.entries.iterator()
        while (iterator.hasNext()) {
            val req = iterator.next().value
            synchronized(req) {
                when (req.status) {
                    ApprovalStatus.EXECUTING -> return@synchronized
                    ApprovalStatus.PENDING -> {
                        if (now > req.expiresAtMs) {
                            req.status = ApprovalStatus.EXPIRED
                            req.completedAtMs = now
                            expiredNow.add(req)
                        }
                    }
                    ApprovalStatus.APPROVED -> {
                        val decidedAt = req.decidedAtMs ?: req.createdAtMs
                        if (now > decidedAt + approvedClaimTtlMs) {
                            req.status = ApprovalStatus.EXPIRED
                            req.completedAtMs = now
                            expiredNow.add(req)
                        }
                    }
                    ApprovalStatus.EXECUTED,
                    ApprovalStatus.FAILED,
                    ApprovalStatus.DENIED,
                    ApprovalStatus.EXPIRED -> {
                        val doneAt = req.completedAtMs ?: req.decidedAtMs ?: req.expiresAtMs
                        if (now - doneAt > finishedRetentionMs) {
                            iterator.remove()
                        }
                    }
                }
            }
        }
        expiredNow.forEach { notifyDecided(it) }
    }

    private fun notifyDecided(req: ApprovalRequest) {
        try {
            onApprovalDecided?.invoke(req)
        } catch (_: Exception) {
        }
    }

    private fun randomUrlToken(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Display-only summary for the owner's approval card (execution always uses [ApprovalRequest.argumentsCopy]).
     * Long string values are shortened first so short identifying fields such as an SMS recipient
     * survive even when another value (e.g. a long message body) sorts before them.
     */
    private fun summarizeArgs(arguments: JSONObject): String {
        val raw = canonicalizeJson(arguments)
        val recipientLen = RECIPIENT_KEYS.sumOf { key ->
            val v = arguments.opt(key)
            if (v is String) v.length else 0
        }
        val limit = maxOf(MAX_SUMMARY_CHARS, recipientLen + 120)
        if (raw.length <= limit) return raw
        val compact = canonicalizeJson(shortenStrings(arguments))
        return if (compact.length <= limit) compact else compact.substring(0, limit - 3) + "..."
    }

    private fun shortenStrings(value: Any?, keyName: String? = null): Any? = when (value) {
        is JSONObject -> JSONObject().also { out ->
            value.keys().forEach { key -> out.put(key, shortenStrings(value.opt(key), key)) }
        }
        is JSONArray -> JSONArray().also { out ->
            for (i in 0 until value.length()) out.put(shortenStrings(value.opt(i)))
        }
        is String -> {
            val cap = if (keyName in RECIPIENT_KEYS) MAX_RECIPIENT_SUMMARY_CHARS else MAX_SUMMARY_VALUE_CHARS
            if (value.length <= cap) value else value.take(cap - 3) + "..."
        }
        else -> value
    }

    companion object {
        private const val MAX_SUMMARY_CHARS = 200
        private const val MAX_SUMMARY_VALUE_CHARS = 60
        private const val MAX_RECIPIENT_SUMMARY_CHARS = 512
        private val RECIPIENT_KEYS = setOf("to", "recipient", "number")
        const val BRIDGE_PACKAGE = "io.paila.bridge"

        val EXTERNAL_APPROVAL_TOOLS = setOf(
            "paila.gmail_send",
            "paila.google_api",
            "paila.telegram_send"
        )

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
