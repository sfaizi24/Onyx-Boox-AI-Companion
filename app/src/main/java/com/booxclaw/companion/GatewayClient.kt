package com.booxclaw.companion

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.booxclaw.companion.BuildConfig
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

data class SessionInfo(val key: String, val label: String)

/**
 * OpenClaw Gateway companion WebSocket client.
 *
 * Protocol (observed from live gateway, protocol v3):
 *   1. Server sends event "connect.challenge" after socket opens
 *   2. Client sends req "connect" with client identity + auth token
 *   3. Server sends res for the connect request (hello-ok or error)
 *   4. Client sends req "chat.send" with sessionKey, message, attachments
 *   5. Server streams chat events with state: delta, final, error
 *
 * Connects to a single gateway endpoint with automatic reconnect-with-backoff.
 */
class GatewayClient(
    private val gatewayUrl: String,
    private val authToken: String = "",
    private val prefs: SharedPreferences? = null,
    val agentName: String = "main"
) {
    interface Listener {
        fun onConnected()
        fun onDisconnected()
        fun onStreamDelta(delta: String)
        fun onResponse(text: String)
        fun onError(message: String)
        fun onStatus(message: String?)
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val deviceAuth = prefs?.let { GatewayDeviceAuth(it) }

    private var webSocket: WebSocket? = null
    private var listener: Listener? = null
    private var handshakeComplete = false
    private val pendingRequestCallbacks = mutableMapOf<String, (JSONObject) -> Unit>()
    private val responseAccumulator = StringBuilder()

    private var connectReqId: String? = null
    private var connectReqCallback: ((JSONObject) -> Unit)? = null

    private var availableMethods: Set<String> = emptySet()

    private var shouldReconnect = true
    private var reconnectAttempt = 0
    private var reconnectRunnable: Runnable? = null
    private var currentStatusMessage: String? = null
    private var wsLivenessRunnable: Runnable? = null
    private var pendingChatReqId: String? = null
    private var rapidFailCount = 0
    private var lastConnectAttemptMs = 0L

    var isConnected = false
        private set

    var isConnectionHealthy = false
        private set

    val connectionStatusMessage: String?
        get() = currentStatusMessage

    var sessionKey = sessionKey("boox")
        private set

    private fun sessionKey(suffix: String) = "agent:$agentName:$suffix"

    fun setListener(listener: Listener) {
        this.listener = listener
    }

    fun connect() {
        if (gatewayUrl.isBlank()) {
            mainHandler.post {
                postStatus("No gateway configured. Enter a gateway URL.")
                listener?.onError("No gateway configured")
            }
            return
        }

        shouldReconnect = true
        reconnectAttempt = 0
        rapidFailCount = 0
        currentStatusMessage = null
        connectToGateway(announce = true)
    }

    fun supportsMethod(method: String): Boolean = method in availableMethods

    fun disconnect() {
        shouldReconnect = false
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        clearWsLiveness()
        webSocket?.close(1000, "User closed")
        webSocket = null
        isConnected = false
        isConnectionHealthy = false
        handshakeComplete = false
        connectReqId = null
        connectReqCallback = null
        availableMethods = emptySet()
        pendingRequestCallbacks.clear()
        responseAccumulator.clear()
        currentStatusMessage = null
        mainHandler.post { postStatus(null) }
    }

    fun sendMessage(text: String, screenshotBase64: String? = null) {
        if (!handshakeComplete) {
            mainHandler.post { listener?.onError("Not connected to gateway yet") }
            return
        }

        val ws = webSocket ?: return
        responseAccumulator.clear()
        mainHandler.post {
            postStatus(
                if (screenshotBase64 != null) "Uploading screenshot..." else "Waiting for response..."
            )
        }

        val params = JSONObject().apply {
            put("sessionKey", sessionKey)
            put("message", text)
            put("deliver", true)
            put("idempotencyKey", UUID.randomUUID().toString())

            if (screenshotBase64 != null) {
                put("attachments", JSONArray().put(JSONObject().apply {
                    put("type", "image")
                    put("mimeType", "image/jpeg")
                    put("content", screenshotBase64)
                }))
            }
        }

        val reqId = UUID.randomUUID().toString()
        val req = JSONObject().apply {
            put("type", "req")
            put("id", reqId)
            put("method", "chat.send")
            put("params", params)
        }

        // Register chat.send ack in pending callbacks so failPendingCallbacks()
        // handles disconnect cleanup automatically.
        pendingChatReqId = reqId
        pendingRequestCallbacks[reqId] = { res ->
            pendingChatReqId = null
            val ok = res.optBoolean("ok", false)
            val error = res.optJSONObject("error")
            if (!ok || error != null) {
                val errMsg = error?.optString("message", "Chat request failed") ?: "Chat request failed"
                Log.e(TAG, "chat.send rejected: $errMsg")
                mainHandler.post { listener?.onError(errMsg) }
            }
        }

        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "Sending chat.send (${text.take(50)}...) id=$reqId hasImage=${screenshotBase64 != null} imageSize=${screenshotBase64?.length ?: 0}"
            )
        }
        val sent = ws.send(req.toString())
        if (!sent) {
            pendingRequestCallbacks.remove(reqId)
            pendingChatReqId = null
            mainHandler.post { listener?.onError("Failed to send - reconnecting...") }
            handleConnectionFailure("Send failed")
        }
    }

    fun testConnection(callback: (Boolean, String) -> Unit) {
        if (gatewayUrl.isBlank()) {
            mainHandler.post { callback(false, "No gateway URL configured") }
            return
        }

        val healthUrl = gatewayUrl
            .replace("ws://", "http://")
            .replace("wss://", "https://") + "/health"
        Log.d(TAG, "Testing connection: $healthUrl")

        val request = Request.Builder().url(healthUrl).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val ok = response.isSuccessful
                val body = response.body?.string() ?: ""
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Health response: code=${response.code} body=$body")
                }
                mainHandler.post {
                    callback(ok, if (ok) "Gateway is reachable" else "Gateway returned: $body")
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                val message = when (e) {
                    is UnknownHostException -> "Cannot resolve gateway host"
                    is SSLHandshakeException -> "TLS handshake failed"
                    is SSLException -> "TLS connection failed"
                    is SocketTimeoutException -> "Gateway connection timed out"
                    is ConnectException -> "Gateway refused the connection"
                    else -> "Cannot reach gateway: ${e.message}"
                }
                Log.e(TAG, "Health request failed", e)
                mainHandler.post { callback(false, message) }
            }
        })
    }

    fun setSessionKey(key: String) {
        cancelPendingChat()
        sessionKey = key
        responseAccumulator.clear()
    }

    fun cancelPendingChat() {
        pendingChatReqId?.let { pendingRequestCallbacks.remove(it) }
        pendingChatReqId = null
        responseAccumulator.clear()
    }

    fun sendRequest(method: String, params: JSONObject, callback: (ok: Boolean, payload: JSONObject?, error: JSONObject?) -> Unit) {
        if (!handshakeComplete) {
            mainHandler.post { callback(false, null, JSONObject().put("message", "not connected")) }
            return
        }
        val ws = webSocket ?: run {
            mainHandler.post { callback(false, null, JSONObject().put("message", "no socket")) }
            return
        }

        val reqId = UUID.randomUUID().toString()
        val req = JSONObject().apply {
            put("type", "req")
            put("id", reqId)
            put("method", method)
            put("params", params)
        }

        val timeoutRunnable = Runnable {
            val cb = pendingRequestCallbacks.remove(reqId) ?: return@Runnable
            cb(JSONObject().apply {
                put("ok", false)
                put("error", JSONObject().put("message", "request timed out"))
            })
        }

        pendingRequestCallbacks[reqId] = { res ->
            mainHandler.removeCallbacks(timeoutRunnable)
            val ok = res.optBoolean("ok", false)
            val payload = res.optJSONObject("payload")
            val error = res.optJSONObject("error")
            callback(ok, payload, error)
        }

        mainHandler.postDelayed(timeoutRunnable, 10_000L)

        if (!ws.send(req.toString())) {
            mainHandler.removeCallbacks(timeoutRunnable)
            pendingRequestCallbacks.remove(reqId)
            callback(false, null, JSONObject().put("message", "send failed"))
        }
    }

    private fun resolveMethod(candidates: List<String>): String? =
        candidates.firstOrNull { it in availableMethods }

    fun deleteSession(sessionKey: String, callback: (ok: Boolean) -> Unit) {
        val method = resolveMethod(listOf("sessions.delete", "sessions.reset", "chat.clear", "chat.reset"))
        if (method == null) {
            mainHandler.post { callback(false) }
            return
        }
        val params = JSONObject()
        // sessions.delete/sessions.reset expect "key"; older methods use "sessionKey"
        if (method.startsWith("sessions.")) {
            params.put("key", sessionKey)
        } else {
            params.put("sessionKey", sessionKey)
        }
        sendRequest(method, params) { ok, _, _ ->
            mainHandler.post { callback(ok) }
        }
    }

    fun clearSessionContext(sessionKey: String, callback: (ok: Boolean) -> Unit) {
        val method = resolveMethod(listOf("chat.clear", "context.clear", "chat.reset"))
        if (method == null) {
            mainHandler.post { callback(false) }
            return
        }
        sendRequest(method, JSONObject().apply {
            put("sessionKey", sessionKey)
        }) { ok, _, _ ->
            mainHandler.post { callback(ok) }
        }
    }

    fun fetchSessionList(callback: (List<SessionInfo>?) -> Unit) {
        val method = resolveMethod(listOf("sessions.list", "chat.sessions"))
        if (method == null) {
            mainHandler.post { callback(null) }
            return
        }
        sendRequest(method, JSONObject()) { ok, payload, _ ->
            if (!ok || payload == null) {
                mainHandler.post { callback(null) }
                return@sendRequest
            }
            try {
                val sessions = mutableListOf<SessionInfo>()
                val arr = payload.optJSONArray("sessions")
                    ?: payload.optJSONArray("items")
                    ?: payload.optJSONArray("list")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val key = obj.optString("key", "")
                            .ifBlank { obj.optString("sessionKey", "") }
                        val label = obj.optString("label", "")
                            .ifBlank { obj.optString("name", "") }
                            .ifBlank { key }
                        if (key.isNotBlank()) {
                            sessions.add(SessionInfo(key, label))
                        }
                    }
                }
                mainHandler.post { callback(sessions) }
            } catch (e: Exception) {
                Log.e(TAG, "Session list parse error", e)
                mainHandler.post { callback(null) }
            }
        }
    }

    fun fetchHistory(sessionKey: String, callback: (List<ChatMessage>?) -> Unit) {
        if (!supportsMethod("chat.history")) {
            mainHandler.post { callback(null) }
            return
        }
        sendRequest("chat.history", JSONObject().apply {
            put("sessionKey", sessionKey)
        }) { ok, payload, _ ->
            if (!ok || payload == null) { callback(null); return@sendRequest }
            try { callback(parseHistoryPayload(payload)) }
            catch (e: Exception) { Log.e(TAG, "History parse error", e); callback(null) }
        }
    }

    internal fun parseHistoryPayload(payload: JSONObject): List<ChatMessage>? {
        if (!payload.has("messages")) return null

        val arr = payload.optJSONArray("messages") ?: return null
        if (arr.length() == 0) return emptyList()

        val result = mutableListOf<ChatMessage>()
        // Take the LAST 50 messages so the most recent history is shown
        val start = maxOf(arr.length() - 50, 0)
        for (i in start until arr.length()) {
            val msg = arr.optJSONObject(i) ?: continue
            val role = msg.optString("role", "")
            if (role.isBlank()) continue

            // Skip tool result messages entirely (same as OpenClaw web UI)
            if (isToolResultMessage(msg, role)) continue

            val text = extractMessageText(msg)
            if (text.isBlank()) continue

            val sender = when (role) {
                "user" -> "You"
                "assistant" -> "Claude"
                else -> continue // skip unknown roles
            }
            result.add(ChatMessage(sender, text))
        }

        // Non-empty array but zero parsed messages = schema mismatch
        if (result.isEmpty()) return null

        return result
    }

    private fun extractMessageText(msg: JSONObject): String {
        // Try flat "text" field first
        val flatText = msg.optString("text", "")
        if (flatText.isNotBlank()) {
            return if (looksLikeToolOutput(flatText)) "[tool result]" else flatText
        }

        val contentArray = msg.optJSONArray("content") ?: return ""

        val textParts = mutableListOf<String>()
        val toolNames = mutableListOf<String>()
        var hasToolResult = false

        for (j in 0 until contentArray.length()) {
            val part = contentArray.optJSONObject(j) ?: continue
            when (part.optString("type", "")) {
                "text" -> {
                    val t = part.optString("text", "")
                    if (t.isNotBlank()) {
                        if (looksLikeToolOutput(t)) {
                            hasToolResult = true
                        } else {
                            textParts.add(t)
                        }
                    }
                }
                "tool_use" -> {
                    val name = part.optString("name", "tool")
                    toolNames.add(name)
                }
                "tool_result" -> {
                    hasToolResult = true
                }
            }
        }

        // If there are text parts, use them (skip tool parts)
        if (textParts.isNotEmpty()) {
            val joined = textParts.joinToString("\n")
            return stripEmbeddedToolOutput(joined)
        }

        // No text -- summarize tool activity
        if (toolNames.isNotEmpty()) {
            return toolNames.joinToString(", ") { "[tool called: $it]" }
        }
        if (hasToolResult) return "[tool result]"

        return ""
    }

    private fun isToolResultMessage(msg: JSONObject, role: String): Boolean {
        val roleLower = role.lowercase()
        if (roleLower == "toolresult" || roleLower == "tool_result") return true
        if (msg.has("toolCallId") || msg.has("tool_call_id")) return true
        if (msg.has("toolName") || msg.has("tool_name")) return true
        val content = msg.optJSONArray("content")
        if (content != null) {
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                val type = part.optString("type", "").lowercase()
                if (type == "toolresult" || type == "tool_result") return true
            }
        }
        return false
    }

    private fun looksLikeToolOutput(text: String): Boolean {
        if (text.startsWith("toolResult:")) return true
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{") && trimmed.length > 200) return true
        return false
    }

    private fun stripEmbeddedToolOutput(text: String): String {
        if (!text.contains("toolResult:")) return text
        val beforeTool = text.substringBefore("toolResult:").trim()
        return if (beforeTool.isNotBlank()) "$beforeTool\n[tool result]" else "[tool result]"
    }

    private fun failPendingCallbacks() {
        pendingChatReqId = null
        val callbacks = pendingRequestCallbacks.values.toList()
        pendingRequestCallbacks.clear()
        val errorRes = JSONObject().apply {
            put("ok", false)
            put("error", JSONObject().put("message", "connection lost"))
        }
        for (cb in callbacks) cb(errorRes)
    }

    private fun connectToGateway(announce: Boolean) {
        handshakeComplete = false
        isConnected = false
        connectReqId = null
        connectReqCallback = null
        availableMethods = emptySet()
        failPendingCallbacks()
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        webSocket?.cancel()
        webSocket = null

        lastConnectAttemptMs = System.currentTimeMillis()

        if (announce) {
            mainHandler.post { postStatus("Connecting...") }
        }

        val request = Request.Builder()
            .url(gatewayUrl)
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WebSocket opened, waiting for connect.challenge")
                mainHandler.post {
                    if (webSocket !== this@GatewayClient.webSocket) return@post
                    reconnectAttempt = 0
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "WS recv: ${text.take(300)}")
                }
                mainHandler.post {
                    if (webSocket !== this@GatewayClient.webSocket) return@post
                    resetWsLiveness()
                    handleMessage(text)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket failure: ${t.message}")
                mainHandler.post {
                    if (webSocket !== this@GatewayClient.webSocket) return@post
                    handleConnectionFailure(classifyTransportError(t))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closed: $code $reason")
                mainHandler.post {
                    if (webSocket !== this@GatewayClient.webSocket) return@post
                    val details = buildString {
                        append("Disconnected")
                        if (reason.isNotBlank()) {
                            append(": ")
                            append(reason)
                        }
                    }
                    handleConnectionFailure(details)
                }
            }
        })
    }

    private fun handleConnectionFailure(
        message: String,
        reconnectDelayMs: Long? = null,
        reconnectStatus: String? = null
    ) {
        isConnected = false
        isConnectionHealthy = false
        handshakeComplete = false
        connectReqId = null
        connectReqCallback = null
        availableMethods = emptySet()
        clearWsLiveness()
        failPendingCallbacks()
        webSocket?.cancel()
        webSocket = null

        if (!shouldReconnect) {
            mainHandler.post { listener?.onDisconnected() }
            return
        }

        // Detect rapid failures (connection rejected within 5s of attempt) which
        // indicate auth/token issues rather than transient network problems.
        val elapsed = System.currentTimeMillis() - lastConnectAttemptMs
        if (elapsed < RAPID_FAIL_THRESHOLD_MS) {
            rapidFailCount++
        } else {
            rapidFailCount = 0
        }

        if (rapidFailCount >= RAPID_FAIL_MAX) {
            Log.w(TAG, "Rapid auth failure detected ($rapidFailCount consecutive). Stopping reconnect.")
            shouldReconnect = false
            mainHandler.post {
                listener?.onDisconnected()
                postStatus("Authentication failed. Check gateway token in settings.")
            }
            return
        }

        mainHandler.post {
            listener?.onDisconnected()
            postStatus(message)
        }
        scheduleReconnect(delayMsOverride = reconnectDelayMs, statusMessage = reconnectStatus)
    }

    private fun scheduleReconnect(delayMsOverride: Long? = null, statusMessage: String? = null) {
        if (!shouldReconnect) return

        val delayMs = if (delayMsOverride != null) {
            reconnectAttempt = 0
            delayMsOverride
        } else {
            reconnectAttempt++
            minOf(1000L * (1L shl minOf(reconnectAttempt - 1, 4)), 30_000L)
        }
        Log.d(TAG, "Reconnecting in ${delayMs}ms (attempt $reconnectAttempt)")

        mainHandler.post {
            listener?.onDisconnected()
            postStatus(statusMessage ?: "Reconnecting in ${delayMs / 1000}s...")
        }

        val runnable = Runnable { connectToGateway(announce = true) }
        reconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun handleMessage(raw: String) {
        try {
            val json = JSONObject(raw)
            when (json.optString("type", "")) {
                "res" -> handleResponse(json)
                "event" -> {
                    val eventName = json.optString("event", "")
                    if (eventName == "connect.challenge") {
                        handleChallenge(payload = json.optJSONObject("payload"))
                    } else {
                        handleEvent(json)
                    }
                }
                else -> Log.w(TAG, "Unknown message type: ${json.optString("type", "")}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse message: ${raw.take(200)}", e)
        }
    }

    private fun handleChallenge(payload: JSONObject?) {
        Log.d(TAG, "Received connect.challenge, sending connect request")
        val ws = webSocket ?: return
        val nonce = payload?.optString("nonce", "")?.trim().orEmpty()

        val reqId = UUID.randomUUID().toString()
        val role = "operator"
        val scopes = listOf("operator.read", "operator.write", "operator.chat", "operator.admin")
        val clientId = "openclaw-android"
        val clientMode = "cli"
        val platform = "android"
        val signedAtMs = System.currentTimeMillis()
        val storedDeviceToken = deviceAuth?.loadOperatorDeviceToken()
        val signatureToken = authToken.ifBlank { storedDeviceToken.orEmpty() }.ifBlank { null }
        val deviceJson = if (deviceAuth != null && nonce.isNotBlank()) {
            val identity = deviceAuth.loadOrCreateIdentity()
            val payloadV3 = deviceAuth.buildDeviceAuthPayloadV3(
                identity = identity,
                clientId = clientId,
                clientMode = clientMode,
                role = role,
                scopes = scopes,
                signedAtMs = signedAtMs,
                token = signatureToken,
                nonce = nonce,
                platform = platform,
                deviceFamily = "android"
            )
            JSONObject().apply {
                put("id", identity.deviceId)
                put("publicKey", deviceAuth.publicKeyRawBase64Url(identity))
                put("signature", deviceAuth.signPayload(identity, payloadV3))
                put("signedAt", signedAtMs)
                put("nonce", nonce)
            }
        } else {
            null
        }
        val connectReq = JSONObject().apply {
            put("type", "req")
            put("id", reqId)
            put("method", "connect")
            put("params", JSONObject().apply {
                put("minProtocol", 3)
                put("maxProtocol", 3)
                put("client", JSONObject().apply {
                    put("id", clientId)
                    put("mode", clientMode)
                    put("version", "1.0.0")
                    put("platform", platform)
                    put("deviceFamily", "android")
                    put("displayName", "BooxClaw Companion")
                })
                put("auth", JSONObject().apply {
                    put("token", authToken)
                    storedDeviceToken?.let { put("deviceToken", it) }
                })
                put("scopes", JSONArray().apply {
                    scopes.forEach { put(it) }
                })
                put("role", role)
                deviceJson?.let { put("device", it) }
            })
        }

        connectReqId = reqId
        connectReqCallback = { res ->
            connectReqId = null
            connectReqCallback = null

            val ok = res.optBoolean("ok", false)
            val error = res.optJSONObject("error")
            if (!ok || error != null) {
                val errorCode = error?.optString("code", "").orEmpty()
                val detailsCode = error?.optJSONObject("details")?.optString("code", "").orEmpty()
                val errMsg = error?.optString("message", "Connect rejected") ?: "Connect rejected"
                Log.e(TAG, "Connect failed: $errMsg")
                if (errorCode == "NOT_PAIRED" || detailsCode == "PAIRING_REQUIRED") {
                    handleConnectionFailure(
                        message = "Pairing required. Waiting for approval...",
                        reconnectDelayMs = 5_000L,
                        reconnectStatus = "Pairing required. Retrying in 5s..."
                    )
                } else {
                    handleConnectionFailure("Connection rejected: $errMsg")
                }
            } else {
                val hello = res.optJSONObject("payload")
                val auth = hello?.optJSONObject("auth")
                val issuedDeviceToken = auth?.optString("deviceToken", "")?.takeIf { it.isNotBlank() }
                if (issuedDeviceToken != null) {
                    deviceAuth?.storeOperatorDeviceToken(issuedDeviceToken)
                }

                // Populate available methods from hello payload
                val methods = mutableSetOf<String>()
                val features = hello?.optJSONObject("features")
                val methodsArray = features?.optJSONArray("methods")
                if (methodsArray != null) {
                    for (i in 0 until methodsArray.length()) {
                        val m = methodsArray.optString(i, "")
                        if (m.isNotBlank()) methods.add(m)
                    }
                }
                availableMethods = methods
                Log.d(TAG, "Available methods: $availableMethods")

                Log.d(TAG, "Connect successful, handshake complete")
                handshakeComplete = true
                isConnected = true
                isConnectionHealthy = true
                rapidFailCount = 0
                listener?.onConnected()
                postStatus("Connected")
            }
        }

        Log.d(TAG, "Sending connect request id=$reqId")
        ws.send(connectReq.toString())
    }

    private fun handleResponse(json: JSONObject) {
        val id = json.optString("id", "")

        // Check connect handshake callback first
        if (id.isNotBlank() && id == connectReqId) {
            connectReqCallback?.invoke(json)
            return
        }

        val callback = pendingRequestCallbacks.remove(id)
        if (callback != null) {
            callback(json)
            return
        }

        val ok = json.optBoolean("ok", true)
        val error = json.optJSONObject("error")
        if (!ok || error != null) {
            val errMsg = error?.optString("message", "Request failed") ?: "Request failed"
            Log.e(TAG, "Request error: $errMsg")
            listener?.onError(errMsg)
        }
    }

    private fun handleEvent(json: JSONObject) {
        val eventName = json.optString("event", "")
        val payload = json.optJSONObject("payload")

        when (eventName) {
            "chat" -> payload?.let { handleChatFinal(it) }
            "agent" -> payload?.let { handleAgentEvent(it) }
            else -> Log.d(TAG, "Non-chat event: $eventName")
        }
    }

    private fun handleAgentEvent(payload: JSONObject) {
        val eventSessionKey = payload.optString("sessionKey", "")
        if (eventSessionKey.isNotEmpty() && eventSessionKey != sessionKey) {
            Log.d(TAG, "Dropping agent event for session $eventSessionKey (current: $sessionKey)")
            return
        }

        val stream = payload.optString("stream", "")
        val data = payload.optJSONObject("data") ?: return

        when (stream) {
            "assistant" -> {
                val delta = data.optString("delta", "")
                if (delta.isNotEmpty()) {
                    responseAccumulator.append(delta)
                    mainHandler.post { listener?.onStreamDelta(delta) }
                }
            }
            "lifecycle" -> {
                if (data.optString("phase", "") == "end") {
                    Log.d(TAG, "Agent lifecycle ended")
                }
            }
            else -> Log.d(TAG, "Agent stream=$stream")
        }
    }

    private fun handleChatFinal(payload: JSONObject) {
        val eventSessionKey = payload.optString("sessionKey", "")
        if (eventSessionKey.isNotEmpty() && eventSessionKey != sessionKey) {
            Log.d(TAG, "Dropping chat event for session $eventSessionKey (current: $sessionKey)")
            return
        }

        val state = payload.optString("state", "")
        Log.d(TAG, "Chat event state=$state")

        when (state) {
            "delta" -> {
                // Chat deltas contain cumulative message content - ignore,
                // we'll use the final message.
            }
            "final" -> {
                val message = payload.optJSONObject("message")
                val contentArray = message?.optJSONArray("content")
                val messageText = if (contentArray != null) {
                    val parts = mutableListOf<String>()
                    for (i in 0 until contentArray.length()) {
                        val part = contentArray.optJSONObject(i)
                        if (part?.optString("type") == "text") {
                            parts.add(part.optString("text", ""))
                        }
                    }
                    parts.joinToString("\n")
                } else {
                    ""
                }

                val fullResponse = if (responseAccumulator.isNotEmpty()) {
                    responseAccumulator.toString()
                } else {
                    messageText
                }
                responseAccumulator.clear()

                if (fullResponse.isNotEmpty()) {
                    mainHandler.post {
                        postStatus("Connected")
                        listener?.onResponse(fullResponse)
                    }
                }
            }
            "error" -> {
                responseAccumulator.clear()
                val errorMsg = payload.optString(
                    "error",
                    payload.optString("message", "Unknown error from gateway")
                )
                mainHandler.post { listener?.onError(errorMsg) }
            }
            else -> Log.d(TAG, "Chat event unhandled state=$state")
        }
    }

    private fun classifyTransportError(t: Throwable): String {
        return when (t) {
            is UnknownHostException -> "cannot resolve gateway host"
            is SSLHandshakeException -> "TLS handshake failed"
            is SSLException -> "TLS connection failed"
            is SocketTimeoutException -> "gateway connection timed out"
            is ConnectException -> "gateway refused the connection"
            is IOException -> t.message ?: "network error"
            else -> t.message ?: "connection failed"
        }
    }

    private fun resetWsLiveness() {
        wsLivenessRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            wsLivenessRunnable = null
            Log.w(TAG, "WS liveness timeout: no messages in ${WS_LIVENESS_TIMEOUT_MS / 1000}s, closing zombie connection")
            webSocket?.cancel()
            webSocket = null
            handleConnectionFailure("Connection lost (no activity)")
        }
        wsLivenessRunnable = runnable
        mainHandler.postDelayed(runnable, WS_LIVENESS_TIMEOUT_MS)
    }

    private fun clearWsLiveness() {
        wsLivenessRunnable?.let { mainHandler.removeCallbacks(it) }
        wsLivenessRunnable = null
    }

    private fun postStatus(message: String?) {
        currentStatusMessage = message
        listener?.onStatus(message)
    }

    companion object {
        private const val TAG = "BooxClaw"
        private const val WS_LIVENESS_TIMEOUT_MS = 60_000L
        private const val RAPID_FAIL_THRESHOLD_MS = 5_000L
        private const val RAPID_FAIL_MAX = 5
    }
}
