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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.config.ServerConfigStore
import com.fancloud.androidserver.core.connection.NtfyMessage
import com.fancloud.androidserver.core.connection.UnifiedPushService
import com.fancloud.androidserver.core.plugin.BackgroundPlugin
import com.fancloud.androidserver.core.plugin.PluginDashboardState
import com.fancloud.androidserver.core.plugin.PluginTone
import com.fancloud.androidserver.core.runtime.AppRuntime
import com.fancloud.androidserver.plugins.clipboard.data.AlignmentState
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryEntity
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryMerger
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryStorage
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncState
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncStatus
import com.fancloud.androidserver.plugins.clipboard.data.InMemoryClipboardHistoryStorage
import com.fancloud.androidserver.plugins.clipboard.data.SyncOpPhase
import com.fancloud.androidserver.ui.components.AppTopHeader
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.StatusPill
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.components.cleanInputColors
import com.fancloud.androidserver.ui.components.formatByteSize
import com.fancloud.androidserver.ui.navigation.LocalShellNavigator
import com.fancloud.androidserver.ui.navigation.SettingsSubPage
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    Synced("已同步"),
    LocalOnly("仅本地"),
    ServerOnly("仅云端"),
    Failed("失败"),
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
    private val storage: ClipboardHistoryStorage = InMemoryClipboardHistoryStorage(),
) : BackgroundPlugin {

    companion object {
        private const val AUTO_WRITE_TIMEOUT_MS = 3_500L
        private const val REMOTE_PAGE_SIZE = 50
    }

    override val id = "clipboard"
    override val displayName = "剪贴板"
    override val icon = Icons.Outlined.ContentPaste
    override val pinnedToBottomBar = true
    override val description = "SyncClipboard 3.3.6 云端/本地双历史持久化、状态可视化与自动写入"

    private val _records = MutableStateFlow<List<ClipboardHistoryEntity>>(emptyList())
    val records: StateFlow<List<ClipboardHistoryEntity>> = _records.asStateFlow()

    private val _syncStatus = MutableStateFlow(
        ClipboardSyncStatus(
            alignment = if (configStore.current.isSyncClipboardConfigured()) {
                AlignmentState.UNKNOWN
            } else {
                AlignmentState.NOT_CONFIGURED
            },
        ),
    )
    val syncStatus: StateFlow<ClipboardSyncStatus> = _syncStatus.asStateFlow()

    private val _loadedRemotePage = MutableStateFlow(0)
    private val _hasMoreRemote = MutableStateFlow(false)
    val hasMoreRemote: StateFlow<Boolean> = _hasMoreRemote.asStateFlow()

    @Volatile
    private var initialRemoteSyncAttempted = false

    init {
        AppRuntime.appScope.launch {
            storage.observeAll().collect { list ->
                _records.value = list
            }
        }
    }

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

        val type = SyncClipboardProfile.normalizeProfileType(obj.optString("type", "Text"))
        val mode = obj.optString("mode", "inline")
        val rawText = obj.optString("text")
        val truncated = obj.optBoolean("truncated", mode == "signal")
        val inlineResolved = if (type == "Text" && mode != "signal" && !truncated && rawText.isNotEmpty()) {
            rawText
        } else {
            null
        }
        val tsSec = obj.optLong("ts", message.time)
        val tsMs = tsSec * 1000L
        val signalHash = hash.ifBlank { message.id }
        val textBytes = obj.optInt("text_bytes", rawText.toByteArray(Charsets.UTF_8).size)
        val fileName = obj.optString("file")

        val entry = ClipboardEntry(
            sha256 = signalHash,
            type = type,
            resolvedText = inlineResolved,
            truncated = truncated || inlineResolved == null,
            textBytes = textBytes,
            fileName = fileName,
            tsSec = tsSec,
        )

        val entity = if (inlineResolved != null) {
            val contentHash = SyncClipboardProfile.computeContentHash(inlineResolved)
            val profileId = SyncClipboardProfile.profileId("Text", contentHash)
            val existing = storage.getById(profileId)
            ClipboardHistoryMerger.buildLocalTextEntity(
                text = inlineResolved,
                state = ClipboardSyncState.SYNCED,
                nowMs = tsMs,
                existing = existing,
            ).copy(signalHash = signalHash)
        } else {
            val existing = storage.getBySignalHash(signalHash)
            ClipboardHistoryEntity(
                profileId = existing?.profileId ?: "signal-$signalHash",
                type = type,
                contentHash = existing?.contentHash.orEmpty(),
                signalHash = signalHash,
                title = existing?.title,
                previewText = existing?.previewText.orEmpty(),
                fullText = existing?.fullText,
                hasData = true,
                fileName = fileName,
                size = textBytes.toLong(),
                syncState = if (existing?.fullText != null) {
                    ClipboardSyncState.SYNCED.name
                } else {
                    ClipboardSyncState.SERVER_ONLY.name
                },
                starred = existing?.starred ?: false,
                pinned = existing?.pinned ?: false,
                autoWritten = existing?.autoWritten ?: false,
                createdAtMs = existing?.createdAtMs ?: tsMs,
                lastModifiedMs = tsMs,
                lastAccessedMs = tsMs,
                remoteExpired = false,
            )
        }
        storage.upsert(entity)

        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SUCCESS,
                lastActionLabel = "收到远端变更信号",
                lastSuccessAtMs = System.currentTimeMillis(),
                lastError = null,
                cloudType = type,
                cloudSyncedAtMs = tsMs,
                alignment = if (inlineResolved != null) {
                    val cHash = SyncClipboardProfile.computeContentHash(inlineResolved)
                    ClipboardHistoryMerger.computeAlignment(config.isSyncClipboardConfigured(), it.localHash, cHash)
                } else {
                    AlignmentState.CLOUD_NEWER
                },
            )
        }

        performAutoWriteIfNeeded(context, entry, entity, config)
        return true
    }

    private suspend fun performAutoWriteIfNeeded(
        context: Context,
        entry: ClipboardEntry,
        storedEntity: ClipboardHistoryEntity,
        config: ServerConfig,
    ) {
        when (val decision = evaluateAutoWriteDecision(entry, config)) {
            AutoWriteDecision.Disabled,
            AutoWriteDecision.NonText,
            AutoWriteDecision.SyncClipboardNotConfigured,
            -> return

            is AutoWriteDecision.ExceedsLimit -> {
                storage.upsert(
                    storedEntity.copy(
                        lastError = "超过自动写入上限 (${config.autoWriteMaxKb} KB)，点击手动拉取",
                    ),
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
                    val contentHash = SyncClipboardProfile.computeContentHash(decision.text)
                    storage.upsert(
                        storedEntity.copy(
                            syncState = ClipboardSyncState.SYNCED.name,
                            autoWritten = true,
                            lastError = null,
                        ),
                    )
                    updateAlignedSuccess("已自动写入本机剪贴板", contentHash, decision.text)
                } else {
                    storage.upsert(
                        storedEntity.copy(
                            lastError = "后台写入被系统拦截，请在应用权限中将剪贴板设为始终允许",
                        ),
                    )
                }
            }

            AutoWriteDecision.FetchAndWrite -> {
                val fetchResult = withTimeoutOrNull(AUTO_WRITE_TIMEOUT_MS) {
                    SyncClipboardClient.fetchLatest(config)
                }
                if (fetchResult == null) {
                    storage.upsert(storedEntity.copy(lastError = "自动拉取超时，可点击手动拉取"))
                    return
                }
                fetchResult.onFailure { err ->
                    storage.upsert(storedEntity.copy(lastError = "自动拉取失败: ${err.message}"))
                }.onSuccess { profile ->
                    when (val outcome = verifyHistoryFetch(entry, profile)) {
                        HistoryFetchOutcome.RemoteOverwritten -> {
                            storage.upsert(storedEntity.copy(remoteExpired = true))
                        }
                        is HistoryFetchOutcome.NonTextRemote -> return
                        is HistoryFetchOutcome.Matched -> {
                            val fullText = outcome.text
                            val nowMs = System.currentTimeMillis()
                            val contentHash = profile.resolvedContentHash()
                            val officialId = SyncClipboardProfile.profileId("Text", contentHash)
                            val existingOfficial = storage.getById(officialId)

                            if (exceedsAutoWriteLimit(fullText, config.autoWriteMaxKb)) {
                                val actualBytes = fullText.toByteArray(Charsets.UTF_8).size
                                if (!storedEntity.isOfficialRecord && storedEntity.profileId != officialId) {
                                    storage.deleteById(storedEntity.profileId)
                                }
                                storage.upsert(
                                    ClipboardHistoryMerger.buildLocalTextEntity(
                                        text = fullText,
                                        state = ClipboardSyncState.SYNCED,
                                        nowMs = nowMs,
                                        existing = existingOfficial,
                                        errorMessage = "文本 ${formatByteSize(actualBytes)} 超过自动写入上限 (${config.autoWriteMaxKb} KB)，已缓存点击复制",
                                    ).copy(signalHash = entry.sha256),
                                )
                                return
                            }

                            val written = withContext(Dispatchers.Main) {
                                context.writeSystemClipboardSilently(
                                    text = fullText,
                                    maskPreview = config.maskClipboardPreview,
                                )
                            }
                            if (!storedEntity.isOfficialRecord && storedEntity.profileId != officialId) {
                                storage.deleteById(storedEntity.profileId)
                            }
                            storage.upsert(
                                ClipboardHistoryMerger.buildLocalTextEntity(
                                    text = fullText,
                                    state = ClipboardSyncState.SYNCED,
                                    nowMs = nowMs,
                                    existing = existingOfficial,
                                    errorMessage = if (written) {
                                        null
                                    } else {
                                        "后台写入被系统拦截，已缓存点击复制（或设剪贴板权限为始终允许）"
                                    },
                                    autoWritten = written,
                                ).copy(signalHash = entry.sha256),
                            )
                            if (written) {
                                updateAlignedSuccess("已自动拉取并写入本机", contentHash, fullText)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResetState() {
        initialRemoteSyncAttempted = false
        _loadedRemotePage.value = 0
        _hasMoreRemote.value = false
        ClipboardLoopGuard.clear()
        _syncStatus.value = ClipboardSyncStatus(
            alignment = if (configStore.current.isSyncClipboardConfigured()) {
                AlignmentState.UNKNOWN
            } else {
                AlignmentState.NOT_CONFIGURED
            },
        )
        AppRuntime.appScope.launch {
            storage.clearAll()
        }
    }

    fun clearHistory() {
        _loadedRemotePage.value = 0
        _hasMoreRemote.value = false
        AppRuntime.appScope.launch {
            storage.clearAll()
        }
    }

    /**
     * Uploads text to SyncClipboard while persisting a real-time UPLOADING -> SYNCED / SYNC_ERROR
     * record in Room so the user always sees whether upload succeeded or failed (with 1-tap retry).
     */
    suspend fun uploadTextAndRecord(text: String): Result<String> {
        val cfg = configStore.current
        val nowMs = System.currentTimeMillis()
        val contentHash = SyncClipboardProfile.computeContentHash(text)
        val profileId = SyncClipboardProfile.profileId("Text", contentHash)
        val existing = storage.getById(profileId)

        val uploadingEntity = ClipboardHistoryMerger.buildLocalTextEntity(
            text = text,
            state = ClipboardSyncState.UPLOADING,
            nowMs = nowMs,
            existing = existing,
        )
        storage.upsert(uploadingEntity)
        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SYNCING,
                lastActionLabel = "正在上传至云端…",
                lastError = null,
                localHash = contentHash,
            )
        }

        val res = SyncClipboardClient.uploadText(cfg, text)
        val finishedMs = System.currentTimeMillis()
        res.onSuccess {
            storage.upsert(
                uploadingEntity.copy(
                    syncState = ClipboardSyncState.SYNCED.name,
                    lastError = null,
                    lastModifiedMs = finishedMs,
                    lastAccessedMs = finishedMs,
                ),
            )
            updateAlignedSuccess("上传成功 · 已同步至云端", contentHash, text)
        }.onFailure { err ->
            val errMsg = err.message ?: "上传失败"
            storage.upsert(
                uploadingEntity.copy(
                    syncState = ClipboardSyncState.SYNC_ERROR.name,
                    lastError = errMsg,
                    lastModifiedMs = finishedMs,
                ),
            )
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.ERROR,
                    lastActionLabel = "上传失败",
                    lastError = errMsg,
                    localHash = contentHash,
                    alignment = ClipboardHistoryMerger.computeAlignment(
                        cfg.isSyncClipboardConfigured(),
                        contentHash,
                        it.cloudHash,
                    ),
                )
            }
        }
        return res
    }

    /**
     * Pulls the current cloud clipboard, persists it to Room as SYNCED, and updates alignment.
     */
    suspend fun pullLatestAndRecord(): Result<RemoteClipboardProfile> {
        val cfg = configStore.current
        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SYNCING,
                lastActionLabel = "正在拉取云端最新剪贴板…",
                lastError = null,
            )
        }

        val res = SyncClipboardClient.fetchLatest(cfg)
        val nowMs = System.currentTimeMillis()
        res.onSuccess { profile ->
            val contentHash = profile.resolvedContentHash()
            val syncedAtMs = SyncClipboardProfile.parseIsoTimestampMs(profile.syncedAt) ?: nowMs
            if (profile.type == "Text" && profile.clipboard.isNotEmpty()) {
                val profileId = SyncClipboardProfile.profileId("Text", contentHash)
                val existing = storage.getById(profileId)
                storage.upsert(
                    ClipboardHistoryMerger.buildLocalTextEntity(
                        text = profile.clipboard,
                        state = ClipboardSyncState.SYNCED,
                        nowMs = nowMs,
                        existing = existing,
                    ).copy(signalHash = profile.signalHash),
                )
                updateAlignedSuccess("已拉取最新云端文本", contentHash, profile.clipboard, syncedAtMs)
            } else {
                _syncStatus.update {
                    it.copy(
                        phase = SyncOpPhase.SUCCESS,
                        lastActionLabel = "远端当前为 [${profile.type}] ${profile.file}",
                        lastSuccessAtMs = nowMs,
                        lastError = null,
                        cloudType = profile.type,
                        cloudHash = contentHash,
                        cloudPreview = profile.file.ifBlank { profile.type },
                        cloudSyncedAtMs = syncedAtMs,
                    )
                }
            }
        }.onFailure { err ->
            val errMsg = err.message ?: "拉取失败"
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.ERROR,
                    lastActionLabel = "拉取失败",
                    lastError = errMsg,
                )
            }
        }
        return res
    }

    /**
     * Refreshes cloud snapshot + official /api/history/query page into Room and computes alignment.
     */
    suspend fun syncCloudHistory(page: Int = 1, checkCapabilities: Boolean = false): Result<Int> {
        val cfg = configStore.current
        if (!cfg.isSyncClipboardConfigured()) {
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.IDLE,
                    lastActionLabel = "未配置 SyncClipboard",
                    alignment = AlignmentState.NOT_CONFIGURED,
                )
            }
            return Result.failure(IllegalStateException("SyncClipboard 未配置"))
        }

        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SYNCING,
                lastActionLabel = if (page <= 1) "正在同步云端历史…" else "正在加载第 $page 页历史…",
                lastError = null,
            )
        }

        return runCatching {
            val nowMs = System.currentTimeMillis()
            var version = _syncStatus.value.serverVersion
            var supportsHistory = _syncStatus.value.supportsHistorySync
            var snapshot: RemoteClipboardSnapshot? = null

            if (page <= 1) {
                if (checkCapabilities || supportsHistory == null) {
                    val report = SyncClipboardClient.testConnection(cfg).getOrThrow()
                    version = report.version
                    supportsHistory = report.capabilities.historySync
                    snapshot = report.snapshot
                } else {
                    snapshot = SyncClipboardClient.fetchCurrentSnapshot(cfg).getOrNull()
                }
            }

            var syncedCount = 0
            if (supportsHistory != false) {
                val queryRes = SyncClipboardClient.queryHistory(
                    config = cfg,
                    page = page,
                    sortByLastAccessed = true,
                )
                queryRes.onSuccess { remoteList ->
                    val localSnapshot = storage.getAllSnapshot()
                    val plan = ClipboardHistoryMerger.buildMergePlan(localSnapshot, remoteList)
                    if (plan.obsoleteSignalIds.isNotEmpty()) {
                        plan.obsoleteSignalIds.forEach { storage.deleteById(it) }
                    }
                    if (plan.toUpsert.isNotEmpty()) {
                        storage.upsertAll(plan.toUpsert)
                    }
                    syncedCount = remoteList.size
                    _loadedRemotePage.value = page
                    _hasMoreRemote.value = remoteList.size >= REMOTE_PAGE_SIZE
                    supportsHistory = true
                }.onFailure { err ->
                    if (err.message?.contains("不支持 /api/history") == true) {
                        supportsHistory = false
                        _hasMoreRemote.value = false
                    } else {
                        throw err
                    }
                }
            }

            val cloudHash = snapshot?.resolvedContentHash() ?: _syncStatus.value.cloudHash
            val cloudType = snapshot?.type ?: _syncStatus.value.cloudType
            val cloudPreview = snapshot?.let {
                if (it.type == "Text") ClipboardHistoryMerger.makePreview(it.text) else it.dataName.ifBlank { it.type }
            } ?: _syncStatus.value.cloudPreview
            val cloudSyncedAt = snapshot?.syncedAtMs ?: _syncStatus.value.cloudSyncedAtMs

            _syncStatus.update { cur ->
                cur.copy(
                    phase = SyncOpPhase.SUCCESS,
                    lastActionLabel = if (supportsHistory == true) {
                        "云端历史已同步（$syncedCount 条）"
                    } else {
                        "已核对云端快照（服务端无历史 API）"
                    },
                    lastSuccessAtMs = nowMs,
                    lastError = null,
                    serverVersion = version,
                    supportsHistorySync = supportsHistory,
                    cloudType = cloudType,
                    cloudHash = cloudHash,
                    cloudPreview = cloudPreview,
                    cloudSyncedAtMs = cloudSyncedAt,
                    alignment = ClipboardHistoryMerger.computeAlignment(true, cur.localHash, cloudHash),
                )
            }
            syncedCount
        }.onFailure { err ->
            val errMsg = err.message ?: "云端同步失败"
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.ERROR,
                    lastActionLabel = "云端同步失败",
                    lastError = errMsg,
                )
            }
        }
    }

    /**
     * Reads the current Android clipboard while foregrounded to verify local/cloud alignment
     * and optionally record new local text as LOCAL_ONLY in Room.
     */
    fun inspectLocalClipboardOnForeground(context: Context) {
        val text = runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
        }.getOrNull().orEmpty()

        val cfg = configStore.current
        if (text.isBlank()) {
            _syncStatus.update {
                it.copy(
                    localHash = null,
                    alignment = ClipboardHistoryMerger.computeAlignment(
                        cfg.isSyncClipboardConfigured(),
                        null,
                        it.cloudHash,
                    ),
                )
            }
            return
        }

        val localHash = SyncClipboardProfile.computeContentHash(text)
        _syncStatus.update {
            it.copy(
                localHash = localHash,
                alignment = ClipboardHistoryMerger.computeAlignment(
                    cfg.isSyncClipboardConfigured(),
                    localHash,
                    it.cloudHash,
                ),
            )
        }

        if (!cfg.captureLocalOnForeground) return

        AppRuntime.appScope.launch {
            val profileId = SyncClipboardProfile.profileId("Text", localHash)
            val existing = storage.getById(profileId)
            val nowMs = System.currentTimeMillis()
            if (existing == null) {
                val matchesCloud = _syncStatus.value.cloudHash?.equals(localHash, ignoreCase = true) == true
                storage.upsert(
                    ClipboardHistoryMerger.buildLocalTextEntity(
                        text = text,
                        state = if (matchesCloud) ClipboardSyncState.SYNCED else ClipboardSyncState.LOCAL_ONLY,
                        nowMs = nowMs,
                    ),
                )
            } else if (existing.fullText == null) {
                storage.upsert(
                    existing.copy(
                        fullText = text,
                        previewText = ClipboardHistoryMerger.makePreview(text),
                        syncState = if (existing.stateEnum == ClipboardSyncState.SERVER_ONLY) {
                            ClipboardSyncState.SYNCED.name
                        } else {
                            existing.syncState
                        },
                    ),
                )
            }
        }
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
            val res = uploadTextAndRecord(text)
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
            val res = pullLatestAndRecord()
            withContext(Dispatchers.Main) {
                res.onSuccess { profile ->
                    if (profile.type == "Text" && profile.clipboard.isNotEmpty()) {
                        context.copyRemoteText(
                            text = profile.clipboard,
                            success = "已拉取并写入本机剪贴板",
                            maskPreview = cfg.maskClipboardPreview,
                        )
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

    private fun updateAlignedSuccess(
        actionLabel: String,
        contentHash: String,
        text: String,
        cloudSyncedAtMs: Long = System.currentTimeMillis(),
    ) {
        val nowMs = System.currentTimeMillis()
        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SUCCESS,
                lastActionLabel = actionLabel,
                lastSuccessAtMs = nowMs,
                lastError = null,
                cloudType = "Text",
                cloudHash = contentHash,
                cloudPreview = ClipboardHistoryMerger.makePreview(text),
                cloudSyncedAtMs = cloudSyncedAtMs,
                localHash = contentHash,
                alignment = AlignmentState.IN_SYNC,
            )
        }
    }

    override fun statusSummary(): String? {
        val latest = _records.value.firstOrNull() ?: return null
        val entry = ClipboardEntry(
            sha256 = latest.contentHash.ifBlank { latest.signalHash },
            type = latest.type,
            resolvedText = latest.fullText,
            truncated = latest.fullText == null,
            textBytes = latest.size.toInt(),
            fileName = latest.fileName,
            tsSec = latest.lastAccessedMs / 1000L,
            autoWritten = latest.autoWritten,
        )
        return formatSafeClipboardStatusSummary(entry)
    }

    @Composable
    override fun observeDashboardState(config: ServerConfig): PluginDashboardState {
        val history by records.collectAsState()
        val status by syncStatus.collectAsState()
        val latest = history.firstOrNull()
        val configured = config.isSyncClipboardConfigured()
        val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

        val failedCount = history.count { it.stateEnum == ClipboardSyncState.SYNC_ERROR }
        val localPendingCount = history.count { it.stateEnum == ClipboardSyncState.LOCAL_ONLY }

        val preview = when {
            !configured -> "尚未配置 SyncClipboard 地址与凭据"
            status.phase == SyncOpPhase.ERROR && !status.lastError.isNullOrBlank() ->
                "最近同步失败：${status.lastError}"
            latest == null -> if (config.autoWriteClipboard) {
                "自动写入待命中 · 上限 ${config.autoWriteMaxKb} KB"
            } else {
                "已就绪 · 支持云端历史与 20 MiB 长文本"
            }
            latest.autoWritten -> "${timeFmt.format(Date(latest.lastAccessedMs))} 已自动写入本机"
            latest.stateEnum == ClipboardSyncState.SYNCED ->
                "${timeFmt.format(Date(latest.lastAccessedMs))} 已同步 · 共 ${history.size} 条历史"
            latest.stateEnum == ClipboardSyncState.LOCAL_ONLY ->
                "$localPendingCount 条仅本地记录待上传"
            else -> "${timeFmt.format(Date(latest.lastAccessedMs))} 云端 [${latest.type}]"
        }

        val badge = when {
            !configured -> "去配置"
            failedCount > 0 -> "$failedCount 条失败"
            status.alignment == AlignmentState.IN_SYNC -> "本机已一致"
            config.autoWriteClipboard -> "自动写入 ≤${config.autoWriteMaxKb}KB"
            else -> "已持久化 ${history.size} 条"
        }

        return PluginDashboardState(
            subtitle = status.serverVersion?.let { "SyncClipboard $it" } ?: if (configured) "SyncClipboard 3.3.6" else "待配置服务器",
            preview = preview,
            badgeText = badge,
            unreadCount = failedCount,
            isActive = configured && failedCount == 0,
            tone = if (failedCount > 0) PluginTone.AMBER else PluginTone.TEAL,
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
        val latest = _records.value.firstOrNull()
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

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalShellNavigator.current
        val config by configStore.config.collectAsState()
        val history by records.collectAsState()
        val status by syncStatus.collectAsState()
        val loadedRemotePage by _loadedRemotePage.collectAsState()
        val canLoadMore by hasMoreRemote.collectAsState()
        val connStatus by UnifiedPushService.status.collectAsState()

        var busy by remember { mutableStateOf(false) }
        var showSearchBar by remember { mutableStateOf(false) }
        var searchQuery by remember { mutableStateOf("") }
        var selectedFilter by remember { mutableStateOf(ClipboardFilter.All) }
        val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

        // Automatically inspect local clipboard on foreground resume & run initial cloud history sync
        LaunchedEffect(config.isSyncClipboardConfigured()) {
            delay(180L)
            inspectLocalClipboardOnForeground(context)
            if (config.isSyncClipboardConfigured() && !initialRemoteSyncAttempted) {
                initialRemoteSyncAttempted = true
                syncCloudHistory(page = 1, checkCapabilities = true)
            }
        }

        DisposableEffect(context) {
            val owner = context as? LifecycleOwner
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    AppRuntime.appScope.launch(Dispatchers.Main) {
                        delay(180L)
                        inspectLocalClipboardOnForeground(context)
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

        Column(modifier = Modifier.fillMaxSize()) {
            AppTopHeader(
                title = "剪贴板",
                subtitle = status.serverVersion?.let { "SyncClipboard $it · 双向历史" } ?: "SyncClipboard 3.3.6 · 直连同步",
                actions = {
                    StatusPill(
                        text = if (connStatus.connected) "通道在线" else "通道离线",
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
                        enabled = status.phase != SyncOpPhase.SYNCING,
                        onClick = {
                            if (!config.isSyncClipboardConfigured()) {
                                navigator.openSettings(SettingsSubPage.ClipboardConfig)
                            } else {
                                inspectLocalClipboardOnForeground(context)
                                AppRuntime.appScope.launch {
                                    syncCloudHistory(page = 1, checkCapabilities = status.supportsHistorySync == null)
                                }
                            }
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Sync,
                            contentDescription = "刷新云端历史",
                            tint = AppColors.Primary,
                            modifier = Modifier.size(20.dp),
                        )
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
                },
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Live Sync Status Card (answers "did it actually sync?")
                item(key = "sync_status_card") {
                    ClipboardSyncStatusCard(
                        status = status,
                        timeFmt = timeFmt,
                        onRefresh = {
                            if (!config.isSyncClipboardConfigured()) {
                                navigator.openSettings(SettingsSubPage.ClipboardConfig)
                            } else {
                                inspectLocalClipboardOnForeground(context)
                                AppRuntime.appScope.launch {
                                    syncCloudHistory(page = 1, checkCapabilities = true)
                                }
                            }
                        },
                        onPullLatest = {
                            if (!busy) {
                                busy = true
                                triggerPullLatest(context) { busy = false }
                            }
                        },
                        onOpenSettings = { navigator.openSettings(SettingsSubPage.ClipboardConfig) },
                    )
                }

                // 2. Primary Dual Action Bar
                item(key = "actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AppColors.Primary,
                                contentColor = Color.White,
                            ),
                            onClick = {
                                if (!config.isSyncClipboardConfigured()) {
                                    navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                } else {
                                    busy = true
                                    triggerUploadFromLocal(context) { busy = false }
                                }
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
                                .height(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !busy) {
                                    if (!config.isSyncClipboardConfigured()) {
                                        navigator.openSettings(SettingsSubPage.ClipboardConfig)
                                    } else {
                                        busy = true
                                        triggerPullLatest(context) { busy = false }
                                    }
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

                // 3. Compact Auto-Write & Privacy Toggle Strip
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
                                .padding(horizontal = 14.dp, vertical = 8.dp),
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
                                    "自动写入已开（≤${config.autoWriteMaxKb} KB$maskLabel）· 点此调参"
                                } else {
                                    "隐私信号模式 · 明文不经 ntfy · 右侧可开启自动写入"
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

                // 4. Optional Search Box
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

                // 5. Status Filter Chips Bar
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

                // 6. History Stream Header
                item(key = "history_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "本地与云端历史 (${filtered.size})",
                            style = MaterialTheme.typography.titleMedium,
                            color = AppColors.InkPrimary,
                        )
                        if (history.isNotEmpty()) {
                            Text(
                                text = "清空本地缓存",
                                style = MaterialTheme.typography.labelMedium,
                                color = AppColors.InkMuted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        clearHistory()
                                        Toast.makeText(context, "已清空本地缓存历史（不影响云端）", Toast.LENGTH_SHORT).show()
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
                                        "点击右上角同步图标拉取 SyncClipboard 云端历史，或上传本机剪贴板。"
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
                            onCardClick = { handleRecordPrimaryClick(context, item) },
                            onSyncActionClick = { handleRecordSyncAction(context, item) },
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
                                        syncCloudHistory(page = nextPage, checkCapabilities = false)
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

    private fun handleRecordPrimaryClick(context: Context, item: ClipboardHistoryEntity) {
        val cfg = configStore.current
        val cached = item.fullText
        if (cached != null) {
            if (context.copyRemoteText(
                    text = cached,
                    success = "已复制到本机剪贴板",
                    maskPreview = cfg.maskClipboardPreview,
                )
            ) {
                val localHash = SyncClipboardProfile.computeContentHash(cached)
                _syncStatus.update {
                    it.copy(
                        localHash = localHash,
                        alignment = ClipboardHistoryMerger.computeAlignment(
                            cfg.isSyncClipboardConfigured(),
                            localHash,
                            it.cloudHash,
                        ),
                    )
                }
            }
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

        // Download on demand via official /api/history/{profileId}/data (works even for older records!)
        downloadRecordAndCopy(context, item)
    }

    private fun handleRecordSyncAction(context: Context, item: ClipboardHistoryEntity) {
        val cfg = configStore.current
        if (!cfg.isSyncClipboardConfigured()) {
            Toast.makeText(context, "请先配置 SyncClipboard 服务器", Toast.LENGTH_SHORT).show()
            return
        }

        when (item.stateEnum) {
            ClipboardSyncState.LOCAL_ONLY,
            ClipboardSyncState.SYNC_ERROR,
            -> {
                val text = item.fullText
                if (text != null) {
                    AppRuntime.appScope.launch {
                        val res = uploadTextAndRecord(text)
                        withContext(Dispatchers.Main) {
                            val msg = if (res.isSuccess) "已同步到云端" else "同步失败: ${res.exceptionOrNull()?.message}"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    downloadRecordAndCopy(context, item)
                }
            }

            ClipboardSyncState.SERVER_ONLY -> {
                if (item.type == "Text") {
                    downloadRecordAndCopy(context, item)
                } else {
                    Toast.makeText(context, "暂不支持下载 [${item.type}] 附件", Toast.LENGTH_SHORT).show()
                }
            }

            ClipboardSyncState.SYNCED -> {
                // Push this historical synced record back as current cloud clipboard (to desktop)
                AppRuntime.appScope.launch {
                    val text = item.fullText
                    val res = if (text != null && !item.hasData) {
                        uploadTextAndRecord(text).map { }
                    } else if (item.isOfficialRecord && item.contentHash.isNotBlank()) {
                        _syncStatus.update {
                            it.copy(phase = SyncOpPhase.SYNCING, lastActionLabel = "正在推送到电脑剪贴板…", lastError = null)
                        }
                        SyncClipboardClient.resumeHistoryAsCurrent(
                            config = cfg,
                            type = item.type,
                            contentHash = item.contentHash,
                            text = item.previewText,
                            hasData = item.hasData,
                            size = item.size,
                        ).onSuccess {
                            _syncStatus.update { cur ->
                                cur.copy(
                                    phase = SyncOpPhase.SUCCESS,
                                    lastActionLabel = "已设为当前云端剪贴板",
                                    lastSuccessAtMs = System.currentTimeMillis(),
                                    cloudType = item.type,
                                    cloudHash = item.contentHash,
                                    cloudPreview = item.previewText,
                                    cloudSyncedAtMs = System.currentTimeMillis(),
                                    alignment = ClipboardHistoryMerger.computeAlignment(true, cur.localHash, item.contentHash),
                                )
                            }
                        }.onFailure { err ->
                            _syncStatus.update { cur ->
                                cur.copy(
                                    phase = SyncOpPhase.ERROR,
                                    lastActionLabel = "推送失败",
                                    lastError = err.message,
                                )
                            }
                        }
                    } else {
                        Result.failure(IllegalStateException("缺少完整正文"))
                    }

                    withContext(Dispatchers.Main) {
                        val msg = if (res.isSuccess) "已设为云端最新（同步到电脑）" else "推送失败: ${res.exceptionOrNull()?.message}"
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }

            ClipboardSyncState.UPLOADING,
            ClipboardSyncState.DOWNLOADING,
            -> Unit
        }
    }

    private fun downloadRecordAndCopy(context: Context, item: ClipboardHistoryEntity) {
        val cfg = configStore.current
        AppRuntime.appScope.launch {
            storage.upsert(item.copy(syncState = ClipboardSyncState.DOWNLOADING.name, lastError = null))
            _syncStatus.update {
                it.copy(phase = SyncOpPhase.SYNCING, lastActionLabel = "正在从云端历史拉取完整文本…", lastError = null)
            }

            val textResult: Result<String> = if (item.isOfficialRecord && item.hasData) {
                SyncClipboardClient.downloadHistoryText(
                    config = cfg,
                    profileId = item.profileId,
                    expectedContentHash = item.contentHash.takeIf { it.isNotBlank() },
                )
            } else {
                // Fallback for legacy signal-only entries
                SyncClipboardClient.fetchLatest(cfg).mapCatching { profile ->
                    val compatEntry = ClipboardEntry(
                        sha256 = item.signalHash,
                        type = item.type,
                        resolvedText = null,
                        truncated = true,
                        textBytes = item.size.toInt(),
                        fileName = item.fileName,
                        tsSec = item.createdAtMs / 1000L,
                    )
                    when (val outcome = verifyHistoryFetch(compatEntry, profile)) {
                        is HistoryFetchOutcome.Matched -> outcome.text
                        HistoryFetchOutcome.RemoteOverwritten -> error("远端已更新，请点顶部同步按钮刷新云端历史")
                        is HistoryFetchOutcome.NonTextRemote -> error("远端当前为 [${outcome.type}] ${outcome.fileName}")
                    }
                }
            }

            val nowMs = System.currentTimeMillis()
            withContext(Dispatchers.Main) {
                textResult.onSuccess { fullText ->
                    val copied = context.copyRemoteText(
                        text = fullText,
                        success = "已下载并复制到剪贴板",
                        maskPreview = cfg.maskClipboardPreview,
                    )
                    val contentHash = item.contentHash.ifBlank { SyncClipboardProfile.computeContentHash(fullText) }
                    val officialId = SyncClipboardProfile.profileId("Text", contentHash)
                    AppRuntime.appScope.launch {
                        if (!item.isOfficialRecord && item.profileId != officialId) {
                            storage.deleteById(item.profileId)
                        }
                        storage.upsert(
                            item.copy(
                                profileId = officialId,
                                contentHash = contentHash,
                                previewText = ClipboardHistoryMerger.makePreview(fullText),
                                fullText = fullText,
                                size = fullText.length.toLong(),
                                syncState = ClipboardSyncState.SYNCED.name,
                                lastError = null,
                                lastAccessedMs = nowMs,
                                remoteExpired = false,
                            ),
                        )
                    }
                    _syncStatus.update { cur ->
                        val localHash = if (copied) contentHash else cur.localHash
                        cur.copy(
                            phase = SyncOpPhase.SUCCESS,
                            lastActionLabel = "已拉取历史文本",
                            lastSuccessAtMs = nowMs,
                            lastError = null,
                            localHash = localHash,
                            alignment = ClipboardHistoryMerger.computeAlignment(true, localHash, cur.cloudHash),
                        )
                    }
                }.onFailure { err ->
                    val errMsg = err.message ?: "下载失败"
                    AppRuntime.appScope.launch {
                        storage.upsert(
                            item.copy(
                                syncState = ClipboardSyncState.SYNC_ERROR.name,
                                lastError = errMsg,
                            ),
                        )
                    }
                    _syncStatus.update {
                        it.copy(
                            phase = SyncOpPhase.ERROR,
                            lastActionLabel = "拉取历史失败",
                            lastError = errMsg,
                        )
                    }
                    Toast.makeText(context, "拉取失败: $errMsg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

@Composable
private fun ClipboardSyncStatusCard(
    status: ClipboardSyncStatus,
    timeFmt: SimpleDateFormat,
    onRefresh: () -> Unit,
    onPullLatest: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val dotColor = when {
        status.alignment == AlignmentState.NOT_CONFIGURED -> AppColors.InkMuted
        status.phase == SyncOpPhase.ERROR -> AppColors.ErrorDot
        status.phase == SyncOpPhase.SYNCING -> AppColors.PrimaryAccent
        status.alignment == AlignmentState.IN_SYNC -> AppColors.EmeraldDot
        status.alignment == AlignmentState.CLOUD_NEWER -> AppColors.AmberDot
        else -> AppColors.EmeraldDot
    }

    val headerTint = when {
        status.phase == SyncOpPhase.ERROR -> AppColors.ErrorContainer.copy(alpha = 0.5f)
        status.alignment == AlignmentState.IN_SYNC -> AppColors.SecondaryContainer.copy(alpha = 0.45f)
        status.alignment == AlignmentState.CLOUD_NEWER -> AppColors.TertiaryContainer.copy(alpha = 0.55f)
        else -> AppColors.PrimaryTint.copy(alpha = 0.55f)
    }

    val alignmentPill = when (status.alignment) {
        AlignmentState.NOT_CONFIGURED -> Triple("未配置", AppColors.SurfaceLow, AppColors.InkMuted)
        AlignmentState.IN_SYNC -> Triple("本机已一致", AppColors.SecondaryContainer, AppColors.OnSecondaryContainer)
        AlignmentState.CLOUD_NEWER -> Triple("云端有更新", AppColors.TertiaryContainer, AppColors.OnTertiaryContainer)
        AlignmentState.LOCAL_EMPTY -> Triple("本机为空", AppColors.SurfaceLow, AppColors.InkMuted)
        AlignmentState.UNKNOWN -> Triple("待核对", AppColors.SurfaceLow, AppColors.InkSecondary)
    }

    HairlineCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
        borderColor = if (status.phase == SyncOpPhase.ERROR) AppColors.ErrorDot.copy(alpha = 0.4f) else AppColors.Hairline,
    ) {
        // Top status bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(headerTint)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (status.phase == SyncOpPhase.SYNCING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = AppColors.Primary,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }
                Text(
                    text = status.lastActionLabel,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (status.phase == SyncOpPhase.ERROR) AppColors.OnErrorContainer else AppColors.InkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            TagPill(
                text = alignmentPill.first,
                containerColor = alignmentPill.second,
                contentColor = alignmentPill.third,
            )
        }

        HorizontalDivider(thickness = 1.dp, color = AppColors.HairlineSubtle)

        // Compact telemetry details
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (status.phase == SyncOpPhase.ERROR && !status.lastError.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = status.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = AppColors.OnErrorContainer,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = CircleShape,
                        color = AppColors.ErrorContainer,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(onClick = onRefresh),
                    ) {
                        Text(
                            text = "重试",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.OnErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            } else if (status.alignment == AlignmentState.NOT_CONFIGURED) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenSettings),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "点击前往配置 SyncClipboard 服务器与凭据",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppColors.InkMuted,
                    )
                    Text(
                        text = "去配置 →",
                        style = MaterialTheme.typography.labelMedium,
                        color = AppColors.Primary,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val cloudInfo = buildString {
                        append("云端最新：")
                        if (!status.cloudPreview.isNullOrBlank()) {
                            append(status.cloudPreview.replace("\n", " ").take(26))
                        } else if (!status.cloudType.isNullOrBlank()) {
                            append("[${status.cloudType}]")
                        } else {
                            append("点击右上角刷新核对")
                        }
                    }
                    Text(
                        text = cloudInfo,
                        style = MaterialTheme.typography.bodySmall,
                        color = AppColors.InkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (status.alignment == AlignmentState.CLOUD_NEWER) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "拉取对齐",
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.Primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(onClick = onPullLatest)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val hashText = status.cloudHash?.let { "云端 #${it.take(8)}" } ?: "云端 #--"
                    val timeText = (status.cloudSyncedAtMs ?: status.lastSuccessAtMs)?.let {
                        timeFmt.format(Date(it))
                    } ?: "--:--:--"
                    val capText = when (status.supportsHistorySync) {
                        true -> "云端历史已接入"
                        false -> "仅快照模式"
                        null -> "待探测能力"
                    }
                    Text(
                        text = "$hashText · $capText",
                        style = AppMonoText.Caption,
                        color = AppColors.InkMuted,
                    )
                    Text(
                        text = "同步于 $timeText",
                        style = AppMonoText.Caption,
                        color = AppColors.InkMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun ClipboardHistoryEntityCard(
    item: ClipboardHistoryEntity,
    timeText: String,
    onCardClick: () -> Unit,
    onSyncActionClick: () -> Unit,
) {
    val state = item.stateEnum
    val accentBarColor = when (state) {
        ClipboardSyncState.SYNCED -> AppColors.EmeraldDot
        ClipboardSyncState.LOCAL_ONLY -> AppColors.AmberDot
        ClipboardSyncState.SERVER_ONLY -> AppColors.InkMuted.copy(alpha = 0.55f)
        ClipboardSyncState.UPLOADING, ClipboardSyncState.DOWNLOADING -> AppColors.PrimaryAccent
        ClipboardSyncState.SYNC_ERROR -> AppColors.ErrorDot
    }

    val isMedia = item.type != "Text"
    val sizeLabel = if (item.type == "Text") {
        "${item.size} 字符"
    } else {
        formatByteSize(item.size.toInt())
    }

    HairlineCard(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(
                when {
                    item.remoteExpired -> 0.72f
                    state == ClipboardSyncState.SERVER_ONLY -> 0.88f
                    else -> 1f
                },
            ),
        cornerRadius = 15.dp,
        borderColor = if (state == ClipboardSyncState.SYNC_ERROR) {
            AppColors.ErrorDot.copy(alpha = 0.45f)
        } else {
            AppColors.Hairline
        },
        onClick = onCardClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            // Left vertical sync status bar (inspired by official SyncClipboard)
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .fillMaxHeight()
                    .background(accentBarColor),
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Top Meta Row: status pill + flags + timestamp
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
                        when (state) {
                            ClipboardSyncState.SYNCED -> StatusPill(
                                text = if (item.autoWritten) "已自动写入" else "已同步 · $sizeLabel",
                                dotColor = AppColors.EmeraldDot,
                                containerColor = AppColors.SecondaryContainer.copy(alpha = 0.75f),
                                contentColor = AppColors.OnSecondaryContainer,
                            )
                            ClipboardSyncState.LOCAL_ONLY -> StatusPill(
                                text = "仅本地 · 可上传",
                                dotColor = AppColors.AmberDot,
                                containerColor = AppColors.TertiaryContainer,
                                contentColor = AppColors.OnTertiaryContainer,
                            )
                            ClipboardSyncState.SERVER_ONLY -> StatusPill(
                                text = if (isMedia) "仅云端 · ${item.type}" else "仅云端 · 点击下载",
                                dotColor = AppColors.InkMuted,
                                containerColor = AppColors.SurfaceLow,
                                contentColor = AppColors.InkSecondary,
                            )
                            ClipboardSyncState.UPLOADING -> StatusPill(
                                text = "上传中…",
                                dotColor = AppColors.PrimaryAccent,
                                containerColor = AppColors.PrimaryTint,
                                contentColor = AppColors.Primary,
                            )
                            ClipboardSyncState.DOWNLOADING -> StatusPill(
                                text = "下载中…",
                                dotColor = AppColors.PrimaryAccent,
                                containerColor = AppColors.PrimaryTint,
                                contentColor = AppColors.Primary,
                            )
                            ClipboardSyncState.SYNC_ERROR -> StatusPill(
                                text = "同步失败",
                                dotColor = AppColors.ErrorDot,
                                containerColor = AppColors.ErrorContainer,
                                contentColor = AppColors.OnErrorContainer,
                            )
                        }

                        if (item.pinned) {
                            Icon(
                                imageVector = Icons.Rounded.PushPin,
                                contentDescription = "置顶",
                                tint = AppColors.Primary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        if (item.starred) {
                            Icon(
                                imageVector = Icons.Rounded.Star,
                                contentDescription = "收藏",
                                tint = AppColors.AmberDot,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    Text(
                        text = timeText,
                        style = AppMonoText.Caption,
                        color = AppColors.InkMuted,
                    )
                }

                // Optional Title from official SyncClipboard v3.3.6
                if (!item.title.isNullOrBlank()) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.InkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Main content + trailing sync/retry action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val displayBody = when {
                            isMedia -> item.fileName.ifBlank { item.previewText.ifBlank { "[${item.type}]" } }
                            item.previewText.isNotBlank() -> item.previewText
                            item.fullText != null -> ClipboardHistoryMerger.makePreview(item.fullText)
                            else -> "sha256: ${(item.contentHash.ifBlank { item.signalHash }).take(12)}…"
                        }

                        if (isMedia) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AppColors.SurfaceLow)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Icon(
                                    imageVector = if (item.type.equals("Image", ignoreCase = true)) {
                                        Icons.Rounded.Image
                                    } else {
                                        Icons.Rounded.Description
                                    },
                                    contentDescription = null,
                                    tint = AppColors.InkSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = displayBody,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppColors.InkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AppColors.SurfaceLow)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = displayBody,
                                    style = if (item.remoteExpired) {
                                        AppMonoText.Code.copy(textDecoration = TextDecoration.LineThrough)
                                    } else {
                                        AppMonoText.Code
                                    },
                                    color = if (item.remoteExpired) AppColors.InkMuted else AppColors.InkPrimary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (!item.lastError.isNullOrBlank()) {
                            Text(
                                text = item.lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state == ClipboardSyncState.SYNC_ERROR) {
                                    AppColors.OnErrorContainer
                                } else {
                                    AppColors.OnTertiaryContainer
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            val hashShort = (item.contentHash.ifBlank { item.signalHash }).take(10)
                            val hint = when (state) {
                                ClipboardSyncState.SYNCED -> "点击复制 · #$hashShort"
                                ClipboardSyncState.LOCAL_ONLY -> "点击复制，右侧上传至云端 · #$hashShort"
                                ClipboardSyncState.SERVER_ONLY -> if (isMedia) "云端媒体记录 · #$hashShort" else "点击按需下载并复制 · #$hashShort"
                                ClipboardSyncState.UPLOADING -> "正在同步到 SyncClipboard…"
                                ClipboardSyncState.DOWNLOADING -> "正在校验下载完整内容…"
                                ClipboardSyncState.SYNC_ERROR -> "点击右侧按钮重试 · #$hashShort"
                            }
                            Text(
                                text = hint,
                                style = AppMonoText.Caption,
                                color = AppColors.InkMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Trailing state-specific action button
                    when (state) {
                        ClipboardSyncState.UPLOADING,
                        ClipboardSyncState.DOWNLOADING,
                        -> {
                            Box(
                                modifier = Modifier.size(36.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = AppColors.Primary,
                                )
                            }
                        }

                        ClipboardSyncState.SYNC_ERROR -> {
                            Surface(
                                shape = CircleShape,
                                color = AppColors.ErrorContainer,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable(onClick = onSyncActionClick),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "重试",
                                        tint = AppColors.OnErrorContainer,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = "重试",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = AppColors.OnErrorContainer,
                                    )
                                }
                            }
                        }

                        ClipboardSyncState.LOCAL_ONLY -> {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.TertiaryContainer)
                                    .clickable(onClick = onSyncActionClick),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CloudUpload,
                                    contentDescription = "上传到云端",
                                    tint = AppColors.OnTertiaryContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        ClipboardSyncState.SERVER_ONLY -> {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.PrimaryTint)
                                    .clickable(onClick = onSyncActionClick),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CloudDownload,
                                    contentDescription = "从云端下载",
                                    tint = AppColors.Primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        ClipboardSyncState.SYNCED -> {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.SurfaceLow)
                                    .clickable(onClick = onSyncActionClick),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CloudUpload,
                                    contentDescription = "推送为云端当前剪贴板",
                                    tint = AppColors.Primary,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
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
