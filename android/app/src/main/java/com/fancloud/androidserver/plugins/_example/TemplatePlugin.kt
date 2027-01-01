package com.fancloud.androidserver.plugins._example

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.plugin.BackgroundPlugin

/**
 * Copy this template to create a new background service feature.
 * Then register an instance inside AndroidServerApp.kt -> PluginRegistry.
 */
class TemplatePlugin : BackgroundPlugin {
    override val id = "template_example"
    override val displayName = "示例插件"
    override val icon = Icons.Default.Extension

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
    override fun Content() {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("在这里编写新模块的 Compose UI")
        }
    }
}
