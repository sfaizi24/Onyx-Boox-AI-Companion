package com.booxclaw.companion

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isVisible

class ChatOverlayView(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onSend: (message: String) -> Unit,
    private val onCapture: () -> Unit,
    private val onSelectArea: () -> Unit,
    private val onClose: () -> Unit,
    private val onSessionSwitch: (sessionKey: String) -> Unit,
    private val onPrefsChanged: () -> Unit,
    private val onClear: () -> Unit,
    private val onDeleteChat: () -> Unit,
    private val onRequestSessionList: () -> Unit
) {
    private var view: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val messages = mutableListOf<ChatMessage>()
    private var connectionStatus: String? = null
    private var activityStatus: String? = null
    private var connectionHealthy = false

    private val density = context.resources.displayMetrics.density

    // Persist position and height across show/hide
    private var savedX = 0
    private var savedY = 0
    private var savedHeight = (300 * density).toInt()
    private val minHeight = (80 * density).toInt()
    private val screenHeight = context.resources.displayMetrics.heightPixels
    private val maxHeight = screenHeight

    // Drag tracking (move)
    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    // Resize tracking
    private var initialHeight = 0
    private var initialResizeTouchY = 0f

    // Streaming state
    private var streamingView: View? = null
    private var streamingTextView: TextView? = null
    private val streamingText = StringBuilder()
    private var pendingRefreshRunnable: Runnable? = null

    // Session management
    private val sessionTranscripts = mutableMapOf<String, List<ChatMessage>>()
    var currentSessionLabel = "boox"
        private set
    var agentName: String = "main"
    private var tempSessionKey: String? = null
    private val historyLoadedSessions = mutableSetOf<String>()
    val sessionDisplayNames = mutableMapOf<String, String>()
    private var sessionDialogView: View? = null

    // Model and thinking selection
    var modelIndex = 0
        private set
    var thinkingIndex = 0
        private set

    // Text size
    var textSizeSp = 16f
        private set

    val currentSessionKey: String
        get() = when (currentSessionLabel) {
            "boox" -> "agent:$agentName:boox"
            "main" -> "agent:$agentName:main"
            else -> "agent:$agentName:$currentSessionLabel"
        }

    val currentModel: String?
        get() = MODEL_IDS[modelIndex]

    val currentThinking: String?
        get() = THINKING_VALUES[thinkingIndex]

    private companion object {
        const val STREAM_REFRESH_DEBOUNCE_MS = 300L
        const val TEXT_SIZE_MIN = 12f
        const val TEXT_SIZE_MAX = 28f
        const val TEXT_SIZE_STEP = 2f
        val SESSION_NAMED = listOf("boox", "main")
        val MODEL_LABELS = listOf("Sonnet", "Opus", "Haiku")
        val MODEL_IDS = listOf<String?>(null, "anthropic/claude-opus-4-6", "anthropic/claude-haiku-4-5")
        val THINKING_LABELS = listOf("Default", "High", "Off")
        val THINKING_VALUES = listOf<String?>(null, "high", "off")
    }

    fun show() {
        if (isShowing) return

        view = LayoutInflater.from(context).inflate(R.layout.overlay_chat, null)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            savedHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }

        setupButtons()
        setupInput()
        setupKeyboardDismiss()
        setupDrag()
        setupResize()

        // Apply current button labels from in-memory state
        updateSessionButtonLabel()
        updateModelButtonLabel()
        updateThinkingButtonLabel()

        windowManager.addView(view, layoutParams)
        isShowing = true

        // Rebuild message views from data
        rebuildMessageViews()

        applyStatus()
        refreshEInk()
    }

    fun hide() {
        if (!isShowing) return
        captureHidden = false
        cancelPendingRefresh()
        layoutParams?.let {
            savedX = it.x
            savedY = it.y
            savedHeight = it.height
        }
        view?.let { windowManager.removeView(it) }
        view = null
        layoutParams = null
        isShowing = false
        // Clear view refs -- they belong to the removed view tree
        streamingView = null
        streamingTextView = null
    }

    fun isVisible(): Boolean = isShowing

    private var captureHidden = false

    fun hideForCapture() {
        if (!isShowing || captureHidden) return
        val v = view ?: return
        dismissKeyboard()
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

    fun appendMessage(sender: String, text: String) {
        mainHandler.post {
            val msg = ChatMessage(sender, text)
            messages.add(msg)

            val container = view?.findViewById<LinearLayout>(R.id.llMessages)
            if (container != null) {
                val bubble = MessageBubbleView.create(context, msg, textSizeSp)
                container.addView(bubble)
            }

            scrollToBottom()
            refreshEInk()
        }
    }

    fun appendStreamDelta(delta: String) {
        mainHandler.post {
            if (streamingTextView == null) {
                // First delta -- create a new streaming message bubble
                streamingText.clear()
                streamingText.append(delta)
                val msg = ChatMessage("Claude", delta, isStreaming = true)
                messages.add(msg)
                val bubble = MessageBubbleView.create(context, msg, textSizeSp)
                streamingView = bubble
                streamingTextView = bubble.findViewWithTag("bodyText")
                view?.findViewById<LinearLayout>(R.id.llMessages)?.addView(bubble)
            } else {
                streamingText.append(delta)
                streamingTextView?.text = streamingText.toString()
            }
            scrollToBottom()
            debounceEInkRefresh()
        }
    }

    fun finalizeStreamingMessage(fullText: String) {
        mainHandler.post {
            if (streamingTextView != null) {
                // Stream was in progress -- finalize the existing bubble
                if (messages.isNotEmpty() && messages.last().isStreaming) {
                    messages[messages.lastIndex] = ChatMessage("Claude", fullText, isStreaming = false)
                }
                streamingTextView?.let { tv ->
                    MarkdownRenderer.setMarkdown(tv, fullText)
                }
                streamingView = null
                streamingTextView = null
                streamingText.clear()
                cancelPendingRefresh()
            } else {
                // No streaming deltas arrived -- add as a regular message
                val msg = ChatMessage("Claude", fullText)
                messages.add(msg)
                val container = view?.findViewById<LinearLayout>(R.id.llMessages)
                if (container != null) {
                    val bubble = MessageBubbleView.create(context, msg, textSizeSp)
                    container.addView(bubble)
                }
            }
            scrollToBottom()
            refreshEInk()
        }
    }

    fun showLoading(statusText: String = context.getString(R.string.status_thinking)) {
        mainHandler.post {
            // Clean up any stale streaming state
            streamingView = null
            streamingTextView = null
            streamingText.clear()
            cancelPendingRefresh()

            activityStatus = statusText
            setSendControlsEnabled(false)
            applyStatus()
        }
    }

    fun hideLoading() {
        mainHandler.post {
            activityStatus = null
            setSendControlsEnabled(true)
            applyStatus()
        }
    }

    fun clearMessages() {
        mainHandler.post {
            messages.clear()
            streamingView = null
            streamingTextView = null
            streamingText.clear()
            cancelPendingRefresh()
            view?.findViewById<LinearLayout>(R.id.llMessages)?.removeAllViews()
            refreshEInk()
        }
    }

    fun setConnectionStatus(statusText: String?) {
        mainHandler.post {
            connectionStatus = statusText
            applyStatus()
        }
    }

    fun setConnectionHealthy(healthy: Boolean) {
        mainHandler.post {
            connectionHealthy = healthy
            applyStatus()
        }
    }

    // --- History loading ---

    fun needsHistoryLoad(sessionKey: String): Boolean =
        sessionKey !in historyLoadedSessions

    fun markHistoryLoaded(sessionKey: String) {
        historyLoadedSessions.add(sessionKey)
    }

    fun loadHistoryMessages(sessionKey: String, messages: List<ChatMessage>) {
        val targetLabel = when (sessionKey) {
            "agent:$agentName:boox" -> "boox"
            "agent:$agentName:main" -> "main"
            else -> sessionKey.removePrefix("agent:$agentName:")
        }

        if (targetLabel == currentSessionLabel) {
            this.messages.clear()
            this.messages.addAll(messages)
            sessionTranscripts[targetLabel] = this.messages.toList()
            rebuildMessageViews()
            refreshEInk()
        } else {
            sessionTranscripts[targetLabel] = messages.toList()
        }
    }

    // --- State restoration from SharedPreferences ---

    fun setSessionState(label: String, tempKey: String?) {
        currentSessionLabel = label
        tempSessionKey = tempKey
    }

    fun setModelIndex(index: Int) {
        modelIndex = index.coerceIn(0, MODEL_LABELS.size - 1)
    }

    fun setThinkingIndex(index: Int) {
        thinkingIndex = index.coerceIn(0, THINKING_LABELS.size - 1)
    }

    fun setTextSizeSp(size: Float) {
        textSizeSp = size.coerceIn(TEXT_SIZE_MIN, TEXT_SIZE_MAX)
    }

    // --- Session management ---

    private fun saveCurrentTranscript() {
        sessionTranscripts[currentSessionLabel] = messages.toList()
    }

    private fun restoreTranscript(label: String) {
        // Clear streaming state
        streamingView = null
        streamingTextView = null
        streamingText.clear()
        cancelPendingRefresh()

        val saved = sessionTranscripts[label]
        messages.clear()
        if (saved != null) {
            messages.addAll(saved)
        }
        rebuildMessageViews()
    }

    private fun showSessionPicker() {
        onRequestSessionList()
    }

    fun switchToSession(label: String) {
        saveCurrentTranscript()
        currentSessionLabel = label
        restoreTranscript(label)
        updateSessionButtonLabel()
        updateDeleteButtonVisibility()
        refreshEInk()
    }

    fun setSessionDisplayName(sessionKey: String, name: String) {
        sessionDisplayNames[sessionKey] = name
        if (currentSessionKey == sessionKey) {
            updateSessionButtonLabel()
            refreshEInk()
        }
    }

    fun showSessionDialog(sessions: List<SessionInfo>) {
        mainHandler.post {
            val v = view ?: return@post
            dismissSessionDialog()

            val dialogContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFFFFFFFF.toInt())
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }

            val allSessions = buildSessionList(sessions)

            for (session in allSessions) {
                val displayLabel = formatSessionLabel(session)
                val btn = Button(context).apply {
                    text = displayLabel
                    textSize = 16f
                    setTextColor(0xFF000000.toInt())
                    setBackgroundColor(
                        if (session.key == currentSessionKey) 0xFFDDDDDD.toInt()
                        else 0xFFFFFFFF.toInt()
                    )
                    minimumHeight = dp(48)
                    setOnClickListener {
                        dismissSessionDialog()
                        selectSession(session)
                    }
                }
                dialogContainer.addView(btn)
            }

            val cancelBtn = Button(context).apply {
                text = "Cancel"
                textSize = 16f
                setTextColor(0xFF000000.toInt())
                minimumHeight = dp(48)
                setOnClickListener { dismissSessionDialog() }
            }
            dialogContainer.addView(cancelBtn)

            showDialogOverlay(dialogContainer)
            refreshEInk()
        }
    }

    private fun dismissSessionDialog() {
        val dialog = sessionDialogView ?: return
        val sv = view?.findViewById<ScrollView>(R.id.svMessages) ?: return
        val parent = sv.parent as? FrameLayout
        if (parent != null) {
            parent.removeView(dialog)
            sessionDialogView = null
            refreshEInk()
        }
    }

    private fun showDialogOverlay(content: View) {
        val sv = view?.findViewById<ScrollView>(R.id.svMessages) ?: return
        val svParent = sv.parent as? android.view.ViewGroup ?: return

        // Wrap svMessages in a FrameLayout if not already wrapped
        if (svParent !is FrameLayout || svParent.id == R.id.llMessages) {
            val index = svParent.indexOfChild(sv)
            val svLayoutParams = sv.layoutParams
            svParent.removeView(sv)

            val frame = FrameLayout(context).apply {
                layoutParams = svLayoutParams
            }
            frame.addView(sv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            svParent.addView(frame, index)

            val scrollContent = ScrollView(context).apply {
                setBackgroundColor(0xFFFFFFFF.toInt())
                addView(content)
            }
            frame.addView(scrollContent, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            sessionDialogView = scrollContent
        } else {
            val scrollContent = ScrollView(context).apply {
                setBackgroundColor(0xFFFFFFFF.toInt())
                addView(content)
            }
            svParent.addView(scrollContent, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            sessionDialogView = scrollContent
        }
    }

    private fun selectSession(session: SessionInfo) {
        saveCurrentTranscript()
        val prefix = "agent:$agentName:"
        val label = if (session.key.startsWith(prefix)) {
            session.key.removePrefix(prefix).ifBlank { session.label }
        } else {
            session.label
        }
        currentSessionLabel = label
        restoreTranscript(label)
        updateSessionButtonLabel()
        updateDeleteButtonVisibility()
        refreshEInk()
        onSessionSwitch(session.key)
    }

    private fun buildSessionList(remote: List<SessionInfo>): List<SessionInfo> {
        val result = mutableListOf<SessionInfo>()
        val seen = mutableSetOf<String>()

        // Always include named sessions
        for (named in SESSION_NAMED) {
            val key = "agent:$agentName:$named"
            val displayName = sessionDisplayNames[key] ?: named
            result.add(SessionInfo(key, displayName))
            seen.add(key)
        }

        // Add current temp session if exists
        val temp = tempSessionKey
        if (temp != null) {
            val key = "agent:$agentName:$temp"
            if (key !in seen) {
                val displayName = sessionDisplayNames[key] ?: "new"
                result.add(SessionInfo(key, displayName))
                seen.add(key)
            }
        }

        // Add remote sessions not already present, filtering out internal ones
        for (session in remote) {
            if (session.key in seen) continue
            val suffix = session.key.removePrefix("agent:$agentName:")
            // Skip subagent sessions, internal keys, and other non-user sessions
            if (suffix.contains("SUBAGENT", ignoreCase = true)) continue
            if (suffix.contains("subagent", ignoreCase = true)) continue
            if (suffix.startsWith("system:")) continue
            if (suffix.startsWith("internal:")) continue
            result.add(session)
            seen.add(session.key)
        }

        return result
    }

    private fun formatSessionLabel(session: SessionInfo): String {
        // Check for a saved display name first
        val displayName = sessionDisplayNames[session.key]
        if (displayName != null) return displayName

        // Use the gateway-provided label if it differs from the raw key
        if (session.label != session.key && session.label.isNotBlank()) {
            return if (session.label.length > 20) session.label.take(20) else session.label
        }

        // Clean up raw keys for display
        val stripped = session.key.removePrefix("agent:$agentName:")
        return when {
            stripped.startsWith("telegram:direct:") -> "Telegram DM"
            stripped.startsWith("telegram:slash:") -> "Telegram Cmd"
            stripped.startsWith("telegram:") -> "Telegram"
            stripped.startsWith("discord:") -> "Discord"
            stripped.startsWith("slack:") -> "Slack"
            stripped.startsWith("chat-") -> "new"
            else -> if (stripped.length > 20) stripped.take(20) else stripped
        }
    }

    fun isNewTempSession(): Boolean =
        currentSessionLabel.startsWith("chat-") && messages.count { it.sender == "Claude" } == 0

    private fun createNewSession() {
        // TODO: Conversation forking -- allow branching a conversation at a specific message point
        saveCurrentTranscript()

        // Discard previous temp session
        val oldTemp = tempSessionKey
        if (oldTemp != null) {
            sessionTranscripts.remove(oldTemp)
        }

        val ts = System.currentTimeMillis()
        val newLabel = "chat-$ts"
        tempSessionKey = newLabel
        currentSessionLabel = newLabel

        messages.clear()
        streamingView = null
        streamingTextView = null
        streamingText.clear()
        cancelPendingRefresh()
        rebuildMessageViews()

        updateSessionButtonLabel()
        updateDeleteButtonVisibility()
        refreshEInk()
        onSessionSwitch(currentSessionKey)
        appendMessage("System", "New chat session started.")
    }

    // --- Button label updates ---

    private fun updateDeleteButtonVisibility() {
        val isProtected = currentSessionLabel == "boox" || currentSessionLabel == "main"
        view?.findViewById<Button>(R.id.btnDelete)?.visibility =
            if (isProtected) View.GONE else View.VISIBLE
    }

    private fun updateSessionButtonLabel() {
        val displayName = sessionDisplayNames[currentSessionKey]
        val label = displayName ?: when (currentSessionLabel) {
            "boox" -> "boox"
            "main" -> "main"
            else -> "new"
        }
        val truncated = if (label.length > 20) label.take(20) + ".." else label
        view?.findViewById<Button>(R.id.btnSession)?.text = truncated
    }

    private fun updateModelButtonLabel() {
        view?.findViewById<Button>(R.id.btnModel)?.text = MODEL_LABELS[modelIndex]
    }

    private fun updateThinkingButtonLabel() {
        view?.findViewById<Button>(R.id.btnThinking)?.text = THINKING_LABELS[thinkingIndex]
    }

    // --- View setup ---

    private fun rebuildMessageViews() {
        val container = view?.findViewById<LinearLayout>(R.id.llMessages) ?: return
        container.removeAllViews()

        // Reset streaming view refs since we're rebuilding
        streamingView = null
        streamingTextView = null

        for (msg in messages) {
            val bubble = MessageBubbleView.create(context, msg, textSizeSp)
            container.addView(bubble)

            // Re-wire streaming refs if the last message is still streaming
            if (msg.isStreaming) {
                streamingView = bubble
                streamingTextView = bubble.findViewWithTag("bodyText")
                // Restore the full accumulated text
                if (streamingText.isNotEmpty()) {
                    streamingTextView?.text = streamingText.toString()
                }
            }
        }

        if (messages.isNotEmpty()) {
            scrollToBottom()
        }
    }

    private fun setupButtons() {
        view?.findViewById<Button>(R.id.btnClose)?.setOnClickListener {
            hide()
            onClose()
        }

        view?.findViewById<Button>(R.id.btnCapture)?.setOnClickListener {
            onCapture()
        }

        view?.findViewById<Button>(R.id.btnSelect)?.setOnClickListener {
            onSelectArea()
        }

        view?.findViewById<Button>(R.id.btnSend)?.setOnClickListener {
            sendCurrentMessage()
        }


        view?.findViewById<Button>(R.id.btnClear)?.setOnClickListener {
            onClear()
        }

        view?.findViewById<Button>(R.id.btnDelete)?.setOnClickListener {
            onDeleteChat()
        }
        updateDeleteButtonVisibility()

        view?.findViewById<Button>(R.id.btnNew)?.setOnClickListener {
            createNewSession()
        }

        view?.findViewById<Button>(R.id.btnSession)?.setOnClickListener {
            showSessionPicker()
        }

        view?.findViewById<Button>(R.id.btnModel)?.setOnClickListener {
            modelIndex = (modelIndex + 1) % MODEL_LABELS.size
            updateModelButtonLabel()
            refreshEInk()
            onPrefsChanged()
        }

        view?.findViewById<Button>(R.id.btnThinking)?.setOnClickListener {
            thinkingIndex = (thinkingIndex + 1) % THINKING_LABELS.size
            updateThinkingButtonLabel()
            refreshEInk()
            onPrefsChanged()
        }

        view?.findViewById<Button>(R.id.btnTextSmaller)?.setOnClickListener {
            if (textSizeSp > TEXT_SIZE_MIN) {
                textSizeSp = (textSizeSp - TEXT_SIZE_STEP).coerceAtLeast(TEXT_SIZE_MIN)
                rebuildMessageViews()
                refreshEInk()
                onPrefsChanged()
            }
        }

        view?.findViewById<Button>(R.id.btnTextLarger)?.setOnClickListener {
            if (textSizeSp < TEXT_SIZE_MAX) {
                textSizeSp = (textSizeSp + TEXT_SIZE_STEP).coerceAtMost(TEXT_SIZE_MAX)
                rebuildMessageViews()
                refreshEInk()
                onPrefsChanged()
            }
        }
    }

    private fun setupInput() {
        view?.findViewById<EditText>(R.id.etMessage)?.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCurrentMessage()
                true
            } else {
                false
            }
        }
    }

    private fun setupKeyboardDismiss() {
        view?.findViewById<ScrollView>(R.id.svMessages)?.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                dismissKeyboard()
            }
            false // don't consume — let scroll still work
        }
    }

    private fun dismissKeyboard() {
        val editText = view?.findViewById<EditText>(R.id.etMessage) ?: return
        editText.clearFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(editText.windowToken, 0)
    }

    private fun setupDrag() {
        view?.findViewById<TextView>(R.id.tvDragHandle)?.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    true
                }
                else -> false
            }
        }
    }

    private fun setupResize() {
        view?.findViewById<View>(R.id.resizeHandle)?.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialHeight = params.height
                    initialResizeTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = (event.rawY - initialResizeTouchY).toInt()
                    params.height = (initialHeight + delta).coerceIn(minHeight, maxHeight)
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    true
                }
                else -> false
            }
        }
    }

    private fun sendCurrentMessage() {
        val editText = view?.findViewById<EditText>(R.id.etMessage) ?: return
        val text = editText.text.toString().trim()
        editText.text.clear()
        onSend(text)
    }

    private fun scrollToBottom() {
        view?.findViewById<ScrollView>(R.id.svMessages)?.post {
            view?.findViewById<ScrollView>(R.id.svMessages)?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun setSendControlsEnabled(enabled: Boolean) {
        view?.findViewById<Button>(R.id.btnSend)?.isEnabled = enabled
        view?.findViewById<Button>(R.id.btnCapture)?.isEnabled = enabled
        view?.findViewById<Button>(R.id.btnSelect)?.isEnabled = enabled
    }

    private fun applyStatus() {
        val statusView = view?.findViewById<TextView>(R.id.tvStatus) ?: return
        // Connection problems override activity status so the user sees
        // "Disconnected" / "Reconnecting..." instead of a stale "Thinking..."
        val statusText = if (!connectionHealthy && connectionStatus != null) {
            connectionStatus
        } else {
            activityStatus ?: connectionStatus
        }
        statusView.isVisible = !statusText.isNullOrBlank()
        statusView.text = statusText.orEmpty()
        refreshEInk()
    }

    private fun debounceEInkRefresh() {
        pendingRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable { refreshEInk() }
        pendingRefreshRunnable = runnable
        mainHandler.postDelayed(runnable, STREAM_REFRESH_DEBOUNCE_MS)
    }

    private fun cancelPendingRefresh() {
        pendingRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRefreshRunnable = null
    }

    private fun refreshEInk() {
        view?.let { EInkHelper.setPartialRefresh(it) }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}
