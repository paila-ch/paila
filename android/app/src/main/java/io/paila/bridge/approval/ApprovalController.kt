package io.paila.bridge.approval

import android.os.Handler
import android.os.Looper
import io.paila.bridge.mcp.ToolRegistry
import io.paila.bridge.mcp.optNonNullString
import io.paila.bridge.policy.ApprovalExecutor
import io.paila.bridge.policy.ApprovalRequest
import io.paila.bridge.policy.ApprovalStatus
import io.paila.bridge.policy.DecisionOutcome
import io.paila.bridge.policy.PolicyGate
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class ApprovalController(
    private val gate: PolicyGate,
    private val registry: ToolRegistry,
    private val activePackage: () -> String?,
    private val onChanged: () -> Unit
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "paila-approval-exec").apply { isDaemon = true }
    }

    fun decide(id: String, approve: Boolean, leaveForeground: () -> Boolean = { false }): DecisionOutcome {
        val outcome = gate.decide(id, approve)
        if (outcome is DecisionOutcome.Execute) {
            execute(outcome.request, leaveForeground)
        }
        onChanged()
        return outcome
    }

    fun execute(request: ApprovalRequest, leaveForeground: () -> Boolean = { false }) {
        if (request.executor != ApprovalExecutor.BRIDGE || request.status != ApprovalStatus.EXECUTING) {
            return
        }
        try {
            executor.execute {
                try {
                    if (request.toolName == "phone.ui_act") {
                        val ready = awaitTargetPackageInFront(request, leaveForeground)
                        if (!ready) {
                            gate.complete(
                                request.id,
                                false,
                                JSONObject().put("ok", false).put("error", "target app is no longer in front")
                            )
                            return@execute
                        }
                    }
                    registry.executeApproved(request)
                } catch (e: Exception) {
                    gate.complete(
                        request.id,
                        false,
                        JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
                    )
                } finally {
                    onChanged()
                }
            }
        } catch (_: RejectedExecutionException) {
            gate.complete(
                request.id,
                false,
                JSONObject().put("ok", false).put("error", "Approval controller shut down")
            )
            onChanged()
        }
    }

    private fun awaitTargetPackageInFront(
        request: ApprovalRequest,
        leaveForeground: () -> Boolean
    ): Boolean {
        val args = request.argumentsCopy()
        val expectedPkg = args.optNonNullString("packageName", "").trim()
        if (expectedPkg.isEmpty() || expectedPkg.equals(PolicyGate.BRIDGE_PACKAGE, ignoreCase = true)) {
            return false
        }

        val moved = callLeaveForegroundOnMain(leaveForeground)
        val deadlineMs = System.currentTimeMillis() + UI_ACT_WAIT_MS
        while (System.currentTimeMillis() <= deadlineMs) {
            val current = activePackage()?.trim().orEmpty()
            if (current.equals(expectedPkg, ignoreCase = true)) {
                return true
            }
            if (!moved && current.equals(PolicyGate.BRIDGE_PACKAGE, ignoreCase = true)) {
                return false
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun callLeaveForegroundOnMain(leaveForeground: () -> Boolean): Boolean {
        val mainLooper = try {
            Looper.getMainLooper()
        } catch (_: Throwable) {
            null
        }
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            return try {
                leaveForeground()
            } catch (_: Exception) {
                false
            }
        }
        var result = false
        val latch = CountDownLatch(1)
        val posted = try {
            Handler(mainLooper).post {
                try {
                    result = leaveForeground()
                } catch (_: Exception) {
                    result = false
                } finally {
                    latch.countDown()
                }
            }
        } catch (_: Throwable) {
            false
        }
        if (!posted) return false
        try {
            latch.await(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return result
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        private const val UI_ACT_WAIT_MS = 3_000L
        private const val POLL_INTERVAL_MS = 100L
    }
}
