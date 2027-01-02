package io.paila.bridge.policy

import org.json.JSONArray
import org.json.JSONObject

private const val MAX_RESULT_STRING_CHARS = 512
private const val MAX_RESULT_TOTAL_CHARS = 4000

/**
 * Bounds an approval execution payload before storing or returning it over `/approvals/{id}`:
 * - Replaces any string longer than 512 characters with `[omitted N chars]` (drops base64 media).
 * - Caps the serialized JSON total at 4,000 characters.
 */
fun boundedResult(payload: JSONObject): JSONObject {
    val sanitized = sanitizeValue(payload) as? JSONObject ?: JSONObject()
    if (sanitized.toString().length <= MAX_RESULT_TOTAL_CHARS) {
        return sanitized
    }
    val compacted = compactLargeObject(sanitized)
    if (compacted.toString().length <= MAX_RESULT_TOTAL_CHARS) {
        return compacted
    }
    val out = JSONObject()
    if (sanitized.has("ok")) out.put("ok", sanitized.opt("ok"))
    if (sanitized.has("status")) out.put("status", sanitized.opt("status"))
    if (sanitized.has("error")) out.put("error", truncateString(sanitized.opt("error")?.toString().orEmpty(), 256))
    out.put("truncated", true)
    val baseLen = out.toString().length
    val budget = (MAX_RESULT_TOTAL_CHARS - baseLen - 24).coerceAtLeast(0)
    if (budget > 0) {
        out.put("preview", sanitized.toString().take(budget))
    }
    while (out.toString().length > MAX_RESULT_TOTAL_CHARS && out.has("preview")) {
        val current = out.optString("preview", "")
        if (current.isEmpty()) {
            out.remove("preview")
            break
        }
        val excess = out.toString().length - MAX_RESULT_TOTAL_CHARS
        val nextLen = (current.length - excess - 16).coerceAtLeast(0)
        if (nextLen == 0) {
            out.remove("preview")
        } else {
            out.put("preview", current.take(nextLen))
        }
    }
    return out
}

private fun sanitizeValue(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> JSONObject.NULL
    is String -> if (value.length > MAX_RESULT_STRING_CHARS) "[omitted ${value.length} chars]" else value
    is JSONObject -> JSONObject().also { copy ->
        val keys = value.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            copy.put(k, sanitizeValue(value.opt(k)))
        }
    }
    is JSONArray -> JSONArray().also { copy ->
        for (i in 0 until value.length()) {
            copy.put(sanitizeValue(value.opt(i)))
        }
    }
    else -> value
}

private fun compactLargeObject(obj: JSONObject): JSONObject {
    val copy = JSONObject(obj.toString())
    while (copy.toString().length > MAX_RESULT_TOTAL_CHARS && copy.length() > 1) {
        var largestKey: String? = null
        var largestLen = -1
        val keys = copy.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "ok" || k == "status" || k == "error") continue
            val vLen = copy.opt(k)?.toString()?.length ?: 0
            if (vLen > largestLen) {
                largestLen = vLen
                largestKey = k
            }
        }
        if (largestKey == null) break
        copy.remove(largestKey)
        copy.put("truncated", true)
    }
    return copy
}

private fun truncateString(s: String, maxChars: Int): String =
    if (s.length <= maxChars) s else s.take(maxChars - 3) + "..."
