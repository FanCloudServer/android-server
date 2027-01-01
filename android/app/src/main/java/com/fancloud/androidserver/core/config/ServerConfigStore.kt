package com.fancloud.androidserver.core.config

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Credentials

data class ServerConfig(
    val ntfyUrl: String = "https://ntfy.example.com",
    val ntfyUser: String = "",
    val ntfyPass: String = "",
    val ntfyToken: String = "",
    val alertTopicsCsv: String = "alerts,ops",
    val clipTopic: String = "sys-clip",
    val keepaliveSec: Long = 75L,
    val syncClipboardUrl: String = "https://clip.example.com",
    val syncClipboardUser: String = "",
    val syncClipboardPass: String = "",
    val autoStartOnBoot: Boolean = true,
) {
    fun parsedAlertTopics(): Set<String> =
        alertTopicsCsv.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun normalizedNtfyUrl(): String = ntfyUrl.trim().trimEnd('/')

    /**
     * Automatically converts https:// -> wss:// and http:// -> ws:// so users can
     * enter standard ntfy server URLs just like the official ntfy client.
     */
    fun resolvedNtfyWsUrl(): String {
        val raw = normalizedNtfyUrl()
        return when {
            raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
            raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.substring(7)
            raw.startsWith("wss://", ignoreCase = true) -> "wss://" + raw.substring(6)
            raw.startsWith("ws://", ignoreCase = true) -> "ws://" + raw.substring(5)
            raw.isNotEmpty() -> "wss://$raw"
            else -> ""
        }
    }

    fun isNtfyConfigured(): Boolean {
        val raw = normalizedNtfyUrl()
        return when {
            raw.startsWith("https://", ignoreCase = true) -> raw.length > 8
            raw.startsWith("http://", ignoreCase = true) -> raw.length > 7
            raw.startsWith("wss://", ignoreCase = true) -> raw.length > 6
            raw.startsWith("ws://", ignoreCase = true) -> raw.length > 5
            else -> false
        }
    }

    /**
     * Dual auth mode matching official ntfy:
     * 1. Access Token (Bearer) takes precedence when provided.
     * 2. Username + Password (Basic Auth) when username is provided.
     * 3. Anonymous (null) for public topics.
     */
    fun ntfyAuthHeader(): String? = when {
        ntfyToken.isNotBlank() -> "Bearer ${ntfyToken.trim()}"
        ntfyUser.isNotBlank() -> Credentials.basic(ntfyUser.trim(), ntfyPass, Charsets.UTF_8)
        else -> null
    }

    fun ntfyAuthModeLabel(): String = when {
        ntfyToken.isNotBlank() -> "Token (Bearer)"
        ntfyUser.isNotBlank() -> "账号密码 (Basic Auth)"
        else -> "无鉴权"
    }

    fun isSyncClipboardConfigured(): Boolean =
        (syncClipboardUrl.startsWith("http://", ignoreCase = true) ||
            syncClipboardUrl.startsWith("https://", ignoreCase = true)) &&
            syncClipboardUser.isNotBlank()
}

class ServerConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("android_server_cfg", Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(load())
    val config: StateFlow<ServerConfig> = _config.asStateFlow()

    val current: ServerConfig
        get() = _config.value

    private fun load(): ServerConfig {
        // Backwards compatible with earlier builds that stored ntfy_ws_url
        val storedUrl = prefs.getString("ntfy_url", null)
            ?: prefs.getString("ntfy_ws_url", null)
            ?: "https://ntfy.example.com"

        return ServerConfig(
            ntfyUrl = storedUrl,
            ntfyUser = prefs.getString("ntfy_user", "") ?: "",
            ntfyPass = prefs.getString("ntfy_pass", "") ?: "",
            ntfyToken = prefs.getString("ntfy_token", "") ?: "",
            alertTopicsCsv = prefs.getString("alert_topics_csv", "alerts,ops") ?: "alerts,ops",
            clipTopic = prefs.getString("clip_topic", "sys-clip") ?: "sys-clip",
            keepaliveSec = prefs.getLong("keepalive_sec", 75L),
            syncClipboardUrl = prefs.getString("sc_url", "https://clip.example.com") ?: "https://clip.example.com",
            syncClipboardUser = prefs.getString("sc_user", "") ?: "",
            syncClipboardPass = prefs.getString("sc_pass", "") ?: "",
            autoStartOnBoot = prefs.getBoolean("auto_start_boot", true),
        )
    }

    fun save(newConfig: ServerConfig) {
        val cleaned = newConfig.copy(
            ntfyUrl = newConfig.ntfyUrl.trim().trimEnd('/'),
            ntfyUser = newConfig.ntfyUser.trim(),
            ntfyToken = newConfig.ntfyToken.trim(),
            clipTopic = newConfig.clipTopic.trim(),
            syncClipboardUrl = newConfig.syncClipboardUrl.trim().trimEnd('/'),
            syncClipboardUser = newConfig.syncClipboardUser.trim(),
        )
        prefs.edit()
            .putString("ntfy_url", cleaned.ntfyUrl)
            .putString("ntfy_user", cleaned.ntfyUser)
            .putString("ntfy_pass", cleaned.ntfyPass)
            .putString("ntfy_token", cleaned.ntfyToken)
            .putString("alert_topics_csv", cleaned.alertTopicsCsv)
            .putString("clip_topic", cleaned.clipTopic)
            .putLong("keepalive_sec", cleaned.keepaliveSec.coerceIn(30L, 180L))
            .putString("sc_url", cleaned.syncClipboardUrl)
            .putString("sc_user", cleaned.syncClipboardUser)
            .putString("sc_pass", cleaned.syncClipboardPass)
            .putBoolean("auto_start_boot", cleaned.autoStartOnBoot)
            .apply()
        _config.value = cleaned
    }
}
