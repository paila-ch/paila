package io.paila.bridge.capabilities

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.paila.bridge.mcp.optNonNullString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Tier-2 semantic UI automation bridge via AccessibilityService.
 * Keeps depth and node count bounded so UI dumps stay compact and fast for LLMs.
 */
class UiAutomationBridge : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { currentPackage = it }
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            currentPackage = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile private var instance: UiAutomationBridge? = null
        @Volatile var currentPackage: String? = null
            private set

        val isConnected: Boolean
            get() = instance != null

        fun resolveActivePackage(): String? {
            val rootPkg = instance?.rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
            if (rootPkg != null) {
                currentPackage = rootPkg
                return rootPkg
            }
            return currentPackage
        }

        fun takeScreenCapture(maxWidth: Int = 1080, quality: Int = 78): JSONObject {
            val svc = instance ?: return JSONObject()
                .put("ok", false)
                .put("error", "AccessibilityService is not enabled")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return JSONObject()
                    .put("ok", false)
                    .put("error", "Accessibility screenshot requires Android 11+ (API 30)")
            }
            val safeMaxW = maxWidth.coerceIn(320, 2560)
            val safeQ = quality.coerceIn(30, 95)
            val latch = CountDownLatch(1)
            val outRef = AtomicReference<JSONObject?>(null)
            try {
                svc.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    svc.mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBuf = screenshot.hardwareBuffer
                                val colorSpace = screenshot.colorSpace
                                val hwBmp = Bitmap.wrapHardwareBuffer(hwBuf, colorSpace)
                                hwBuf.close()
                                if (hwBmp == null) {
                                    outRef.set(JSONObject().put("ok", false).put("error", "Failed to wrap screenshot buffer"))
                                } else {
                                    val soft = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBmp.recycle()
                                    try {
                                        val scale = if (soft.width > safeMaxW) safeMaxW.toFloat() / soft.width.toFloat() else 1f
                                        val tw = max(1, (soft.width * scale).roundToInt())
                                        val th = max(1, (soft.height * scale).roundToInt())
                                        val scaled = if (scale < 0.99f) Bitmap.createScaledBitmap(soft, tw, th, true) else soft
                                        val baos = ByteArrayOutputStream()
                                        scaled.compress(Bitmap.CompressFormat.JPEG, safeQ, baos)
                                        if (scaled !== soft) scaled.recycle()
                                        val bytes = baos.toByteArray()
                                        outRef.set(
                                            JSONObject()
                                                .put("ok", true)
                                                .put("width", tw)
                                                .put("height", th)
                                                .put("bytes", bytes.size)
                                                .put("mimeType", "image/jpeg")
                                                .put("imageBase64", Base64.getEncoder().encodeToString(bytes))
                                                .put("timestampMs", System.currentTimeMillis())
                                        )
                                    } finally {
                                        soft.recycle()
                                    }
                                }
                            } catch (e: Exception) {
                                outRef.set(JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName))
                            } finally {
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            outRef.set(JSONObject().put("ok", false).put("error", "takeScreenshot failed (code=$errorCode)"))
                            latch.countDown()
                        }
                    }
                )
            } catch (e: Exception) {
                return JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            }
            if (!latch.await(6, TimeUnit.SECONDS)) {
                return JSONObject().put("ok", false).put("error", "Timed out waiting for screenshot")
            }
            return outRef.get() ?: JSONObject().put("ok", false).put("error", "Empty screenshot result")
        }

        fun dumpTree(maxNodes: Int = 80, maxDepth: Int = 8): JSONObject {
            val svc = instance ?: return JSONObject()
                .put("ok", false)
                .put("error", "AccessibilityService is not enabled")
            val root = svc.rootInActiveWindow ?: return JSONObject()
                .put("ok", false)
                .put("error", "No active window available")

            val pkg = root.packageName?.toString() ?: currentPackage ?: ""
            currentPackage = pkg.ifBlank { currentPackage }
            val nodes = JSONArray()
            val safeMax = maxNodes.coerceIn(1, 200)
            val safeDepth = maxDepth.coerceIn(1, 16)
            collectNodes(root, 0, safeDepth, safeMax, nodes)

            return JSONObject()
                .put("ok", true)
                .put("packageName", pkg)
                .put("nodeCount", nodes.length())
                .put("nodes", nodes)
        }

        fun performAction(args: JSONObject): JSONObject {
            val svc = instance ?: return JSONObject()
                .put("ok", false)
                .put("error", "AccessibilityService is not enabled")
            val root = svc.rootInActiveWindow
            val expectedPkg = args.optNonNullString("packageName", "").trim()
            if (expectedPkg.isNotEmpty()) {
                val actualPkg = root?.packageName?.toString()?.trim().orEmpty()
                if (actualPkg.isEmpty() || !actualPkg.equals(expectedPkg, ignoreCase = true)) {
                    return JSONObject()
                        .put("ok", false)
                        .put("error", "Active window changed from '$expectedPkg' to '${actualPkg.ifEmpty { "none" }}'")
                }
            }
            val action = args.optNonNullString("action", "")
            return when (action) {
                "global_back" -> JSONObject().put("ok", svc.performGlobalAction(GLOBAL_ACTION_BACK))
                "global_home" -> JSONObject().put("ok", svc.performGlobalAction(GLOBAL_ACTION_HOME))
                "global_recents" -> JSONObject().put("ok", svc.performGlobalAction(GLOBAL_ACTION_RECENTS))
                "click_text" -> clickByText(root, args.optNonNullString("text", ""))
                "tap" -> tapAt(svc, args)
                "set_text" -> setTextByHintOrId(root, args.optNonNullString("target", ""), args.optNonNullString("text", ""))
                "scroll_forward" -> scroll(root, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                "scroll_backward" -> scroll(root, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                else -> JSONObject().put("ok", false).put("error", "Unsupported UI action: $action")
            }
        }

        private fun tapAt(svc: AccessibilityService, args: JSONObject): JSONObject {
            if (!args.has("x") || args.isNull("x") || !args.has("y") || args.isNull("y")) {
                return JSONObject().put("ok", false).put("error", "Missing numeric 'x' or 'y'")
            }
            val xRaw = args.optDouble("x", Double.NaN)
            val yRaw = args.optDouble("y", Double.NaN)
            if (!xRaw.isFinite() || !yRaw.isFinite() || xRaw < 0.0 || yRaw < 0.0) {
                return JSONObject().put("ok", false).put("error", "Invalid tap coordinates ($xRaw, $yRaw)")
            }
            val (maxW, maxH) = resolveDisplaySize(svc)
            if (maxW > 0 && maxH > 0 && (xRaw >= maxW || yRaw >= maxH)) {
                return JSONObject().put("ok", false)
                    .put("error", "Tap coordinates ($xRaw, $yRaw) out of screen bounds (${maxW}x${maxH})")
            }
            val x = xRaw.toFloat()
            val y = yRaw.toFloat()
            val durationMs = args.optLong("durationMs", 60L).coerceIn(20L, 500L)
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            val latch = CountDownLatch(1)
            val outRef = AtomicReference<JSONObject?>(null)
            val dispatched = try {
                svc.dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            outRef.set(
                                JSONObject()
                                    .put("ok", true)
                                    .put("action", "tap")
                                    .put("x", xRaw.roundToInt())
                                    .put("y", yRaw.roundToInt())
                            )
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            outRef.set(
                                JSONObject()
                                    .put("ok", false)
                                    .put("error", "Tap gesture was cancelled")
                            )
                            latch.countDown()
                        }
                    },
                    null
                )
            } catch (e: Exception) {
                return JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            }
            if (!dispatched) {
                return JSONObject().put("ok", false)
                    .put("error", "dispatchGesture returned false (ensure canPerformGestures is enabled)")
            }
            if (!latch.await(5, TimeUnit.SECONDS)) {
                return JSONObject().put("ok", false).put("error", "Timed out waiting for tap gesture")
            }
            return outRef.get() ?: JSONObject().put("ok", false).put("error", "Empty tap gesture result")
        }

        private fun resolveDisplaySize(svc: AccessibilityService): Pair<Int, Int> {
            return try {
                val wm = svc.getSystemService(WindowManager::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
                    val b = wm.maximumWindowMetrics.bounds
                    b.width() to b.height()
                } else {
                    val dm = svc.resources.displayMetrics
                    dm.widthPixels to dm.heightPixels
                }
            } catch (_: Exception) {
                val dm = svc.resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
        }

        private fun clickByText(root: AccessibilityNodeInfo?, query: String): JSONObject {
            if (query.isBlank()) return JSONObject().put("ok", false).put("error", "Missing 'text'")
            if (root == null) return JSONObject().put("ok", false).put("error", "No active window")
            val matches = root.findAccessibilityNodeInfosByText(query) ?: emptyList()
            for (node in matches) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) {
                    target = target.parent
                }
                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return JSONObject().put("ok", true).put("clicked", query)
                }
            }
            return JSONObject().put("ok", false).put("error", "No clickable node matching '$query'")
        }

        private fun setTextByHintOrId(root: AccessibilityNodeInfo?, targetQuery: String, value: String): JSONObject {
            if (root == null) return JSONObject().put("ok", false).put("error", "No active window")
            val candidates = if (targetQuery.isNotBlank()) {
                root.findAccessibilityNodeInfosByText(targetQuery) ?: emptyList()
            } else {
                listOfNotNull(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
            }
            for (node in candidates) {
                if (node.isEditable) {
                    val bundle = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                    }
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
                        return JSONObject().put("ok", true).put("target", targetQuery)
                    }
                }
            }
            return JSONObject().put("ok", false).put("error", "No editable field found")
        }

        private fun scroll(root: AccessibilityNodeInfo?, directionAction: Int): JSONObject {
            if (root == null) return JSONObject().put("ok", false).put("error", "No active window")
            val scrollable = findFirstScrollable(root)
                ?: return JSONObject().put("ok", false).put("error", "No scrollable container found")
            val ok = scrollable.performAction(directionAction)
            return JSONObject().put("ok", ok)
        }

        private fun findFirstScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isScrollable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findFirstScrollable(child)
                if (found != null) return found
            }
            return null
        }

        private fun collectNodes(
            node: AccessibilityNodeInfo,
            depth: Int,
            maxDepth: Int,
            maxNodes: Int,
            out: JSONArray
        ) {
            if (depth > maxDepth || out.length() >= maxNodes) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName.orEmpty()
            if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                out.put(
                    JSONObject()
                        .put("depth", depth)
                        .put("class", node.className?.toString()?.substringAfterLast('.') ?: "")
                        .put("viewId", viewId)
                        .put("text", text)
                        .put("desc", desc)
                        .put("clickable", node.isClickable)
                        .put("editable", node.isEditable)
                        .put("bounds", "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}")
                )
            }
            for (i in 0 until node.childCount) {
                if (out.length() >= maxNodes) break
                val child = node.getChild(i) ?: continue
                collectNodes(child, depth + 1, maxDepth, maxNodes, out)
            }
        }
    }
}
