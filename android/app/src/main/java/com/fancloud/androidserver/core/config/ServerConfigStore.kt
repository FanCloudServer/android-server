package com.fancloud.androidserver.core.config

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ServerConfig(
    val ntfyWsUrl: String = "wss://ntfy.example.com",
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

    fun isNtfyConfigured(): Boolean =
        ntfyWsUrl.startsWith("ws://") || ntfyWsUrl.startsWith("wss://")

    fun isSyncClipboardConfigured(): Boolean =
        (syncClipboardUrl.startsWith("http://") || syncClipboardUrl.startsWith("https://")) &&
            syncClipboardUser.isNotBlank()
}

class ServerConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("android_server_cfg", Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(load())
    val config: StateFlow<ServerConfig> = _config.asStateFlow()

    val current: ServerConfig
        get() = _config.value

    private fun load(): ServerConfig = ServerConfig(
        ntfyWsUrl = prefs.getString("ntfy_ws_url", "wss://ntfy.example.com") ?: "wss://ntfy.example.com",
        ntfyToken = prefs.getString("ntfy_token", "") ?: "",
        alertTopicsCsv = prefs.getString("alert_topics_csv", "alerts,ops") ?: "alerts,ops",
        clipTopic = prefs.getString("clip_topic", "sys-clip") ?: "sys-clip",
        keepaliveSec = prefs.getLong("keepalive_sec", 75L),
        syncClipboardUrl = prefs.getString("sc_url", "https://clip.example.com") ?: "https://clip.example.com",
        syncClipboardUser = prefs.getString("sc_user", "") ?: "",
        syncClipboardPass = prefs.getString("sc_pass", "") ?: "",
        autoStartOnBoot = prefs.getBoolean("auto_start_boot", true),
    )

    fun save(newConfig: ServerConfig) {
        val cleaned = newConfig.copy(
            ntfyWsUrl = newConfig.ntfyWsUrl.trim().trimEnd('/'),
            syncClipboardUrl = newConfig.syncClipboardUrl.trim().trimEnd('/'),
            clipTopic = newConfig.clipTopic.trim(),
            ntfyToken = newConfig.ntfyToken.trim(),
        )
        prefs.edit()
            .putString("ntfy_ws_url", cleaned.ntfyWsUrl)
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
