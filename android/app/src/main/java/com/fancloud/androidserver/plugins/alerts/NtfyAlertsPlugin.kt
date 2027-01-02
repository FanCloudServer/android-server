package com.fancloud.androidserver.plugins.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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

class NtfyAlertsPlugin(
    private val storage: AlertHistoryStorage = InMemoryAlertHistoryStorage(),
) : BackgroundPlugin {
    companion object {
        private const val ALERT_CHANNEL_ID = "ch_ntfy_alerts_high"
        private const val MAX_HISTORY = 500
        private const val ACCENT_COLOR_TEAL = 0xFF00685F.toInt()
    }

    override val id = "alerts"
    override val displayName = "通知"
    override val icon = Icons.Outlined.Notifications
    override val pinnedToBottomBar = true
    override val description = "基于单一 WebSocket 的 ntfy 实时告警与多 Topic 订阅流"

    private val records = MutableStateFlow<List<AlertRecord>>(emptyList())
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
        if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "ntfy 告警推送",
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }

        val notif = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_alert)
            .setColor(ACCENT_COLOR_TEAL)
            .setContentTitle("[${record.topic}] ${record.title}")
            .setContentText(record.body)
            .setWhen(record.receivedAtMs)
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(record.body))
            .setAutoCancel(true)
            .build()

        nm.notify(record.id.hashCode(), notif)
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalShellNavigator.current
        val app = context.applicationContext as AndroidServerApp
        val savedConfig by app.configStore.config.collectAsState()
        val connStatus by UnifiedPushService.status.collectAsState()
        val items by records.collectAsState()

        var selectedTopic by remember { mutableStateOf<String?>(null) }
        var searchExpanded by remember { mutableStateOf(false) }
        var searchQuery by remember { mutableStateOf("") }
        val todayTimeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
        val fullTimeFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

        LaunchedEffect(items.size) {
            markAllRead()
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

        Column(modifier = Modifier.fillMaxSize()) {
            AppTopHeader(
                title = "告警通知",
                subtitle = "ntfy 实时推送流",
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
                    if (items.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { clearHistory() }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = null,
                                tint = AppColors.InkMuted,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "清空",
                                style = MaterialTheme.typography.labelMedium,
                                color = AppColors.InkMuted,
                            )
                        }
                    }
                },
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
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

                // Section label
                item(key = "feed_header") {
                    Text(
                        text = "最近 · ${filtered.size} 条推送",
                        style = MaterialTheme.typography.labelMedium,
                        color = AppColors.InkMuted,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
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
                    items(filtered, key = { it.id }) { item ->
                        AlertFeedCard(
                            item = item,
                            timeText = formatAlertTimestamp(item.receivedAtMs, todayTimeFmt, fullTimeFmt),
                        )
                    }
                }
            }
        }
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
) {
    val isRecovery = item.tags.any {
        it.contains("check", ignoreCase = true) || it.equals("ok", ignoreCase = true)
    }
    val accentColor = when {
        item.priority >= 4 -> AppColors.ErrorDot
        isRecovery -> AppColors.EmeraldDot
        item.priority <= 2 -> AppColors.InkMuted
        else -> AppColors.Primary
    }

    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 14.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            // Left semantic priority bar
            Box(
                modifier = Modifier
                    .width(4.dp)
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

                    Text(
                        text = timeText,
                        style = AppMonoText.Caption,
                        color = AppColors.InkMuted,
                    )
                }

                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.InkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                if (item.body.isNotBlank()) {
                    Text(
                        text = item.body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = AppColors.InkSecondary,
                    )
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
