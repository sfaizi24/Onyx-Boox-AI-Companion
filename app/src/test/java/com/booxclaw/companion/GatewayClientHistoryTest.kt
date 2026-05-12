package com.booxclaw.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayClientHistoryTest {

    // Construct a GatewayClient with a dummy URL; prefs is nullable so pass null.
    // No connection is opened until connect() is called.
    private val client = GatewayClient(
        gatewayUrl = "ws://localhost:18789/ws",
        authToken = "",
        prefs = null
    )

    @Test
    fun parsesValidHistoryWithTwoMessages() {
        val payload = JSONObject().apply {
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("text", "Hello there")
                })
                put(JSONObject().apply {
                    put("role", "assistant")
                    put("text", "Hi! How can I help you?")
                })
            })
        }

        val result = client.parseHistoryPayload(payload)

        assertNotNull("Expected non-null result", result)
        assertEquals("Expected 2 messages", 2, result!!.size)

        assertEquals("You", result[0].sender)
        assertEquals("Hello there", result[0].text)

        assertEquals("Claude", result[1].sender)
        assertEquals("Hi! How can I help you?", result[1].text)
    }

    @Test
    fun returnsEmptyListWhenMessagesArrayIsEmpty() {
        val payload = JSONObject().apply {
            put("messages", JSONArray())
        }

        val result = client.parseHistoryPayload(payload)

        assertNotNull("Expected non-null result for empty array", result)
        assertTrue("Expected empty list", result!!.isEmpty())
    }

    @Test
    fun returnsNullWhenMessagesKeyIsMissing() {
        val payload = JSONObject().apply {
            put("sessionKey", "agent:main:boox")
            put("someOtherField", "value")
        }

        val result = client.parseHistoryPayload(payload)

        assertNull("Expected null when messages key is absent", result)
    }
}
