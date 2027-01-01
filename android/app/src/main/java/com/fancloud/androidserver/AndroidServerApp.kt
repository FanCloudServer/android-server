package com.fancloud.androidserver

import android.app.Application
import com.fancloud.androidserver.core.config.ServerConfigStore
import com.fancloud.androidserver.core.connection.CheckpointStore
import com.fancloud.androidserver.core.connection.SharedPrefsCheckpointStore
import com.fancloud.androidserver.core.plugin.PluginRegistry
import com.fancloud.androidserver.plugins.alerts.NtfyAlertsPlugin
import com.fancloud.androidserver.plugins.clipboard.ClipboardPlugin

class AndroidServerApp : Application() {

    lateinit var configStore: ServerConfigStore
        private set

    lateinit var checkpointStore: CheckpointStore
        private set

    lateinit var pluginRegistry: PluginRegistry
        private set

    override fun onCreate() {
        super.onCreate()
        configStore = ServerConfigStore(this)
        checkpointStore = SharedPrefsCheckpointStore(this)

        // Register all plugins here. Adding a new background module is a 1-line addition.
        pluginRegistry = PluginRegistry(
            plugins = listOf(
                ClipboardPlugin(configStore),
                NtfyAlertsPlugin(),
            ),
        )
    }
}
