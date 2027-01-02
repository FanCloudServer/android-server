package com.fancloud.androidserver.plugins.clipboard.data

import com.fancloud.androidserver.plugins.clipboard.ClipboardLoopGuard
import com.fancloud.androidserver.plugins.clipboard.RemoteHistoryRecord
import com.fancloud.androidserver.plugins.clipboard.SyncClipboardProfile
import java.io.File

enum class SyncOpPhase {
    IDLE,
    SYNCING,
    SUCCESS,
    ERROR,
}

enum class AlignmentState {
    NOT_CONFIGURED,
    UNKNOWN,
    IN_SYNC,
    CLOUD_NEWER,
    LOCAL_EMPTY,
}

data class ClipboardSyncStatus(
    val phase: SyncOpPhase = SyncOpPhase.IDLE,
    val lastActionLabel: String = "尚未同步",
    val lastSuccessAtMs: Long? = null,
    val lastError: String? = null,
    val serverVersion: String? = null,
    val supportsHistorySync: Boolean? = null,
    val cloudType: String? = null,
    val cloudHash: String? = null,
    val cloudPreview: String? = null,
    val cloudSyncedAtMs: Long? = null,
    val localHash: String? = null,
    val alignment: AlignmentState = AlignmentState.UNKNOWN,
)

data class HistoryMergePlan(
    val toUpsert: List<ClipboardHistoryEntity>,
    val obsoleteSignalIds: List<String>,
)

object ClipboardHistoryMerger {
    private const val PREVIEW_MAX_CHARS = 320

    fun makePreview(text: String): String =
        if (text.length <= PREVIEW_MAX_CHARS) text else text.take(PREVIEW_MAX_CHARS) + "…"

    fun buildLocalTextEntity(
        text: String,
        state: ClipboardSyncState,
        nowMs: Long,
        existing: ClipboardHistoryEntity? = null,
        errorMessage: String? = null,
        autoWritten: Boolean = false,
    ): ClipboardHistoryEntity {
        val contentHash = SyncClipboardProfile.computeContentHash(text)
        val profileId = SyncClipboardProfile.profileId("Text", contentHash)
        val signalHash = ClipboardLoopGuard.computeHash("Text", text, "")
        return ClipboardHistoryEntity(
            profileId = profileId,
            type = "Text",
            contentHash = contentHash,
            signalHash = signalHash,
            title = existing?.title,
            previewText = makePreview(text),
            fullText = text,
            hasData = text.length > 10_240,
            fileName = existing?.fileName.orEmpty(),
            size = text.length.toLong(),
            localFilePath = existing?.localFilePath,
            transferDataHash = existing?.transferDataHash,
            syncState = state.name,
            lastError = errorMessage,
            starred = existing?.starred ?: false,
            pinned = existing?.pinned ?: false,
            autoWritten = (existing?.autoWritten ?: false) || autoWritten,
            createdAtMs = existing?.createdAtMs?.takeIf { it > 0L } ?: nowMs,
            lastModifiedMs = nowMs,
            lastAccessedMs = nowMs,
            remoteExpired = false,
        )
    }

    fun buildLocalMediaEntity(
        type: String,
        fileName: String,
        profileHash: String,
        transferDataHash: String,
        sizeBytes: Long,
        localFilePath: String,
        state: ClipboardSyncState,
        nowMs: Long,
        existing: ClipboardHistoryEntity? = null,
        errorMessage: String? = null,
    ): ClipboardHistoryEntity {
        val normalizedType = SyncClipboardProfile.normalizeProfileType(type)
        val profileId = SyncClipboardProfile.profileId(normalizedType, profileHash)
        val signalHash = ClipboardLoopGuard.computeHash(normalizedType, fileName, fileName, profileHash)
        return ClipboardHistoryEntity(
            profileId = profileId,
            type = normalizedType,
            contentHash = profileHash,
            signalHash = signalHash,
            title = existing?.title,
            previewText = fileName,
            fullText = null,
            hasData = true,
            fileName = fileName,
            size = sizeBytes,
            localFilePath = localFilePath,
            transferDataHash = transferDataHash,
            syncState = state.name,
            lastError = errorMessage,
            starred = existing?.starred ?: false,
            pinned = existing?.pinned ?: false,
            autoWritten = existing?.autoWritten ?: false,
            createdAtMs = existing?.createdAtMs?.takeIf { it > 0L } ?: nowMs,
            lastModifiedMs = nowMs,
            lastAccessedMs = nowMs,
            remoteExpired = false,
        )
    }

    fun buildMergePlan(
        existingLocal: List<ClipboardHistoryEntity>,
        remoteRecords: List<RemoteHistoryRecord>,
    ): HistoryMergePlan {
        val existingById = existingLocal.associateBy { it.profileId }
        val signalPlaceholders = existingLocal.filter { !it.isOfficialRecord }

        val toUpsert = ArrayList<ClipboardHistoryEntity>(remoteRecords.size)
        val obsoleteSignals = mutableSetOf<String>()

        for (remote in remoteRecords) {
            val prev = existingById[remote.profileId]
            val inlineComplete = remote.type == "Text" && !remote.hasData
            val resolvedFullText = when {
                inlineComplete -> remote.text
                prev?.fullText != null -> prev.fullText
                else -> null
            }

            val existingLocalPath = prev?.localFilePath?.takeIf { path ->
                path.isNotBlank() && File(path).exists()
            }
            val existingTransferHash = if (existingLocalPath != null) prev?.transferDataHash else null

            val computedSignalHash = if (remote.type == "Text") {
                ClipboardLoopGuard.computeHash("Text", remote.text, "")
            } else {
                ClipboardLoopGuard.computeHash(remote.type, remote.text, remote.text, remote.hash)
            }
            val legacySignalHash = if (remote.type == "Text") {
                computedSignalHash
            } else {
                ClipboardLoopGuard.computeHash(remote.type, remote.text, remote.text)
            }

            // Reconcile any temporary ntfy signal placeholder matching this remote record
            val matchedForRemote = signalPlaceholders.filter { placeholder ->
                val matchesSignal = (computedSignalHash.isNotEmpty() && placeholder.signalHash == computedSignalHash) ||
                    (legacySignalHash.isNotEmpty() && placeholder.signalHash == legacySignalHash)
                val matchesHash = placeholder.contentHash.isNotBlank() &&
                    placeholder.contentHash.equals(remote.hash, ignoreCase = true)
                val matchesText = placeholder.fullText != null &&
                    SyncClipboardProfile.computeContentHash(placeholder.fullText)
                        .equals(remote.hash, ignoreCase = true)
                matchesSignal || matchesHash || matchesText
            }
            matchedForRemote.forEach { obsoleteSignals += it.profileId }

            val matchedPlaceholder = matchedForRemote.firstOrNull()
            val finalFullText = resolvedFullText ?: matchedPlaceholder?.fullText
            val finalLocalPath = existingLocalPath ?: matchedPlaceholder?.localFilePath?.takeIf {
                it.isNotBlank() && File(it).exists()
            }
            val finalTransferHash = existingTransferHash ?: if (finalLocalPath != null) {
                matchedPlaceholder?.transferDataHash
            } else {
                null
            }

            val isLocallyAvailable = if (remote.type == "Text") {
                finalFullText != null
            } else {
                finalLocalPath != null
            }

            // Determine synced vs server-only status without overwriting active transfer states
            val effectiveState = when {
                prev?.stateEnum == ClipboardSyncState.UPLOADING ||
                    prev?.stateEnum == ClipboardSyncState.DOWNLOADING -> prev.stateEnum
                isLocallyAvailable -> ClipboardSyncState.SYNCED
                else -> ClipboardSyncState.SERVER_ONLY
            }

            toUpsert += ClipboardHistoryEntity(
                profileId = remote.profileId,
                type = remote.type,
                contentHash = remote.hash,
                signalHash = prev?.signalHash?.takeIf { it.isNotBlank() } ?: computedSignalHash,
                title = remote.title ?: prev?.title,
                previewText = if (remote.text.isNotEmpty()) makePreview(remote.text) else prev?.previewText.orEmpty(),
                fullText = finalFullText,
                hasData = remote.hasData,
                fileName = if (remote.type != "Text") remote.text else prev?.fileName.orEmpty(),
                size = remote.size,
                localFilePath = finalLocalPath,
                transferDataHash = finalTransferHash,
                syncState = effectiveState.name,
                lastError = if (effectiveState == ClipboardSyncState.SYNC_ERROR) prev?.lastError else null,
                starred = remote.starred,
                pinned = remote.pinned,
                autoWritten = prev?.autoWritten ?: false,
                createdAtMs = remote.createTimeMs,
                lastModifiedMs = maxOf(remote.lastModifiedMs, prev?.lastModifiedMs ?: 0L),
                lastAccessedMs = maxOf(remote.lastAccessedMs, prev?.lastAccessedMs ?: 0L),
                remoteExpired = false,
            )
        }

        return HistoryMergePlan(
            toUpsert = toUpsert,
            obsoleteSignalIds = obsoleteSignals.toList(),
        )
    }

    fun computeAlignment(
        isConfigured: Boolean,
        localHash: String?,
        cloudHash: String?,
    ): AlignmentState {
        if (!isConfigured) return AlignmentState.NOT_CONFIGURED
        if (cloudHash.isNullOrBlank()) return AlignmentState.UNKNOWN
        if (localHash.isNullOrBlank()) return AlignmentState.LOCAL_EMPTY
        return if (localHash.equals(cloudHash, ignoreCase = true)) {
            AlignmentState.IN_SYNC
        } else {
            AlignmentState.CLOUD_NEWER
        }
    }
}
