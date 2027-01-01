package com.fancloud.androidserver

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.fancloud.androidserver.core.config.ConfigValidator
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.UnifiedPushService

class MainActivity : ComponentActivity() {

    private val requestNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Permission result handled silently */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
            MaterialTheme {
                MainShell(app)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainShell(app: AndroidServerApp) {
    val plugins = app.pluginRegistry.plugins
    val connStatus by UnifiedPushService.status.collectAsState()
    val initialTab = if (app.configStore.current.isNtfyConfigured()) {
        plugins.firstOrNull()?.id ?: "settings"
    } else {
        "settings"
    }
    var selectedTab by remember { mutableStateOf(initialTab) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Android Server", style = MaterialTheme.typography.titleMedium)
                        Text(
                            connStatus.detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (connStatus.connected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                plugins.forEach { plugin ->
                    NavigationBarItem(
                        selected = selectedTab == plugin.id,
                        onClick = { selectedTab = plugin.id },
                        icon = { Icon(plugin.icon, contentDescription = plugin.displayName) },
                        label = { Text(plugin.displayName) },
                    )
                }
                NavigationBarItem(
                    selected = selectedTab == "settings",
                    onClick = { selectedTab = "settings" },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "设置") },
                    label = { Text("设置") },
                )
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            val activePlugin = plugins.firstOrNull { it.id == selectedTab }
            if (activePlugin != null) {
                activePlugin.Content()
            } else {
                SettingsScreen(app)
            }
        }
    }
}

@Composable
private fun SettingsScreen(app: AndroidServerApp) {
    val context = LocalContext.current
    val configStore = app.configStore
    val saved by configStore.config.collectAsState()
    val status by UnifiedPushService.status.collectAsState()

    var ntfyUrl by remember(saved) { mutableStateOf(saved.ntfyUrl) }
    var ntfyUser by remember(saved) { mutableStateOf(saved.ntfyUser) }
    var ntfyPass by remember(saved) { mutableStateOf(saved.ntfyPass) }
    var ntfyToken by remember(saved) { mutableStateOf(saved.ntfyToken) }
    var alertTopics by remember(saved) { mutableStateOf(saved.alertTopicsCsv) }
    var clipTopic by remember(saved) { mutableStateOf(saved.clipTopic) }
    var keepaliveSec by remember(saved) { mutableStateOf(saved.keepaliveSec.toString()) }
    var scUrl by remember(saved) { mutableStateOf(saved.syncClipboardUrl) }
    var scUser by remember(saved) { mutableStateOf(saved.syncClipboardUser) }
    var scPass by remember(saved) { mutableStateOf(saved.syncClipboardPass) }
    var autoStart by remember(saved) { mutableStateOf(saved.autoStartOnBoot) }
    var validationErrors by remember { mutableStateOf<List<String>>(emptyList()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("连接诊断", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                Text("状态: ${status.detail}", style = MaterialTheme.typography.bodySmall)
                Text("鉴权模式: ${saved.ntfyAuthModeLabel()}", style = MaterialTheme.typography.bodySmall)
                Text(
                    "长连接地址: ${saved.resolvedNtfyWsUrl().ifBlank { "未配置" }}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("已合并订阅: ${status.activeTopics.joinToString(", ").ifBlank { "无" }}", style = MaterialTheme.typography.bodySmall)
                Text("本次启动重连次数: ${status.reconnectCount}", style = MaterialTheme.typography.bodySmall)
            }
        }

        if (validationErrors.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "配置校验未通过",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    validationErrors.forEach { err ->
                        Text(
                            "• $err",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        }

        Text("ntfy 单通道配置", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = ntfyUrl,
            onValueChange = { ntfyUrl = it },
            label = { Text("ntfy 服务器地址 (自动转 wss://)") },
            placeholder = { Text("https://ntfy.example.com") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = ntfyUser,
            onValueChange = { ntfyUser = it },
            label = { Text("ntfy 用户名（账号密码模式，选填）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = ntfyPass,
            onValueChange = { ntfyPass = it },
            label = { Text("ntfy 密码（账号密码模式，选填）") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = ntfyToken,
            onValueChange = { ntfyToken = it },
            label = { Text("ntfy Access Token（选填，优先于账号密码）") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = alertTopics,
            onValueChange = { alertTopics = it },
            label = { Text("告警 Topics（逗号分隔）") },
            placeholder = { Text("alerts,ops") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = clipTopic,
            onValueChange = { clipTopic = it },
            label = { Text("剪贴板专属 Topic（不可与告警重名）") },
            placeholder = { Text("sys-clip") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = keepaliveSec,
            onValueChange = { keepaliveSec = it.filter(Char::isDigit) },
            label = { Text("心跳间隔（30~180 秒，建议 60~90）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        HorizontalDivider()
        Text("SyncClipboard 配置", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = scUrl,
            onValueChange = { scUrl = it },
            label = { Text("SyncClipboard 地址") },
            placeholder = { Text("https://clip.example.com") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = scUser,
            onValueChange = { scUser = it },
            label = { Text("用户名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = scPass,
            onValueChange = { scPass = it },
            label = { Text("密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("开机自动拉起后台连接", modifier = Modifier.padding(top = 12.dp))
            Switch(checked = autoStart, onCheckedChange = { autoStart = it })
        }

        Button(
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val candidate = ServerConfig(
                    ntfyUrl = ntfyUrl,
                    ntfyUser = ntfyUser,
                    ntfyPass = ntfyPass,
                    ntfyToken = ntfyToken,
                    alertTopicsCsv = alertTopics,
                    clipTopic = clipTopic,
                    keepaliveSec = keepaliveSec.toLongOrNull() ?: -1L,
                    syncClipboardUrl = scUrl,
                    syncClipboardUser = scUser,
                    syncClipboardPass = scPass,
                    autoStartOnBoot = autoStart,
                )

                val conflicts = app.pluginRegistry.findTopicConflicts(candidate)
                val result = ConfigValidator.validate(candidate, conflicts)
                if (!result.isValid) {
                    validationErrors = result.errors
                    return@Button
                }
                validationErrors = emptyList()

                val diff = configStore.save(candidate)
                if (diff.ntfyAccountChanged) {
                    app.checkpointStore.clear()
                    app.pluginRegistry.resetAll()
                } else if (diff.clipboardAccountChanged) {
                    app.pluginRegistry.resetByIds(setOf("clipboard"))
                }

                UnifiedPushService.start(context, reconnect = true)
                Toast.makeText(context, "配置已加密保存，正在重连单通道...", Toast.LENGTH_SHORT).show()
            },
        ) {
            Text("保存配置并重连")
        }
    }
}
