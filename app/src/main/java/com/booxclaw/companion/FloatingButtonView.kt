package com.booxclaw.companion

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView

class FloatingButtonView(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit
) {
    private var view: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing = false

    // Persist position across show/hide
    private var savedX = 20
    private var savedY = 200

    // Drag tracking
    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var longPressPosted = false
    private val longPressRunnable = Runnable {
        longPressPosted = false
        onLongPress()
    }

    fun show() {
        if (isShowing) return

        view = LayoutInflater.from(context).inflate(R.layout.overlay_button, null)

        val density = context.resources.displayMetrics.density
        val widthPx = (36 * density).toInt()
        val heightPx = (50 * density).toInt()
        layoutParams = WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }

        view?.setOnTouchListener(::onTouch)

        windowManager.addView(view, layoutParams)
        isShowing = true

        view?.let { EInkHelper.setPartialRefresh(it) }
    }

    fun hide() {
        if (!isShowing) return
        captureHidden = false
        layoutParams?.let {
            savedX = it.x
            savedY = it.y
        }
        view?.let {
            it.removeCallbacks(longPressRunnable)
            windowManager.removeView(it)
        }
        view = null
        isShowing = false
    }

    private var captureHidden = false

    fun hideForCapture() {
        if (!isShowing || captureHidden) return
        val v = view ?: return
        windowManager.removeView(v)
        captureHidden = true
    }

    fun showAfterCapture() {
        if (!captureHidden) return
        val v = view ?: return
        val params = layoutParams ?: return
        windowManager.addView(v, params)
        captureHidden = false
    }

    fun showBriefFeedback(text: String, durationMs: Long = 1500L) {
        val tv = view?.findViewWithTag<TextView>("fabLabel") ?: return
        val originalText = tv.text
        tv.text = text
        view?.let { EInkHelper.setPartialRefresh(it) }
        view?.postDelayed({
            tv.text = originalText
            view?.let { EInkHelper.setPartialRefresh(it) }
        }, durationMs)
    }

    private fun onTouch(v: View, event: MotionEvent): Boolean {
        val params = layoutParams ?: return false

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                initialX = params.x
                initialY = params.y
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                longPressPosted = true
                v.postDelayed(longPressRunnable, 800)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - initialTouchX).toInt()
                val dy = (event.rawY - initialTouchY).toInt()

                // Cancel long press if moved more than touch slop
                if (longPressPosted && (Math.abs(dx) > 30 || Math.abs(dy) > 30)) {
                    v.removeCallbacks(longPressRunnable)
                    longPressPosted = false
                }

                params.x = initialX + dx
                params.y = initialY + dy
                windowManager.updateViewLayout(view, params)
                return true
            }
            MotionEvent.ACTION_UP -> {
                v.removeCallbacks(longPressRunnable)
                val dx = Math.abs(event.rawX - initialTouchX)
                val dy = Math.abs(event.rawY - initialTouchY)

                // Treat as tap if barely moved
                if (dx < 30 && dy < 30 && longPressPosted) {
                    longPressPosted = false
                    onTap()
                }
                return true
            }
        }
        return false
    }
}
