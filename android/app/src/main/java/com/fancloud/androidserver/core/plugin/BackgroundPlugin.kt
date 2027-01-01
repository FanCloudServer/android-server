package com.fancloud.androidserver.core.plugin

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.app.NotificationCompat
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage

enum class PluginTone {
    TEAL,
    BLUE,
    AMBER,
    SLATE,
}

/**
 * Snapshot rendered inside the modular 2-column Bento grid on the Hub screen.
 */
data class PluginDashboardState(
    val subtitle: String,
    val preview: String,
    val badgeText: String,
    val unreadCount: Int = 0,
    val isActive: Boolean = true,
    val tone: PluginTone = PluginTone.TEAL,
)

/**
 * Core extensibility contract for Android Server.
 *
 * Every background service feature implements this interface and registers itself
 * in [PluginRegistry]. It automatically shares:
 *  - The single persistent ntfy WebSocket connection (zero extra heartbeat wakeups)
 *  - Ordered message delivery & persistent post-dispatch checkpointing (?since=lastId)
 *  - Automatic Bento card placement in the Hub dashboard (plus optional bottom-bar pinning)
 *  - Optional persistent status notification actions & summaries
 */
interface BackgroundPlugin {
    val id: String
    val displayName: String
    val icon: ImageVector

    /**
     * Whether this plugin should occupy one of the pinned primary tabs in the fixed 4-tab
     * Bottom Navigation Bar. Future plugins default to false and open cleanly from the Hub grid.
     */
    val pinnedToBottomBar: Boolean
        get() = false

    /** Short description shown in the Plugin Manager screen. */
    val description: String
        get() = "复用单通道的扩展服务模块"

    /**
     * Topics this plugin needs from ntfy.
     * UnifiedPushService unions all plugins' topics into ONE single WebSocket subscription.
     */
    fun subscribedTopics(config: ServerConfig): Set<String>

    /**
     * Called sequentially in FIFO order on a background dispatcher when a message arrives.
     * Return true if this plugin consumed the message and stops further dispatch.
     */
    suspend fun onMessage(context: Context, message: NtfyMessage, config: ServerConfig): Boolean

    /** Optional quick action button(s) added to the persistent foreground notification. */
    fun statusNotificationActions(context: Context): List<NotificationCompat.Action> = emptyList()

    /** Optional short status line shown in the persistent notification (MUST NOT leak secrets). */
    fun statusSummary(): String? = null

    /** Called when user switches server/account to clear stale in-memory state cleanly. */
    fun onResetState() {}

    /** Reactive summary rendered automatically as a Bento module card in HubScreen. */
    @Composable
    fun observeDashboardState(config: ServerConfig): PluginDashboardState {
        val topics = subscribedTopics(config)
        return PluginDashboardState(
            subtitle = topics.joinToString(", ").ifBlank { "未配置 Topic" },
            preview = statusSummary() ?: description,
            badgeText = if (topics.isNotEmpty()) "运行中" else "待配置",
            isActive = topics.isNotEmpty(),
            tone = PluginTone.SLATE,
        )
    }

    /** Compose UI rendered when the user opens this plugin from the Hub or Bottom Bar. */
    @Composable
    fun Content()
}
