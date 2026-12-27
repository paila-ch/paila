package io.paila.tolino

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import io.paila.tolino.ui.UiStyle
import kotlin.math.abs

/**
 * Floating «Zurück zur Zeitung» button over other apps; it can be dragged up and down. Android keeps
 * a process with a visible overlay alive, so no service is needed.
 */
class ReturnButton(context: Context, private val prefs: Prefs, private val onReturn: () -> Unit) {
    private val app = context.applicationContext
    private val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: View? = null

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (view != null || !Settings.canDrawOverlays(app)) return
        val button = UiStyle.arrowButton(
            app, pointsRight = false, arrowDp = 36, label = "Zurück zur Zeitung", textSizeSp = 24f
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            y = prefs.returnButtonY ?: UiStyle.dp(app, 26)
            windowAnimations = 0
        }
        val slop = ViewConfiguration.get(app).scaledTouchSlop
        var downY = 0f
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = event.rawY
                // Moved once on release: following the finger would flicker on E-Ink.
                MotionEvent.ACTION_UP -> {
                    val moved = event.rawY - downY
                    if (abs(moved) <= slop) {
                        onReturn()
                    } else {
                        val lowest = app.resources.displayMetrics.heightPixels - v.height
                        params.y = (params.y + moved.toInt()).coerceIn(0, lowest.coerceAtLeast(0))
                        prefs.returnButtonY = params.y
                        windows.updateViewLayout(v, params)
                    }
                }
            }
            true
        }
        try {
            windows.addView(button, params)
            view = button
        } catch (_: WindowManager.BadTokenException) {
            // Permission withdrawn in the meantime.
        }
    }

    fun hide() {
        view?.let(windows::removeViewImmediate)
        view = null
    }
}
