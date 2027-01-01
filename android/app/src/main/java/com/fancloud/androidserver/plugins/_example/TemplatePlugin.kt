package com.fancloud.androidserver.plugins._example

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import com.fancloud.androidserver.core.plugin.PluginDashboardState
import com.fancloud.androidserver.core.plugin.PluginTone

/**
 * Copy this template to create a new background service feature.
 * Register an instance inside AndroidServerApp.kt -> PluginRegistry:
 *   - Automatically joins the single persistent ntfy WebSocket tunnel
 *   - Automatically appears as a Bento card on the Hub screen
 *   - Opens cleanly in a dedicated detail view without crowding the 4-tab Bottom Bar
 */
class TemplatePlugin : BackgroundPlugin {
    override val id = "template_example"
    override val displayName = "示例插件"
    override val icon = Icons.Rounded.Extension
    override val description = "用于快速接入新后台服务的插件模板"

    override fun subscribedTopics(config: ServerConfig): Set<String> = setOf("sys-custom")

    override suspend fun onMessage(
        context: Context,
        message: NtfyMessage,
        config: ServerConfig,
    ): Boolean {
        if (message.topic != "sys-custom") return false
        // Handle incoming command/event here
        return true
    }

    @Composable
    override fun observeDashboardState(config: ServerConfig): PluginDashboardState =
        PluginDashboardState(
            subtitle = "sys-custom",
            preview = "接入 BackgroundPlugin 自动上屏",
            badgeText = "开发者模板",
            isActive = true,
            tone = PluginTone.SLATE,
        )

    @Composable
    override fun Content() {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("在这里编写新模块的 Compose UI")
        }
    }
}
