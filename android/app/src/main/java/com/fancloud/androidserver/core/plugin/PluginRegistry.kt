package com.fancloud.androidserver.core.plugin

import android.content.Context
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage

/**
 * Central hub that aggregates all registered [BackgroundPlugin] modules.
 *
 * Order matters: specific topic plugins (e.g. ClipboardPlugin) should come BEFORE
 * catch-all/fallback plugins (e.g. NtfyAlertsPlugin).
 */
class PluginRegistry(
    val plugins: List<BackgroundPlugin>,
) {
    fun allSubscribedTopics(config: ServerConfig): Set<String> =
        plugins.flatMap { it.subscribedTopics(config) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    suspend fun dispatch(context: Context, message: NtfyMessage, config: ServerConfig) {
        for (plugin in plugins) {
            val consumed = runCatching {
                plugin.onMessage(context, message, config)
            }.getOrDefault(false)
            if (consumed) break
        }
    }
}
