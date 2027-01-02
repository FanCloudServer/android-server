package com.fancloud.androidserver.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import com.fancloud.androidserver.plugins.alerts.AlertRecord
import com.fancloud.androidserver.plugins.alerts.NtfyAlertsPlugin
import com.fancloud.androidserver.plugins.clipboard.ClipboardPlugin
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryEntity
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncState
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.StatusPill
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.components.formatByteSize
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    val alertsPlugin = remember(plugins) {
        plugins.filterIsInstance<NtfyAlertsPlugin>().firstOrNull()
    }

    val clipHistory = clipboardPlugin?.records?.collectAsState()?.value.orEmpty()
    val alertHistory = alertsPlugin?.alertRecords?.collectAsState()?.value.orEmpty()
    val unreadAlerts = alertsPlugin?.unreadCount?.collectAsState()?.value ?: 0

    var quickBusy by remember { mutableStateOf(false) }
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null && clipboardPlugin != null) {
            if (!config.isSyncClipboardConfigured()) {
                navigator.openSettings(SettingsSubPage.ClipboardConfig)
            } else {
                quickBusy = true
                clipboardPlugin.uploadMediaFromUri(context, uri, forcedType = "Image") { quickBusy = false }
            }
        }
    }
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null && clipboardPlugin != null) {
            if (!config.isSyncClipboardConfigured()) {
                navigator.openSettings(SettingsSubPage.ClipboardConfig)
            } else {
                quickBusy = true
                clipboardPlugin.uploadMediaFromUri(context, uri, forcedType = null) { quickBusy = false }
            }
        }
    }

    val configuredTopics = remember(config, plugins) {
        app.pluginRegistry.allSubscribedTopics(config)
    }
    val activeTopicCount = if (connStatus.activeTopics.isNotEmpty()) {
        connStatus.activeTopics.size
    } else {
        configuredTopics.size
    }

    val watchdogLabel = if (config.watchdogIntervalMin > 0) {
        "看门狗 ${config.watchdogIntervalMin} 分钟"
    } else {
        "看门狗已关"
    }
    val topSubtitle = when {
        !config.isNtfyConfigured() -> "待配置 ntfy 长连接通道"
        connStatus.connected -> "$activeTopicCount 个 Topic · $watchdogLabel"
        else -> "通道重连中 · $watchdogLabel"
    }

    Column(modifier = Modifier.fillMaxSize()) {
        AppTopHeader(
            title = "Android Server",
            subtitle = topSubtitle,
            leadingIcon = Icons.Rounded.Dns,
            containerColor = AppColors.Canvas,
            showDivider = false,
            actions = {
                val pillText = when {
                    !config.isNtfyConfigured() -> "未配置"
                    connStatus.connected -> "在线"
                    else -> "重连中"
                }
                val dotColor = when {
                    !config.isNtfyConfigured() -> AppColors.InkMuted
                    connStatus.connected -> AppColors.EmeraldDot
                    else -> AppColors.AmberDot
                }
                val pillBg = when {
                    !config.isNtfyConfigured() -> AppColors.SurfaceLow
                    connStatus.connected -> AppColors.SecondaryContainer.copy(alpha = 0.75f)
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
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Slim Single-Channel Status Strip
            item(key = "tunnel_strip") {
                CompactTunnelStrip(
                    config = config,
                    status = connStatus,
                    topicCount = activeTopicCount,
                    onClick = {
                        if (config.isNtfyConfigured()) {
                            navigator.openSettings(SettingsSubPage.NtfyChannel)
                        } else {
                            navigator.openSettings(SettingsSubPage.NtfyChannel)
                        }
                    },
                )
            }

            // 2. 2x2 Quick Action Grid (Zero horizontal scroll)
            item(key = "quick_actions_grid") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HubActionTile(
                            icon = Icons.Rounded.Upload,
                            title = "上传剪贴板",
                            subtitle = "推送本机内容",
                            containerColor = AppColors.Primary,
                            contentColor = Color.White,
                            subtitleColor = Color.White.copy(alpha = 0.85f),
                            iconBg = Color.White.copy(alpha = 0.18f),
                            borderColor = null,
                            enabled = !quickBusy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else if (clipboardPlugin != null) {
                                    quickBusy = true
                                    clipboardPlugin.triggerUploadFromLocal(context) { quickBusy = false }
                                }
                            },
                        )
                        HubActionTile(
                            icon = Icons.Rounded.Download,
                            title = "拉取最新",
                            subtitle = "同步云端最新",
                            containerColor = AppColors.PrimaryTint,
                            contentColor = AppColors.Primary,
                            subtitleColor = AppColors.InkSecondary,
                            iconBg = AppColors.SurfaceLowest,
                            borderColor = AppColors.PrimaryBorder.copy(alpha = 0.7f),
                            enabled = !quickBusy,
                            modifier = Modifier.weight(1f),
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HubActionTile(
                            icon = Icons.Rounded.Image,
                            title = "传图片",
                            subtitle = "选图同步至电脑",
                            containerColor = AppColors.SurfaceLowest,
                            contentColor = AppColors.InkPrimary,
                            subtitleColor = AppColors.InkMuted,
                            iconBg = AppColors.PrimaryTint,
                            iconTint = AppColors.Primary,
                            borderColor = AppColors.Hairline,
                            enabled = !quickBusy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else {
                                    imagePickerLauncher.launch("image/*")
                                }
                            },
                        )
                        HubActionTile(
                            icon = Icons.Rounded.AttachFile,
                            title = "传文件",
                            subtitle = "选文档上传云端",
                            containerColor = AppColors.SurfaceLowest,
                            contentColor = AppColors.InkPrimary,
                            subtitleColor = AppColors.InkMuted,
                            iconBg = AppColors.PrimaryTint,
                            iconTint = AppColors.Primary,
                            borderColor = AppColors.Hairline,
                            enabled = !quickBusy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else {
                                    filePickerLauncher.launch(arrayOf("*/*"))
                                }
                            },
                        )
                    }
                }
            }

            // 3. Live Latest Clipboard Card
            item(key = "latest_clipboard") {
                val latestClip = clipHistory.firstOrNull()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubSectionHeader(
                        title = "最新剪贴板",
                        actionLabel = "查看全部",
                        onAction = { navigator.openPlugin("clipboard") },
                    )
                    LatestClipboardCard(
                        item = latestClip,
                        timeText = latestClip?.let { timeFmt.format(Date(it.lastAccessedMs)) }.orEmpty(),
                        isConfigured = config.isSyncClipboardConfigured(),
                        onOpenAll = { navigator.openPlugin("clipboard") },
                        onQuickCopy = {
                            if (latestClip != null && clipboardPlugin != null) {
                                clipboardPlugin.handleRecordPrimaryClick(context, latestClip)
                            }
                        },
                    )
                }
            }

            // 4. Live Recent Alerts Card
            item(key = "latest_alerts") {
                val recentAlerts = alertHistory.take(2)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubSectionHeader(
                        title = "最新告警通知",
                        badgeCount = unreadAlerts,
                        actionLabel = "查看全部",
                        onAction = { navigator.openPlugin("alerts") },
                    )
                    RecentAlertsCard(
                        items = recentAlerts,
                        subscribedTopicCount = config.parsedAlertTopics().size,
                        timeFmt = timeFmt,
                        onOpenAll = { navigator.openPlugin("alerts") },
                        onConfigure = { navigator.openSettings(SettingsSubPage.AlertsConfig) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactTunnelStrip(
    config: ServerConfig,
    status: ConnectionStatus,
    topicCount: Int,
    onClick: () -> Unit,
) {
    val authShort = when {
        config.ntfyToken.isNotBlank() -> "WSS · Token"
        config.ntfyUser.isNotBlank() -> "WSS · Basic"
        config.isNtfyConfigured() -> "WSS · Public"
        else -> "未配置"
    }
    val dotColor = when {
        !config.isNtfyConfigured() -> AppColors.AmberDot
        status.connected -> AppColors.EmeraldDot
        else -> AppColors.AmberDot
    }

    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 14.dp,
        containerColor = if (!config.isNtfyConfigured()) AppColors.TertiaryContainer.copy(alpha = 0.45f) else AppColors.SurfaceLowest,
        borderColor = if (!config.isNtfyConfigured()) AppColors.AmberDot.copy(alpha = 0.4f) else AppColors.Hairline,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (!config.isNtfyConfigured()) {
                            "配置 ntfy 长连接通道以启用实时推送"
                        } else {
                            "ntfy 单通道 · 心跳 ${config.keepaliveSec}s · 重连 ${status.reconnectCount}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = AppColors.InkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TagPill(
                    text = if (config.isNtfyConfigured()) "$authShort · $topicCount" else authShort,
                    containerColor = AppColors.PrimaryTint,
                    contentColor = AppColors.Primary,
                    mono = true,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "通道配置",
                    tint = AppColors.InkMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun HubActionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    containerColor: Color,
    contentColor: Color,
    subtitleColor: Color,
    iconBg: Color,
    iconTint: Color = contentColor,
    borderColor: Color?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        modifier = modifier
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = containerColor,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = subtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun HubSectionHeader(
    title: String,
    actionLabel: String,
    badgeCount: Int = 0,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.InkPrimary,
            )
            if (badgeCount > 0) {
                Box(
                    modifier = Modifier
                        .height(19.dp)
                        .defaultMinSize(minWidth = 19.dp)
                        .clip(CircleShape)
                        .background(AppColors.ErrorDot)
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                        style = AppMonoText.Caption,
                        color = Color.White,
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onAction)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelMedium,
                color = AppColors.Primary,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = AppColors.Primary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun LatestClipboardCard(
    item: ClipboardHistoryEntity?,
    timeText: String,
    isConfigured: Boolean,
    onOpenAll: () -> Unit,
    onQuickCopy: () -> Unit,
) {
    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        onClick = onOpenAll,
    ) {
        if (item == null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentPaste,
                    contentDescription = null,
                    tint = AppColors.InkMuted,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = if (isConfigured) {
                        "暂无剪贴板同步记录，点击上方按钮上传或拉取"
                    } else {
                        "尚未配置 SyncClipboard，点击进入设置"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkMuted,
                )
            }
            return@HairlineCard
        }

        val typeLabel = when (item.type) {
            "Image" -> "图片"
            "File", "Group" -> "文件"
            else -> "文本"
        }
        val (stateLabel, stateBg, stateFg) = when (item.stateEnum) {
            ClipboardSyncState.SYNCED -> Triple("已同步", AppColors.SecondaryContainer.copy(alpha = 0.7f), AppColors.OnSecondaryContainer)
            ClipboardSyncState.LOCAL_ONLY -> Triple("仅本地", AppColors.PrimaryTint, AppColors.Primary)
            ClipboardSyncState.SERVER_ONLY -> Triple("仅云端", AppColors.SurfaceLow, AppColors.InkSecondary)
            ClipboardSyncState.SYNC_ERROR -> Triple("失败", AppColors.ErrorContainer, AppColors.OnErrorContainer)
            ClipboardSyncState.UPLOADING -> Triple("上传中", AppColors.PrimaryTint, AppColors.Primary)
            ClipboardSyncState.DOWNLOADING -> Triple("下载中", AppColors.PrimaryTint, AppColors.Primary)
        }
        val previewLine = when {
            item.type == "Text" -> item.previewText.ifBlank { item.fullText.orEmpty() }.ifBlank { "(空文本)" }
            item.fileName.isNotBlank() -> {
                val sizeStr = if (item.size > 0L) " · ${formatByteSize(item.size.toInt())}" else ""
                "${item.fileName}$sizeStr"
            }
            else -> item.previewText.ifBlank { "云端媒体文件" }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TagPill(
                        text = typeLabel,
                        containerColor = AppColors.SurfaceLow,
                        contentColor = AppColors.InkSecondary,
                    )
                    TagPill(
                        text = stateLabel,
                        containerColor = stateBg,
                        contentColor = stateFg,
                    )
                    Text(
                        text = timeText,
                        style = AppMonoText.Caption,
                        color = AppColors.InkMuted,
                    )
                }

                Surface(
                    shape = CircleShape,
                    color = AppColors.PrimaryTint,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onQuickCopy),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (item.type == "Text") Icons.Rounded.ContentCopy else Icons.Rounded.Download,
                            contentDescription = null,
                            tint = AppColors.Primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = if (item.type == "Text") "复制" else "获取",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.Primary,
                        )
                    }
                }
            }

            Text(
                text = previewLine,
                style = MaterialTheme.typography.bodyMedium,
                color = AppColors.InkPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RecentAlertsCard(
    items: List<AlertRecord>,
    subscribedTopicCount: Int,
    timeFmt: SimpleDateFormat,
    onOpenAll: () -> Unit,
    onConfigure: () -> Unit,
) {
    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        onClick = if (subscribedTopicCount == 0 && items.isEmpty()) onConfigure else onOpenAll,
    ) {
        if (items.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsNone,
                    contentDescription = null,
                    tint = AppColors.InkMuted,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = if (subscribedTopicCount > 0) {
                        "已监听 $subscribedTopicCount 个告警 Topic · 暂无新推送"
                    } else {
                        "尚未订阅告警 Topic，点击前往添加"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkMuted,
                )
            }
            return@HairlineCard
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            items.forEachIndexed { index, rec ->
                if (index > 0) {
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                }
                val isRecovery = rec.tags.any {
                    it.contains("check", ignoreCase = true) || it.equals("ok", ignoreCase = true)
                }
                val accentColor = when {
                    rec.priority >= 4 -> AppColors.ErrorDot
                    isRecovery -> AppColors.EmeraldDot
                    rec.priority <= 2 -> AppColors.InkMuted
                    else -> AppColors.Primary
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(accentColor),
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "[${rec.topic}]",
                                style = AppMonoText.Caption,
                                color = AppColors.InkMuted,
                                maxLines = 1,
                            )
                            Text(
                                text = timeFmt.format(Date(rec.receivedAtMs)),
                                style = AppMonoText.Caption,
                                color = AppColors.InkMuted,
                            )
                        }
                        Text(
                            text = rec.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AppColors.InkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (rec.body.isNotBlank()) {
                            Text(
                                text = rec.body,
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.InkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
