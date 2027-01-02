package com.fancloud.androidserver

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.fancloud.androidserver.core.connection.UnifiedPushService
import com.fancloud.androidserver.plugins.alerts.NtfyAlertsPlugin
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.navigation.ShellNavigator
import com.fancloud.androidserver.ui.navigation.ShellRoute
import com.fancloud.androidserver.ui.screens.HubScreen
import com.fancloud.androidserver.ui.screens.SettingsRouter
import com.fancloud.androidserver.ui.theme.AndroidServerTheme
import com.fancloud.androidserver.ui.theme.AppColors

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_PLUGIN_ID = "com.fancloud.androidserver.extra.OPEN_PLUGIN_ID"

        fun createOpenPluginIntent(context: android.content.Context, pluginId: String): Intent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(EXTRA_OPEN_PLUGIN_ID, pluginId)
            }
    }

    private val pendingPluginId = mutableStateOf<String?>(null)

    private val requestNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Permission result handled silently */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consumeRouteIntent(intent)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val app = application as AndroidServerApp
        val cfg = app.configStore.current
        if (cfg.isNtfyConfigured() && app.pluginRegistry.allSubscribedTopics(cfg).isNotEmpty()) {
            UnifiedPushService.start(this)
        }

        setContent {
            AndroidServerTheme {
                MainShell(
                    app = app,
                    pendingPluginId = pendingPluginId.value,
                    onPendingPluginConsumed = { pendingPluginId.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeRouteIntent(intent)
    }

    private fun consumeRouteIntent(intent: Intent?) {
        val targetPluginId = intent?.getStringExtra(EXTRA_OPEN_PLUGIN_ID)?.takeIf { it.isNotBlank() }
        if (targetPluginId != null) {
            pendingPluginId.value = targetPluginId
            intent.removeExtra(EXTRA_OPEN_PLUGIN_ID)
        }
    }
}

private val ShellRouteSaver: Saver<ShellRoute, List<String>> = Saver(
    save = { route ->
        when (route) {
            ShellRoute.Hub -> listOf("hub")
            is ShellRoute.PluginScreen -> listOf("plugin", route.pluginId)
            is ShellRoute.Settings -> listOf("settings", route.subPage.name)
        }
    },
    restore = { saved ->
        when (saved.firstOrNull()) {
            "plugin" -> saved.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { ShellRoute.PluginScreen(it) }
                ?: ShellRoute.Hub
            "settings" -> {
                val sub = saved.getOrNull(1)?.let { name ->
                    SettingsSubPage.entries.firstOrNull { it.name == name }
                } ?: SettingsSubPage.Root
                ShellRoute.Settings(sub)
            }
            else -> ShellRoute.Hub
        }
    },
)

@Composable
private fun MainShell(
    app: AndroidServerApp,
    pendingPluginId: String? = null,
    onPendingPluginConsumed: () -> Unit = {},
) {
    val plugins = app.pluginRegistry.plugins
    val alertsPlugin = remember(plugins) {
        plugins.filterIsInstance<NtfyAlertsPlugin>().firstOrNull()
    }
    val unreadAlerts = alertsPlugin?.unreadCount?.collectAsState()?.value ?: 0

    var currentRoute by rememberSaveable(stateSaver = ShellRouteSaver) {
        mutableStateOf<ShellRoute>(ShellRoute.Hub)
    }

    LaunchedEffect(pendingPluginId) {
        if (!pendingPluginId.isNullOrBlank()) {
            currentRoute = ShellRoute.PluginScreen(pendingPluginId)
            onPendingPluginConsumed()
        }
    }

    val navigator = remember {
        object : ShellNavigator {
            override fun openHub() {
                currentRoute = ShellRoute.Hub
            }

            override fun openPlugin(pluginId: String) {
                currentRoute = ShellRoute.PluginScreen(pluginId)
            }

            override fun openSettings(subPage: SettingsSubPage) {
                currentRoute = ShellRoute.Settings(subPage)
            }

            override fun navigateBack() {
                currentRoute = when (val r = currentRoute) {
                    is ShellRoute.Settings -> {
                        if (r.subPage != SettingsSubPage.Root) {
                            ShellRoute.Settings(SettingsSubPage.Root)
                        } else {
                            ShellRoute.Hub
                        }
                    }
                    is ShellRoute.PluginScreen -> ShellRoute.Hub
                    ShellRoute.Hub -> ShellRoute.Hub
                }
            }
        }
    }

    BackHandler(enabled = currentRoute != ShellRoute.Hub) {
        navigator.navigateBack()
    }

    val activePlugin = (currentRoute as? ShellRoute.PluginScreen)?.let { route ->
        plugins.firstOrNull { it.id == route.pluginId }
    }
    val isTopLevelRoute = when (val r = currentRoute) {
        ShellRoute.Hub -> true
        is ShellRoute.Settings -> r.subPage == SettingsSubPage.Root
        is ShellRoute.PluginScreen -> activePlugin?.pinnedToBottomBar == true
    }

    CompositionLocalProvider(LocalShellNavigator provides navigator) {
        Scaffold(
            containerColor = AppColors.Canvas,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (isTopLevelRoute) {
                    FixedFourTabBottomBar(
                        currentRoute = currentRoute,
                        hasUnreadAlerts = unreadAlerts > 0,
                        onSelect = { currentRoute = it },
                    )
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = innerPadding.calculateBottomPadding()),
            ) {
                when (val route = currentRoute) {
                    ShellRoute.Hub -> HubScreen(app)
                    is ShellRoute.Settings -> SettingsRouter(app, route.subPage)
                    is ShellRoute.PluginScreen -> {
                        val target = activePlugin
                        if (target == null) {
                            HubScreen(app)
                        } else if (target.pinnedToBottomBar) {
                            target.Content()
                        } else {
                            Column(modifier = Modifier.fillMaxSize()) {
                                AppTopHeader(
                                    title = target.displayName,
                                    subtitle = target.description,
                                    onBack = navigator::navigateBack,
                                )
                                Box(modifier = Modifier.weight(1f)) {
                                    target.Content()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class NavTabSpec(
    val label: String,
    val route: ShellRoute,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val showBadgeDot: Boolean = false,
)

@Composable
private fun FixedFourTabBottomBar(
    currentRoute: ShellRoute,
    hasUnreadAlerts: Boolean,
    onSelect: (ShellRoute) -> Unit,
) {
    val tabs = listOf(
        NavTabSpec(
            label = "总览",
            route = ShellRoute.Hub,
            selectedIcon = Icons.Rounded.Dashboard,
            unselectedIcon = Icons.Outlined.Dashboard,
        ),
        NavTabSpec(
            label = "剪贴板",
            route = ShellRoute.PluginScreen("clipboard"),
            selectedIcon = Icons.Rounded.ContentPaste,
            unselectedIcon = Icons.Outlined.ContentPaste,
        ),
        NavTabSpec(
            label = "通知",
            route = ShellRoute.PluginScreen("alerts"),
            selectedIcon = Icons.Rounded.Notifications,
            unselectedIcon = Icons.Outlined.Notifications,
            showBadgeDot = hasUnreadAlerts,
        ),
        NavTabSpec(
            label = "设置",
            route = ShellRoute.Settings(SettingsSubPage.Root),
            selectedIcon = Icons.Rounded.Settings,
            unselectedIcon = Icons.Outlined.Settings,
        ),
    )

    Surface(
        color = AppColors.SurfaceLowest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { tab ->
                    val selected = currentRoute == tab.route
                    val interaction = remember { MutableInteractionSource() }
                    Column(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(
                                if (selected) AppColors.PrimaryTint else Color.Transparent,
                            )
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = { onSelect(tab.route) },
                            )
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box {
                            Icon(
                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                contentDescription = tab.label,
                                tint = if (selected) AppColors.Primary else AppColors.InkMuted,
                                modifier = Modifier.size(22.dp),
                            )
                            if (tab.showBadgeDot && !selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(AppColors.ErrorDot),
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = tab.label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) AppColors.Primary else AppColors.InkMuted,
                        )
                    }
                }
            }
        }
    }
}
