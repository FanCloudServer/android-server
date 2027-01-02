package com.fancloud.androidserver.core.plugin

import android.content.Context
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage
import kotlinx.coroutines.CancellationException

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

    /** Detect topics claimed by more than one plugin to prevent routing ambiguity. */
    fun findTopicConflicts(config: ServerConfig): Map<String, List<String>> {
        val ownersByTopic = mutableMapOf<String, MutableList<String>>()
        for (plugin in plugins) {
            for (topic in plugin.subscribedTopics(config)) {
                val clean = topic.trim()
                if (clean.isNotEmpty()) {
                    ownersByTopic.getOrPut(clean) { mutableListOf() }.add(plugin.displayName)
                }
            }
        }
        return ownersByTopic.filterValues { it.size > 1 }
    }

    /**
     * Dispatches a message sequentially through registered plugins.
     * Returns true if dispatch completed without throwing; returns false on plugin exception
     * so the connection coordinator does NOT advance the offline recovery checkpoint.
     */
    suspend fun dispatch(context: Context, message: NtfyMessage, config: ServerConfig): Boolean {
        for (plugin in plugins) {
            val consumed = try {
                plugin.onMessage(context, message, config)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                return false
            }
            if (consumed) return true
        }
        return true
    }

    fun resetByIds(ids: Set<String>) {
        plugins.filter { it.id in ids }.forEach { it.onResetState() }
    }

    fun resetAll() {
        plugins.forEach { it.onResetState() }
    }
}
