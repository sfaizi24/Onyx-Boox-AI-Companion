package com.booxclaw.companion

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors

object ScreenCaptureHelper {

    private val executor: Executor = Executors.newSingleThreadExecutor()
    private const val MAX_CAPTURE_WIDTH = 1240
    private const val MAX_CAPTURE_HEIGHT = 930

    /**
     * Takes a screenshot using AccessibilityService.takeScreenshot() (Android 11+).
     * Returns the screenshot as a base64-encoded JPEG string via callback.
     */
    fun capture(
        service: AccessibilityService,
        callback: (base64: String?) -> Unit
    ) {
        captureBitmap(service) { bitmap ->
            if (bitmap != null) {
                val scaledBitmap = scaleBitmapIfNeeded(bitmap)
                if (scaledBitmap !== bitmap) {
                    bitmap.recycle()
                }

                callback(bitmapToBase64(scaledBitmap))
                scaledBitmap.recycle()
            } else {
                callback(null)
            }
        }
    }

    /**
     * Takes a screenshot and returns the raw Bitmap (caller must recycle).
     * Used for marquee selection where we need to crop before encoding.
     */
    fun captureBitmap(
        service: AccessibilityService,
        callback: (bitmap: Bitmap?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null)
            return
        }

        service.takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            executor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val hwBitmap = Bitmap.wrapHardwareBuffer(
                        result.hardwareBuffer,
                        result.colorSpace
                    )
                    result.hardwareBuffer.close()

                    if (hwBitmap == null) {
                        callback(null)
                        return
                    }

                    val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                    hwBitmap.recycle()
                    callback(softBitmap)
                }

                override fun onFailure(errorCode: Int) {
                    callback(null)
                }
            }
        )
    }

    /**
     * Crop a bitmap to the given rectangle and encode as base64 JPEG.
     * Clamps the rect to bitmap bounds for safety.
     */
    fun cropAndEncode(bitmap: Bitmap, selection: Rect): String? {
        val left = selection.left.coerceIn(0, bitmap.width - 1)
        val top = selection.top.coerceIn(0, bitmap.height - 1)
        val right = selection.right.coerceIn(left + 1, bitmap.width)
        val bottom = selection.bottom.coerceIn(top + 1, bitmap.height)

        val width = right - left
        val height = bottom - top
        if (width <= 0 || height <= 0) return null

        val cropped = Bitmap.createBitmap(bitmap, left, top, width, height)
        val scaled = scaleBitmapIfNeeded(cropped)
        if (scaled !== cropped) {
            cropped.recycle()
        }

        val base64 = bitmapToBase64(scaled)
        scaled.recycle()
        return base64
    }

    private fun bitmapToBase64(bitmap: Bitmap): String {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap): Bitmap {
        if (bitmap.width <= MAX_CAPTURE_WIDTH && bitmap.height <= MAX_CAPTURE_HEIGHT) {
            return bitmap
        }

        val scale = minOf(
            MAX_CAPTURE_WIDTH.toFloat() / bitmap.width.toFloat(),
            MAX_CAPTURE_HEIGHT.toFloat() / bitmap.height.toFloat()
        )
        val scaledWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val scaledHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
    }
}
