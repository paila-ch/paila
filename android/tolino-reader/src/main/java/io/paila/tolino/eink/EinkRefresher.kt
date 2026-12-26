package io.paila.tolino.eink

import android.view.View
import java.lang.reflect.Method

class EinkRefresher(private var mode: String = MODE_OFF) {

    private var pageTurnCount = 0
    private var vendorDisabled = false
    private var probeAttempted = false
    private var ntxMethod: Method? = null

    fun setMode(newMode: String) {
        mode = if (newMode == MODE_NTX) MODE_NTX else MODE_OFF
    }

    fun getMode(): String = mode

    fun resetCounter() {
        pageTurnCount = 0
    }

    fun recordPageTurn(view: View) {
        pageTurnCount++
        if (pageTurnCount >= FULL_REFRESH_INTERVAL) {
            pageTurnCount = 0
            fullRefresh(view)
        }
    }

    fun fullRefresh(view: View) {
        if (mode != MODE_NTX || vendorDisabled) {
            view.invalidate()
            return
        }
        try {
            if (!probeAttempted) {
                probeAttempted = true
                // Probe for vendor NTX View.postInvalidateDelayed overload with extra int parameters.
                // Signature and mode constants must be verified on the physical Tolino Vision 6;
                // until then ntx stays a safe no-op fallback to view.invalidate().
                ntxMethod = View::class.java.methods.firstOrNull { m ->
                    m.name == "postInvalidateDelayed" &&
                        m.parameterTypes.size >= 5 &&
                        m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                        m.parameterTypes.drop(1).all { it == Int::class.javaPrimitiveType }
                }
            }
            // Deliberately keep invoking only view.invalidate() until NTX constants are verified [VERIFY].
            view.invalidate()
        } catch (_: Throwable) {
            vendorDisabled = true
            ntxMethod = null
            view.invalidate()
        }
    }

    companion object {
        const val MODE_OFF = "off"
        const val MODE_NTX = "ntx"
        const val FULL_REFRESH_INTERVAL = 8
    }
}
