package com.fancloud.androidserver.plugins.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AlertRecord(
    val id: String,
    val topic: String,
    val title: String,
    val body: String,
    val priority: Int,
    val receivedAtMs: Long,
)

class NtfyAlertsPlugin : BackgroundPlugin {
    companion object {
        private const val ALERT_CHANNEL_ID = "ch_ntfy_alerts_high"
        private const val MAX_HISTORY = 100
    }

    override val id = "alerts"
    override val displayName = "告警通知"
    override val icon = Icons.Default.Notifications

    private val records = MutableStateFlow<List<AlertRecord>>(emptyList())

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
        )
        records.update { list -> (listOf(record) + list).distinctBy { it.id }.take(MAX_HISTORY) }
        postNotification(context, record)
        return true
    }

    override fun onResetState() {
        records.value = emptyList()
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
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("[${record.topic}] ${record.title}")
            .setContentText(record.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(record.body))
            .setAutoCancel(true)
            .build()

        nm.notify(record.id.hashCode(), notif)
    }

    @Composable
    override fun Content() {
        val items by records.collectAsState()
        val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("ntfy 实时通知", style = MaterialTheme.typography.titleMedium)
                if (items.isNotEmpty()) {
                    TextButton(onClick = { records.value = emptyList() }) {
                        Text("清空")
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            if (items.isEmpty()) {
                Text(
                    "暂无收到的告警消息。确认「设置」中已配置 ntfy 地址与告警 Topics。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items, key = { it.id }) { item ->
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "[${item.topic}] ${item.title}",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        timeFmt.format(Date(item.receivedAtMs)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(item.body, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}
