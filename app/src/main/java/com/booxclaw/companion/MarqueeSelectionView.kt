package com.booxclaw.companion

import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Full-screen transparent overlay for marquee (region) selection.
 * User taps two points to define opposite corners of a rectangle.
 * The rectangle is drawn on-screen, then the selection is returned.
 *
 * E-ink optimized: no continuous drawing/rubber-banding. Just two taps.
 */
class MarqueeSelectionView(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onSelection: (Rect) -> Unit,
    private val onCancel: () -> Unit
) {
    private var overlayView: SelectionCanvas? = null
    private var isShowing = false

    fun show() {
        if (isShowing) return

        overlayView = SelectionCanvas(context).apply {
            selectionCallback = { rect -> handleSelection(rect) }
            cancelCallback = { handleCancel() }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        windowManager.addView(overlayView, params)
        isShowing = true
    }

    fun hide() {
        if (!isShowing) return
        overlayView?.let { windowManager.removeView(it) }
        overlayView = null
        isShowing = false
    }

    private fun handleSelection(rect: Rect) {
        hide()
        onSelection(rect)
    }

    private fun handleCancel() {
        hide()
        onCancel()
    }

    /**
     * Custom View that handles touch input for two-corner selection.
     * Transparent background so the user can see the content underneath.
     */
    private class SelectionCanvas(context: Context) : View(context) {

        var selectionCallback: ((Rect) -> Unit)? = null
        var cancelCallback: (() -> Unit)? = null

        private var firstPoint: PointF? = null
        private var secondPoint: PointF? = null

        private val crosshairPaint = Paint().apply {
            color = Color.BLACK
            strokeWidth = 4f
            style = Paint.Style.STROKE
            isAntiAlias = false // crisp lines for e-ink
        }

        private val rectPaint = Paint().apply {
            color = Color.BLACK
            strokeWidth = 4f
            style = Paint.Style.STROKE
            isAntiAlias = false
        }

        private val fillPaint = Paint().apply {
            // Dim area outside selection — use a light overlay
            color = Color.argb(60, 0, 0, 0)
            style = Paint.Style.FILL
        }

        private val textPaint = Paint().apply {
            color = Color.BLACK
            textSize = 48f
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        private val textBgPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        private val instructionText: String
            get() = when {
                firstPoint == null -> "Tap first corner  |  Back = cancel"
                secondPoint == null -> "Tap second corner  |  Back = cancel"
                else -> "Selection complete"
            }

        init {
            // Transparent background — user sees content underneath
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isClickable = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)

            // Draw instruction bar at top
            val barHeight = 80f
            canvas.drawRect(0f, 0f, width.toFloat(), barHeight, textBgPaint)
            canvas.drawLine(0f, barHeight, width.toFloat(), barHeight, crosshairPaint)
            canvas.drawText(instructionText, width / 2f, 54f, textPaint)

            // Draw first corner crosshair
            firstPoint?.let { p ->
                val size = 30f
                canvas.drawLine(p.x - size, p.y, p.x + size, p.y, crosshairPaint)
                canvas.drawLine(p.x, p.y - size, p.x, p.y + size, crosshairPaint)
                canvas.drawCircle(p.x, p.y, 8f, crosshairPaint)
            }

            // Draw selection rectangle
            val p1 = firstPoint
            val p2 = secondPoint
            if (p1 != null && p2 != null) {
                val left = minOf(p1.x, p2.x)
                val top = minOf(p1.y, p2.y)
                val right = maxOf(p1.x, p2.x)
                val bottom = maxOf(p1.y, p2.y)

                // Dim the area outside the selection
                canvas.drawRect(0f, barHeight, width.toFloat(), top, fillPaint)
                canvas.drawRect(0f, top, left, bottom, fillPaint)
                canvas.drawRect(right, top, width.toFloat(), bottom, fillPaint)
                canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), fillPaint)

                // Draw selection border
                canvas.drawRect(left, top, right, bottom, rectPaint)

                // Draw second crosshair
                val size = 30f
                canvas.drawLine(p2.x - size, p2.y, p2.x + size, p2.y, crosshairPaint)
                canvas.drawLine(p2.x, p2.y - size, p2.x, p2.y + size, crosshairPaint)
                canvas.drawCircle(p2.x, p2.y, 8f, crosshairPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action != MotionEvent.ACTION_UP) return true

            val x = event.x
            val y = event.y

            // Ignore taps in the instruction bar
            if (y < 80f) return true

            when {
                firstPoint == null -> {
                    firstPoint = PointF(x, y)
                    invalidate()
                }
                secondPoint == null -> {
                    secondPoint = PointF(x, y)
                    invalidate()

                    // Build the selection rect and fire callback after a brief pause
                    // so the user can see the drawn rectangle on e-ink
                    val p1 = firstPoint!!
                    val p2 = secondPoint!!
                    val rect = Rect(
                        minOf(p1.x, p2.x).toInt(),
                        minOf(p1.y, p2.y).toInt(),
                        maxOf(p1.x, p2.x).toInt(),
                        maxOf(p1.y, p2.y).toInt()
                    )

                    postDelayed({ selectionCallback?.invoke(rect) }, 500)
                }
            }
            return true
        }

        override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent?): Boolean {
            // Back button cancels
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                cancelCallback?.invoke()
                return true
            }
            return super.onKeyUp(keyCode, event)
        }
    }
}
