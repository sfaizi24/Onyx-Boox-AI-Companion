package com.booxclaw.companion

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.util.UUID

class CompanionAccessibilityService : AccessibilityService(), GatewayClient.Listener {

    private lateinit var gatewayClient: GatewayClient
    private lateinit var floatingButton: FloatingButtonView
    private lateinit var chatOverlay: ChatOverlayView
    private lateinit var prefs: SharedPreferences
    private lateinit var wm: WindowManager

    private var pendingScreenshot: String? = null
    private var marqueeSelection: MarqueeSelectionView? = null
    private var marqueeScreenshotBitmap: Bitmap? = null
    private var screenshotObserver: ScreenshotClipboardObserver? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var historyFetchGen = 0L
    private val renamedSessions = mutableSetOf<String>()

    companion object {
        var instance: CompanionAccessibilityService? = null
            private set
        private const val CAPTURE_DELAY_MS = 300L
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        runStartupStage(1, "Read SharedPreferences") {
            prefs = getSharedPreferences("booxclaw", MODE_PRIVATE)
        }

        val gatewaySettings = runStartupStage(2, "Resolve gateway settings") {
            GatewaySettings.load(prefs)
        }

        runStartupStage(3, "Create GatewayClient") {
            gatewayClient = GatewayClient(gatewaySettings.gatewayUrl, gatewaySettings.gatewayToken, prefs, gatewaySettings.agentName)
            gatewayClient.setListener(this)
        }

        runStartupStage(4, "Acquire WindowManager") {
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
        }

        runStartupStage(5, "Initialize Markdown Renderer") {
            MarkdownRenderer.init(this)
        }

        runStartupStage(6, "Create ChatOverlayView") {
            chatOverlay = ChatOverlayView(
                context = this,
                windowManager = wm,
                onSend = ::onUserSendMessage,
                onCapture = ::onCaptureRequest,
                onSelectArea = ::onMarqueeRequest,
                onClose = { floatingButton.show() },
                onSessionSwitch = ::onSessionSwitch,
                onPrefsChanged = ::onPrefsChanged,
                onClear = ::onClearChat,
                onDeleteChat = ::onDeleteChat,
                onRequestSessionList = ::onRequestSessionList
            )
        }

        runStartupStage(7, "Restore session/model/thinking preferences") {
            val lastSession = prefs.getString("last_named_session", "boox") ?: "boox"
            val modelIdx = prefs.getInt("model_index", 0)
            val thinkingIdx = prefs.getInt("thinking_index", 0)

            val textSize = prefs.getFloat("text_size_sp", 16f)

            chatOverlay.agentName = gatewayClient.agentName
            chatOverlay.setSessionState(lastSession, null)
            chatOverlay.setModelIndex(modelIdx)
            chatOverlay.setThinkingIndex(thinkingIdx)
            chatOverlay.setTextSizeSp(textSize)

            val agentName = gatewayClient.agentName
            val sessionKey = when (lastSession) {
                "main" -> "agent:$agentName:main"
                else -> "agent:$agentName:boox"
            }
            gatewayClient.setSessionKey(sessionKey)
        }

        runStartupStage(8, "Create FloatingButtonView") {
            floatingButton = FloatingButtonView(
                context = this,
                windowManager = wm,
                onTap = ::onFloatingButtonTap,
                onLongPress = ::onFloatingButtonLongPress
            )
        }

        runStartupStage(9, "Show floating button") {
            floatingButton.show()
        }

        runStartupStage(10, "Register screenshot clipboard observer") {
            val enabled = prefs.getBoolean("screenshot_clipboard_enabled", false)
            if (enabled) {
                screenshotObserver = ScreenshotClipboardObserver(
                    context = this,
                    mainHandler = mainHandler,
                    onClipboardCopied = ::onScreenshotCopied,
                    onError = ::onScreenshotCopyError
                )
                screenshotObserver?.register()
            }
        }

        runStartupStage(11, "Connect gateway client") {
            gatewayClient.connect()
        }

        Log.d("BooxClaw", "onServiceConnected completed")
    }

    override fun onDestroy() {
        instance = null
        screenshotObserver?.unregister()
        screenshotObserver = null
        if (::floatingButton.isInitialized) {
            floatingButton.hide()
        }
        if (::chatOverlay.isInitialized) {
            chatOverlay.hide()
        }
        marqueeSelection?.hide()
        marqueeSelection = null
        marqueeScreenshotBitmap?.recycle()
        marqueeScreenshotBitmap = null
        pendingScreenshot = null
        if (::gatewayClient.isInitialized) {
            gatewayClient.disconnect()
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We only need the service for overlays and screenshots;
        // no need to process accessibility events.
    }

    override fun onInterrupt() {
        // Required override - nothing to do.
    }

    override fun onConnected() {
        chatOverlay.setConnectionHealthy(true)
        chatOverlay.setConnectionStatus("Connected")

        Log.d("BooxClaw", "onConnected: supportsMethod(chat.history)=${gatewayClient.supportsMethod("chat.history")}")

        val currentKey = gatewayClient.sessionKey
        if (gatewayClient.supportsMethod("chat.history")
            && chatOverlay.needsHistoryLoad(currentKey)) {

            val gen = ++historyFetchGen
            chatOverlay.showLoading("Loading history...")
            gatewayClient.fetchHistory(currentKey) { messages ->
                if (historyFetchGen == gen) {
                    if (messages != null) {
                        chatOverlay.markHistoryLoaded(currentKey)
                        if (messages.isNotEmpty()) {
                            chatOverlay.loadHistoryMessages(currentKey, messages)
                        }
                    }
                    chatOverlay.hideLoading()
                }
            }
        }
    }

    override fun onDisconnected() {
        chatOverlay.setConnectionHealthy(false)
        chatOverlay.setConnectionStatus("Disconnected")
    }

    override fun onStreamDelta(delta: String) {
        chatOverlay.appendStreamDelta(delta)
    }

    override fun onResponse(text: String) {
        chatOverlay.finalizeStreamingMessage(text)
        chatOverlay.hideLoading()
        maybeAutoRenameSession(text)
    }

    override fun onError(message: String) {
        chatOverlay.appendMessage("Error", message)
        chatOverlay.hideLoading()
    }

    override fun onStatus(message: String?) {
        chatOverlay.setConnectionStatus(message)
    }

    private fun onScreenshotCopied(filename: String) {
        Log.d("BooxClaw", "Screenshot copied to clipboard: $filename")
        if (::chatOverlay.isInitialized && chatOverlay.isVisible()) {
            chatOverlay.appendMessage("System", "Screenshot copied to clipboard.")
        }
        if (::floatingButton.isInitialized) {
            floatingButton.showBriefFeedback("\u2713")
        }
    }

    private fun onScreenshotCopyError(message: String) {
        Log.e("BooxClaw", "Screenshot clipboard error: $message")
    }

    fun setScreenshotClipboardEnabled(enabled: Boolean) {
        if (enabled && screenshotObserver == null) {
            screenshotObserver = ScreenshotClipboardObserver(
                context = this,
                mainHandler = mainHandler,
                onClipboardCopied = ::onScreenshotCopied,
                onError = ::onScreenshotCopyError
            )
            screenshotObserver?.register()
        } else if (!enabled) {
            screenshotObserver?.unregister()
            screenshotObserver = null
        }
    }

    private fun onFloatingButtonTap() {
        floatingButton.hide()
        chatOverlay.show()

        // If the gateway gave up reconnecting (e.g. rapid auth failures after
        // idle), kick off a fresh connection attempt when the user opens the overlay.
        if (!gatewayClient.isConnected) {
            gatewayClient.connect()
        }
    }

    private fun onFloatingButtonLongPress() {
        floatingButton.hide()
        chatOverlay.show()
        onCaptureRequest()
    }

    private fun onCaptureRequest() {
        pendingScreenshot = null
        chatOverlay.showLoading(getString(R.string.status_capturing))
        chatOverlay.hideForCapture()
        floatingButton.hideForCapture()

        mainHandler.postDelayed({
            ScreenCaptureHelper.capture(this) { base64 ->
                mainHandler.post {
                    chatOverlay.showAfterCapture()
                    floatingButton.showAfterCapture()
                    if (base64 != null) {
                        pendingScreenshot = base64
                        chatOverlay.appendMessage("System", "Screen captured. Type your question or tap Send for a general analysis.")
                    } else {
                        pendingScreenshot = null
                        chatOverlay.appendMessage("Error", "Failed to capture screen.")
                    }
                    chatOverlay.hideLoading()
                }
            }
        }, CAPTURE_DELAY_MS)
    }

    private fun onMarqueeRequest() {
        pendingScreenshot = null
        chatOverlay.showLoading(getString(R.string.status_capturing))
        chatOverlay.hideForCapture()
        floatingButton.hideForCapture()

        mainHandler.postDelayed({
            ScreenCaptureHelper.captureBitmap(this) { bitmap ->
                mainHandler.post {
                    if (bitmap == null) {
                        pendingScreenshot = null
                        chatOverlay.showAfterCapture()
                        floatingButton.showAfterCapture()
                        chatOverlay.appendMessage("Error", "Failed to capture screen for selection.")
                        chatOverlay.hideLoading()
                        return@post
                    }

                    marqueeScreenshotBitmap?.recycle()
                    marqueeScreenshotBitmap = bitmap
                    chatOverlay.hideLoading()

                    marqueeSelection = MarqueeSelectionView(
                        context = this,
                        windowManager = wm,
                        onSelection = { rect ->
                            val bmp = marqueeScreenshotBitmap
                            if (bmp != null) {
                                val base64 = ScreenCaptureHelper.cropAndEncode(bmp, rect)
                                bmp.recycle()
                                marqueeScreenshotBitmap = null

                                if (base64 != null) {
                                    pendingScreenshot = base64
                                    chatOverlay.showAfterCapture()
                                    floatingButton.showAfterCapture()
                                    chatOverlay.appendMessage("System", "Region captured. Type your question or tap Send for analysis.")
                                } else {
                                    pendingScreenshot = null
                                    chatOverlay.showAfterCapture()
                                    floatingButton.showAfterCapture()
                                    chatOverlay.appendMessage("Error", "Selection too small. Try again.")
                                }
                            }
                            marqueeSelection = null
                        },
                        onCancel = {
                            pendingScreenshot = null
                            marqueeScreenshotBitmap?.recycle()
                            marqueeScreenshotBitmap = null
                            chatOverlay.showAfterCapture()
                            floatingButton.showAfterCapture()
                            marqueeSelection = null
                        }
                    )
                    marqueeSelection?.show()
                }
            }
        }, CAPTURE_DELAY_MS)
    }

    private fun onSessionSwitch(sessionKey: String) {
        historyFetchGen++

        chatOverlay.hideLoading()
        gatewayClient.setSessionKey(sessionKey)
        pendingScreenshot = null

        // Persist -- only save named sessions for restart
        val agentName = gatewayClient.agentName
        val editor = prefs.edit()
        when (sessionKey) {
            "agent:$agentName:boox" -> editor.putString("last_named_session", "boox")
            "agent:$agentName:main" -> editor.putString("last_named_session", "main")
        }
        editor.putString("current_session_key", sessionKey)
        editor.apply()

        // Fetch history if connected and method is supported and not already loaded
        if (gatewayClient.isConnected
            && gatewayClient.supportsMethod("chat.history")
            && chatOverlay.needsHistoryLoad(sessionKey)) {

            val gen = historyFetchGen
            chatOverlay.showLoading("Loading history...")
            gatewayClient.fetchHistory(sessionKey) { messages ->
                if (historyFetchGen == gen) {
                    if (messages != null) {
                        chatOverlay.markHistoryLoaded(sessionKey)
                        if (messages.isNotEmpty()) {
                            chatOverlay.loadHistoryMessages(sessionKey, messages)
                        }
                    }
                    chatOverlay.hideLoading()
                }
            }
        }
    }

    private fun onClearChat() {
        historyFetchGen++
        chatOverlay.clearMessages()
        pendingScreenshot = null

        val sessionKey = gatewayClient.sessionKey
        if (gatewayClient.isConnected) {
            gatewayClient.clearSessionContext(sessionKey) { ok ->
                mainHandler.post {
                    if (ok) {
                        chatOverlay.appendMessage("System", "Chat cleared.")
                    } else {
                        chatOverlay.appendMessage("System", "Local chat cleared. Gateway context may persist.")
                    }
                }
            }
        }
    }

    private fun onDeleteChat() {
        val sessionKey = gatewayClient.sessionKey
        val sessionLabel = chatOverlay.currentSessionLabel
        pendingScreenshot = null

        if (!gatewayClient.isConnected) {
            chatOverlay.appendMessage("System", "Not connected. Cannot delete session.")
            return
        }

        chatOverlay.showLoading("Deleting...")
        gatewayClient.deleteSession(sessionKey) { ok ->
            mainHandler.post {
                chatOverlay.hideLoading()
                if (ok) {
                    historyFetchGen++
                    chatOverlay.clearMessages()
                    if (sessionLabel in listOf("boox", "main")) {
                        chatOverlay.appendMessage("System", "Session deleted and recreated.")
                    } else {
                        chatOverlay.switchToSession("boox")
                        onSessionSwitch(chatOverlay.currentSessionKey)
                        chatOverlay.appendMessage("System", "Chat deleted.")
                    }
                } else {
                    chatOverlay.appendMessage("System", "Could not delete session on gateway.")
                }
            }
        }
    }

    private fun onRequestSessionList() {
        if (!gatewayClient.isConnected) {
            chatOverlay.showSessionDialog(emptyList())
            return
        }
        chatOverlay.showLoading("Loading sessions...")
        gatewayClient.fetchSessionList { sessions ->
            mainHandler.post {
                chatOverlay.hideLoading()
                chatOverlay.showSessionDialog(sessions ?: emptyList())
            }
        }
    }

    private fun maybeAutoRenameSession(firstResponse: String) {
        val sessionKey = gatewayClient.sessionKey
        val label = chatOverlay.currentSessionLabel

        if (!label.startsWith("chat-")) return
        if (sessionKey in renamedSessions) return
        if (chatOverlay.sessionDisplayNames.containsKey(sessionKey)) return
        renamedSessions.add(sessionKey)

        val title = generateLocalTitle(firstResponse)
        if (title.isNotBlank()) {
            chatOverlay.setSessionDisplayName(sessionKey, title)

            if (gatewayClient.supportsMethod("sessions.update")) {
                gatewayClient.sendRequest("sessions.update", JSONObject().apply {
                    put("sessionKey", sessionKey)
                    put("label", title)
                }) { _, _, _ -> /* best effort */ }
            }
        }
    }

    private fun generateLocalTitle(response: String): String {
        val firstLine = response.lineSequence().firstOrNull { it.isNotBlank() } ?: return ""
        val cleaned = firstLine
            .removePrefix("#")
            .removePrefix("*")
            .trim()
            .take(20)
        // Break at last word boundary if possible
        val spaceIdx = cleaned.lastIndexOf(' ')
        return if (cleaned.length >= 20 && spaceIdx > 8) cleaned.substring(0, spaceIdx) else cleaned
    }

    private fun onPrefsChanged() {
        prefs.edit()
            .putInt("model_index", chatOverlay.modelIndex)
            .putInt("thinking_index", chatOverlay.thinkingIndex)
            .putFloat("text_size_sp", chatOverlay.textSizeSp)
            .apply()
    }

    private fun onUserSendMessage(text: String) {
        val screenshot = pendingScreenshot
        if (text.isBlank() && screenshot == null) {
            chatOverlay.appendMessage("Error", "Enter a message or capture the screen first.")
            return
        }

        if (!gatewayClient.isConnected) {
            val status = gatewayClient.connectionStatusMessage ?: "Disconnected"
            chatOverlay.setConnectionStatus(status)
            chatOverlay.appendMessage(
                "Error",
                if (status.contains("pairing", ignoreCase = true)) {
                    "Gateway access is waiting for device approval."
                } else {
                    "Not connected to a gateway. $status"
                }
            )
            return
        }

        if (text.isNotBlank()) {
            chatOverlay.appendMessage("You", text)
        } else {
            chatOverlay.appendMessage("You", "[Screenshot]")
        }
        chatOverlay.showLoading(getString(R.string.status_thinking))
        pendingScreenshot = null

        val messageText = if (screenshot != null && text.isBlank()) {
            "What is shown on this screen? Provide a helpful analysis."
        } else {
            text
        }

        gatewayClient.sendMessage(messageText, screenshot)
    }

    private fun <T> runStartupStage(stage: Int, description: String, action: () -> T): T {
        Log.d("BooxClaw", "Stage $stage start: $description")
        return try {
            action().also {
                Log.d("BooxClaw", "Stage $stage success: $description")
            }
        } catch (t: Throwable) {
            Log.e("BooxClaw", "Stage $stage failure: $description", t)
            throw t
        }
    }

}
