package com.fancloud.androidserver

import android.app.Application
import com.fancloud.androidserver.core.config.ServerConfigStore
import com.fancloud.androidserver.core.connection.CheckpointStore
import com.fancloud.androidserver.core.connection.SharedPrefsCheckpointStore
import com.fancloud.androidserver.core.plugin.PluginRegistry
import com.fancloud.androidserver.plugins.alerts.NtfyAlertsPlugin
import com.fancloud.androidserver.plugins.alerts.data.AlertsDatabase
import com.fancloud.androidserver.plugins.alerts.data.RoomAlertHistoryStorage
import com.fancloud.androidserver.plugins.clipboard.ClipboardMediaStore
import com.fancloud.androidserver.plugins.clipboard.ClipboardPlugin
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardDatabase
import com.fancloud.androidserver.plugins.clipboard.data.RoomClipboardHistoryStorage

class AndroidServerApp : Application() {

    lateinit var configStore: ServerConfigStore
        private set

    lateinit var checkpointStore: CheckpointStore
        private set

    lateinit var clipboardPlugin: ClipboardPlugin
        private set

    lateinit var pluginRegistry: PluginRegistry
        private set

    override fun onCreate() {
        super.onCreate()
        configStore = ServerConfigStore(this)
        checkpointStore = SharedPrefsCheckpointStore(this)

        val clipboardDb = ClipboardDatabase.getInstance(this)
        clipboardPlugin = ClipboardPlugin(
            configStore = configStore,
            storage = RoomClipboardHistoryStorage(clipboardDb.clipboardHistoryDao()),
            onClearMediaCache = { ClipboardMediaStore.clearCache(this) },
        )

        val alertsDb = AlertsDatabase.getInstance(this)
        val alertsPlugin = NtfyAlertsPlugin(
            storage = RoomAlertHistoryStorage(alertsDb.alertHistoryDao()),
        )

        // Register all plugins here. Adding a new background module is a 1-line addition.
        pluginRegistry = PluginRegistry(
            plugins = listOf(
                clipboardPlugin,
                alertsPlugin,
            ),
        )
    }
}
