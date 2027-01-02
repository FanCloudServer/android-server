package com.fancloud.androidserver.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.core.config.ConfigValidator
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.ConnectionStatus
import com.fancloud.androidserver.core.connection.UnifiedPushService
import com.fancloud.androidserver.core.runtime.AppRuntime
import com.fancloud.androidserver.plugins.clipboard.ServerConnectionReport
import com.fancloud.androidserver.plugins.clipboard.SyncClipboardClient
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.SectionHeaderRow
import com.fancloud.androidserver.ui.components.SettingsNavigationRow
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.components.cleanInputColors
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsRouter(
    app: AndroidServerApp,
    subPage: SettingsSubPage,
) {
    when (subPage) {
        SettingsSubPage.Root -> SettingsRootScreen(app)
        SettingsSubPage.NtfyChannel -> NtfyChannelSettingsScreen(app)
        SettingsSubPage.KeepalivePolicy -> KeepaliveSettingsScreen(app)
        SettingsSubPage.ClipboardConfig -> ClipboardSettingsScreen(app)
        SettingsSubPage.AlertsConfig -> AlertsSettingsScreen(app)
        SettingsSubPage.PluginManager -> PluginManagerScreen(app)
        SettingsSubPage.KeepAliveGuide -> KeepAliveGuideScreen()
    }
}

@Composable
private fun SettingsRootScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val saved by app.configStore.config.collectAsState()
    val credentialDecryptionFailed by app.configStore.credentialDecryptionFailed.collectAsState()
    val status by UnifiedPushService.status.collectAsState()
    var showSecurityDialog by remember { mutableStateOf(false) }

    val allTopics = remember(saved) { app.pluginRegistry.allSubscribedTopics(saved) }
    val checkpointTime = remember(saved, status) {
        if (saved.isNtfyConfigured() && allTopics.isNotEmpty()) {
            app.checkpointStore.load(saved.subscriptionScopeFingerprint(allTopics))?.since
        } else {
            null
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        AppTopHeader(
            title = "设置与诊断",
            subtitle = "通道参数与模块化插件配置",
            actions = {
                Surface(
                    shape = CircleShape,
                    color = AppColors.SurfaceLowest,
                    border = BorderStroke(1.dp, AppColors.Hairline),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            val conflicts = app.pluginRegistry.findTopicConflicts(saved)
                            val res = ConfigValidator.validate(saved, conflicts)
                            val msg = if (res.isValid) {
                                "配置校验通过 · 通道参数完整"
                            } else {
                                res.errors.first()
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = AppColors.Primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "校验配置",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.InkPrimary,
                        )
                    }
                }
            },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (credentialDecryptionFailed) {
                ValidationErrorsBanner(
                    errors = listOf("检测到系统密钥库已重置，先前加密保存的密码/Token 无法解密，请重新填写并保存配置。"),
                )
            }

            // 1. Live Connection Diagnostics Telemetry Card
            LiveDiagnosticsCard(
                config = saved,
                status = status,
                topics = allTopics,
                checkpointTime = checkpointTime,
                onReconnect = {
                    if (!saved.isNtfyConfigured()) {
                        navigator.openSettings(SettingsSubPage.NtfyChannel)
                    } else {
                        UnifiedPushService.start(context, reconnect = true)
                        Toast.makeText(context, "已触发 WSS 单通道重连", Toast.LENGTH_SHORT).show()
                    }
                },
            )

            // 2. Section 1: 核心连接通道
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeaderRow(title = "核心连接通道")
                HairlineCard(modifier = Modifier.fillMaxWidth()) {
                    SettingsNavigationRow(
                        icon = Icons.Rounded.Link,
                        iconTint = AppColors.Primary,
                        iconBg = AppColors.PrimaryTint,
                        title = "ntfy 服务器与鉴权",
                        subtitle = if (saved.isNtfyConfigured()) {
                            "${saved.normalizedNtfyUrl()} · ${saved.ntfyAuthModeLabel()}"
                        } else {
                            "未配置 · 点击设置服务器与账号/Token"
                        },
                        monoSubtitle = true,
                        onClick = { navigator.openSettings(SettingsSubPage.NtfyChannel) },
                    )
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                    SettingsNavigationRow(
                        icon = Icons.Rounded.MonitorHeart,
                        iconTint = AppColors.Primary,
                        iconBg = AppColors.PrimaryTint,
                        title = "心跳间隔与锁屏保活",
                        subtitle = "${saved.keepaliveSec}s 心跳 · 看门狗 ${saved.watchdogIntervalLabel()}",
                        monoSubtitle = true,
                        onClick = { navigator.openSettings(SettingsSubPage.KeepalivePolicy) },
                    )
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                    SettingsNavigationRow(
                        icon = Icons.Rounded.PowerSettingsNew,
                        iconTint = AppColors.Primary,
                        iconBg = AppColors.PrimaryTint,
                        title = "开机自动拉起后台连接",
                        subtitle = "系统重启后自动恢复前台单通道",
                        trailing = {
                            Switch(
                                checked = saved.autoStartOnBoot,
                                onCheckedChange = { enabled ->
                                    app.configStore.save(saved.copy(autoStartOnBoot = enabled))
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AppColors.Primary,
                                ),
                            )
                        },
                    )
                }
            }

            // 3. Section 2: 服务插件配置
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeaderRow(
                    title = "服务插件配置",
                    trailing = {
                        TagPill(
                            text = "可扩展",
                            containerColor = AppColors.SurfaceLow,
                            contentColor = AppColors.InkMuted,
                        )
                    },
                )
                HairlineCard(modifier = Modifier.fillMaxWidth()) {
                    SettingsNavigationRow(
                        icon = Icons.Rounded.ContentPaste,
                        iconTint = AppColors.Primary,
                        iconBg = AppColors.PrimaryTint,
                        title = "剪贴板同步 (SyncClipboard)",
                        subtitle = if (saved.isSyncClipboardConfigured()) {
                            if (saved.autoWriteClipboard) {
                                "协议 3.3.6 · 自动写入已开 (≤${saved.autoWriteMaxKb}KB)"
                            } else {
                                "协议 3.3.6 · 云端/本地双历史 · Topic: ${saved.clipTopic}"
                            }
                        } else {
                            "未配置 · 点击填入地址并测试连接"
                        },
                        monoSubtitle = true,
                        onClick = { navigator.openSettings(SettingsSubPage.ClipboardConfig) },
                    )
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                    val alertCount = saved.parsedAlertTopics().size
                    SettingsNavigationRow(
                        icon = Icons.Rounded.NotificationsActive,
                        iconTint = AppColors.Primary,
                        iconBg = AppColors.PrimaryTint,
                        title = "告警通知 (ntfy Alerts)",
                        subtitle = if (alertCount > 0) {
                            "订阅 $alertCount 个 Topics · ${saved.parsedAlertTopics().joinToString(", ")}"
                        } else {
                            "尚未订阅告警 Topic · 点击添加"
                        },
                        monoSubtitle = true,
                        onClick = { navigator.openSettings(SettingsSubPage.AlertsConfig) },
                    )
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                    SettingsNavigationRow(
                        icon = Icons.Rounded.Extension,
                        iconTint = AppColors.InkSecondary,
                        iconBg = AppColors.SurfaceLow,
                        title = "插件管理与扩展概览",
                        subtitle = "已注册 ${app.pluginRegistry.plugins.size} 个模块 · 查看订阅与扩展方式",
                        onClick = { navigator.openSettings(SettingsSubPage.PluginManager) },
                    )
                }
            }

            // 4. Section 3: 安全隐私与系统保活
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeaderRow(title = "安全隐私与系统保活")
                HairlineCard(modifier = Modifier.fillMaxWidth()) {
                    SettingsNavigationRow(
                        icon = Icons.Rounded.VerifiedUser,
                        iconTint = AppColors.OnSecondaryContainer,
                        iconBg = AppColors.SecondaryContainer,
                        title = "凭据加密与隐私防泄漏",
                        subtitle = "Keystore AES-256-GCM · 已禁用系统云备份",
                        trailing = {
                            TagPill(
                                text = "已保护",
                                containerColor = AppColors.SecondaryContainer,
                                contentColor = AppColors.OnSecondaryContainer,
                            )
                        },
                        onClick = { showSecurityDialog = true },
                    )
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                    SettingsNavigationRow(
                        icon = Icons.Rounded.Bolt,
                        iconTint = AppColors.OnTertiaryContainer,
                        iconBg = AppColors.TertiaryContainer,
                        title = "后台保活与快捷磁贴向导",
                        subtitle = "电池无限制 · 自启动 · 下拉「传剪贴板」",
                        onClick = { navigator.openSettings(SettingsSubPage.KeepAliveGuide) },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    if (showSecurityDialog) {
        AlertDialog(
            onDismissRequest = { showSecurityDialog = false },
            containerColor = AppColors.SurfaceLowest,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = AppColors.Primary,
                )
            },
            title = { Text("安全与隐私保护状态") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("• 凭据存储：ntfy 密码、Token 与 SyncClipboard 密码均通过 Android Keystore AES-256-GCM 加密落盘。", style = MaterialTheme.typography.bodySmall)
                    Text("• 备份隔离：已禁用系统云备份与设备迁移（allowBackup=false），Room 本地历史数据库不会自动上传云备份。", style = MaterialTheme.typography.bodySmall)
                    Text("• 组件隔离：内部剪贴板代理 Activity 严格私有（exported=false），系统分享入口独立隔离且不读取剪贴板。", style = MaterialTheme.typography.bodySmall)
                    Text("• 隐私信号与打码：剪贴板明文默认不经过 ntfy 缓存，不在锁屏通知栏展示，拉取时校验 SHA-256 并支持 Android 13+ 敏感预览打码。", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { showSecurityDialog = false }) {
                    Text("了解", color = AppColors.Primary)
                }
            },
        )
    }
}

@Composable
private fun LiveDiagnosticsCard(
    config: ServerConfig,
    status: ConnectionStatus,
    topics: Set<String>,
    checkpointTime: Long?,
    onReconnect: () -> Unit,
) {
    val dotColor = when {
        !config.isNtfyConfigured() -> AppColors.InkMuted
        status.connected -> AppColors.EmeraldDot
        else -> AppColors.AmberDot
    }
    val titleText = when {
        !config.isNtfyConfigured() -> "尚未配置单通道"
        status.connected -> "单通道运行正常"
        else -> status.detail
    }

    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleMedium,
                        color = AppColors.InkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = AppColors.PrimaryTint,
                    border = BorderStroke(1.dp, AppColors.PrimaryBorder.copy(alpha = 0.7f)),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onReconnect),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            tint = AppColors.Primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "立即重连",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.Primary,
                        )
                    }
                }
            }

            // Inner telemetry panel
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppColors.SurfaceLow)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("连接通道", style = MaterialTheme.typography.labelMedium, color = AppColors.InkMuted)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = if (topics.isEmpty()) {
                            "无订阅 Topic"
                        } else {
                            "WSS 单通道 · ${topics.joinToString(", ")}"
                        },
                        style = AppMonoText.Code,
                        color = AppColors.InkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.Hairline)

                Row(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("鉴权模式", style = MaterialTheme.typography.labelMedium, color = AppColors.InkMuted)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = config.ntfyAuthModeLabel(),
                            style = AppMonoText.Code,
                            color = AppColors.InkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .width(1.dp)
                            .height(34.dp)
                            .background(AppColors.Hairline),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("本次重连", style = MaterialTheme.typography.labelMedium, color = AppColors.InkMuted)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${status.reconnectCount} 次",
                            style = AppMonoText.Code,
                            color = AppColors.InkPrimary,
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.Hairline)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("离线断点", style = MaterialTheme.typography.labelMedium, color = AppColors.InkMuted)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = checkpointTime?.let { "since=$it (已持久化)" } ?: "暂无断点",
                        style = AppMonoText.Code,
                        color = if (checkpointTime != null) AppColors.Primary else AppColors.InkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun NtfyChannelSettingsScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val saved by app.configStore.config.collectAsState()

    var ntfyUrl by remember(saved) { mutableStateOf(saved.ntfyUrl) }
    var ntfyUser by remember(saved) { mutableStateOf(saved.ntfyUser) }
    var ntfyPass by remember(saved) { mutableStateOf(saved.ntfyPass) }
    var ntfyToken by remember(saved) { mutableStateOf(saved.ntfyToken) }
    var showPass by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }

    val previewWs = remember(ntfyUrl) {
        saved.copy(ntfyUrl = ntfyUrl).resolvedNtfyWsUrl()
    }

    SettingsSubPageContainer(
        title = "ntfy 服务器与鉴权",
        subtitle = "支持 https:// 自动转 wss:// 与双鉴权",
        onBack = navigator::navigateBack,
    ) {
        ValidationErrorsBanner(errors)

        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = ntfyUrl,
                    onValueChange = { ntfyUrl = it },
                    label = { Text("ntfy 服务器地址") },
                    placeholder = { Text("https://ntfy.example.com") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (previewWs.isNotBlank()) {
                    Text(
                        text = "实际长连接：$previewWs",
                        style = AppMonoText.Caption,
                        color = AppColors.Primary,
                    )
                }
                OutlinedTextField(
                    value = ntfyUser,
                    onValueChange = { ntfyUser = it },
                    label = { Text("用户名（账号密码模式，选填）") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = ntfyPass,
                    onValueChange = { ntfyPass = it },
                    label = { Text("密码（账号密码模式，选填）") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPass = !showPass }) {
                            Icon(
                                imageVector = if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示或隐藏密码",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = ntfyToken,
                    onValueChange = { ntfyToken = it },
                    label = { Text("Access Token（选填，填写后优先于账号密码）") },
                    placeholder = { Text("tk_...") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示或隐藏 Token",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        PrimarySaveButton(label = "保存并重连单通道") {
            val candidate = saved.copy(
                ntfyUrl = ntfyUrl,
                ntfyUser = ntfyUser,
                ntfyPass = ntfyPass,
                ntfyToken = ntfyToken,
            )
            val result = ConfigValidator.validate(candidate, app.pluginRegistry.findTopicConflicts(candidate))
            if (!result.isValid) {
                errors = result.errors
                return@PrimarySaveButton
            }
            errors = emptyList()
            applyConfigSave(context, app, candidate, toastMessage = "ntfy 配置已加密保存并重连")
            navigator.navigateBack()
        }
    }
}

@Composable
private fun KeepaliveSettingsScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val saved by app.configStore.config.collectAsState()

    var keepaliveText by remember(saved) { mutableStateOf(saved.keepaliveSec.toString()) }
    var watchdogMin by remember(saved) { mutableStateOf(saved.watchdogIntervalMin) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    val presets = listOf(45L, 60L, 75L, 90L, 120L)
    val watchdogPresets = listOf(0, 5, 10, 15, 30)

    SettingsSubPageContainer(
        title = "心跳间隔与锁屏保活",
        subtitle = "平衡移动网络 NAT 保活与待机功耗",
        onBack = navigator::navigateBack,
    ) {
        ValidationErrorsBanner(errors)

        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("WebSocket 心跳预设", style = MaterialTheme.typography.titleSmall, color = AppColors.InkPrimary)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(presets) { sec ->
                        val active = keepaliveText == sec.toString()
                        Surface(
                            shape = CircleShape,
                            color = if (active) AppColors.Primary else AppColors.SurfaceLow,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { keepaliveText = sec.toString() },
                        ) {
                            Text(
                                text = if (sec == 75L) "${sec}s (推荐)" else "${sec}s",
                                style = AppMonoText.Caption,
                                color = if (active) Color.White else AppColors.InkPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = keepaliveText,
                    onValueChange = { keepaliveText = it.filter(Char::isDigit) },
                    label = { Text("自定义心跳间隔（30~180 秒）") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = "断线策略：网络中断时立即暂停重连避免空耗电量，网络恢复后立即握手；异常断开按 2s → 4s → … → 60s 指数退避。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkMuted,
                )
            }
        }

        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("锁屏 / Doze 看门狗", style = MaterialTheme.typography.titleSmall, color = AppColors.InkPrimary)
                    TagPill(
                        text = if (watchdogMin <= 0) "已关闭" else "${watchdogMin} 分钟",
                        containerColor = if (watchdogMin <= 0) AppColors.SurfaceLow else AppColors.PrimaryTint,
                        contentColor = if (watchdogMin <= 0) AppColors.InkMuted else AppColors.Primary,
                        mono = true,
                    )
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(watchdogPresets) { min ->
                        val active = watchdogMin == min
                        val label = when (min) {
                            0 -> "关闭"
                            ServerConfig.DEFAULT_WATCHDOG_INTERVAL_MIN -> "${min} 分钟 (推荐)"
                            else -> "${min} 分钟"
                        }
                        Surface(
                            shape = CircleShape,
                            color = if (active) AppColors.Primary else AppColors.SurfaceLow,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { watchdogMin = min },
                        ) {
                            Text(
                                text = label,
                                style = AppMonoText.Caption,
                                color = if (active) Color.White else AppColors.InkPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                Text(
                    text = "手机锁屏进入 Doze 深睡后，通过 AlarmManager 定时唤醒检查长连接是否假死并按需重连。间隔越长越省电；关闭后仅依赖系统心跳与亮屏/解锁恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkMuted,
                )
            }
        }

        PrimarySaveButton(label = "保存保活策略") {
            val sec = keepaliveText.toLongOrNull() ?: -1L
            if (sec !in 30L..180L) {
                errors = listOf("心跳间隔必须在 30 到 180 秒之间")
                return@PrimarySaveButton
            }
            errors = emptyList()
            val updated = saved.copy(
                keepaliveSec = sec,
                watchdogIntervalMin = watchdogMin,
            )
            applyConfigSave(
                context,
                app,
                updated,
                toastMessage = "已更新：${sec}s 心跳 · 看门狗 ${updated.watchdogIntervalLabel()}",
            )
            navigator.navigateBack()
        }
    }
}

@Composable
private fun ClipboardSettingsScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val saved by app.configStore.config.collectAsState()

    var scUrl by remember(saved) { mutableStateOf(saved.syncClipboardUrl) }
    var scUser by remember(saved) { mutableStateOf(saved.syncClipboardUser) }
    var scPass by remember(saved) { mutableStateOf(saved.syncClipboardPass) }
    var clipTopic by remember(saved) { mutableStateOf(saved.clipTopic) }
    var autoWrite by remember(saved) { mutableStateOf(saved.autoWriteClipboard) }
    var maxKbText by remember(saved) { mutableStateOf(saved.autoWriteMaxKb.toString()) }
    var autoWriteImage by remember(saved) { mutableStateOf(saved.autoWriteImage) }
    var maxImageMbText by remember(saved) { mutableStateOf(saved.autoWriteImageMaxMb.toString()) }
    var autoWriteOnlyWhenUnlocked by remember(saved) { mutableStateOf(saved.autoWriteOnlyWhenUnlocked) }
    var maskPreview by remember(saved) { mutableStateOf(saved.maskClipboardPreview) }
    var captureLocal by remember(saved) { mutableStateOf(saved.captureLocalOnForeground) }
    var showPass by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }

    var testing by remember { mutableStateOf(false) }
    var testReport by remember { mutableStateOf<ServerConnectionReport?>(null) }
    var testError by remember { mutableStateOf<String?>(null) }

    val kbPresets = listOf(64, 128, 256, 512)
    val imageMbPresets = listOf(2, 5, 10, 20)

    SettingsSubPageContainer(
        title = "剪贴板同步配置",
        subtitle = "SyncClipboard 3.3.6 连接检测、云端历史与自动写入",
        onBack = navigator::navigateBack,
    ) {
        ValidationErrorsBanner(errors)

        SectionHeaderRow(title = "服务器与 Topic")
        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = scUrl,
                    onValueChange = { scUrl = it },
                    label = { Text("SyncClipboard 服务器地址") },
                    placeholder = { Text("https://clip.example.com") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = scUser,
                    onValueChange = { scUser = it },
                    label = { Text("用户名") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = scPass,
                    onValueChange = { scPass = it },
                    label = { Text("密码") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPass = !showPass }) {
                            Icon(
                                imageVector = if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示或隐藏密码",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = clipTopic,
                    onValueChange = { clipTopic = it },
                    label = { Text("剪贴板专属 ntfy Topic（不可与告警重名）") },
                    placeholder = { Text("sys-clip") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Connection test & capability probe button
                OutlinedButton(
                    enabled = !testing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, AppColors.PrimaryBorder),
                    onClick = {
                        val candidate = saved.copy(
                            syncClipboardUrl = scUrl,
                            syncClipboardUser = scUser,
                            syncClipboardPass = scPass,
                            clipTopic = clipTopic,
                        )
                        val check = ConfigValidator.validateSyncClipboardSection(
                            candidate,
                            app.pluginRegistry.findTopicConflicts(candidate),
                        )
                        if (!check.isValid) {
                            errors = check.errors
                            return@OutlinedButton
                        }
                        errors = emptyList()
                        testing = true
                        testReport = null
                        testError = null
                        AppRuntime.appScope.launch {
                            val res = SyncClipboardClient.testConnection(candidate)
                            withContext(Dispatchers.Main) {
                                testing = false
                                res.onSuccess { testReport = it }
                                    .onFailure { testError = it.message ?: "连接失败" }
                            }
                        }
                    },
                ) {
                    if (testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = AppColors.Primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在探测版本与能力…", color = AppColors.Primary)
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.NetworkCheck,
                            contentDescription = null,
                            tint = AppColors.Primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("测试连接并探测云端历史能力", color = AppColors.Primary)
                    }
                }

                testReport?.let { report ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = AppColors.SecondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "连接成功 · SyncClipboard ${report.version} (${report.latencyMs}ms)",
                                style = AppMonoText.Caption,
                                fontWeight = FontWeight.SemiBold,
                                color = AppColors.OnSecondaryContainer,
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item {
                                    TagPill(
                                        text = if (report.capabilities.historySync) "云端历史 ✓" else "仅快照模式",
                                        containerColor = AppColors.SurfaceLowest,
                                        contentColor = AppColors.OnSecondaryContainer,
                                    )
                                }
                                if (report.capabilities.historyTags) {
                                    item {
                                        TagPill(
                                            text = "标签同步 ✓",
                                            containerColor = AppColors.SurfaceLowest,
                                            contentColor = AppColors.OnSecondaryContainer,
                                        )
                                    }
                                }
                                if (report.capabilities.historyTitle) {
                                    item {
                                        TagPill(
                                            text = "历史标题 ✓",
                                            containerColor = AppColors.SurfaceLowest,
                                            contentColor = AppColors.OnSecondaryContainer,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                testError?.let { errMsg ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = AppColors.ErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "连接失败：$errMsg",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.OnErrorContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
        }

        SectionHeaderRow(title = "双向历史与自动写入")
        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "自动写入本机剪贴板",
                            style = MaterialTheme.typography.titleSmall,
                            color = AppColors.InkPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "收到远端文本信号后自动直连拉取、校验并静默写入手机剪贴板",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.InkMuted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = autoWrite,
                        onCheckedChange = { autoWrite = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppColors.Primary,
                        ),
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "自动写入图片到本机剪贴板",
                            style = MaterialTheme.typography.titleSmall,
                            color = AppColors.InkPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "电脑复制图片后后台自动下载并写入剪贴板，输入法候选栏可直接点击发图",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.InkMuted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = autoWriteImage,
                        onCheckedChange = { autoWriteImage = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppColors.Primary,
                        ),
                    )
                }

                if (autoWriteImage) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "图片自动写入上限（超过此大小仅记录，需手动点击下载）",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.InkSecondary,
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(imageMbPresets) { mb ->
                                val active = maxImageMbText == mb.toString()
                                Surface(
                                    shape = CircleShape,
                                    color = if (active) AppColors.Primary else AppColors.SurfaceLow,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable { maxImageMbText = mb.toString() },
                                ) {
                                    Text(
                                        text = if (mb == ServerConfig.DEFAULT_AUTO_WRITE_IMAGE_MAX_MB) "${mb} MB (推荐)" else "${mb} MB",
                                        style = AppMonoText.Caption,
                                        color = if (active) Color.White else AppColors.InkPrimary,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                        OutlinedTextField(
                            value = maxImageMbText,
                            onValueChange = { maxImageMbText = it.filter(Char::isDigit) },
                            label = { Text("自定义图片上限（1 ~ 20 MB）") },
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            colors = cleanInputColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "仅亮屏解锁后自动同步",
                            style = MaterialTheme.typography.titleSmall,
                            color = AppColors.InkPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "锁屏期间只记录信号不下载正文/图片，解锁瞬间自动合并拉取最新一条并写入剪贴板（更省电省流）",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.InkMuted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = autoWriteOnlyWhenUnlocked,
                        onCheckedChange = { autoWriteOnlyWhenUnlocked = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppColors.Primary,
                        ),
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "进入剪贴板页时自动收录本机内容",
                            style = MaterialTheme.typography.titleSmall,
                            color = AppColors.InkPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "检测本机剪贴板与云端是否一致，未上传项记录为「仅本地」方便一键补传",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.InkMuted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = captureLocal,
                        onCheckedChange = { captureLocal = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppColors.Primary,
                        ),
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "自动写入体积上限（防止超大文本耗流或 Binder 溢出）",
                        style = MaterialTheme.typography.labelMedium,
                        color = AppColors.InkSecondary,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(kbPresets) { kb ->
                            val active = maxKbText == kb.toString()
                            Surface(
                                shape = CircleShape,
                                color = if (active) AppColors.Primary else AppColors.SurfaceLow,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { maxKbText = kb.toString() },
                            ) {
                                Text(
                                    text = if (kb == ServerConfig.DEFAULT_AUTO_WRITE_MAX_KB) "${kb} KB (推荐)" else "${kb} KB",
                                    style = AppMonoText.Caption,
                                    color = if (active) Color.White else AppColors.InkPrimary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = maxKbText,
                        onValueChange = { maxKbText = it.filter(Char::isDigit) },
                        label = { Text("自定义体积上限（1 ~ 512 KB）") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = cleanInputColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "敏感内容打码预览 (Android 13+)",
                            style = MaterialTheme.typography.titleSmall,
                            color = AppColors.InkPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "写入时附加 EXTRA_IS_SENSITIVE 标记，系统剪贴板浮窗隐藏明文",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.InkMuted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = maskPreview,
                        onCheckedChange = { maskPreview = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppColors.Primary,
                        ),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = AppColors.SurfaceLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "提示：澎湃 OS / ColorOS / OriginOS 等国产系统若拦截后台写入，请在「应用详情 → 权限管理 → 读写剪贴板」设为始终允许。",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppColors.InkMuted,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }

        PrimarySaveButton(label = "保存剪贴板配置") {
            val parsedMaxKb = maxKbText.toIntOrNull() ?: -1
            val parsedMaxImageMb = maxImageMbText.toIntOrNull() ?: -1
            val candidate = saved.copy(
                syncClipboardUrl = scUrl,
                syncClipboardUser = scUser,
                syncClipboardPass = scPass,
                clipTopic = clipTopic,
                autoWriteClipboard = autoWrite,
                autoWriteMaxKb = parsedMaxKb,
                autoWriteImage = autoWriteImage,
                autoWriteImageMaxMb = parsedMaxImageMb,
                autoWriteOnlyWhenUnlocked = autoWriteOnlyWhenUnlocked,
                maskClipboardPreview = maskPreview,
                captureLocalOnForeground = captureLocal,
            )
            val result = ConfigValidator.validateSyncClipboardSection(
                candidate,
                app.pluginRegistry.findTopicConflicts(candidate),
            )
            if (!result.isValid) {
                errors = result.errors
                return@PrimarySaveButton
            }
            errors = emptyList()
            applyConfigSave(context, app, candidate, toastMessage = "SyncClipboard 配置已加密保存")
            navigator.navigateBack()
        }
    }
}

@Composable
private fun AlertsSettingsScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val saved by app.configStore.config.collectAsState()

    var alertTopicsCsv by remember(saved) { mutableStateOf(saved.alertTopicsCsv) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }

    val parsedPreview = remember(alertTopicsCsv) {
        alertTopicsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    SettingsSubPageContainer(
        title = "告警通知 Topics",
        subtitle = "与剪贴板共享同一条 WebSocket 长连接",
        onBack = navigator::navigateBack,
    ) {
        ValidationErrorsBanner(errors)

        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = alertTopicsCsv,
                    onValueChange = { alertTopicsCsv = it },
                    label = { Text("订阅 Topics（英文逗号分隔）") },
                    placeholder = { Text("alerts,ops,home-nas") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cleanInputColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (parsedPreview.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(parsedPreview) { topic ->
                            TagPill(
                                text = topic,
                                containerColor = AppColors.PrimaryTint,
                                contentColor = AppColors.Primary,
                                mono = true,
                            )
                        }
                    }
                }

                Text(
                    text = "Topic 仅允许字母、数字、下划线（_）和连字符（-），且不能与剪贴板专属 Topic「${saved.clipTopic}」冲突。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkMuted,
                )
            }
        }

        PrimarySaveButton(label = "保存订阅并重连") {
            val candidate = saved.copy(alertTopicsCsv = alertTopicsCsv)
            val result = ConfigValidator.validateAlertsSection(
                candidate,
                app.pluginRegistry.findTopicConflicts(candidate),
            )
            if (!result.isValid) {
                errors = result.errors
                return@PrimarySaveButton
            }
            errors = emptyList()
            applyConfigSave(context, app, candidate, toastMessage = "告警 Topics 已保存并生效")
            navigator.navigateBack()
        }
    }
}

@Composable
private fun PluginManagerScreen(app: AndroidServerApp) {
    val navigator = LocalShellNavigator.current
    val saved by app.configStore.config.collectAsState()
    val plugins = app.pluginRegistry.plugins

    SettingsSubPageContainer(
        title = "插件管理与扩展概览",
        subtitle = "基于 BackgroundPlugin 契约的热插拔架构",
        onBack = navigator::navigateBack,
    ) {
        SectionHeaderRow(title = "已注册模块 (${plugins.size})")
        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            plugins.forEachIndexed { index, plugin ->
                val topics = plugin.subscribedTopics(saved)
                SettingsNavigationRow(
                    icon = plugin.icon,
                    iconTint = AppColors.Primary,
                    iconBg = AppColors.PrimaryTint,
                    title = plugin.displayName,
                    subtitle = "id=${plugin.id} · Topics: ${topics.joinToString(", ").ifBlank { "无" }}",
                    monoSubtitle = true,
                    trailing = {
                        TagPill(
                            text = if (plugin.pinnedToBottomBar) "底部固定" else "总览入口",
                            containerColor = if (plugin.pinnedToBottomBar) {
                                AppColors.PrimaryTint
                            } else {
                                AppColors.SurfaceLow
                            },
                            contentColor = if (plugin.pinnedToBottomBar) {
                                AppColors.Primary
                            } else {
                                AppColors.InkMuted
                            },
                        )
                    },
                    onClick = { navigator.openPlugin(plugin.id) },
                )
                if (index < plugins.lastIndex) {
                    HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                }
            }
        }

        SectionHeaderRow(title = "后续扩展新服务（3 步接入）")
        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "1. 复制 plugins/_example/TemplatePlugin.kt 实现 BackgroundPlugin，声明 subscribedTopics、onMessage 与 observeDashboardState。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkSecondary,
                )
                Text(
                    "2. 在 AndroidServerApp.kt 的 PluginRegistry 中追加 1 行实例，新服务将自动合并进单条 WebSocket 并出现在「总览」Bento 网格，无需改动底部 4 Tab 导航。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkSecondary,
                )
                Text(
                    "3. 如需接入外部服务端，复制 server/bridges/_template/ 编写轻量桥接器推送信号至对应 Topic 即可。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.InkSecondary,
                )
            }
        }
    }
}

@Composable
private fun KeepAliveGuideScreen() {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current

    SettingsSubPageContainer(
        title = "后台保活与快捷磁贴向导",
        subtitle = "确保国内 ROM 下单通道稳定不掉线",
        onBack = navigator::navigateBack,
    ) {
        HairlineCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GuideStepRow("1", "电池策略设为「无限制」", "防止系统 Doze 冻结单条 WebSocket 心跳。")
                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                GuideStepRow("2", "开启「允许自启动」与多任务加锁", "确保重启或一键清理后台后通道自动恢复。")
                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                GuideStepRow("3", "下拉控制中心添加「传剪贴板」磁贴", "任意界面一键上传本机剪贴板到 SyncClipboard。")
                HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)
                GuideStepRow("4", "开启自动写入时放行「读写剪贴板」", "国产 ROM 请在应用权限中设为始终允许，确保后台静默写入生效。")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Primary),
                onClick = {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
                    runCatching { context.startActivity(intent) }
                        .onFailure { Toast.makeText(context, "无法打开应用详情页", Toast.LENGTH_SHORT).show() }
                },
            ) {
                Text("应用详情与权限")
            }

            OutlinedButton(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, AppColors.Hairline),
                onClick = {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    runCatching { context.startActivity(intent) }
                        .onFailure { Toast.makeText(context, "请在系统设置中手动关闭电池优化", Toast.LENGTH_SHORT).show() }
                },
            ) {
                Text("电池优化设置", color = AppColors.InkPrimary)
            }
        }
    }
}

@Composable
private fun GuideStepRow(step: String, title: String, desc: String) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(AppColors.PrimaryTint),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = step, style = AppMonoText.Caption, color = AppColors.Primary)
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, color = AppColors.InkPrimary)
            Text(text = desc, style = MaterialTheme.typography.bodySmall, color = AppColors.InkMuted)
        }
    }
}

@Composable
private fun SettingsSubPageContainer(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        AppTopHeader(
            title = title,
            subtitle = subtitle,
            onBack = onBack,
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

@Composable
private fun ValidationErrorsBanner(errors: List<String>) {
    if (errors.isEmpty()) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.ErrorContainer,
        border = BorderStroke(1.dp, AppColors.ErrorDot.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "配置校验未通过",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.OnErrorContainer,
            )
            errors.forEach { err ->
                Text(
                    text = "• $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.OnErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun PrimarySaveButton(
    label: String,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.Primary,
            contentColor = Color.White,
        ),
    ) {
        Text(text = label, style = MaterialTheme.typography.labelLarge)
    }
}

private fun applyConfigSave(
    context: Context,
    app: AndroidServerApp,
    candidate: ServerConfig,
    toastMessage: String,
) {
    val diff = app.configStore.save(candidate)
    if (diff.ntfyAccountChanged) {
        app.checkpointStore.clear()
        app.pluginRegistry.resetAll()
    } else if (diff.clipboardAccountChanged) {
        app.pluginRegistry.resetByIds(setOf("clipboard"))
    }

    val saved = app.configStore.current
    if (saved.isNtfyConfigured() && app.pluginRegistry.allSubscribedTopics(saved).isNotEmpty()) {
        UnifiedPushService.start(context, reconnect = true)
    } else {
        UnifiedPushService.stop(context)
    }
    Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
}
