package com.fancloud.androidserver.plugins.clipboard

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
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
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.config.ServerConfigStore
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.connection.UnifiedPushService
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import com.fancloud.androidserver.core.plugin.PluginDashboardState
import com.fancloud.androidserver.core.plugin.PluginTone
import com.fancloud.androidserver.core.runtime.AppRuntime
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.StatusPill
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.components.formatByteSize
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    val autoWritten: Boolean = false,
    val autoWriteSkippedReason: String? = null,
)

sealed class HistoryFetchOutcome {
    data class Matched(val text: String) : HistoryFetchOutcome()
    data object RemoteOverwritten : HistoryFetchOutcome()
    data class NonTextRemote(val type: String, val fileName: String) : HistoryFetchOutcome()
}

sealed class AutoWriteDecision {
    data object Disabled : AutoWriteDecision()
    data object NonText : AutoWriteDecision()
    data object SyncClipboardNotConfigured : AutoWriteDecision()
    data class ExceedsLimit(val actualBytes: Int, val limitBytes: Int) : AutoWriteDecision()
    data class WriteInline(val text: String) : AutoWriteDecision()
    data object FetchAndWrite : AutoWriteDecision()
}

private enum class ClipboardFilter(val label: String) {
    All("全部"),
    Pending("待拉取"),
    Cached("已缓存"),
    Media("媒体/文件"),
}

/**
 * Verifies the fetched remote clipboard profile matches the clicked history entry's SHA-256
 * so clicking an older entry NEVER silently copies a newer unrelated clipboard item.
 */
fun verifyHistoryFetch(
    entry: ClipboardEntry,
    profile: RemoteClipboardProfile,
): HistoryFetchOutcome {
    val fetchedHash = profile.signalHash
    if (entry.sha256.isNotBlank() && fetchedHash != entry.sha256) {
        return HistoryFetchOutcome.RemoteOverwritten
    }
    if (profile.type != "Text") {
        return HistoryFetchOutcome.NonTextRemote(profile.type, profile.file)
    }
    return HistoryFetchOutcome.Matched(profile.clipboard)
}

/**
 * Evaluates whether an incoming clipboard signal should trigger automatic background write
 * to the local Android clipboard under the user's configured size limit.
 */
fun evaluateAutoWriteDecision(
    entry: ClipboardEntry,
    config: ServerConfig,
): AutoWriteDecision {
    if (!config.autoWriteClipboard) return AutoWriteDecision.Disabled
    if (entry.type != "Text") return AutoWriteDecision.NonText

    val limitBytes = config.autoWriteLimitBytes()
    val inline = entry.resolvedText
    if (!inline.isNullOrEmpty()) {
        val inlineBytes = inline.toByteArray(Charsets.UTF_8).size
        return if (inlineBytes > limitBytes) {
            AutoWriteDecision.ExceedsLimit(inlineBytes, limitBytes)
        } else {
            AutoWriteDecision.WriteInline(inline)
        }
    }

    if (entry.textBytes > limitBytes) {
        return AutoWriteDecision.ExceedsLimit(entry.textBytes, limitBytes)
    }
    if (!config.isSyncClipboardConfigured()) {
        return AutoWriteDecision.SyncClipboardNotConfigured
    }
    return AutoWriteDecision.FetchAndWrite
}

fun exceedsAutoWriteLimit(text: String, maxKb: Int): Boolean {
    val limitBytes = maxKb.coerceIn(ServerConfig.MIN_AUTO_WRITE_KB, ServerConfig.MAX_AUTO_WRITE_KB) * 1024
    return text.toByteArray(Charsets.UTF_8).size > limitBytes
}

/**
 * Produces a privacy-safe persistent notification summary that never leaks clipboard plaintext.
 */
fun formatSafeClipboardStatusSummary(entry: ClipboardEntry?): String? {
    entry ?: return null
    val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(entry.tsSec * 1000L))
    return when {
        entry.autoWritten -> "剪贴板: 已自动写入 ($timeStr)"
        entry.type == "Text" -> "剪贴板: 收到文本更新 ($timeStr)"
        else -> "剪贴板: 收到 [${entry.type}] ($timeStr)"
    }
}

class ClipboardPlugin(
    private val configStore: ServerConfigStore,
) : BackgroundPlugin {

    companion object {
        private const val AUTO_WRITE_TIMEOUT_MS = 3_500L
    }

    override val id = "clipboard"
    override val displayName = "剪贴板"
    override val icon = Icons.Outlined.ContentPaste
    override val pinnedToBottomBar = true
    override val description = "SyncClipboard 3.3.6 隐私信号同步、自动写入与 20 MiB 长文本校验"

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

        performAutoWriteIfNeeded(context, entry, config)
        return true
    }

    private suspend fun performAutoWriteIfNeeded(
        context: Context,
        entry: ClipboardEntry,
        config: ServerConfig,
    ) {
        when (val decision = evaluateAutoWriteDecision(entry, config)) {
            AutoWriteDecision.Disabled,
            AutoWriteDecision.NonText,
            AutoWriteDecision.SyncClipboardNotConfigured,
            -> return

            is AutoWriteDecision.ExceedsLimit -> {
                markAutoWriteSkipped(
                    sha256 = entry.sha256,
                    reason = "超过自动写入上限 (${config.autoWriteMaxKb} KB)，点击手动拉取",
                )
            }

            is AutoWriteDecision.WriteInline -> {
                val written = withContext(Dispatchers.Main) {
                    context.writeSystemClipboardSilently(
                        text = decision.text,
                        maskPreview = config.maskClipboardPreview,
                    )
                }
                if (written) {
                    cacheResolvedText(entry.sha256, decision.text, autoWritten = true)
                } else {
                    markAutoWriteSkipped(
                        sha256 = entry.sha256,
                        reason = "后台写入被系统拦截，请在应用权限中将剪贴板设为始终允许",
                    )
                }
            }

            AutoWriteDecision.FetchAndWrite -> {
                val fetchResult = withTimeoutOrNull(AUTO_WRITE_TIMEOUT_MS) {
                    SyncClipboardClient.fetchLatest(config)
                }
                if (fetchResult == null) {
                    markAutoWriteSkipped(entry.sha256, "自动拉取超时，可点击手动拉取")
                    return
                }
                fetchResult.onFailure {
                    markAutoWriteSkipped(entry.sha256, "自动拉取失败，可点击手动重试")
                }.onSuccess { profile ->
                    when (val outcome = verifyHistoryFetch(entry, profile)) {
                        HistoryFetchOutcome.RemoteOverwritten -> {
                            markRemoteExpired(entry.sha256)
                        }
                        is HistoryFetchOutcome.NonTextRemote -> return
                        is HistoryFetchOutcome.Matched -> {
                            val fullText = outcome.text
                            if (exceedsAutoWriteLimit(fullText, config.autoWriteMaxKb)) {
                                val actualBytes = fullText.toByteArray(Charsets.UTF_8).size
                                cacheResolvedText(
                                    sha256 = entry.sha256,
                                    text = fullText,
                                    autoWritten = false,
                                    skippedReason = "文本 ${formatByteSize(actualBytes)} 超过自动写入上限 (${config.autoWriteMaxKb} KB)，已缓存点击复制",
                                )
                                return
                            }
                            val written = withContext(Dispatchers.Main) {
                                context.writeSystemClipboardSilently(
                                    text = fullText,
                                    maskPreview = config.maskClipboardPreview,
                                )
                            }
                            if (written) {
                                cacheResolvedText(entry.sha256, fullText, autoWritten = true)
                            } else {
                                cacheResolvedText(
                                    sha256 = entry.sha256,
                                    text = fullText,
                                    autoWritten = false,
                                    skippedReason = "后台写入被系统拦截，已缓存点击复制（或设剪贴板权限为始终允许）",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResetState() {
        entries.value = emptyList()
        ClipboardLoopGuard.clear()
    }

    fun clearHistory() {
        entries.value = emptyList()
    }

    fun triggerUploadFromLocal(context: Context, onFinished: () -> Unit = {}) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            .orEmpty()
        if (text.isBlank()) {
            Toast.makeText(context, "本机剪贴板为空", Toast.LENGTH_SHORT).show()
            onFinished()
            return
        }
        AppRuntime.appScope.launch {
            val res = SyncClipboardClient.uploadText(configStore.current, text)
            withContext(Dispatchers.Main) {
                val msg = if (res.isSuccess) {
                    "已上传到 SyncClipboard"
                } else {
                    "上传失败: ${res.exceptionOrNull()?.message}"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                onFinished()
            }
        }
    }

    fun triggerPullLatest(context: Context, onFinished: () -> Unit = {}) {
        val cfg = configStore.current
        AppRuntime.appScope.launch {
            val res = SyncClipboardClient.fetchLatest(cfg)
            withContext(Dispatchers.Main) {
                res.onSuccess { profile ->
                    if (profile.type == "Text" && profile.clipboard.isNotEmpty()) {
                        if (context.copyRemoteText(
                                text = profile.clipboard,
                                success = "已拉取并写入本机剪贴板",
                                maskPreview = cfg.maskClipboardPreview,
                            )
                        ) {
                            cacheResolvedText(profile.signalHash, profile.clipboard)
                        }
                    } else {
                        Toast.makeText(context, "远端为 [${profile.type}] ${profile.file}", Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { err ->
                    Toast.makeText(context, "拉取失败: ${err.message}", Toast.LENGTH_SHORT).show()
                }
                onFinished()
            }
        }
    }

    override fun statusSummary(): String? = formatSafeClipboardStatusSummary(entries.value.firstOrNull())

    @Composable
    override fun observeDashboardState(config: ServerConfig): PluginDashboardState {
        val history by entries.collectAsState()
        val latest = history.firstOrNull()
        val configured = config.isSyncClipboardConfigured()
        val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

        val preview = when {
            !configured -> "尚未配置 SyncClipboard 地址与凭据"
            latest == null -> if (config.autoWriteClipboard) {
                "自动写入待命中 · 上限 ${config.autoWriteMaxKb} KB"
            } else {
                "等待桌面端变更信号 · 支持 20 MiB 长文本"
            }
            latest.autoWritten -> "${timeFmt.format(Date(latest.tsSec * 1000L))} 已自动写入本机 (${formatByteSize(latest.textBytes)})"
            latest.type == "Text" -> "${timeFmt.format(Date(latest.tsSec * 1000L))} 收到文本信号 (${formatByteSize(latest.textBytes)})"
            else -> "${timeFmt.format(Date(latest.tsSec * 1000L))} 收到 [${latest.type}] ${latest.fileName}"
        }

        val badge = when {
            !configured -> "去配置"
            config.autoWriteClipboard -> "自动写入 ≤${config.autoWriteMaxKb}KB"
            else -> "隐私信号模式"
        }

        return PluginDashboardState(
            subtitle = if (configured) "SyncClipboard 3.3.6" else "待配置服务器",
            preview = preview,
            badgeText = badge,
            unreadCount = 0,
            isActive = configured,
            tone = PluginTone.TEAL,
        )
    }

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

    private fun cacheResolvedText(
        sha256: String,
        text: String,
        autoWritten: Boolean = false,
        skippedReason: String? = null,
    ) {
        entries.update { list ->
            list.map {
                if (it.sha256 == sha256) {
                    it.copy(
                        resolvedText = text,
                        truncated = false,
                        textBytes = text.toByteArray(Charsets.UTF_8).size,
                        remoteExpired = false,
                        autoWritten = it.autoWritten || autoWritten,
                        autoWriteSkippedReason = skippedReason,
                    )
                } else {
                    it
                }
            }
        }
    }

    private fun markAutoWriteSkipped(sha256: String, reason: String) {
        entries.update { list ->
            list.map {
                if (it.sha256 == sha256) {
                    it.copy(autoWriteSkippedReason = reason)
                } else {
                    it
                }
            }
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
        val navigator = LocalShellNavigator.current
        val config by configStore.config.collectAsState()
        val history by entries.collectAsState()
        val connStatus by UnifiedPushService.status.collectAsState()
        var busy by remember { mutableStateOf(false) }
        var showFilterBar by remember { mutableStateOf(false) }
        var selectedFilter by remember { mutableStateOf(ClipboardFilter.All) }
        val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

        val filtered = remember(history, selectedFilter) {
            when (selectedFilter) {
                ClipboardFilter.All -> history
                ClipboardFilter.Pending -> history.filter { it.type == "Text" && it.resolvedText == null && !it.remoteExpired }
                ClipboardFilter.Cached -> history.filter { it.resolvedText != null }
                ClipboardFilter.Media -> history.filter { it.type != "Text" }
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            AppTopHeader(
                title = "剪贴板",
                subtitle = "SyncClipboard 3.3.6 · 直连同步",
                actions = {
                    StatusPill(
                        text = if (connStatus.connected) "已连接" else "离线",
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
                    )
                    IconButton(
                        onClick = { showFilterBar = !showFilterBar },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FilterList,
                            contentDescription = "筛选记录",
                            tint = if (showFilterBar || selectedFilter != ClipboardFilter.All) {
                                AppColors.Primary
                            } else {
                                AppColors.InkMuted
                            },
                            modifier = Modifier.size(20.dp),
                        )
                    }
                },
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 1. Primary Dual Action Bar
                item(key = "actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AppColors.Primary,
                                contentColor = Color.White,
                            ),
                            onClick = {
                                busy = true
                                triggerUploadFromLocal(context) { busy = false }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Upload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("上传本机", style = MaterialTheme.typography.labelLarge)
                        }

                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !busy) {
                                    busy = true
                                    triggerPullLatest(context) { busy = false }
                                },
                            shape = RoundedCornerShape(12.dp),
                            color = AppColors.PrimaryTint,
                            border = BorderStroke(1.dp, AppColors.PrimaryBorder.copy(alpha = 0.7f)),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = null,
                                    tint = AppColors.Primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "拉取最新",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = AppColors.Primary,
                                )
                            }
                        }
                    }
                }

                // 2. Compact Privacy & Auto-Write Control Banner
                item(key = "privacy_banner") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (config.autoWriteClipboard) AppColors.PrimaryTint.copy(alpha = 0.65f) else AppColors.SurfaceLow,
                        border = BorderStroke(
                            1.dp,
                            if (config.autoWriteClipboard) AppColors.PrimaryBorder.copy(alpha = 0.7f) else AppColors.Hairline,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { navigator.openSettings(SettingsSubPage.ClipboardConfig) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (config.autoWriteClipboard) Icons.Rounded.Bolt else Icons.Rounded.VerifiedUser,
                                contentDescription = null,
                                tint = AppColors.Primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = if (config.autoWriteClipboard) {
                                    val maskLabel = if (config.maskClipboardPreview) " · 隐私打码" else ""
                                    "自动写入已开（≤${config.autoWriteMaxKb} KB$maskLabel）：收到信号后直连校验 SHA-256 并写入本机"
                                } else {
                                    "隐私信号模式：明文不经过 ntfy 缓存，点击条目直连校验 SHA-256（支持 20 MiB 长文本）"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.InkSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = config.autoWriteClipboard,
                                onCheckedChange = { enabled ->
                                    if (enabled && !config.isSyncClipboardConfigured()) {
                                        Toast.makeText(context, "请先配置 SyncClipboard 服务器与凭据", Toast.LENGTH_SHORT).show()
                                        navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                    } else {
                                        configStore.save(config.copy(autoWriteClipboard = enabled))
                                        val msg = if (enabled) {
                                            "已开启自动写入本机（≤${config.autoWriteMaxKb} KB）"
                                        } else {
                                            "已切换为手动点击拉取模式"
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AppColors.Primary,
                                ),
                            )
                        }
                    }
                }

                // Optional filter chips bar
                if (showFilterBar) {
                    item(key = "filters") {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(ClipboardFilter.entries) { filter ->
                                val active = selectedFilter == filter
                                Surface(
                                    shape = CircleShape,
                                    color = if (active) AppColors.Primary else AppColors.SurfaceLowest,
                                    border = if (active) null else BorderStroke(1.dp, AppColors.Hairline),
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable { selectedFilter = filter },
                                ) {
                                    Text(
                                        text = filter.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (active) Color.White else AppColors.InkPrimary,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // 3. History Stream Header
                item(key = "history_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "远端变更记录",
                            style = MaterialTheme.typography.titleMedium,
                            color = AppColors.InkPrimary,
                        )
                        if (history.isNotEmpty()) {
                            Text(
                                text = "清空记录",
                                style = MaterialTheme.typography.labelMedium,
                                color = AppColors.InkMuted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        clearHistory()
                                        Toast.makeText(context, "已清空本地远端记录", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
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
                                    .padding(horizontal = 24.dp, vertical = 32.dp),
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
                                    text = if (history.isEmpty()) "暂无远端变更记录" else "当前筛选条件下无记录",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = AppColors.InkPrimary,
                                )
                                Text(
                                    text = if (config.autoWriteClipboard) {
                                        "桌面端复制后将自动直连拉取并写入手机剪贴板（超过 ${config.autoWriteMaxKb} KB 时保留手动点击拉取）。"
                                    } else {
                                        "桌面端复制后将通过单通道推送变更信号，点击条目即可直连 SyncClipboard 校验并复制。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppColors.InkMuted,
                                )
                            }
                        }
                    }
                } else {
                    items(filtered, key = { it.sha256 }) { item ->
                        ClipboardHistoryCard(
                            item = item,
                            timeText = timeFmt.format(Date(item.tsSec * 1000L)),
                            onClick = {
                                handleHistoryClick(context, item)
                            },
                        )
                    }
                }
            }
        }
    }

    private fun handleHistoryClick(context: Context, item: ClipboardEntry) {
        val cfg = configStore.current
        val cached = item.resolvedText
        if (cached != null) {
            context.copyRemoteText(
                text = cached,
                success = "已复制到剪贴板",
                maskPreview = cfg.maskClipboardPreview,
            )
            return
        }
        if (item.remoteExpired) {
            Toast.makeText(
                context,
                "远端剪贴板已更新，该历史条目已过期（请使用顶部「拉取最新」）",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        if (item.type != "Text") {
            Toast.makeText(
                context,
                "当前暂不支持直接复制 [${item.type}] ${item.fileName}",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        AppRuntime.appScope.launch {
            val res = SyncClipboardClient.fetchLatest(cfg)
            withContext(Dispatchers.Main) {
                res.onSuccess { profile ->
                    when (val outcome = verifyHistoryFetch(item, profile)) {
                        is HistoryFetchOutcome.Matched -> {
                            if (context.copyRemoteText(
                                    text = outcome.text,
                                    success = "已拉取并复制到剪贴板",
                                    maskPreview = cfg.maskClipboardPreview,
                                )
                            ) {
                                cacheResolvedText(item.sha256, outcome.text)
                            }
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
}

@Composable
private fun ClipboardHistoryCard(
    item: ClipboardEntry,
    timeText: String,
    onClick: () -> Unit,
) {
    val sizeLabel = formatByteSize(item.textBytes)
    val isCached = item.resolvedText != null
    val isMedia = item.type != "Text"

    HairlineCard(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (item.remoteExpired) 0.8f else 1f),
        borderColor = if (item.remoteExpired) AppColors.ErrorContainer else AppColors.Hairline,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Top Meta Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                when {
                    item.remoteExpired -> StatusPill(
                        text = "远端已覆盖",
                        dotColor = AppColors.ErrorDot,
                        containerColor = AppColors.ErrorContainer,
                        contentColor = AppColors.OnErrorContainer,
                    )
                    item.autoWritten -> StatusPill(
                        text = "已自动写入 · $sizeLabel",
                        dotColor = AppColors.EmeraldDot,
                        containerColor = AppColors.SecondaryContainer.copy(alpha = 0.8f),
                        contentColor = AppColors.OnSecondaryContainer,
                    )
                    isCached -> StatusPill(
                        text = "已缓存 · $sizeLabel · 校验通过",
                        dotColor = AppColors.EmeraldDot,
                        containerColor = AppColors.SecondaryContainer.copy(alpha = 0.75f),
                        contentColor = AppColors.OnSecondaryContainer,
                    )
                    isMedia -> StatusPill(
                        text = "${item.type} · ${item.fileName.ifBlank { "附件" }}",
                        dotColor = AppColors.AmberDot,
                        containerColor = AppColors.TertiaryContainer,
                        contentColor = AppColors.OnTertiaryContainer,
                    )
                    else -> StatusPill(
                        text = "文本信号 · $sizeLabel",
                        dotColor = AppColors.Primary,
                        containerColor = AppColors.PrimaryTint,
                        contentColor = AppColors.Primary,
                    )
                }

                Text(
                    text = timeText,
                    style = AppMonoText.Caption,
                    color = AppColors.InkMuted,
                )
            }

            // Body Content per State
            when {
                item.remoteExpired -> {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "sha256: ${item.sha256.take(12)}…",
                            style = AppMonoText.Code.copy(textDecoration = TextDecoration.LineThrough),
                            color = AppColors.InkMuted,
                        )
                        Text(
                            text = "远端已更新，已拦截旧条目防误复制",
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.OnErrorContainer.copy(alpha = 0.85f),
                        )
                    }
                }

                isCached -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AppColors.SurfaceLow)
                                    .padding(10.dp),
                            ) {
                                Text(
                                    text = item.resolvedText.orEmpty(),
                                    style = AppMonoText.Code,
                                    color = AppColors.InkPrimary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.SurfaceLow),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "复制",
                                    tint = AppColors.InkMuted,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        if (!item.autoWriteSkippedReason.isNullOrBlank()) {
                            Text(
                                text = item.autoWriteSkippedReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.OnTertiaryContainer,
                            )
                        }
                    }
                }

                isMedia -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(AppColors.SurfaceLow)
                            .padding(10.dp),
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
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AppColors.SurfaceContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (item.type.equals("Image", ignoreCase = true)) {
                                        Icons.Rounded.Image
                                    } else {
                                        Icons.Rounded.Description
                                    },
                                    contentDescription = null,
                                    tint = AppColors.InkSecondary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.fileName.ifBlank { item.type },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = AppColors.InkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${item.type} · sha256: ${item.sha256.take(8)}…",
                                    style = AppMonoText.Caption,
                                    color = AppColors.InkMuted,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        TagPill(
                            text = "媒体扩展槽",
                            containerColor = AppColors.SurfaceLowest,
                            contentColor = AppColors.Primary,
                            borderColor = AppColors.Hairline,
                        )
                    }
                }

                else -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Fingerprint,
                                    contentDescription = null,
                                    tint = AppColors.Primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = "sha256: ${item.sha256.take(12)}…",
                                    style = AppMonoText.Code,
                                    color = AppColors.InkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = item.autoWriteSkippedReason ?: "点击直连 SyncClipboard 校验并复制",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (item.autoWriteSkippedReason != null) {
                                    AppColors.OnTertiaryContainer
                                } else {
                                    AppColors.InkMuted
                                },
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(AppColors.PrimaryTint),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = "直连拉取",
                                tint = AppColors.Primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun buildPlainTextClipData(
    label: String,
    text: String,
    maskPreview: Boolean,
): ClipData {
    val clip = ClipData.newPlainText(label, text)
    if (maskPreview) {
        val sensitiveKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }
        clip.description.extras = PersistableBundle().apply {
            putBoolean(sensitiveKey, true)
        }
    }
    return clip
}

internal fun Context.writeSystemClipboardSilently(
    text: String,
    maskPreview: Boolean = true,
): Boolean {
    return try {
        val clip = buildPlainTextClipData("SyncClipboard", text, maskPreview)
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        true
    } catch (_: RuntimeException) {
        false
    }
}

// Android can reject large Binder transactions even after the download succeeded.
internal fun Context.copyRemoteText(
    text: String,
    success: String,
    maskPreview: Boolean = true,
): Boolean {
    if (!writeSystemClipboardSilently(text, maskPreview)) {
        Toast.makeText(this, "系统无法写入剪贴板，文本可能过长", Toast.LENGTH_LONG).show()
        return false
    }
    Toast.makeText(this, success, Toast.LENGTH_SHORT).show()
    return true
}
