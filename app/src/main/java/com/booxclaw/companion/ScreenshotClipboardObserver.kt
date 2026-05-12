package com.booxclaw.companion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

class ScreenshotClipboardObserver(
    private val context: Context,
    private val mainHandler: Handler,
    private val onClipboardCopied: (filename: String) -> Unit,
    private val onError: (message: String) -> Unit
) {
    private var observer: ContentObserver? = null
    private var lastProcessedUri: String? = null
    private var lastProcessedTime: Long = 0L
    private var debounceRunnable: Runnable? = null

    companion object {
        private const val TAG = "BooxClaw"
        private const val DEBOUNCE_MS = 500L
        private const val MIN_INTERVAL_MS = 2000L
        private const val RECENCY_THRESHOLD_S = 10L
    }

    fun register() {
        if (observer != null) return

        observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                debounceRunnable?.let { mainHandler.removeCallbacks(it) }
                val runnable = Runnable { processLatestScreenshot() }
                debounceRunnable = runnable
                mainHandler.postDelayed(runnable, DEBOUNCE_MS)
            }
        }

        context.contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            observer!!
        )
        Log.d(TAG, "Screenshot clipboard observer registered")
    }

    fun unregister() {
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        debounceRunnable = null
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
        Log.d(TAG, "Screenshot clipboard observer unregistered")
    }

    fun isRegistered(): Boolean = observer != null

    @Suppress("DEPRECATION")
    private fun processLatestScreenshot() {
        try {
            val now = System.currentTimeMillis()
            if (now - lastProcessedTime < MIN_INTERVAL_MS) return

            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATA,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.SIZE
            )
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, null, null, sortOrder
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return

                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)) ?: return
                val path = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)) ?: ""
                val dateAdded = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE))

                // Filter: must be a screenshot
                val nameLower = name.lowercase()
                val pathLower = path.lowercase()
                if (!nameLower.startsWith("screenshot") && !pathLower.contains("/screenshots/")) return

                // Filter: must be recent
                val nowSeconds = now / 1000
                if (nowSeconds - dateAdded > RECENCY_THRESHOLD_S) return

                // Filter: must have content
                if (size <= 0) return

                // Filter: must not be already processed
                val contentUri = android.content.ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                ).toString()
                if (contentUri == lastProcessedUri) return

                copyToClipboard(Uri.parse(contentUri), name)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing screenshot", e)
            onError(e.message ?: "Unknown error")
        }
    }

    private fun copyToClipboard(sourceUri: Uri, displayName: String) {
        try {
            val clipDir = File(context.cacheDir, "clipboard")
            clipDir.mkdirs()
            val clipFile = File(clipDir, "screenshot_clipboard.jpg")

            // Copy raw bytes — no bitmap decode, no re-encode
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                clipFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: run {
                onError("Could not read screenshot")
                return
            }

            val clipUri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", clipFile
            )
            val clip = ClipData.newUri(context.contentResolver, "Screenshot", clipUri)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(clip)

            lastProcessedUri = sourceUri.toString()
            lastProcessedTime = System.currentTimeMillis()

            Log.d(TAG, "Screenshot copied to clipboard: $displayName")
            mainHandler.post { onClipboardCopied(displayName) }
        } catch (e: Exception) {
            Log.e(TAG, "Error copying to clipboard", e)
            mainHandler.post { onError(e.message ?: "Clipboard copy failed") }
        }
    }
}
