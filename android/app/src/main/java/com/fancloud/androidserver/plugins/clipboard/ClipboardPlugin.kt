package com.fancloud.androidserver.plugins.clipboard

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.app.NotificationCompat
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.config.ServerConfigStore
import com.fancloud.androidserver.core.connection.NtfyMessage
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
import com.fancloud.androidserver.ui.components.formatByteSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
    val sizeBytes: Long = 0L,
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
    data object DeferredUntilUnlock : AutoWriteDecision()
    data class ExceedsLimit(val actualBytes: Int, val limitBytes: Int) : AutoWriteDecision()
    data class ImageExceedsLimit(val actualBytes: Long, val limitBytes: Long) : AutoWriteDecision()
    data class WriteInline(val text: String) : AutoWriteDecision()
    data object FetchAndWrite : AutoWriteDecision()
    data object FetchAndWriteImage : AutoWriteDecision()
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
    deviceUnlocked: Boolean = true,
): AutoWriteDecision {
    if (entry.type == "Image") {
        if (!config.autoWriteImage) return AutoWriteDecision.NonText
        val imageLimitBytes = config.autoWriteImageLimitBytes()
        if (entry.sizeBytes > imageLimitBytes) {
            return AutoWriteDecision.ImageExceedsLimit(entry.sizeBytes, imageLimitBytes)
        }
        if (!config.isSyncClipboardConfigured()) {
            return AutoWriteDecision.SyncClipboardNotConfigured
        }
        if (config.autoWriteOnlyWhenUnlocked && !deviceUnlocked) {
            return AutoWriteDecision.DeferredUntilUnlock
        }
        return AutoWriteDecision.FetchAndWriteImage
    }

    if (!config.autoWriteClipboard) return AutoWriteDecision.Disabled
    if (entry.type != "Text") return AutoWriteDecision.NonText

    val limitBytes = config.autoWriteLimitBytes()
    val inline = entry.resolvedText
    if (!inline.isNullOrEmpty()) {
        val inlineBytes = inline.toByteArray(Charsets.UTF_8).size
        return when {
            inlineBytes > limitBytes -> AutoWriteDecision.ExceedsLimit(inlineBytes, limitBytes)
            config.autoWriteOnlyWhenUnlocked && !deviceUnlocked -> AutoWriteDecision.DeferredUntilUnlock
            else -> AutoWriteDecision.WriteInline(inline)
        }
    }

    if (entry.textBytes > limitBytes) {
        return AutoWriteDecision.ExceedsLimit(entry.textBytes, limitBytes)
    }
    if (!config.isSyncClipboardConfigured()) {
        return AutoWriteDecision.SyncClipboardNotConfigured
    }
    if (config.autoWriteOnlyWhenUnlocked && !deviceUnlocked) {
        return AutoWriteDecision.DeferredUntilUnlock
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
    internal val configStore: ServerConfigStore,
    private val storage: ClipboardHistoryStorage = InMemoryClipboardHistoryStorage(),
    private val onClearMediaCache: () -> Unit = {},
) : BackgroundPlugin {

    companion object {
        private const val AUTO_WRITE_TIMEOUT_MS = 3_500L
        private const val AUTO_WRITE_IMAGE_TIMEOUT_MS = 20_000L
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
    internal val loadedRemotePage: StateFlow<Int> = _loadedRemotePage.asStateFlow()
    private val _hasMoreRemote = MutableStateFlow(false)
    val hasMoreRemote: StateFlow<Boolean> = _hasMoreRemote.asStateFlow()

    @Volatile
    internal var initialRemoteSyncAttempted = false

    private val pendingUnlockSync = AtomicBoolean(false)
    private val unlockSyncInFlight = AtomicBoolean(false)

    @Volatile
    private var lastDeferredEntityId: String? = null

    private fun isDeviceUnlockedAndInteractive(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
        val km = context.getSystemService(KeyguardManager::class.java)
        pm.isInteractive && !km.isKeyguardLocked
    }.getOrDefault(true)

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
        val type = SyncClipboardProfile.normalizeProfileType(obj.optString("type", "Text"))
        val reportedContentHash = obj.optString("content_hash").trim().uppercase(Locale.US)
        val fileName = obj.optString("file")

        val isLocalEcho = (hash.isNotBlank() && ClipboardLoopGuard.consumeIfLocalEcho(hash)) ||
            (
                type != "Text" &&
                    reportedContentHash.isNotBlank() &&
                    fileName.isNotBlank() &&
                    ClipboardLoopGuard.consumeIfLocalEcho(
                        ClipboardLoopGuard.computeHash(type, fileName, fileName, reportedContentHash),
                    )
                )
        if (isLocalEcho) {
            return true
        }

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
        val reportedSize = if (obj.has("size")) {
            obj.optLong("size", 0L).coerceAtLeast(0L)
        } else if (type == "Text") {
            textBytes.toLong().coerceAtLeast(0L)
        } else {
            0L
        }

        val entry = ClipboardEntry(
            sha256 = signalHash,
            type = type,
            resolvedText = inlineResolved,
            truncated = truncated || inlineResolved == null,
            textBytes = textBytes,
            fileName = fileName,
            tsSec = tsSec,
            sizeBytes = reportedSize,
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
            val resolvedHash = existing?.contentHash?.takeIf { it.isNotBlank() } ?: reportedContentHash
            val resolvedProfileId = existing?.profileId
                ?: if (resolvedHash.isNotBlank()) SyncClipboardProfile.profileId(type, resolvedHash) else "signal-$signalHash"
            val hasLocal = if (type == "Text") existing?.fullText != null else !existing?.localFilePath.isNullOrBlank()
            ClipboardHistoryEntity(
                profileId = resolvedProfileId,
                type = type,
                contentHash = resolvedHash,
                signalHash = signalHash,
                title = existing?.title,
                previewText = existing?.previewText?.takeIf { it.isNotBlank() } ?: fileName,
                fullText = existing?.fullText,
                hasData = true,
                fileName = fileName.ifBlank { existing?.fileName.orEmpty() },
                size = if (reportedSize > 0L) reportedSize else (existing?.size ?: 0L),
                localFilePath = existing?.localFilePath,
                transferDataHash = existing?.transferDataHash,
                syncState = if (hasLocal) {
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

        val deviceUnlocked = isDeviceUnlockedAndInteractive(context)
        performAutoWriteIfNeeded(context, entry, entity, config, deviceUnlocked)
        val deferredByLock = config.autoWriteOnlyWhenUnlocked && !deviceUnlocked
        val handledByAutoWrite = (type == "Text" && config.autoWriteClipboard) ||
            (type == "Image" && config.autoWriteImage)
        if (inlineResolved == null && config.isSyncClipboardConfigured() && !handledByAutoWrite && !deferredByLock) {
            AppRuntime.appScope.launch(Dispatchers.IO) {
                resolveSignalMetadataInBackground(config, entity)
            }
        }
        return true
    }

    private suspend fun resolveSignalMetadataInBackground(
        cfg: ServerConfig,
        placeholder: ClipboardHistoryEntity,
    ) {
        if (placeholder.isOfficialRecord && (placeholder.type == "Text" || placeholder.fileName.isNotBlank())) {
            return
        }
        runCatching {
            syncCloudHistory(page = 1, checkCapabilities = false)
            // If still unresolved (e.g. WebDAV-only server without /api/history), upgrade from current snapshot
            val stillThere = storage.getById(placeholder.profileId) ?: return@runCatching
            if (stillThere.isOfficialRecord && stillThere.fileName.isNotBlank()) return@runCatching
            upgradePlaceholderFromSnapshot(cfg, stillThere)
        }
    }

    private suspend fun upgradePlaceholderFromSnapshot(
        cfg: ServerConfig,
        item: ClipboardHistoryEntity,
    ): ClipboardHistoryEntity? {
        val snapshot = SyncClipboardClient.fetchCurrentSnapshot(cfg).getOrNull() ?: return null
        if (!snapshot.type.equals(item.type, ignoreCase = true)) return null
        if (item.type != "Text" && !SyncClipboardProfile.isValidTransferFileName(snapshot.dataName)) return null

        val snapHash = snapshot.resolvedContentHash().orEmpty()
        val snapText = snapshot.text.ifBlank { snapshot.dataName }
        val bridgeSig = if (snapshot.type == "Text") {
            ClipboardLoopGuard.computeHash("Text", snapshot.text, snapshot.dataName)
        } else {
            ClipboardLoopGuard.computeHash(snapshot.type, snapText, snapshot.dataName, snapHash)
        }
        val legacySig = ClipboardLoopGuard.computeHash(snapshot.type, snapText, snapshot.dataName)

        val matches = item.signalHash.isBlank() ||
            item.signalHash == bridgeSig ||
            item.signalHash == legacySig ||
            (item.contentHash.isNotBlank() && item.contentHash.equals(snapHash, ignoreCase = true))
        if (!matches) return null

        val upgradedId = if (snapHash.isNotBlank()) {
            SyncClipboardProfile.profileId(snapshot.type, snapHash)
        } else {
            item.profileId
        }
        val upgraded = item.copy(
            profileId = upgradedId,
            contentHash = snapHash.ifBlank { item.contentHash },
            signalHash = bridgeSig.ifBlank { item.signalHash },
            fileName = if (snapshot.type != "Text") snapshot.dataName else item.fileName,
            previewText = if (snapshot.type != "Text") {
                snapshot.dataName
            } else {
                ClipboardHistoryMerger.makePreview(snapshot.text)
            },
            size = snapshot.size ?: item.size,
            transferDataHash = snapshot.transferDataHash ?: item.transferDataHash,
            lastError = null,
        )
        if (upgraded.profileId != item.profileId) {
            storage.deleteById(item.profileId)
        }
        storage.upsert(upgraded)
        return upgraded
    }

    private suspend fun performAutoWriteIfNeeded(
        context: Context,
        entry: ClipboardEntry,
        storedEntity: ClipboardHistoryEntity,
        config: ServerConfig,
        deviceUnlocked: Boolean,
    ) {
        when (val decision = evaluateAutoWriteDecision(entry, config, deviceUnlocked)) {
            AutoWriteDecision.Disabled,
            AutoWriteDecision.NonText,
            AutoWriteDecision.SyncClipboardNotConfigured,
            -> return

            AutoWriteDecision.DeferredUntilUnlock -> {
                pendingUnlockSync.set(true)
                lastDeferredEntityId = storedEntity.profileId
                storage.upsert(
                    storedEntity.copy(
                        lastError = "锁屏中，解锁后自动拉取最新内容并写入",
                    ),
                )
            }

            is AutoWriteDecision.ExceedsLimit -> {
                storage.upsert(
                    storedEntity.copy(
                        lastError = "超过自动写入上限 (${config.autoWriteMaxKb} KB)，点击手动拉取",
                    ),
                )
            }

            is AutoWriteDecision.ImageExceedsLimit -> {
                storage.upsert(
                    storedEntity.copy(
                        lastError = "图片 ${formatByteSize(decision.actualBytes)} 超过自动写入上限 (${config.autoWriteImageMaxMb} MB)，点击手动下载",
                    ),
                )
            }

            AutoWriteDecision.FetchAndWriteImage -> {
                val appCtx = context.applicationContext
                AppRuntime.appScope.launch(Dispatchers.IO) {
                    autoFetchAndWriteImage(appCtx, entry, storedEntity, config)
                }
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

    private suspend fun autoFetchAndWriteImage(
        context: Context,
        entry: ClipboardEntry,
        storedEntity: ClipboardHistoryEntity,
        config: ServerConfig,
    ) {
        val limitBytes = config.autoWriteImageLimitBytes()
        val snapshotResult = withTimeoutOrNull(AUTO_WRITE_IMAGE_TIMEOUT_MS) {
            SyncClipboardClient.fetchCurrentSnapshot(config)
        }
        if (snapshotResult == null) {
            storage.upsert(storedEntity.copy(lastError = "图片自动拉取超时，可点击手动下载"))
            return
        }
        val snapshot = snapshotResult.getOrElse { err ->
            storage.upsert(storedEntity.copy(lastError = "图片自动拉取失败: ${err.message}"))
            return
        }
        if (!snapshot.type.equals("Image", ignoreCase = true) ||
            !SyncClipboardProfile.isValidTransferFileName(snapshot.dataName)
        ) {
            storage.upsert(storedEntity.copy(remoteExpired = true))
            return
        }

        val snapHash = snapshot.resolvedContentHash().orEmpty()
        val snapText = snapshot.text.ifBlank { snapshot.dataName }
        val bridgeSig = ClipboardLoopGuard.computeHash("Image", snapText, snapshot.dataName, snapHash)
        val legacySig = ClipboardLoopGuard.computeHash("Image", snapText, snapshot.dataName)
        val matches = entry.sha256.isBlank() ||
            entry.sha256 == bridgeSig ||
            entry.sha256 == legacySig ||
            (storedEntity.contentHash.isNotBlank() && storedEntity.contentHash.equals(snapHash, ignoreCase = true))
        if (!matches) {
            storage.upsert(storedEntity.copy(remoteExpired = true))
            return
        }

        val officialId = if (snapHash.isNotBlank()) {
            SyncClipboardProfile.profileId("Image", snapHash)
        } else {
            storedEntity.profileId
        }
        val existingOfficial = storage.getById(officialId)
        val safeFileName = snapshot.dataName
        val nowMs = System.currentTimeMillis()
        val baseUpgraded = (existingOfficial ?: storedEntity).copy(
            profileId = officialId,
            type = "Image",
            contentHash = snapHash.ifBlank { storedEntity.contentHash },
            signalHash = bridgeSig.ifBlank { entry.sha256 },
            fileName = safeFileName,
            previewText = safeFileName,
            hasData = true,
            size = snapshot.size ?: storedEntity.size,
            transferDataHash = snapshot.transferDataHash ?: storedEntity.transferDataHash,
            lastModifiedMs = nowMs,
            lastAccessedMs = nowMs,
            remoteExpired = false,
        )

        if (snapshot.size != null && snapshot.size > limitBytes) {
            if (!storedEntity.isOfficialRecord && storedEntity.profileId != officialId) {
                storage.deleteById(storedEntity.profileId)
            }
            storage.upsert(
                baseUpgraded.copy(
                    syncState = ClipboardSyncState.SERVER_ONLY.name,
                    lastError = "图片 ${formatByteSize(snapshot.size)} 超过自动写入上限 (${config.autoWriteImageMaxMb} MB)，点击手动下载",
                ),
            )
            return
        }

        val existingFile = baseUpgraded.localFilePath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        var downloadedMime: String? = null
        val localFile = if (existingFile != null) {
            existingFile
        } else {
            val destFile = ClipboardMediaStore.destinationFile(context, officialId, safeFileName)
            val downloadRes = withTimeoutOrNull(AUTO_WRITE_IMAGE_TIMEOUT_MS) {
                SyncClipboardClient.downloadCurrentMedia(
                    config = config,
                    fileName = safeFileName,
                    destFile = destFile,
                    expectedTransferHash = snapshot.transferDataHash,
                    expectedProfileHash = snapHash.takeIf { it.isNotBlank() },
                    type = "Image",
                )
            }
            if (downloadRes == null) {
                storage.upsert(baseUpgraded.copy(lastError = "图片自动下载超时，可点击手动下载"))
                return
            }
            val downloaded = downloadRes.getOrElse { err ->
                storage.upsert(baseUpgraded.copy(lastError = "图片自动下载失败: ${err.message}"))
                return
            }
            ClipboardMediaStore.trimCacheIfNeeded(context)
            downloadedMime = downloaded.contentType
            downloaded.file
        }

        val actualSize = localFile.length()
        if (actualSize > limitBytes) {
            if (!storedEntity.isOfficialRecord && storedEntity.profileId != officialId) {
                storage.deleteById(storedEntity.profileId)
            }
            storage.upsert(
                baseUpgraded.copy(
                    localFilePath = localFile.absolutePath,
                    size = actualSize,
                    syncState = ClipboardSyncState.SYNCED.name,
                    lastError = "图片 ${formatByteSize(actualSize)} 超过自动写入上限 (${config.autoWriteImageMaxMb} MB)，已缓存点击复制",
                ),
            )
            return
        }

        val written = withContext(Dispatchers.Main) {
            ClipboardMediaStore.copyImageToSystemClipboard(context, localFile, downloadedMime)
        }
        if (!storedEntity.isOfficialRecord && storedEntity.profileId != officialId) {
            storage.deleteById(storedEntity.profileId)
        }
        storage.upsert(
            baseUpgraded.copy(
                localFilePath = localFile.absolutePath,
                size = actualSize,
                syncState = ClipboardSyncState.SYNCED.name,
                autoWritten = written,
                lastError = if (written) {
                    null
                } else {
                    "后台写入图片被系统拦截，已缓存点击复制（或设剪贴板权限为始终允许）"
                },
            ),
        )
        if (written) {
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.SUCCESS,
                    lastActionLabel = "已自动拉取图片并写入本机",
                    lastSuccessAtMs = System.currentTimeMillis(),
                    lastError = null,
                    cloudType = "Image",
                    cloudHash = snapHash.takeIf { h -> h.isNotBlank() } ?: it.cloudHash,
                    localHash = snapHash.takeIf { h -> h.isNotBlank() } ?: it.localHash,
                    alignment = AlignmentState.IN_SYNC,
                )
            }
        }
    }

    /**
     * Called when the user unlocks the screen (ACTION_USER_PRESENT / unlocked ACTION_SCREEN_ON).
     * Coalesces any clipboard updates received while locked into a single latest-snapshot sync.
     */
    fun onDeviceUnlocked(context: Context) {
        val cfg = configStore.current
        if (!cfg.isSyncClipboardConfigured() || (!cfg.autoWriteClipboard && !cfg.autoWriteImage)) {
            pendingUnlockSync.set(false)
            lastDeferredEntityId = null
            return
        }
        if (!pendingUnlockSync.compareAndSet(true, false)) return
        if (!unlockSyncInFlight.compareAndSet(false, true)) {
            pendingUnlockSync.set(true)
            return
        }

        val appCtx = context.applicationContext
        val deferredId = lastDeferredEntityId
        lastDeferredEntityId = null

        AppRuntime.appScope.launch(Dispatchers.IO) {
            try {
                syncLatestAfterUnlock(appCtx, cfg, deferredId)
            } finally {
                unlockSyncInFlight.set(false)
            }
        }
    }

    private suspend fun syncLatestAfterUnlock(
        context: Context,
        config: ServerConfig,
        deferredEntityId: String?,
    ) {
        val snapshot = withTimeoutOrNull(AUTO_WRITE_IMAGE_TIMEOUT_MS) {
            SyncClipboardClient.fetchCurrentSnapshot(config)
        }?.getOrNull() ?: return

        val snapHash = snapshot.resolvedContentHash().orEmpty()
        if (snapHash.isNotBlank() && _syncStatus.value.localHash?.equals(snapHash, ignoreCase = true) == true) {
            if (deferredEntityId != null) {
                storage.getById(deferredEntityId)?.let { old ->
                    if (!old.isOfficialRecord) storage.deleteById(old.profileId)
                }
            }
            return
        }

        val deferredEntity = deferredEntityId?.let { storage.getById(it) }
        val nowMs = System.currentTimeMillis()
        when (snapshot.type) {
            "Text" -> {
                if (!config.autoWriteClipboard) return
                val profile = withTimeoutOrNull(AUTO_WRITE_TIMEOUT_MS) {
                    SyncClipboardClient.fetchLatest(config)
                }?.getOrNull() ?: return
                if (profile.type != "Text") return

                val fullText = profile.clipboard
                val contentHash = profile.resolvedContentHash()
                val officialId = SyncClipboardProfile.profileId("Text", contentHash)
                val existingOfficial = storage.getById(officialId)
                val signalHash = profile.signalHash

                if (deferredEntity != null && !deferredEntity.isOfficialRecord && deferredEntity.profileId != officialId) {
                    storage.deleteById(deferredEntity.profileId)
                }

                if (exceedsAutoWriteLimit(fullText, config.autoWriteMaxKb)) {
                    val actualBytes = fullText.toByteArray(Charsets.UTF_8).size
                    storage.upsert(
                        ClipboardHistoryMerger.buildLocalTextEntity(
                            text = fullText,
                            state = ClipboardSyncState.SYNCED,
                            nowMs = nowMs,
                            existing = existingOfficial,
                            errorMessage = "文本 ${formatByteSize(actualBytes)} 超过自动写入上限 (${config.autoWriteMaxKb} KB)，已缓存点击复制",
                        ).copy(signalHash = signalHash),
                    )
                    return
                }

                val written = withContext(Dispatchers.Main) {
                    context.writeSystemClipboardSilently(
                        text = fullText,
                        maskPreview = config.maskClipboardPreview,
                    )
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
                    ).copy(signalHash = signalHash),
                )
                if (written) {
                    updateAlignedSuccess("解锁后已自动拉取并写入本机", contentHash, fullText)
                }
            }

            "Image" -> {
                if (!config.autoWriteImage) return
                val seedEntity = deferredEntity ?: ClipboardHistoryEntity(
                    profileId = if (snapHash.isNotBlank()) {
                        SyncClipboardProfile.profileId("Image", snapHash)
                    } else {
                        "signal-unlock-$nowMs"
                    },
                    type = "Image",
                    contentHash = snapHash,
                    fileName = snapshot.dataName,
                    previewText = snapshot.dataName,
                    hasData = true,
                    size = snapshot.size ?: 0L,
                    createdAtMs = nowMs,
                    lastModifiedMs = nowMs,
                    lastAccessedMs = nowMs,
                )
                val syntheticEntry = ClipboardEntry(
                    sha256 = "",
                    type = "Image",
                    resolvedText = null,
                    truncated = false,
                    textBytes = 0,
                    fileName = snapshot.dataName,
                    tsSec = nowMs / 1000L,
                    sizeBytes = snapshot.size ?: 0L,
                )
                autoFetchAndWriteImage(context, syntheticEntry, seedEntity, config)
            }
        }
    }

    override fun onResetState() {
        initialRemoteSyncAttempted = false
        pendingUnlockSync.set(false)
        lastDeferredEntityId = null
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
            onClearMediaCache()
            storage.clearAll()
        }
    }

    fun clearHistory() {
        _loadedRemotePage.value = 0
        _hasMoreRemote.value = false
        AppRuntime.appScope.launch {
            onClearMediaCache()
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
     * Uploads a staged local Image or File to SyncClipboard 3.3.6+ while persisting
     * UPLOADING -> SYNCED / SYNC_ERROR state in Room.
     */
    suspend fun uploadStagedMediaAndRecord(media: StagedLocalMedia): Result<UploadedMediaResult> {
        val cfg = configStore.current
        val nowMs = System.currentTimeMillis()
        val profileId = SyncClipboardProfile.profileId(media.type, media.profileHash)
        val existing = storage.getById(profileId)

        val uploadingEntity = ClipboardHistoryMerger.buildLocalMediaEntity(
            type = media.type,
            fileName = media.fileName,
            profileHash = media.profileHash,
            transferDataHash = media.transferDataHash,
            sizeBytes = media.sizeBytes,
            localFilePath = media.file.absolutePath,
            state = ClipboardSyncState.UPLOADING,
            nowMs = nowMs,
            existing = existing,
        )
        storage.upsert(uploadingEntity)
        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SYNCING,
                lastActionLabel = "正在上传 ${media.fileName}…",
                lastError = null,
                localHash = media.profileHash,
            )
        }

        val res = withContext(Dispatchers.IO) {
            SyncClipboardClient.uploadMedia(
                config = cfg,
                type = media.type,
                fileName = media.fileName,
                file = media.file,
                mimeType = media.mimeType,
            )
        }
        val finishedMs = System.currentTimeMillis()
        res.onSuccess { uploaded ->
            storage.upsert(
                uploadingEntity.copy(
                    syncState = ClipboardSyncState.SYNCED.name,
                    lastError = null,
                    lastModifiedMs = finishedMs,
                    lastAccessedMs = finishedMs,
                ),
            )
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.SUCCESS,
                    lastActionLabel = "已上传 [${uploaded.type}] ${uploaded.fileName}",
                    lastSuccessAtMs = finishedMs,
                    lastError = null,
                    cloudType = uploaded.type,
                    cloudHash = uploaded.profileHash,
                    cloudPreview = uploaded.fileName,
                    cloudSyncedAtMs = finishedMs,
                    localHash = uploaded.profileHash,
                    alignment = AlignmentState.IN_SYNC,
                )
            }
        }.onFailure { err ->
            val errMsg = err.message ?: "媒体上传失败"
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
                    lastActionLabel = "媒体上传失败",
                    lastError = errMsg,
                    localHash = media.profileHash,
                    alignment = ClipboardHistoryMerger.computeAlignment(
                        cfg.isSyncClipboardConfigured(),
                        media.profileHash,
                        it.cloudHash,
                    ),
                )
            }
        }
        return res
    }

    fun uploadMediaFromUri(
        context: Context,
        uri: Uri,
        forcedType: String? = null,
        onFinished: () -> Unit = {},
    ) {
        AppRuntime.appScope.launch {
            val staged = withContext(Dispatchers.IO) {
                ClipboardMediaStore.stageFromUri(context, uri, forcedType)
            }
            val result = staged.fold(
                onSuccess = { media -> uploadStagedMediaAndRecord(media) },
                onFailure = { err -> Result.failure(err) },
            )
            withContext(Dispatchers.Main) {
                val msg = result.fold(
                    onSuccess = { "已上传 ${it.fileName} 到 SyncClipboard" },
                    onFailure = { "上传失败: ${it.message}" },
                )
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                onFinished()
            }
        }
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
        val clip = cm.primaryClip
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val uri = item?.uri
        val hasImageMime = clip?.description?.let { desc ->
            (0 until desc.mimeTypeCount).any { desc.getMimeType(it).startsWith("image/", ignoreCase = true) }
        } == true

        if (uri != null && (hasImageMime || item.text.isNullOrBlank())) {
            uploadMediaFromUri(
                context = context,
                uri = uri,
                forcedType = if (hasImageMime) "Image" else null,
                onFinished = onFinished,
            )
            return
        }

        val text = item?.coerceToText(context)?.toString().orEmpty()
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
        AppRuntime.appScope.launch {
            triggerPullLatestSuspend(context)
            withContext(Dispatchers.Main) {
                onFinished()
            }
        }
    }

    suspend fun triggerPullLatestSuspend(context: Context) {
        val cfg = configStore.current
        val res = pullLatestAndRecord()
        res.onSuccess { profile ->
            if (profile.type == "Text" && profile.clipboard.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    context.copyRemoteText(
                        text = profile.clipboard,
                        success = "已拉取并写入本机剪贴板",
                        maskPreview = cfg.maskClipboardPreview,
                    )
                }
            } else if (profile.type != "Text" && profile.file.isNotBlank()) {
                downloadCurrentRemoteMediaAndHandle(context, profile)
            } else {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "远端剪贴板为空", Toast.LENGTH_SHORT).show()
                }
            }
        }.onFailure { err ->
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "拉取失败: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun downloadCurrentRemoteMediaAndHandle(
        context: Context,
        profile: RemoteClipboardProfile,
    ) {
        val cfg = configStore.current
        val nowMs = System.currentTimeMillis()
        val contentHash = profile.resolvedContentHash()
        val profileId = SyncClipboardProfile.profileId(profile.type, contentHash)
        val destFile = ClipboardMediaStore.destinationFile(context, profileId, profile.file)

        _syncStatus.update {
            it.copy(
                phase = SyncOpPhase.SYNCING,
                lastActionLabel = "正在下载 [${profile.type}] ${profile.file}…",
                lastError = null,
            )
        }

        val dlRes = withContext(Dispatchers.IO) {
            SyncClipboardClient.downloadCurrentMedia(
                config = cfg,
                fileName = profile.file,
                destFile = destFile,
                expectedTransferHash = profile.transferDataHash,
                expectedProfileHash = profile.remoteHash,
                type = profile.type,
            )
        }

        dlRes.onSuccess { downloaded ->
            ClipboardMediaStore.trimCacheIfNeeded(context)
            val resolvedHash = profile.remoteHash?.takeIf { it.isNotBlank() }
                ?: SyncClipboardProfile.computeFileProfileHash(profile.file, downloaded.transferDataHash)
            val officialId = SyncClipboardProfile.profileId(profile.type, resolvedHash)
            val existing = storage.getById(officialId)
            storage.upsert(
                ClipboardHistoryMerger.buildLocalMediaEntity(
                    type = profile.type,
                    fileName = profile.file,
                    profileHash = resolvedHash,
                    transferDataHash = downloaded.transferDataHash,
                    sizeBytes = downloaded.sizeBytes,
                    localFilePath = downloaded.file.absolutePath,
                    state = ClipboardSyncState.SYNCED,
                    nowMs = nowMs,
                    existing = existing,
                ).copy(signalHash = profile.signalHash),
            )
            val savedPath = withContext(Dispatchers.IO) {
                ClipboardMediaStore.saveToPublicStorage(
                    context = context,
                    sourceFile = downloaded.file,
                    fileName = profile.file,
                    type = profile.type,
                    mimeType = downloaded.contentType,
                ).getOrNull()
            }
            val copiedImage = if (profile.type == "Image") {
                withContext(Dispatchers.Main) {
                    ClipboardMediaStore.copyImageToSystemClipboard(context, downloaded.file)
                }
            } else {
                false
            }
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.SUCCESS,
                    lastActionLabel = "已下载 [${profile.type}] ${profile.file}",
                    lastSuccessAtMs = System.currentTimeMillis(),
                    lastError = null,
                    cloudType = profile.type,
                    cloudHash = resolvedHash,
                    cloudPreview = profile.file,
                    localHash = if (copiedImage) resolvedHash else it.localHash,
                    alignment = if (copiedImage) AlignmentState.IN_SYNC else it.alignment,
                )
            }
            withContext(Dispatchers.Main) {
                val toastMsg = when {
                    profile.type == "Image" && copiedImage && savedPath != null ->
                        "已复制图片到剪贴板并保存到 $savedPath"
                    profile.type == "Image" && copiedImage ->
                        "已复制图片到本机剪贴板"
                    savedPath != null ->
                        "已保存文件到 $savedPath"
                    else ->
                        "已下载 ${profile.file}"
                }
                Toast.makeText(context, toastMsg, Toast.LENGTH_LONG).show()
            }
        }.onFailure { err ->
            val errMsg = err.message ?: "下载失败"
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.ERROR,
                    lastActionLabel = "媒体下载失败",
                    lastError = errMsg,
                )
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "下载失败: $errMsg", Toast.LENGTH_LONG).show()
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
                "已就绪 · 支持文本、图片与文件同步（最大 100 MiB）"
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
        if (latest != null) {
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
        ClipboardPluginScreen(this)
    }

    internal fun handleRecordPrimaryClick(context: Context, item: ClipboardHistoryEntity) {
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
            val localFile = item.localFilePath?.let(::File)?.takeIf { it.exists() }
            if (localFile != null) {
                if (item.type.equals("Image", ignoreCase = true)) {
                    val ok = ClipboardMediaStore.copyImageToSystemClipboard(context, localFile)
                    val msg = if (ok) "已复制图片到本机剪贴板" else "系统不支持写入该图片，可点击下方保存或分享"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } else {
                    if (!ClipboardMediaStore.shareMedia(context, localFile, item.type)) {
                        Toast.makeText(context, "未找到可打开该文件的应用", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                downloadMediaRecordAndHandle(context, item)
            }
            return
        }

        // Download on demand via official /api/history/{profileId}/data (works even for older records!)
        downloadRecordAndCopy(context, item)
    }

    internal fun handleRecordSyncAction(context: Context, item: ClipboardHistoryEntity) {
        val cfg = configStore.current
        if (!cfg.isSyncClipboardConfigured()) {
            Toast.makeText(context, "请先配置 SyncClipboard 服务器", Toast.LENGTH_SHORT).show()
            return
        }

        when (item.stateEnum) {
            ClipboardSyncState.LOCAL_ONLY,
            ClipboardSyncState.SYNC_ERROR,
            -> {
                if (item.type != "Text") {
                    val localFile = item.localFilePath?.let(::File)?.takeIf { it.exists() }
                    if (localFile != null) {
                        val mediaName = item.fileName.ifBlank { localFile.name }
                        val staged = StagedLocalMedia(
                            type = item.type,
                            fileName = mediaName,
                            mimeType = ClipboardMediaStore.guessMimeType(mediaName, item.type),
                            file = localFile,
                            sizeBytes = localFile.length(),
                            transferDataHash = item.transferDataHash.orEmpty(),
                            profileHash = item.contentHash,
                        )
                        AppRuntime.appScope.launch {
                            val res = uploadStagedMediaAndRecord(staged)
                            withContext(Dispatchers.Main) {
                                val msg = if (res.isSuccess) "已同步到云端" else "同步失败: ${res.exceptionOrNull()?.message}"
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        downloadMediaRecordAndHandle(context, item)
                    }
                } else {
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
            }

            ClipboardSyncState.SERVER_ONLY -> {
                if (item.type == "Text") {
                    downloadRecordAndCopy(context, item)
                } else {
                    downloadMediaRecordAndHandle(context, item)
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

    private suspend fun resolveMediaRecordForDownload(
        cfg: ServerConfig,
        item: ClipboardHistoryEntity,
    ): ClipboardHistoryEntity? {
        if (item.isOfficialRecord && item.fileName.isNotBlank()) {
            return item
        }
        syncCloudHistory(page = 1, checkCapabilities = false)
        val all = storage.getAllSnapshot()
        val matchedOfficial = all.firstOrNull { candidate ->
            candidate.isOfficialRecord &&
                candidate.type.equals(item.type, ignoreCase = true) &&
                candidate.fileName.isNotBlank() &&
                (
                    (item.signalHash.isNotBlank() && candidate.signalHash == item.signalHash) ||
                        (item.contentHash.isNotBlank() && candidate.contentHash.equals(item.contentHash, ignoreCase = true))
                    )
        }
        if (matchedOfficial != null) {
            if (!item.isOfficialRecord && item.profileId != matchedOfficial.profileId) {
                storage.deleteById(item.profileId)
            }
            return matchedOfficial
        }
        return upgradePlaceholderFromSnapshot(cfg, item)
    }

    private fun downloadMediaRecordAndHandle(context: Context, item: ClipboardHistoryEntity) {
        val cfg = configStore.current
        if (!cfg.isSyncClipboardConfigured()) {
            Toast.makeText(context, "请先配置 SyncClipboard 服务器", Toast.LENGTH_SHORT).show()
            return
        }

        AppRuntime.appScope.launch {
            storage.upsert(item.copy(syncState = ClipboardSyncState.DOWNLOADING.name, lastError = null))
            val initialLabel = item.fileName.ifBlank { item.previewText.ifBlank { item.type } }
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.SYNCING,
                    lastActionLabel = "正在下载 [${item.type}] $initialLabel…",
                    lastError = null,
                )
            }

            val resolvedItem = withContext(Dispatchers.IO) {
                resolveMediaRecordForDownload(cfg, item)
            }
            if (resolvedItem == null) {
                val errMsg = "云端文件记录已更新或过期，请下拉刷新历史后重试"
                storage.upsert(
                    item.copy(
                        syncState = ClipboardSyncState.SYNC_ERROR.name,
                        lastError = errMsg,
                        remoteExpired = true,
                    ),
                )
                _syncStatus.update {
                    it.copy(
                        phase = SyncOpPhase.ERROR,
                        lastActionLabel = "下载媒体失败",
                        lastError = errMsg,
                    )
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, errMsg, Toast.LENGTH_LONG).show()
                }
                return@launch
            }

            val mediaName = resolvedItem.fileName.ifBlank { resolvedItem.previewText }
            val destFile = ClipboardMediaStore.destinationFile(context, resolvedItem.profileId, mediaName)
            storage.upsert(resolvedItem.copy(syncState = ClipboardSyncState.DOWNLOADING.name, lastError = null))
            _syncStatus.update {
                it.copy(
                    phase = SyncOpPhase.SYNCING,
                    lastActionLabel = "正在下载 [${resolvedItem.type}] $mediaName…",
                    lastError = null,
                )
            }

            val dlRes = withContext(Dispatchers.IO) {
                if (resolvedItem.isOfficialRecord) {
                    val histRes = SyncClipboardClient.downloadHistoryMedia(
                        config = cfg,
                        profileId = resolvedItem.profileId,
                        fileName = mediaName,
                        destFile = destFile,
                        expectedProfileHash = resolvedItem.contentHash.takeIf { it.isNotBlank() },
                        type = resolvedItem.type,
                    )
                    if (histRes.isFailure &&
                        histRes.exceptionOrNull()?.message?.contains("HTTP 404") == true &&
                        SyncClipboardProfile.isValidTransferFileName(mediaName)
                    ) {
                        SyncClipboardClient.downloadCurrentMedia(
                            config = cfg,
                            fileName = mediaName,
                            destFile = destFile,
                            expectedTransferHash = resolvedItem.transferDataHash,
                            expectedProfileHash = resolvedItem.contentHash.takeIf { it.isNotBlank() },
                            type = resolvedItem.type,
                        )
                    } else {
                        histRes
                    }
                } else {
                    SyncClipboardClient.downloadCurrentMedia(
                        config = cfg,
                        fileName = mediaName,
                        destFile = destFile,
                        expectedTransferHash = resolvedItem.transferDataHash,
                        expectedProfileHash = resolvedItem.contentHash.takeIf { it.isNotBlank() },
                        type = resolvedItem.type,
                    )
                }
            }

            val nowMs = System.currentTimeMillis()
            dlRes.onSuccess { downloaded ->
                ClipboardMediaStore.trimCacheIfNeeded(context)
                val resolvedHash = resolvedItem.contentHash.ifBlank {
                    SyncClipboardProfile.computeFileProfileHash(mediaName, downloaded.transferDataHash)
                }
                val officialId = SyncClipboardProfile.profileId(resolvedItem.type, resolvedHash)
                if (!resolvedItem.isOfficialRecord && resolvedItem.profileId != officialId) {
                    storage.deleteById(resolvedItem.profileId)
                }
                storage.upsert(
                    resolvedItem.copy(
                        profileId = officialId,
                        contentHash = resolvedHash,
                        fileName = mediaName,
                        previewText = mediaName,
                        size = downloaded.sizeBytes,
                        localFilePath = downloaded.file.absolutePath,
                        transferDataHash = downloaded.transferDataHash,
                        syncState = ClipboardSyncState.SYNCED.name,
                        lastError = null,
                        lastAccessedMs = nowMs,
                        remoteExpired = false,
                    ),
                )

                val copiedImage = if (resolvedItem.type.equals("Image", ignoreCase = true)) {
                    withContext(Dispatchers.Main) {
                        ClipboardMediaStore.copyImageToSystemClipboard(context, downloaded.file)
                    }
                } else {
                    false
                }
                val savedPath = withContext(Dispatchers.IO) {
                    ClipboardMediaStore.saveToPublicStorage(
                        context = context,
                        sourceFile = downloaded.file,
                        fileName = mediaName,
                        type = resolvedItem.type,
                        mimeType = downloaded.contentType,
                    ).getOrNull()
                }
                _syncStatus.update { cur ->
                    val localHash = if (copiedImage) resolvedHash else cur.localHash
                    cur.copy(
                        phase = SyncOpPhase.SUCCESS,
                        lastActionLabel = "已下载 [${resolvedItem.type}] $mediaName",
                        lastSuccessAtMs = nowMs,
                        lastError = null,
                        localHash = localHash,
                        alignment = ClipboardHistoryMerger.computeAlignment(true, localHash, cur.cloudHash),
                    )
                }
                withContext(Dispatchers.Main) {
                    val msg = when {
                        resolvedItem.type.equals("Image", ignoreCase = true) && copiedImage && savedPath != null ->
                            "已复制图片到剪贴板并保存到 $savedPath"
                        resolvedItem.type.equals("Image", ignoreCase = true) && copiedImage ->
                            "已复制图片到本机剪贴板"
                        savedPath != null ->
                            "已保存到 $savedPath"
                        else ->
                            "已下载 $mediaName"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }.onFailure { err ->
                val errMsg = err.message ?: "下载失败"
                storage.upsert(
                    resolvedItem.copy(
                        syncState = ClipboardSyncState.SYNC_ERROR.name,
                        lastError = errMsg,
                    ),
                )
                _syncStatus.update {
                    it.copy(
                        phase = SyncOpPhase.ERROR,
                        lastActionLabel = "下载媒体失败",
                        lastError = errMsg,
                    )
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "下载失败: $errMsg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    internal fun handleSaveMediaToPublic(context: Context, item: ClipboardHistoryEntity) {
        val localFile = item.localFilePath?.let(::File)?.takeIf { it.exists() }
        if (localFile == null) {
            downloadMediaRecordAndHandle(context, item)
            return
        }
        val mediaName = item.fileName.ifBlank { localFile.name }
        AppRuntime.appScope.launch {
            val res = withContext(Dispatchers.IO) {
                ClipboardMediaStore.saveToPublicStorage(
                    context = context,
                    sourceFile = localFile,
                    fileName = mediaName,
                    type = item.type,
                )
            }
            withContext(Dispatchers.Main) {
                val msg = res.fold(
                    onSuccess = { "已保存到 $it" },
                    onFailure = { "保存失败: ${it.message}" },
                )
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    internal fun handleShareMedia(context: Context, item: ClipboardHistoryEntity) {
        val localFile = item.localFilePath?.let(::File)?.takeIf { it.exists() }
        if (localFile == null) {
            downloadMediaRecordAndHandle(context, item)
            return
        }
        if (!ClipboardMediaStore.shareMedia(context, localFile, item.type)) {
            Toast.makeText(context, "无法打开系统分享", Toast.LENGTH_SHORT).show()
        }
    }
}
