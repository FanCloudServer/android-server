package com.fancloud.androidserver.ui.navigation

import androidx.compose.runtime.staticCompositionLocalOf

enum class SettingsSubPage {
    Root,
    NtfyChannel,
    KeepalivePolicy,
    ClipboardConfig,
    AlertsConfig,
    PluginManager,
    KeepAliveGuide,
}

sealed class ShellRoute {
    data object Hub : ShellRoute()
    data class PluginScreen(val pluginId: String) : ShellRoute()
    data class Settings(val subPage: SettingsSubPage = SettingsSubPage.Root) : ShellRoute()
}

interface ShellNavigator {
    fun openHub()
    fun openPlugin(pluginId: String)
    fun openSettings(subPage: SettingsSubPage = SettingsSubPage.Root)
    fun navigateBack()
}

val LocalShellNavigator = staticCompositionLocalOf<ShellNavigator> {
    object : ShellNavigator {
        override fun openHub() {}
        override fun openPlugin(pluginId: String) {}
        override fun openSettings(subPage: SettingsSubPage) {}
        override fun navigateBack() {}
    }
}
