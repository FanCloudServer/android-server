package com.fancloud.androidserver.ui.screens

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.ConnectionStatus
import com.fancloud.androidserver.core.connection.UnifiedPushService
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import com.fancloud.androidserver.core.plugin.PluginDashboardState
import com.fancloud.androidserver.core.plugin.PluginTone
import com.fancloud.androidserver.plugins.clipboard.ClipboardPlugin
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.DashedExtensibilityCard
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.StatusPill
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText

private sealed class BentoItem {
    data class ActivePlugin(val plugin: BackgroundPlugin) : BentoItem()
    data class ExtensibilitySlot(
        val icon: ImageVector,
        val title: String,
        val subtitle: String,
        val tag: String,
    ) : BentoItem()
}

@Composable
fun HubScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val config by app.configStore.config.collectAsState()
    val connStatus by UnifiedPushService.status.collectAsState()
    val plugins = app.pluginRegistry.plugins
    val clipboardPlugin = remember(plugins) {
        plugins.filterIsInstance<ClipboardPlugin>().firstOrNull()
    }
    var quickBusy by remember { mutableStateOf(false) }

    val configuredTopics = remember(config, plugins) {
        app.pluginRegistry.allSubscribedTopics(config)
    }

    val bentoItems = remember(plugins) {
        buildList {
            plugins.forEach { add(BentoItem.ActivePlugin(it)) }
            add(
                BentoItem.ExtensibilitySlot(
                    icon = Icons.Rounded.PowerSettingsNew,
                    title = "远程唤醒 WoL",
                    subtitle = "预留插件槽位 · 复用单通道",
                    tag = "可扩展",
                ),
            )
            add(
                BentoItem.ExtensibilitySlot(
                    icon = Icons.Rounded.Add,
                    title = "扩展新服务",
                    subtitle = "接入 BackgroundPlugin 自动上屏",
                    tag = "开发者模板",
                ),
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 1. Top App Bar
        AppTopHeader(
            title = "Android Server",
            subtitle = "单通道聚合中心",
            leadingIcon = Icons.Rounded.Dns,
            actions = {
                val pillText = when {
                    !config.isNtfyConfigured() -> "未配置"
                    connStatus.connected -> "在线 · 单通道"
                    else -> "重连中"
                }
                val dotColor = when {
                    !config.isNtfyConfigured() -> AppColors.InkMuted
                    connStatus.connected -> AppColors.EmeraldDot
                    else -> AppColors.AmberDot
                }
                val pillBg = when {
                    !config.isNtfyConfigured() -> AppColors.SurfaceLow
                    connStatus.connected -> AppColors.SecondaryContainer.copy(alpha = 0.7f)
                    else -> AppColors.TertiaryContainer
                }
                val pillFg = when {
                    !config.isNtfyConfigured() -> AppColors.InkMuted
                    connStatus.connected -> AppColors.OnSecondaryContainer
                    else -> AppColors.OnTertiaryContainer
                }
                StatusPill(
                    text = pillText,
                    dotColor = dotColor,
                    containerColor = pillBg,
                    contentColor = pillFg,
                    mono = true,
                )
                IconButton(
                    onClick = {
                        if (!config.isNtfyConfigured()) {
                            navigator.openSettings(SettingsSubPage.NtfyChannel)
                        } else {
                            UnifiedPushService.start(context, reconnect = true)
                            Toast.makeText(context, "已触发单通道重连", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新连接",
                        tint = AppColors.InkMuted,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // 2. Unified Tunnel Hero Card
            item(key = "hero_tunnel") {
                UnifiedTunnelHeroCard(
                    config = config,
                    status = connStatus,
                    topicCount = if (connStatus.activeTopics.isNotEmpty()) {
                        connStatus.activeTopics.size
                    } else {
                        configuredTopics.size
                    },
                    onOpenDiagnostics = {
                        if (config.isNtfyConfigured()) {
                            navigator.openSettings(SettingsSubPage.Root)
                        } else {
                            navigator.openSettings(SettingsSubPage.NtfyChannel)
                        }
                    },
                )
            }

            // 3. Quick Actions Dock
            item(key = "quick_actions") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "快捷操作",
                        style = MaterialTheme.typography.labelMedium,
                        color = AppColors.InkMuted,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        item(key = "upload_clip") {
                            QuickActionPill(
                                icon = Icons.Rounded.Upload,
                                label = "上传本机剪贴板",
                                containerColor = AppColors.Primary,
                                contentColor = Color.White,
                                borderColor = null,
                                enabled = !quickBusy,
                                onClick = {
                                    if (!config.isSyncClipboardConfigured()) {
                                        navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                    } else if (clipboardPlugin != null) {
                                        quickBusy = true
                                        clipboardPlugin.triggerUploadFromLocal(context) { quickBusy = false }
                                    }
                                },
                            )
                        }
                        item(key = "pull_clip") {
                            QuickActionPill(
                                icon = Icons.Rounded.Download,
                                label = "拉取最新",
                                containerColor = AppColors.SecondaryContainer.copy(alpha = 0.75f),
                                contentColor = AppColors.OnSecondaryContainer,
                                borderColor = null,
                                enabled = !quickBusy,
                                onClick = {
                                    if (!config.isSyncClipboardConfigured()) {
                                        navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                    } else if (clipboardPlugin != null) {
                                        quickBusy = true
                                        clipboardPlugin.triggerPullLatest(context) { quickBusy = false }
                                    }
                                },
                            )
                        }
                        item(key = "test_reconnect") {
                            QuickActionPill(
                                icon = Icons.Rounded.Sync,
                                label = "测试重连",
                                containerColor = AppColors.SurfaceLowest,
                                contentColor = AppColors.InkPrimary,
                                borderColor = AppColors.Hairline,
                                enabled = true,
                                onClick = {
                                    if (!config.isNtfyConfigured()) {
                                        navigator.openSettings(SettingsSubPage.NtfyChannel)
                                    } else {
                                        UnifiedPushService.start(context, reconnect = true)
                                        Toast.makeText(context, "正在重新握手 WSS 单通道…", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                        item(key = "tile_guide") {
                            QuickActionPill(
                                icon = Icons.Rounded.GridView,
                                label = "保活与磁贴",
                                containerColor = AppColors.SurfaceLowest,
                                contentColor = AppColors.InkPrimary,
                                borderColor = AppColors.Hairline,
                                enabled = true,
                                onClick = { navigator.openSettings(SettingsSubPage.KeepAliveGuide) },
                            )
                        }
                    }
                }
            }

            // 4. Modular Plugins Bento Grid
            item(key = "plugins_grid") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "服务模块",
                            style = MaterialTheme.typography.titleMedium,
                            color = AppColors.InkPrimary,
                        )
                        Text(
                            text = "${plugins.size} 运行中 · 管理",
                            style = MaterialTheme.typography.labelLarge,
                            color = AppColors.Primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { navigator.openSettings(SettingsSubPage.PluginManager) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    val rows = bentoItems.chunked(2)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        rows.forEach { rowItems ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Max),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                rowItems.forEach { entry ->
                                    when (entry) {
                                        is BentoItem.ActivePlugin -> {
                                            val state = entry.plugin.observeDashboardState(config)
                                            PluginBentoCard(
                                                plugin = entry.plugin,
                                                state = state,
                                                onClick = { navigator.openPlugin(entry.plugin.id) },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                                    .heightIn(min = 166.dp),
                                            )
                                        }
                                        is BentoItem.ExtensibilitySlot -> {
                                            DashedExtensibilityCard(
                                                icon = entry.icon,
                                                title = entry.title,
                                                subtitle = entry.subtitle,
                                                tag = entry.tag,
                                                onClick = { navigator.openSettings(SettingsSubPage.PluginManager) },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                                    .heightIn(min = 156.dp),
                                            )
                                        }
                                    }
                                }
                                if (rowItems.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UnifiedTunnelHeroCard(
    config: ServerConfig,
    status: ConnectionStatus,
    topicCount: Int,
    onOpenDiagnostics: () -> Unit,
) {
    val authShort = when {
        config.ntfyToken.isNotBlank() -> "WSS · Token"
        config.ntfyUser.isNotBlank() -> "WSS · Basic"
        config.isNtfyConfigured() -> "WSS · Public"
        else -> "待配置"
    }

    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
    ) {
        // Soft mint tint header strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AppColors.PrimaryTint.copy(alpha = 0.7f))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Sensors,
                    contentDescription = null,
                    tint = AppColors.Primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "ntfy 统一长连接通道",
                    style = MaterialTheme.typography.titleMedium,
                    color = AppColors.InkPrimary,
                )
            }
            TagPill(
                text = authShort,
                containerColor = AppColors.SurfaceLowest,
                contentColor = AppColors.Primary,
                borderColor = AppColors.PrimaryBorder.copy(alpha = 0.65f),
                mono = true,
            )
        }

        HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

        // 3-column metrics strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeroMetricCell(
                value = topicCount.toString(),
                label = "已合并 Topics",
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(34.dp)
                    .background(AppColors.HairlineSubtle),
            )
            HeroMetricCell(
                value = "${config.keepaliveSec}s",
                label = "心跳间隔",
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(34.dp)
                    .background(AppColors.HairlineSubtle),
            )
            HeroMetricCell(
                value = "${status.reconnectCount} 次",
                label = "本次重连",
                modifier = Modifier.weight(1f),
            )
        }

        HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

        // Footer status / CTA strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenDiagnostics)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                !config.isNtfyConfigured() -> AppColors.AmberDot
                                status.connected -> AppColors.EmeraldDot
                                else -> AppColors.AmberDot
                            },
                        ),
                )
                Text(
                    text = when {
                        !config.isNtfyConfigured() -> "点击配置 ntfy 服务器地址与鉴权以启动单通道"
                        status.connected -> "前台服务保活中 · 低功耗单通道模式"
                        else -> status.detail
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "查看诊断",
                tint = AppColors.InkMuted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun HeroMetricCell(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = AppMonoText.Metric,
            color = AppColors.InkPrimary,
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = AppColors.InkMuted,
            maxLines = 1,
        )
    }
}

@Composable
private fun QuickActionPill(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = containerColor,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        modifier = Modifier
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PluginBentoCard(
    plugin: BackgroundPlugin,
    state: PluginDashboardState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val iconBg = when (state.tone) {
        PluginTone.TEAL -> AppColors.PrimaryTint
        PluginTone.BLUE -> AppColors.SurfaceContainer
        PluginTone.AMBER -> AppColors.TertiaryContainer
        PluginTone.SLATE -> AppColors.SurfaceLow
    }
    val iconTint = when (state.tone) {
        PluginTone.TEAL -> AppColors.Primary
        PluginTone.BLUE -> AppColors.Primary
        PluginTone.AMBER -> AppColors.Tertiary
        PluginTone.SLATE -> AppColors.InkSecondary
    }
    val badgeBg = when (state.tone) {
        PluginTone.TEAL -> AppColors.SecondaryContainer.copy(alpha = 0.7f)
        PluginTone.BLUE -> AppColors.SurfaceLow
        PluginTone.AMBER -> AppColors.TertiaryContainer
        PluginTone.SLATE -> AppColors.SurfaceLow
    }
    val badgeFg = when (state.tone) {
        PluginTone.TEAL -> AppColors.OnSecondaryContainer
        PluginTone.BLUE -> AppColors.InkSecondary
        PluginTone.AMBER -> AppColors.OnTertiaryContainer
        PluginTone.SLATE -> AppColors.InkMuted
    }

    HairlineCard(
        modifier = modifier,
        cornerRadius = 16.dp,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(iconBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = plugin.icon,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    if (state.unreadCount > 0) {
                        Box(
                            modifier = Modifier
                                .height(20.dp)
                                .defaultMinSize(minWidth = 20.dp)
                                .clip(CircleShape)
                                .background(AppColors.Primary)
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (state.unreadCount > 99) "99+" else state.unreadCount.toString(),
                                style = AppMonoText.Caption,
                                color = Color.White,
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (state.isActive) AppColors.EmeraldDot else AppColors.AmberDot),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text(
                    text = plugin.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.InkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = state.subtitle,
                    style = AppMonoText.Caption,
                    color = AppColors.InkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = state.preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(12.dp))
            TagPill(
                text = state.badgeText,
                containerColor = badgeBg,
                contentColor = badgeFg,
            )
        }
    }
}
