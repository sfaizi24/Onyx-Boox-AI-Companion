package com.booxclaw.companion

import android.view.View

/**
 * Wrapper around the Onyx SDK for e-ink display optimization.
 * Uses reflection to avoid hard compile-time dependency failures
 * if the SDK isn't available at runtime.
 */
object EInkHelper {

    private var epdControllerClass: Class<*>? = null
    private var updateModeClass: Class<*>? = null
    private var guMode: Any? = null
    private var gcMode: Any? = null
    private var isAvailable = false

    init {
        try {
            epdControllerClass = Class.forName("com.onyx.android.sdk.device.EpdController")
            updateModeClass = Class.forName("com.onyx.android.sdk.device.UpdateMode")
            guMode = updateModeClass?.getField("GU")?.get(null)
            gcMode = updateModeClass?.getField("GC")?.get(null)
            isAvailable = true
        } catch (_: Exception) {
            isAvailable = false
        }
    }

    /**
     * Set partial refresh mode on a view (fast, no full flash).
     * Use for overlay content that updates frequently.
     */
    fun setPartialRefresh(view: View) {
        if (!isAvailable) return
        try {
            val method = epdControllerClass?.getMethod(
                "setViewRefreshMode",
                View::class.java,
                updateModeClass
            )
            method?.invoke(null, view, guMode)
        } catch (_: Exception) {
            // Silently fail on non-Onyx devices
        }
    }

    /**
     * Force a full e-ink refresh (GC mode) to clear ghosting.
     */
    fun forceFullRefresh(view: View) {
        if (!isAvailable) return
        try {
            val method = epdControllerClass?.getMethod(
                "setViewRefreshMode",
                View::class.java,
                updateModeClass
            )
            method?.invoke(null, view, gcMode)
            view.invalidate()
        } catch (_: Exception) {
            // Silently fail on non-Onyx devices
        }
    }
}
