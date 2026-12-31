package io.paila.tolino.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

private const val HOLD_MS = 3_000L

/** Runs [action] after the view was held for 3 s; moving the finger or letting go cancels it. A short touch is [onTap]. */
@SuppressLint("ClickableViewAccessibility")
internal fun View.onHold(action: () -> Unit, onTap: () -> Unit = {}) {
    val slop = ViewConfiguration.get(context).scaledTouchSlop
    var pending = false
    val fire = Runnable {
        pending = false
        if (isShown) action()
    }
    var downX = 0f
    var downY = 0f
    setOnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                v.removeCallbacks(fire)
                v.postDelayed(fire, HOLD_MS)
                pending = true
            }
            MotionEvent.ACTION_MOVE ->
                if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                    v.removeCallbacks(fire)
                    pending = false
                }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.removeCallbacks(fire)
                if (pending && event.actionMasked == MotionEvent.ACTION_UP) onTap()
                pending = false
            }
        }
        true
    }
}
