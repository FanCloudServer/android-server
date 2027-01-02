package com.fancloud.androidserver.plugins.clipboard

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.fancloud.androidserver.core.runtime.AppRuntime
import com.fancloud.androidserver.plugins.clipboard.data.AlignmentState
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncState
import com.fancloud.androidserver.plugins.clipboard.data.SyncOpPhase
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.cleanInputColors
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ClipboardFilter(val label: String) {
    All("全部"),
    Synced("已同步"),
    LocalOnly("仅本地"),
    ServerOnly("仅云端"),
    Failed("失败"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClipboardPluginScreen(plugin: ClipboardPlugin) {
    val context = LocalContext.current
    val navigator = LocalShellNavigator.current
    val config by plugin.configStore.config.collectAsState()
    val history by plugin.records.collectAsState()
    val status by plugin.syncStatus.collectAsState()
    val loadedRemotePage by plugin.loadedRemotePage.collectAsState()
    val canLoadMore by plugin.hasMoreRemote.collectAsState()

    var busy by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf(ClipboardFilter.All) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val shortTimeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            if (!config.isSyncClipboardConfigured()) {
                navigator.openSettings(SettingsSubPage.ClipboardConfig)
            } else {
                busy = true
                plugin.uploadMediaFromUri(context, uri, forcedType = "Image") { busy = false }
            }
        }
    }
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            if (!config.isSyncClipboardConfigured()) {
                navigator.openSettings(SettingsSubPage.ClipboardConfig)
            } else {
                busy = true
                plugin.uploadMediaFromUri(context, uri, forcedType = null) { busy = false }
            }
        }
    }

    // Automatically inspect local clipboard on foreground resume & run initial cloud history sync
    LaunchedEffect(config.isSyncClipboardConfigured()) {
        delay(180L)
        plugin.inspectLocalClipboardOnForeground(context)
        if (config.isSyncClipboardConfigured() && !plugin.initialRemoteSyncAttempted) {
            plugin.initialRemoteSyncAttempted = true
            AppRuntime.appScope.launch {
                plugin.syncCloudHistory(page = 1, checkCapabilities = true)
            }
        }
    }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                AppRuntime.appScope.launch(Dispatchers.Main) {
                    delay(180L)
                    plugin.inspectLocalClipboardOnForeground(context)
                }
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val failedCount = remember(history) { history.count { it.stateEnum == ClipboardSyncState.SYNC_ERROR } }
    val syncedCount = remember(history) { history.count { it.stateEnum == ClipboardSyncState.SYNCED } }
    val localCount = remember(history) { history.count { it.stateEnum == ClipboardSyncState.LOCAL_ONLY } }
    val serverCount = remember(history) { history.count { it.stateEnum == ClipboardSyncState.SERVER_ONLY } }

    val filtered = remember(history, selectedFilter, searchQuery) {
        val q = searchQuery.trim()
        history.filter { item ->
            val stateMatch = when (selectedFilter) {
                ClipboardFilter.All -> true
                ClipboardFilter.Synced -> item.stateEnum == ClipboardSyncState.SYNCED
                ClipboardFilter.LocalOnly -> item.stateEnum == ClipboardSyncState.LOCAL_ONLY
                ClipboardFilter.ServerOnly -> item.stateEnum == ClipboardSyncState.SERVER_ONLY
                ClipboardFilter.Failed -> item.stateEnum == ClipboardSyncState.SYNC_ERROR
            }
            val queryMatch = q.isEmpty() ||
                item.previewText.contains(q, ignoreCase = true) ||
                (item.fullText?.contains(q, ignoreCase = true) == true) ||
                (item.title?.contains(q, ignoreCase = true) == true) ||
                item.fileName.contains(q, ignoreCase = true) ||
                item.contentHash.contains(q, ignoreCase = true)
            stateMatch && queryMatch
        }
    }

    val lastSyncSuffix = status.lastSuccessAtMs?.let { " · ${shortTimeFmt.format(Date(it))}" }.orEmpty()
    val headerSubtitle = when {
        !config.isSyncClipboardConfigured() -> "未配置 SyncClipboard 服务器"
        status.phase == SyncOpPhase.SYNCING -> "正在同步云端历史…"
        status.phase == SyncOpPhase.ERROR -> "同步异常 · 点击下方重试"
        status.alignment == AlignmentState.IN_SYNC -> "已对齐$lastSyncSuffix"
        status.alignment == AlignmentState.CLOUD_NEWER -> "云端有更新 · 下拉或点拉取"
        else -> "SyncClipboard ${status.serverVersion ?: "3.3.6"}$lastSyncSuffix"
    }

    fun triggerRefresh() {
        if (!config.isSyncClipboardConfigured()) {
            navigator.openSettings(SettingsSubPage.ClipboardConfig)
        } else {
            plugin.inspectLocalClipboardOnForeground(context)
            AppRuntime.appScope.launch {
                plugin.syncCloudHistory(page = 1, checkCapabilities = status.supportsHistorySync == null)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        AppTopHeader(
            title = "剪贴板",
            subtitle = headerSubtitle,
            containerColor = AppColors.Canvas,
            showDivider = false,
            actions = {
                // Compact Auto-Write Toggle Pill (replaces full-width privacy banner)
                Surface(
                    shape = CircleShape,
                    color = if (config.autoWriteClipboard) AppColors.PrimaryTint else AppColors.SurfaceLowest,
                    border = BorderStroke(
                        1.dp,
                        if (config.autoWriteClipboard) AppColors.PrimaryBorder else AppColors.Hairline,
                    ),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            val nextEnabled = !config.autoWriteClipboard
                            if (nextEnabled && !config.isSyncClipboardConfigured()) {
                                Toast.makeText(context, "请先配置 SyncClipboard 服务器与凭据", Toast.LENGTH_SHORT).show()
                                navigator.openSettings(SettingsSubPage.ClipboardConfig)
                            } else {
                                plugin.configStore.save(config.copy(autoWriteClipboard = nextEnabled))
                                val msg = if (nextEnabled) {
                                    "已开启自动写入本机（≤${config.autoWriteMaxKb} KB）"
                                } else {
                                    "已切换为手动点击拉取模式"
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (config.autoWriteClipboard) Icons.Rounded.Bolt else Icons.Rounded.VerifiedUser,
                            contentDescription = "自动写入开关",
                            tint = if (config.autoWriteClipboard) AppColors.Primary else AppColors.InkMuted,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = if (config.autoWriteClipboard) "自动写入" else "手动拉取",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (config.autoWriteClipboard) AppColors.Primary else AppColors.InkMuted,
                        )
                    }
                }

                IconButton(
                    onClick = {
                        showSearchBar = !showSearchBar
                        if (!showSearchBar) searchQuery = ""
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = if (showSearchBar) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription = "搜索剪贴板历史",
                        tint = if (showSearchBar) AppColors.Primary else AppColors.InkMuted,
                        modifier = Modifier.size(20.dp),
                    )
                }

                IconButton(
                    enabled = status.phase != SyncOpPhase.SYNCING,
                    onClick = { triggerRefresh() },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = "刷新云端历史",
                        tint = AppColors.Primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )

        PullToRefreshBox(
            isRefreshing = status.phase == SyncOpPhase.SYNCING,
            onRefresh = { triggerRefresh() },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Conditional Compact Alert Banner (hidden when synced/healthy!)
                if (!config.isSyncClipboardConfigured()) {
                    item(key = "unconfigured_banner") {
                        CompactSyncBanner(
                            icon = Icons.Rounded.Settings,
                            message = "尚未配置 SyncClipboard 服务器与凭据",
                            actionLabel = "去配置",
                            containerColor = AppColors.TertiaryContainer.copy(alpha = 0.7f),
                            borderColor = AppColors.AmberDot.copy(alpha = 0.45f),
                            contentColor = AppColors.OnTertiaryContainer,
                            onAction = { navigator.openSettings(SettingsSubPage.ClipboardConfig) },
                        )
                    }
                } else if (status.phase == SyncOpPhase.ERROR) {
                    item(key = "error_banner") {
                        CompactSyncBanner(
                            icon = Icons.Rounded.ErrorOutline,
                            message = status.lastError?.takeIf { it.isNotBlank() } ?: "云端同步失败",
                            actionLabel = "重试",
                            containerColor = AppColors.ErrorContainer.copy(alpha = 0.75f),
                            borderColor = AppColors.ErrorDot.copy(alpha = 0.45f),
                            contentColor = AppColors.OnErrorContainer,
                            onAction = { triggerRefresh() },
                        )
                    }
                } else if (status.alignment == AlignmentState.CLOUD_NEWER) {
                    item(key = "cloud_newer_banner") {
                        CompactSyncBanner(
                            icon = Icons.Rounded.CloudDownload,
                            message = "检测到云端有较新内容",
                            actionLabel = "拉取",
                            containerColor = AppColors.PrimaryTint,
                            borderColor = AppColors.PrimaryBorder,
                            contentColor = AppColors.Primary,
                            onAction = {
                                if (!busy) {
                                    busy = true
                                    plugin.triggerPullLatest(context) { busy = false }
                                }
                            },
                        )
                    }
                }

                // 2. Single Compact 4-Column Quick Action Row
                item(key = "compact_actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CompactClipActionTile(
                            icon = Icons.Rounded.Upload,
                            label = "上传本机",
                            containerColor = AppColors.Primary,
                            contentColor = Color.White,
                            borderColor = null,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else {
                                    busy = true
                                    plugin.triggerUploadFromLocal(context) { busy = false }
                                }
                            },
                        )
                        CompactClipActionTile(
                            icon = Icons.Rounded.Download,
                            label = "拉取最新",
                            containerColor = AppColors.PrimaryTint,
                            contentColor = AppColors.Primary,
                            borderColor = AppColors.PrimaryBorder.copy(alpha = 0.7f),
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else {
                                    busy = true
                                    plugin.triggerPullLatest(context) { busy = false }
                                }
                            },
                        )
                        CompactClipActionTile(
                            icon = Icons.Rounded.Image,
                            label = "传图片",
                            containerColor = AppColors.SurfaceLowest,
                            contentColor = AppColors.InkPrimary,
                            iconTint = AppColors.Primary,
                            borderColor = AppColors.Hairline,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else {
                                    imagePickerLauncher.launch("image/*")
                                }
                            },
                        )
                        CompactClipActionTile(
                            icon = Icons.Rounded.AttachFile,
                            label = "传文件",
                            containerColor = AppColors.SurfaceLowest,
                            contentColor = AppColors.InkPrimary,
                            iconTint = AppColors.Primary,
                            borderColor = AppColors.Hairline,
                            enabled = !busy,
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

                // 3. Optional Search Box
                if (showSearchBar) {
                    item(key = "search_box") {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("搜索标题、正文、文件名或 SHA-256…") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = AppColors.InkMuted,
                                )
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = cleanInputColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // 4. Status Filter Chips Bar
                item(key = "status_filters") {
                    val chips = listOf(
                        Triple(ClipboardFilter.All, history.size, true),
                        Triple(ClipboardFilter.Synced, syncedCount, true),
                        Triple(ClipboardFilter.LocalOnly, localCount, true),
                        Triple(ClipboardFilter.ServerOnly, serverCount, true),
                        Triple(ClipboardFilter.Failed, failedCount, failedCount > 0 || selectedFilter == ClipboardFilter.Failed),
                    ).filter { it.third }

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(chips, key = { it.first.name }) { (filter, count, _) ->
                            val active = selectedFilter == filter
                            val isErrChip = filter == ClipboardFilter.Failed
                            Surface(
                                shape = CircleShape,
                                color = when {
                                    active && isErrChip -> AppColors.Error
                                    active -> AppColors.Primary
                                    isErrChip -> AppColors.ErrorContainer
                                    else -> AppColors.SurfaceLowest
                                },
                                border = if (active || isErrChip) null else BorderStroke(1.dp, AppColors.Hairline),
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { selectedFilter = filter },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = filter.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = when {
                                            active -> Color.White
                                            isErrChip -> AppColors.OnErrorContainer
                                            else -> AppColors.InkPrimary
                                        },
                                    )
                                    Text(
                                        text = count.toString(),
                                        style = AppMonoText.Caption,
                                        color = when {
                                            active -> Color.White.copy(alpha = 0.9f)
                                            isErrChip -> AppColors.OnErrorContainer
                                            else -> AppColors.InkMuted
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // 5. Compact History Header
                item(key = "history_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "同步历史 (${filtered.size})",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AppColors.InkSecondary,
                        )
                        if (history.isNotEmpty()) {
                            Text(
                                text = "清空本地缓存",
                                style = MaterialTheme.typography.labelMedium,
                                color = AppColors.InkMuted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        plugin.clearHistory()
                                        ClipboardMediaStore.clearCache(context)
                                        Toast.makeText(context, "已清空本地缓存历史（不影响云端）", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item(key = "empty") {
                        HairlineCard(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 30.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPasteOff,
                                    contentDescription = null,
                                    tint = AppColors.InkMuted,
                                    modifier = Modifier.size(32.dp),
                                )
                                Text(
                                    text = if (history.isEmpty()) "暂无剪贴板历史记录" else "当前筛选条件下无记录",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = AppColors.InkPrimary,
                                )
                                Text(
                                    text = if (config.isSyncClipboardConfigured()) {
                                        "下拉刷新拉取 SyncClipboard 云端历史，或点击上方上传本机剪贴板。"
                                    } else {
                                        "请先在「设置 → 剪贴板同步」填入 SyncClipboard 地址与凭据。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppColors.InkMuted,
                                )
                            }
                        }
                    }
                } else {
                    items(filtered, key = { it.profileId }) { item ->
                        ClipboardHistoryEntityCard(
                            item = item,
                            timeText = timeFmt.format(Date(item.lastAccessedMs)),
                            onCardClick = { plugin.handleRecordPrimaryClick(context, item) },
                            onSyncActionClick = { plugin.handleRecordSyncAction(context, item) },
                            onSaveMediaClick = { plugin.handleSaveMediaToPublic(context, item) },
                            onShareMediaClick = { plugin.handleShareMedia(context, item) },
                        )
                    }

                    if (canLoadMore && selectedFilter == ClipboardFilter.All && searchQuery.isBlank()) {
                        item(key = "load_more") {
                            OutlinedButton(
                                enabled = status.phase != SyncOpPhase.SYNCING,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, AppColors.Hairline),
                                onClick = {
                                    val nextPage = loadedRemotePage + 1
                                    AppRuntime.appScope.launch {
                                        plugin.syncCloudHistory(page = nextPage, checkCapabilities = false)
                                    }
                                },
                            ) {
                                Text(
                                    text = "加载更多云端历史（第 ${loadedRemotePage + 1} 页）",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = AppColors.Primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactSyncBanner(
    icon: ImageVector,
    message: String,
    actionLabel: String,
    containerColor: Color,
    borderColor: Color,
    contentColor: Color,
    onAction: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = CircleShape,
                color = AppColors.SurfaceLowest,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onAction),
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun CompactClipActionTile(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    iconTint: Color = contentColor,
    borderColor: Color?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .height(62.dp)
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = containerColor,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
