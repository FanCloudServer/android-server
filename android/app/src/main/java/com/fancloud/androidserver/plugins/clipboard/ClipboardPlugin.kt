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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ClipboardEntry(
    val sha256: String,
    val type: String,
    val resolvedText: String?,
    val truncated: Boolean,
    val textBytes: Int,
    val fileName: String,
    val tsSec: Long,
    val remoteExpired: Boolean = false,
)

sealed class HistoryFetchOutcome {
    data class Matched(val text: String) : HistoryFetchOutcome()
    data object RemoteOverwritten : HistoryFetchOutcome()
    data class NonTextRemote(val type: String, val fileName: String) : HistoryFetchOutcome()
}

/**
 * Verifies the fetched remote clipboard profile matches the clicked history entry's SHA-256
 * so clicking an older entry NEVER silently copies a newer unrelated clipboard item.
 */
fun verifyHistoryFetch(
    entry: ClipboardEntry,
    profile: RemoteClipboardProfile,
): HistoryFetchOutcome {
    val fetchedHash = ClipboardLoopGuard.computeHash(profile.type, profile.clipboard, profile.file)
    if (entry.sha256.isNotBlank() && fetchedHash != entry.sha256) {
        return HistoryFetchOutcome.RemoteOverwritten
    }
    if (profile.type != "Text") {
        return HistoryFetchOutcome.NonTextRemote(profile.type, profile.file)
    }
    return HistoryFetchOutcome.Matched(profile.clipboard)
}

/**
 * Produces a privacy-safe persistent notification summary that never leaks clipboard plaintext.
 */
fun formatSafeClipboardStatusSummary(entry: ClipboardEntry?): String? {
    entry ?: return null
    val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(entry.tsSec * 1000L))
    return when (entry.type) {
        "Text" -> "剪贴板: 收到文本更新 ($timeStr)"
        else -> "剪贴板: 收到 [${entry.type}] ($timeStr)"
    }
}

class ClipboardPlugin(
    private val configStore: ServerConfigStore,
) : BackgroundPlugin {

    override val id = "clipboard"
    override val displayName = "剪贴板"
    override val icon = Icons.Default.ContentPaste

    private val entries = MutableStateFlow<List<ClipboardEntry>>(emptyList())

    override fun subscribedTopics(config: ServerConfig): Set<String> =
        if (config.clipTopic.isNotBlank()) setOf(config.clipTopic.trim()) else emptySet()

    override suspend fun onMessage(
        context: Context,
        message: NtfyMessage,
        config: ServerConfig,
    ): Boolean {
        if (message.topic != config.clipTopic.trim()) return false

        val obj = runCatching { JSONObject(message.body) }.getOrNull() ?: return true
        val hash = obj.optString("sha256")
        if (hash.isNotBlank() && ClipboardLoopGuard.consumeIfLocalEcho(hash)) {
            return true
        }

        val type = obj.optString("type", "Text")
        val mode = obj.optString("mode", "inline")
        val rawText = obj.optString("text")
        val truncated = obj.optBoolean("truncated", mode == "signal")
        val inlineResolved = if (type == "Text" && mode != "signal" && !truncated && rawText.isNotEmpty()) {
            rawText
        } else {
            null
        }

        val entry = ClipboardEntry(
            sha256 = hash.ifBlank { message.id },
            type = type,
            resolvedText = inlineResolved,
            truncated = truncated || inlineResolved == null,
            textBytes = obj.optInt("text_bytes", rawText.toByteArray(Charsets.UTF_8).size),
            fileName = obj.optString("file"),
            tsSec = obj.optLong("ts", message.time),
        )
        entries.update { list -> (listOf(entry) + list).distinctBy { it.sha256 }.take(50) }
        return true
    }

    override fun onResetState() {
        entries.value = emptyList()
        ClipboardLoopGuard.clear()
    }

    override fun statusSummary(): String? = formatSafeClipboardStatusSummary(entries.value.firstOrNull())

    override fun statusNotificationActions(context: Context): List<NotificationCompat.Action> {
        val actions = mutableListOf<NotificationCompat.Action>()

        val uploadIntent = Intent(context, ClipboardProxyActivity::class.java).apply {
            action = ClipboardProxyActivity.ACTION_UPLOAD
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val uploadPi = PendingIntent.getActivity(
            context,
            201,
            uploadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        actions += NotificationCompat.Action(0, "上传剪贴板", uploadPi)

        // Always pull directly from SyncClipboard HTTPS server on click (never embed plaintext in notification)
        val latest = entries.value.firstOrNull()
        if (latest != null && latest.type == "Text") {
            val copyIntent = Intent(context, ClipboardProxyActivity::class.java).apply {
                action = ClipboardProxyActivity.ACTION_PULL_AND_COPY
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val copyPi = PendingIntent.getActivity(
                context,
                202,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            actions += NotificationCompat.Action(0, "拉取最新", copyPi)
        }
        return actions
    }

    private fun cacheResolvedText(sha256: String, text: String) {
        entries.update { list ->
            list.map { if (it.sha256 == sha256) it.copy(resolvedText = text, truncated = false, remoteExpired = false) else it }
        }
    }

    private fun markRemoteExpired(sha256: String) {
        entries.update { list ->
            list.map { if (it.sha256 == sha256) it.copy(remoteExpired = true) else it }
        }
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val history by entries.collectAsState()
        var busy by remember { mutableStateOf(false) }
        val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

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
                                    val msg = if (res.isSuccess) {
                                        "已上传到 SyncClipboard"
                                    } else {
                                        "上传失败: ${res.exceptionOrNull()?.message}"
                                    }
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
                                        val fetchedHash = ClipboardLoopGuard.computeHash(
                                            profile.type,
                                            profile.clipboard,
                                            profile.file,
                                        )
                                        cacheResolvedText(fetchedHash, profile.clipboard)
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
            Text("远端变更记录（默认按需直连拉取，保护隐私）", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            if (history.isEmpty()) {
                Text(
                    "暂无同步记录。桌面端复制后将通过单通道推送变更信号，点击条目即可从 SyncClipboard 直连拉取。",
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
                                    val cached = item.resolvedText
                                    if (cached != null) {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm.setPrimaryClip(ClipData.newPlainText("SyncClipboard", cached))
                                        Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                                    } else if (item.remoteExpired) {
                                        Toast.makeText(
                                            context,
                                            "远端剪贴板已更新，该历史条目已过期（请使用顶部「拉取最新」）",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else if (item.type == "Text") {
                                        AppRuntime.appScope.launch {
                                            val res = SyncClipboardClient.fetchLatest(configStore.current)
                                            withContext(Dispatchers.Main) {
                                                res.onSuccess { profile ->
                                                    when (val outcome = verifyHistoryFetch(item, profile)) {
                                                        is HistoryFetchOutcome.Matched -> {
                                                            cacheResolvedText(item.sha256, outcome.text)
                                                            val cm = context.getSystemService(ClipboardManager::class.java)
                                                            cm.setPrimaryClip(
                                                                ClipData.newPlainText("SyncClipboard", outcome.text),
                                                            )
                                                            Toast.makeText(context, "已拉取并复制到剪贴板", Toast.LENGTH_SHORT).show()
                                                        }
                                                        HistoryFetchOutcome.RemoteOverwritten -> {
                                                            markRemoteExpired(item.sha256)
                                                            Toast.makeText(
                                                                context,
                                                                "远端已更新，该历史条目内容已过期，未复制错误内容",
                                                                Toast.LENGTH_LONG,
                                                            ).show()
                                                        }
                                                        is HistoryFetchOutcome.NonTextRemote -> {
                                                            Toast.makeText(
                                                                context,
                                                                "远端当前为 [${outcome.type}] ${outcome.fileName}",
                                                                Toast.LENGTH_SHORT,
                                                            ).show()
                                                        }
                                                    }
                                                }.onFailure { err ->
                                                    Toast.makeText(context, "拉取失败: ${err.message}", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    }
                                },
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    val label = when {
                                        item.remoteExpired -> "[${item.type} · 远端已覆盖]"
                                        item.resolvedText != null -> "[${item.type} · 已缓存，点击复制]"
                                        item.type == "Text" -> "[Text · ${item.textBytes}B，点击直连拉取]"
                                        else -> "[${item.type}] ${item.fileName}"
                                    }
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (item.remoteExpired) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                    )
                                    Text(
                                        timeFmt.format(Date(item.tsSec * 1000L)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (item.resolvedText != null) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(item.resolvedText, maxLines = 4, style = MaterialTheme.typography.bodyMedium)
                                } else {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "指纹: ${item.sha256.take(12)}…（未经过 ntfy 明文传输）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
