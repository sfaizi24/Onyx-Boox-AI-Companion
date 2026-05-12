package com.booxclaw.companion

data class ChatMessage(
    val sender: String,
    val text: String,
    val isStreaming: Boolean = false
)
