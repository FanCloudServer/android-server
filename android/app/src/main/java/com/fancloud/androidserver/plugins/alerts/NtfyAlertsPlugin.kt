package com.fancloud.androidserver.plugins.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.MainActivity
import com.fancloud.androidserver.R
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.connection.UnifiedPushService
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import com.fancloud.androidserver.core.plugin.PluginDashboardState
import com.fancloud.androidserver.core.plugin.PluginTone
import com.fancloud.androidserver.core.runtime.AppRuntime
import com.fancloud.androidserver.plugins.alerts.data.AlertHistoryStorage
import com.fancloud.androidserver.plugins.alerts.data.InMemoryAlertHistoryStorage
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.StatusPill
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.components.cleanInputColors
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class AlertRecord(
    val id: String,
    val topic: String,
    val title: String,
    val body: String,
    val priority: Int,
    val receivedAtMs: Long,
    val tags: List<String> = emptyList(),
)

data class AlertNotificationChannelSpec(
    val channelId: String,
    val channelName: String,
    val importance: Int,
    val compatPriority: Int,
)

class NtfyAlertsPlugin(
    private val storage: AlertHistoryStorage = InMemoryAlertHistoryStorage(),
) : BackgroundPlugin {
    companion object {
        const val ALERT_CHANNEL_HIGH_ID = "ch_ntfy_alerts_high"
        const val ALERT_CHANNEL_DEFAULT_ID = "ch_ntfy_alerts_default"
        const val ALERT_CHANNEL_LOW_ID = "ch_ntfy_alerts_low"
        const val ALERT_NOTIFICATION_GROUP = "com.fancloud.androidserver.ALERTS_GROUP"
        private const val MAX_HISTORY = 500
        private const val ACCENT_COLOR_PRIMARY = 0xFF2563EB.toInt()

        fun channelSpecForPriority(priority: Int): AlertNotificationChannelSpec = when {
            priority >= 4 -> AlertNotificationChannelSpec(
                channelId = ALERT_CHANNEL_HIGH_ID,
                channelName = "ntfy 高优告警",
                importance = NotificationManager.IMPORTANCE_HIGH,
                compatPriority = NotificationCompat.PRIORITY_HIGH,
            )
            priority <= 2 -> AlertNotificationChannelSpec(
                channelId = ALERT_CHANNEL_LOW_ID,
                channelName = "ntfy 低优通知",
                importance = NotificationManager.IMPORTANCE_LOW,
                compatPriority = NotificationCompat.PRIORITY_LOW,
            )
            else -> AlertNotificationChannelSpec(
                channelId = ALERT_CHANNEL_DEFAULT_ID,
                channelName = "ntfy 普通通知",
                importance = NotificationManager.IMPORTANCE_DEFAULT,
                compatPriority = NotificationCompat.PRIORITY_DEFAULT,
            )
        }
    }

    override val id = "alerts"
    override val displayName = "通知"
    override val icon = Icons.Outlined.Notifications
    override val pinnedToBottomBar = true
    override val description = "基于单一 WebSocket 的 ntfy 实时告警与多 Topic 订阅流"

    private val records = MutableStateFlow<List<AlertRecord>>(emptyList())
    val alertRecords: StateFlow<List<AlertRecord>> = records.asStateFlow()

    private val _unreadCount = MutableStateFlow(0)
    val unreadCount: StateFlow<Int> = _unreadCount.asStateFlow()

    init {
        AppRuntime.appScope.launch {
            storage.observeAll().collect { list ->
                records.value = list
            }
        }
        AppRuntime.appScope.launch {
            storage.observeUnreadCount().collect { count ->
                _unreadCount.value = count
            }
        }
    }

    override fun subscribedTopics(config: ServerConfig): Set<String> = config.parsedAlertTopics()

    override suspend fun onMessage(
        context: Context,
        message: NtfyMessage,
        config: ServerConfig,
    ): Boolean {
        val alertTopics = config.parsedAlertTopics()
        if (message.topic !in alertTopics) return false

        val record = AlertRecord(
            id = message.id.ifBlank { System.currentTimeMillis().toString() },
            topic = message.topic,
            title = message.title,
            body = message.body,
            priority = message.priority,
            receivedAtMs = message.time * 1000L,
            tags = message.tags,
        )
        val added = storage.insertIfAbsent(record, maxRows = MAX_HISTORY)
        if (added) {
            postNotification(context, record)
        }
        return true
    }

    override fun onResetState() {
        clearHistory()
    }

    fun clearHistory() {
        AppRuntime.appScope.launch {
            storage.clearAll()
        }
    }

    fun markAllRead() {
        AppRuntime.appScope.launch {
            storage.markAllRead()
        }
    }

    @Composable
    override fun observeDashboardState(config: ServerConfig): PluginDashboardState {
        val items by records.collectAsState()
        val unread by unreadCount.collectAsState()
        val topics = config.parsedAlertTopics()
        val latest = items.firstOrNull()

        val preview = when {
            topics.isEmpty() -> "未订阅告警 Topic，点击进入配置"
            latest == null -> "等待实时推送 · 已监听 ${topics.size} 个 Topic"
            else -> "[${latest.topic}] ${latest.title}"
        }

        return PluginDashboardState(
            subtitle = topics.joinToString(", ").ifBlank { "未配置 Topic" },
            preview = preview,
            badgeText = "高优推送",
            unreadCount = unread,
            isActive = topics.isNotEmpty(),
            tone = PluginTone.BLUE,
        )
    }

    private fun postNotification(context: Context, record: AlertRecord) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val nm = context.getSystemService(NotificationManager::class.java)
        val spec = channelSpecForPriority(record.priority)
        if (nm.getNotificationChannel(spec.channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    spec.channelId,
                    spec.channelName,
                    spec.importance,
                ),
            )
        }

        val openAlertsIntent = MainActivity.createOpenPluginIntent(context, id)
        val openAlertsPi = PendingIntent.getActivity(
            context,
            record.id.hashCode(),
            openAlertsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(context, spec.channelId)
            .setSmallIcon(R.drawable.ic_stat_alert)
            .setColor(ACCENT_COLOR_PRIMARY)
            .setContentTitle("[${record.topic}] ${record.title}")
            .setContentText(record.body)
            .setContentIntent(openAlertsPi)
            .setGroup(ALERT_NOTIFICATION_GROUP)
            .setPriority(spec.compatPriority)
            .setWhen(record.receivedAtMs)
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(record.body))
            .setAutoCancel(true)
            .build()

        nm.notify(record.id.hashCode(), notif)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalShellNavigator.current
        val scope = rememberCoroutineScope()
        val app = context.applicationContext as AndroidServerApp
        val savedConfig by app.configStore.config.collectAsState()
        val connStatus by UnifiedPushService.status.collectAsState()
        val items by records.collectAsState()
        val unread by unreadCount.collectAsState()

        var selectedTopic by remember { mutableStateOf<String?>(null) }
        var searchExpanded by remember { mutableStateOf(false) }
        var searchQuery by remember { mutableStateOf("") }
        var showClearDialog by remember { mutableStateOf(false) }
        var isRefreshing by remember { mutableStateOf(false) }
        val todayTimeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
        val fullTimeFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

        LaunchedEffect(unread, items.firstOrNull()?.id) {
            if (unread > 0) {
                markAllRead()
            }
        }

        val allTopics = remember(savedConfig.alertTopicsCsv, items) {
            (savedConfig.parsedAlertTopics() + items.map { it.topic }).toList()
        }

        val filtered = remember(items, selectedTopic, searchQuery) {
            val q = searchQuery.trim()
            items.filter { rec ->
                val topicMatch = selectedTopic == null || rec.topic == selectedTopic
                val queryMatch = q.isEmpty() ||
                    rec.title.contains(q, ignoreCase = true) ||
                    rec.body.contains(q, ignoreCase = true) ||
                    rec.topic.contains(q, ignoreCase = true) ||
                    rec.tags.any { it.contains(q, ignoreCase = true) }
                topicMatch && queryMatch
            }
        }

        val groupedSections = remember(filtered) {
            groupAlertsByDay(filtered)
        }

        if (showClearDialog) {
            AlertDialog(
                onDismissRequest = { showClearDialog = false },
                containerColor = AppColors.SurfaceLowest,
                title = {
                    Text(
                        text = "清空所有告警记录？",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.InkPrimary,
                    )
                },
                text = {
                    Text(
                        text = "将清空本地保存的 ${items.size} 条告警历史，此操作无法撤销。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = AppColors.InkSecondary,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearDialog = false
                            clearHistory()
                            Toast.makeText(context, "已清空本地告警记录", Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Text(
                            text = "确认清空",
                            color = AppColors.Error,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showClearDialog = false }) {
                        Text("取消", color = AppColors.InkMuted)
                    }
                },
            )
        }

        Column(modifier = Modifier.fillMaxSize()) {
            AppTopHeader(
                title = "告警通知",
                subtitle = when {
                    !savedConfig.isNtfyConfigured() -> "未配置 ntfy 通道"
                    connStatus.connected -> "WS 实时监听 · ${allTopics.size} 个 Topic"
                    else -> "通道重连中 · 下拉可手动重连"
                },
                containerColor = AppColors.Canvas,
                showDivider = false,
                titleBadge = {
                    StatusPill(
                        text = if (connStatus.connected) "WS" else "离线",
                        dotColor = if (connStatus.connected) AppColors.EmeraldDot else AppColors.AmberDot,
                        containerColor = if (connStatus.connected) {
                            AppColors.SecondaryContainer.copy(alpha = 0.7f)
                        } else {
                            AppColors.TertiaryContainer
                        },
                        contentColor = if (connStatus.connected) {
                            AppColors.OnSecondaryContainer
                        } else {
                            AppColors.OnTertiaryContainer
                        },
                        mono = true,
                    )
                },
                actions = {
                    IconButton(
                        onClick = {
                            searchExpanded = !searchExpanded
                            if (!searchExpanded) searchQuery = ""
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = if (searchExpanded) Icons.Rounded.Close else Icons.Rounded.Search,
                            contentDescription = "搜索通知",
                            tint = if (searchExpanded) AppColors.Primary else AppColors.InkMuted,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    if (unread > 0) {
                        IconButton(
                            onClick = {
                                markAllRead()
                                Toast.makeText(context, "已全部标为已读", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DoneAll,
                                contentDescription = "全部已读",
                                tint = AppColors.Primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    if (items.isNotEmpty()) {
                        IconButton(
                            onClick = { showClearDialog = true },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = "清空记录",
                                tint = AppColors.InkMuted,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                },
            )

            PullToRefreshBox(
                isRefreshing = isRefreshing,
                onRefresh = {
                    isRefreshing = true
                    if (!savedConfig.isNtfyConfigured()) {
                        navigator.openSettings(SettingsSubPage.NtfyChannel)
                        isRefreshing = false
                    } else {
                        UnifiedPushService.start(context, reconnect = true)
                        Toast.makeText(context, "已触发单通道重连", Toast.LENGTH_SHORT).show()
                        scope.launch {
                            delay(550L)
                            isRefreshing = false
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (searchExpanded) {
                        item(key = "search_box") {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("搜索标题、正文、Topic 或标签…") },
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

                    // Horizontal Topic Filter Chips
                    item(key = "topic_chips") {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            item(key = "all") {
                                TopicFilterChip(
                                    label = "全部",
                                    count = items.size,
                                    selected = selectedTopic == null,
                                    onClick = { selectedTopic = null },
                                )
                            }
                            items(allTopics, key = { it }) { topic ->
                                val count = items.count { it.topic == topic }
                                TopicFilterChip(
                                    label = topic,
                                    count = count,
                                    selected = selectedTopic == topic,
                                    onClick = { selectedTopic = if (selectedTopic == topic) null else topic },
                                )
                            }
                            item(key = "manage_topics") {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .drawBehind {
                                            drawRoundRect(
                                                color = AppColors.InkMuted.copy(alpha = 0.55f),
                                                style = Stroke(
                                                    width = 1.dp.toPx(),
                                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f),
                                                ),
                                                cornerRadius = CornerRadius(size.height / 2f),
                                            )
                                        }
                                        .clickable { navigator.openSettings(SettingsSubPage.AlertsConfig) }
                                        .padding(horizontal = 14.dp, vertical = 7.dp),
                                ) {
                                    Text(
                                        text = "+ 管理 Topic",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = AppColors.InkMuted,
                                    )
                                }
                            }
                        }
                    }

                    if (filtered.isEmpty()) {
                        item(key = "empty") {
                            HairlineCard(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 24.dp, vertical = 32.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Notifications,
                                        contentDescription = null,
                                        tint = AppColors.InkMuted,
                                        modifier = Modifier.size(32.dp),
                                    )
                                    Text(
                                        text = if (items.isEmpty()) "暂无收到的告警消息" else "没有匹配的告警记录",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = AppColors.InkPrimary,
                                    )
                                    Text(
                                        text = if (allTopics.isEmpty()) {
                                            "尚未订阅任何告警 Topic，点击上方「+ 管理 Topic」添加。"
                                        } else {
                                            "正在通过单通道监听 ${allTopics.joinToString(", ")}。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = AppColors.InkMuted,
                                    )
                                }
                            }
                        }
                    } else {
                        groupedSections.forEach { (sectionLabel, sectionItems) ->
                            item(key = "section_$sectionLabel") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp, start = 2.dp, end = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = sectionLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AppColors.InkSecondary,
                                    )
                                    Text(
                                        text = "${sectionItems.size} 条",
                                        style = AppMonoText.Caption,
                                        color = AppColors.InkMuted,
                                    )
                                }
                            }
                            items(sectionItems, key = { it.id }) { item ->
                                AlertFeedCard(
                                    item = item,
                                    timeText = formatAlertTimestamp(item.receivedAtMs, todayTimeFmt, fullTimeFmt),
                                    onCopy = {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        val copyText = buildString {
                                            append(item.title)
                                            if (item.body.isNotBlank()) {
                                                append('\n')
                                                append(item.body)
                                            }
                                        }.trim()
                                        cm.setPrimaryClip(ClipData.newPlainText("alert", copyText))
                                        Toast.makeText(context, "已复制告警内容", Toast.LENGTH_SHORT).show()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun groupAlertsByDay(items: List<AlertRecord>): List<Pair<String, List<AlertRecord>>> {
    if (items.isEmpty()) return emptyList()
    val now = Calendar.getInstance()
    val todayYear = now.get(Calendar.YEAR)
    val todayDay = now.get(Calendar.DAY_OF_YEAR)

    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val yesterdayYear = yesterday.get(Calendar.YEAR)
    val yesterdayDay = yesterday.get(Calendar.DAY_OF_YEAR)

    val todayList = mutableListOf<AlertRecord>()
    val yesterdayList = mutableListOf<AlertRecord>()
    val earlierList = mutableListOf<AlertRecord>()

    items.forEach { rec ->
        val cal = Calendar.getInstance().apply { timeInMillis = rec.receivedAtMs }
        val y = cal.get(Calendar.YEAR)
        val d = cal.get(Calendar.DAY_OF_YEAR)
        when {
            y == todayYear && d == todayDay -> todayList += rec
            y == yesterdayYear && d == yesterdayDay -> yesterdayList += rec
            else -> earlierList += rec
        }
    }

    return buildList {
        if (todayList.isNotEmpty()) add("今天" to todayList)
        if (yesterdayList.isNotEmpty()) add("昨天" to yesterdayList)
        if (earlierList.isNotEmpty()) add("更早" to earlierList)
    }
}

private fun formatAlertTimestamp(
    timestampMs: Long,
    todayFmt: SimpleDateFormat,
    fullFmt: SimpleDateFormat,
): String {
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val sameDay = now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) todayFmt.format(Date(timestampMs)) else fullFmt.format(Date(timestampMs))
}

@Composable
private fun TopicFilterChip(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = if (selected) AppColors.Primary else AppColors.SurfaceLowest,
        border = if (selected) null else BorderStroke(1.dp, AppColors.Hairline),
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) Color.White else AppColors.InkPrimary,
            )
            Text(
                text = count.toString(),
                style = AppMonoText.Caption,
                color = if (selected) Color.White.copy(alpha = 0.9f) else AppColors.InkMuted,
            )
        }
    }
}

@Composable
private fun AlertFeedCard(
    item: AlertRecord,
    timeText: String,
    onCopy: () -> Unit,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    val isRecovery = item.tags.any {
        it.contains("check", ignoreCase = true) || it.equals("ok", ignoreCase = true)
    }
    val accentColor = when {
        item.priority >= 4 -> AppColors.ErrorDot
        isRecovery -> AppColors.EmeraldDot
        item.priority <= 2 -> AppColors.InkMuted
        else -> AppColors.Primary
    }
    val isLongBody = item.body.length > 96 || item.body.count { it == '\n' } >= 2

    HairlineCard(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
        cornerRadius = 14.dp,
        onClick = { if (item.body.isNotBlank()) expanded = !expanded },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            // Left semantic priority bar
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(accentColor),
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(AppColors.SurfaceLow)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "[${item.topic}]",
                                style = AppMonoText.Caption,
                                color = AppColors.InkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (item.priority >= 4) {
                            TagPill(
                                text = "高优 P${item.priority}",
                                containerColor = AppColors.ErrorContainer,
                                contentColor = AppColors.OnErrorContainer,
                            )
                        } else if (isRecovery) {
                            TagPill(
                                text = "恢复",
                                containerColor = AppColors.SecondaryContainer,
                                contentColor = AppColors.OnSecondaryContainer,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = timeText,
                            style = AppMonoText.Caption,
                            color = AppColors.InkMuted,
                        )
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onCopy),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "复制告警内容",
                                tint = AppColors.InkMuted,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.InkPrimary,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                )

                if (item.body.isNotBlank()) {
                    Text(
                        text = item.body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = AppColors.InkSecondary,
                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isLongBody) {
                        Text(
                            text = if (expanded) "收起" else "展开全文",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.Primary,
                        )
                    }
                }

                if (item.tags.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        items(item.tags.take(6)) { tag ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(AppColors.SurfaceLow)
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = tag,
                                    style = AppMonoText.Caption,
                                    color = AppColors.InkMuted,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
