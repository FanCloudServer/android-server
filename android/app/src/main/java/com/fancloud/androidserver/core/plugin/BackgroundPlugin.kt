package com.fancloud.androidserver.core.plugin

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.app.NotificationCompat
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage

/**
 * Core extensibility contract for Android Server.
 *
 * Every background service feature implements this interface and registers itself
 * in [PluginRegistry]. It automatically shares:
 *  - The single persistent ntfy WebSocket connection (zero extra heartbeat wakeups)
 *  - Network-aware reconnection & offline catch-up (?since=lastId)
 *  - MainActivity bottom navigation tabs
 *  - Optional persistent status notification actions & summaries
 */
interface BackgroundPlugin {
    val id: String
    val displayName: String
    val icon: ImageVector

    /**
     * Topics this plugin needs from ntfy.
     * UnifiedPushService unions all plugins' topics into ONE single WebSocket subscription.
     */
    fun subscribedTopics(config: ServerConfig): Set<String>

    /**
     * Called on a background dispatcher when a message arrives.
     * Return true if this plugin consumed the message and stops further dispatch.
     */
    suspend fun onMessage(context: Context, message: NtfyMessage, config: ServerConfig): Boolean

    /** Optional quick action button(s) added to the persistent foreground notification. */
    fun statusNotificationActions(context: Context): List<NotificationCompat.Action> = emptyList()

    /** Optional short status line shown in the persistent notification. */
    fun statusSummary(): String? = null

    /** Compose UI tab rendered automatically in MainActivity. */
    @Composable
    fun Content()
}
