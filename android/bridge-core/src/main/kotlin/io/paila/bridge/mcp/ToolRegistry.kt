package io.paila.bridge.mcp

import io.paila.bridge.policy.ApprovalExecutor
import io.paila.bridge.policy.ApprovalRequest
import io.paila.bridge.policy.ApprovalStatus
import io.paila.bridge.policy.CallContext
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyDecision
import io.paila.bridge.policy.PolicyGate
import io.paila.bridge.policy.boundedResult
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads a string field from JSONObject while treating explicit JSON `null` (`JSONObject.NULL`)
 * identically to a missing key. Android's framework `org.json.JSONObject.optString` otherwise
 * coerces `JSONObject.NULL` to the literal string `"null"`.
 */
fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
    if (isNull(key)) fallback else optString(key, fallback)

/**
 * @param contextHandler used instead of [handler] when set; for tools that call back into the
 *   registry (`phone.batch`) and must hand the caller's trust source to every sub-call.
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val tier: CapabilityTier,
    val inputSchema: JSONObject,
    val contextHandler: ((JSONObject, CallContext) -> JSONObject)? = null,
    val handler: (JSONObject) -> JSONObject = {
        JSONObject().put("ok", false).put("error", "Tool has no handler")
    }
)

data class ToolExecutionResult(
    val ok: Boolean,
    val payload: JSONObject,
    val isError: Boolean = false
)

/**
 * @param onToolExecuted optional observer invoked after every evaluated call of a registered tool
 *   (allowed, approval-required or denied), e.g. to feed the on-phone activity timeline. It runs on
 *   the calling thread; exceptions it throws are swallowed so observers can never break tool calls.
 */
class ToolRegistry(
    val policyGate: PolicyGate,
    private val activePackageProvider: () -> String? = { null },
    private val notificationPackageResolver: (String) -> String? = { null },
    private val onToolExecuted: ((toolName: String, ok: Boolean, approvalRequired: Boolean) -> Unit)? = null
) {
    private val tools = ConcurrentHashMap<String, ToolDefinition>()

    fun register(definition: ToolDefinition) {
        tools[definition.name] = definition
    }

    fun listToolsJson(): JSONArray {
        val arr = JSONArray()
        tools.values.sortedBy { it.name }.forEach { tool ->
            arr.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchema", tool.inputSchema)
                    .put("annotations", JSONObject().put("pailaTier", tool.tier.level))
            )
        }
        return arr
    }

    fun execute(
        toolName: String,
        arguments: JSONObject,
        meta: JSONObject?
    ): ToolExecutionResult {
        val tool = tools[toolName]
            ?: return ToolExecutionResult(
                ok = false,
                isError = true,
                payload = JSONObject().put("error", "Unknown tool: $toolName")
            )

        val activePkg = activePackageProvider()?.trim()?.takeIf { it.isNotEmpty() }
        // Fail closed: callers that omit _meta.source are treated as untrusted so
        // non-Tier-0 actions cannot bypass owner approval without an explicit trust claim.
        // Any _meta.approvalId / _meta.approvalToken supplied by a caller is ignored.
        val context = CallContext(
            source = meta?.optNonNullString("source", "untrusted")?.ifBlank { "untrusted" } ?: "untrusted",
            activePackage = activePkg
        )

        val effectiveArgs = JSONObject(arguments.toString())
        if (tool.name == "phone.notify_reply") {
            effectiveArgs.remove("packageName")
            val key = effectiveArgs.optNonNullString("key", "")
            val resolvedPkg = if (key.isNotBlank()) notificationPackageResolver(key) else null
            if (!resolvedPkg.isNullOrBlank()) {
                effectiveArgs.put("packageName", resolvedPkg)
            }
        } else if (tool.name == "phone.ui_act") {
            effectiveArgs.remove("packageName")
            if (activePkg != null) {
                effectiveArgs.put("packageName", activePkg)
            }
        }

        val decision = policyGate.evaluate(tool.name, tool.tier, effectiveArgs, context)
        val result = when (decision) {
            is PolicyDecision.Allow -> invokeTool(tool, effectiveArgs, context)
            is PolicyDecision.RequireApproval -> {
                ToolExecutionResult(
                    ok = false,
                    isError = true,
                    payload = JSONObject()
                        .put("status", "approval_required")
                        .put("approval", decision.request.toJson())
                )
            }
            is PolicyDecision.Deny -> {
                ToolExecutionResult(
                    ok = false,
                    isError = true,
                    payload = JSONObject()
                        .put("status", "denied")
                        .put("reason", decision.reason)
                )
            }
        }
        notifyExecuted(tool.name, result.ok, decision is PolicyDecision.RequireApproval)
        return result
    }

    fun executeApproved(request: ApprovalRequest): ToolExecutionResult {
        if (request.status != ApprovalStatus.EXECUTING || request.executor != ApprovalExecutor.BRIDGE) {
            return ToolExecutionResult(
                ok = false,
                isError = true,
                payload = JSONObject()
                    .put("status", "denied")
                    .put("reason", "Approval is not in EXECUTING state for bridge execution")
            )
        }
        if (policyGate.paused) {
            val err = JSONObject().put("ok", false).put("error", "PAILA is paused")
            policyGate.complete(request.id, false, boundedResult(err))
            return ToolExecutionResult(
                ok = false,
                isError = true,
                payload = JSONObject().put("status", "denied").put("reason", "PAILA is paused")
            )
        }
        val tool = tools[request.toolName]
        if (tool == null) {
            val err = JSONObject().put("ok", false).put("error", "Unknown tool: ${request.toolName}")
            policyGate.complete(request.id, false, boundedResult(err))
            return ToolExecutionResult(ok = false, isError = true, payload = err)
        }

        val args = request.argumentsCopy()
        if (tool.name == "phone.notify_reply") {
            val key = args.optNonNullString("key", "")
            val expectedPkg = args.optNonNullString("packageName", "").trim()
            val currentPkg = if (key.isNotBlank()) notificationPackageResolver(key)?.trim().orEmpty() else ""
            if (currentPkg.isEmpty() || (expectedPkg.isNotEmpty() && !currentPkg.equals(expectedPkg, ignoreCase = true))) {
                val err = JSONObject().put("ok", false).put("error", "Notification is gone or now belongs to another package")
                policyGate.complete(request.id, false, boundedResult(err))
                notifyExecuted(tool.name, ok = false, approvalRequired = false)
                return ToolExecutionResult(ok = false, isError = true, payload = err)
            }
        } else if (tool.name == "phone.ui_act") {
            val expectedPkg = args.optNonNullString("packageName", "").trim()
            if (expectedPkg.isEmpty() || expectedPkg.equals(PolicyGate.BRIDGE_PACKAGE, ignoreCase = true)) {
                val err = JSONObject().put("ok", false).put("error", "UI automation target package is missing or forbidden")
                policyGate.complete(request.id, false, boundedResult(err))
                notifyExecuted(tool.name, ok = false, approvalRequired = false)
                return ToolExecutionResult(ok = false, isError = true, payload = err)
            }
        }

        val activePkg = activePackageProvider()?.trim()?.takeIf { it.isNotEmpty() }
        val context = CallContext(source = request.source, activePackage = activePkg)
        val result = invokeTool(tool, args, context)
        policyGate.complete(request.id, result.ok, boundedResult(result.payload))
        notifyExecuted(tool.name, result.ok, approvalRequired = false)
        return result
    }

    private fun invokeTool(
        tool: ToolDefinition,
        args: JSONObject,
        context: CallContext
    ): ToolExecutionResult = try {
        val payload = tool.contextHandler?.invoke(args, context) ?: tool.handler(args)
        val handlerOk = !payload.has("ok") || payload.optBoolean("ok", true)
        ToolExecutionResult(ok = handlerOk, payload = payload, isError = !handlerOk)
    } catch (e: Exception) {
        ToolExecutionResult(
            ok = false,
            isError = true,
            payload = JSONObject()
                .put("error", e.message ?: e.javaClass.simpleName)
                .put("tool", tool.name)
        )
    }

    private fun notifyExecuted(toolName: String, ok: Boolean, approvalRequired: Boolean) {
        val observer = onToolExecuted ?: return
        try {
            observer(toolName, ok, approvalRequired)
        } catch (_: Exception) {
        }
    }
}
