package io.paila.bridge.mcp

import io.paila.bridge.policy.CallContext
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyDecision
import io.paila.bridge.policy.PolicyGate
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

data class ToolDefinition(
    val name: String,
    val description: String,
    val tier: CapabilityTier,
    val inputSchema: JSONObject,
    val handler: (JSONObject) -> JSONObject
)

data class ToolExecutionResult(
    val ok: Boolean,
    val payload: JSONObject,
    val isError: Boolean = false
)

class ToolRegistry(
    val policyGate: PolicyGate,
    private val activePackageProvider: () -> String? = { null },
    private val notificationPackageResolver: (String) -> String? = { null }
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
        val context = CallContext(
            source = meta?.optNonNullString("source", "trusted")?.ifBlank { "trusted" } ?: "trusted",
            approvalId = meta?.optNonNullString("approvalId", "")?.ifBlank { null },
            approvalToken = meta?.optNonNullString("approvalToken", "")?.ifBlank { null },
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

        return when (val decision = policyGate.evaluate(tool.name, tool.tier, effectiveArgs, context)) {
            is PolicyDecision.Allow -> {
                try {
                    val result = tool.handler(effectiveArgs)
                    val handlerOk = !result.has("ok") || result.optBoolean("ok", true)
                    ToolExecutionResult(ok = handlerOk, payload = result, isError = !handlerOk)
                } catch (e: Exception) {
                    ToolExecutionResult(
                        ok = false,
                        isError = true,
                        payload = JSONObject()
                            .put("error", e.message ?: e.javaClass.simpleName)
                            .put("tool", tool.name)
                    )
                }
            }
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
    }
}
