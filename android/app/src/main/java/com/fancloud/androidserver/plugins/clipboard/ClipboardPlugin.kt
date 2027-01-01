package com.fancloud.androidserver.plugins.clipboard

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.config.ServerConfigStore
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class ClipboardEntry(
    val sha256: String,
    val type: String,
    val text: String,
    val truncated: Boolean,
    val fileName: String,
    val tsSec: Long,
)

class ClipboardPlugin(
    private val configStore: ServerConfigStore,
) : BackgroundPlugin {

    override val id = "clipboard"
    override val displayName = "剪贴板"
    override val icon = Icons.Default.ContentPaste

    private val entries = MutableStateFlow<List<ClipboardEntry>>(emptyList())

    override fun subscribedTopics(config: ServerConfig): Set<String> =
        if (config.clipTopic.isNotBlank()) setOf(config.clipTopic) else emptySet()

    override suspend fun onMessage(
        context: Context,
        message: NtfyMessage,
        config: ServerConfig,
    ): Boolean {
        if (message.topic != config.clipTopic) return false

        val obj = runCatching { JSONObject(message.body) }.getOrNull() ?: return true
        val hash = obj.optString("sha256")
        if (hash.isNotBlank() && ClipboardLoopGuard.consumeIfLocalEcho(hash)) {
            return true
        }

        val entry = ClipboardEntry(
            sha256 = hash.ifBlank { message.id },
            type = obj.optString("type", "Text"),
            text = obj.optString("text"),
            truncated = obj.optBoolean("truncated", false),
            fileName = obj.optString("file"),
            tsSec = obj.optLong("ts", message.time),
        )
        entries.update { list -> (listOf(entry) + list).distinctBy { it.sha256 }.take(50) }
        return true
    }

    override fun statusSummary(): String? {
        val latest = entries.value.firstOrNull() ?: return null
        return when {
            latest.type == "Text" && !latest.truncated -> "剪贴板: ${latest.text.take(20)}"
            latest.type == "Text" -> "剪贴板: [长文本]"
            else -> "剪贴板: [${latest.type}] ${latest.fileName}"
        }
    }

    override fun statusNotificationActions(context: Context): List<NotificationCompat.Action> {
        val actions = mutableListOf<NotificationCompat.Action>()

        val uploadIntent = Intent(context, ClipboardProxyActivity::class.java).apply {
            action = ClipboardProxyActivity.ACTION_UPLOAD
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val uploadPi = PendingIntent.getActivity(
            context, 201, uploadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        actions += NotificationCompat.Action(0, "上传剪贴板", uploadPi)

        val latest = entries.value.firstOrNull()
        if (latest != null && latest.type == "Text") {
            val copyIntent = Intent(context, ClipboardProxyActivity::class.java).apply {
                action = if (latest.truncated) {
                    ClipboardProxyActivity.ACTION_PULL_AND_COPY
                } else {
                    ClipboardProxyActivity.ACTION_WRITE_LOCAL
                }
                putExtra(ClipboardProxyActivity.EXTRA_TEXT, latest.text)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val copyPi = PendingIntent.getActivity(
                context, 202, copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            actions += NotificationCompat.Action(0, "复制最新", copyPi)
        }
        return actions
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val history by entries.collectAsState()
        var busy by remember { mutableStateOf(false) }

        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        val text = cm.primaryClip
                            ?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)
                            ?.coerceToText(context)
                            ?.toString()
                            .orEmpty()
                        if (text.isBlank()) {
                            Toast.makeText(context, "本机剪贴板为空", Toast.LENGTH_SHORT).show()
                        } else {
                            busy = true
                            AppRuntime.appScope.launch {
                                val res = SyncClipboardClient.uploadText(configStore.current, text)
                                withContext(Dispatchers.Main) {
                                    busy = false
                                    val msg = if (res.isSuccess) "已上传到 SyncClipboard" else "上传失败: ${res.exceptionOrNull()?.message}"
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                ) {
                    Text("上传本机")
                }

                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        busy = true
                        AppRuntime.appScope.launch {
                            val res = SyncClipboardClient.fetchLatest(configStore.current)
                            withContext(Dispatchers.Main) {
                                busy = false
                                res.onSuccess { profile ->
                                    if (profile.type == "Text" && profile.clipboard.isNotEmpty()) {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm.setPrimaryClip(ClipData.newPlainText("SyncClipboard", profile.clipboard))
                                        Toast.makeText(context, "已拉取并写入本机剪贴板", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, "远端为 [${profile.type}] ${profile.file}", Toast.LENGTH_SHORT).show()
                                    }
                                }.onFailure { err ->
                                    Toast.makeText(context, "拉取失败: ${err.message}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                ) {
                    Text("拉取最新")
                }
            }

            Spacer(Modifier.height(12.dp))
            Text("远端推送记录（点击直接复制）", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            if (history.isEmpty()) {
                Text(
                    "暂无同步记录。桌面端复制后将通过单通道实时推送至此。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(history, key = { it.sha256 }) { item ->
                        ElevatedCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (item.type == "Text" && !item.truncated) {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm.setPrimaryClip(ClipData.newPlainText("SyncClipboard", item.text))
                                        Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                                    } else if (item.type == "Text") {
                                        AppRuntime.appScope.launch {
                                            val res = SyncClipboardClient.fetchLatest(configStore.current)
                                            withContext(Dispatchers.Main) {
                                                res.onSuccess { p ->
                                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                                    cm.setPrimaryClip(ClipData.newPlainText("SyncClipboard", p.clipboard))
                                                    Toast.makeText(context, "完整长文本已写入剪贴板", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    }
                                },
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    if (item.truncated) "[${item.type} · 长文本点击拉取]" else "[${item.type}] ${item.fileName}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                if (item.text.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(item.text, maxLines = 4, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
