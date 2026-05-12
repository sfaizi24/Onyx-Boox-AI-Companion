package com.booxclaw.companion

import android.content.SharedPreferences

data class GatewaySettingsSnapshot(
    val gatewayUrl: String,
    val gatewayToken: String,
    val agentName: String = "main"
)

object GatewaySettings {
    private const val KEY_LEGACY_URL = "gateway_url"
    private const val KEY_LEGACY_TOKEN = "gateway_token"
    private const val KEY_URL = "primary_gateway_url"
    private const val KEY_TOKEN = "primary_gateway_token"
    private const val KEY_AGENT_NAME = "agent_name"

    fun load(prefs: SharedPreferences): GatewaySettingsSnapshot {
        val legacyUrl = prefs.getTrimmedString(KEY_LEGACY_URL)
        val legacyToken = prefs.getTrimmedString(KEY_LEGACY_TOKEN)

        val url = when {
            prefs.contains(KEY_URL) -> prefs.getTrimmedString(KEY_URL)
            legacyUrl.isNotBlank() && !isLocalGatewayUrl(legacyUrl) -> legacyUrl
            else -> ""
        }

        val token = when {
            prefs.contains(KEY_TOKEN) -> prefs.getTrimmedString(KEY_TOKEN)
            url.isNotBlank() && url == legacyUrl -> legacyToken
            else -> ""
        }

        val agentName = prefs.getTrimmedString(KEY_AGENT_NAME).ifBlank { "main" }

        return GatewaySettingsSnapshot(
            gatewayUrl = url,
            gatewayToken = token,
            agentName = agentName
        )
    }

    fun save(prefs: SharedPreferences, snapshot: GatewaySettingsSnapshot) {
        prefs.edit()
            .putString(KEY_URL, snapshot.gatewayUrl.trim())
            .putString(KEY_TOKEN, snapshot.gatewayToken.trim())
            .putString(KEY_AGENT_NAME, snapshot.agentName.trim().ifBlank { "main" })
            .remove(KEY_LEGACY_URL)
            .remove(KEY_LEGACY_TOKEN)
            .remove("fallback_gateway_enabled")
            .remove("fallback_gateway_url")
            .remove("fallback_gateway_token")
            .apply()
    }

    private fun isLocalGatewayUrl(url: String): Boolean {
        val normalized = url.trim().lowercase()
        return normalized.startsWith("ws://localhost") ||
            normalized.startsWith("http://localhost") ||
            normalized.startsWith("ws://127.0.0.1") ||
            normalized.startsWith("http://127.0.0.1")
    }

    private fun SharedPreferences.getTrimmedString(key: String): String {
        return getString(key, "")?.trim().orEmpty()
    }
}
