package com.fancloud.androidserver.plugins.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fancloud.androidserver.plugins.clipboard.data.AlignmentState
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryEntity
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryMerger
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncState
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncStatus
import com.fancloud.androidserver.plugins.clipboard.data.SyncOpPhase
import com.fancloud.androidserver.ui.components.HairlineCard
import com.fancloud.androidserver.ui.components.StatusPill
import com.fancloud.androidserver.ui.components.TagPill
import com.fancloud.androidserver.ui.components.formatByteSize
import com.fancloud.androidserver.ui.theme.AppColors
import com.fancloud.androidserver.ui.theme.AppMonoText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ClipboardSyncStatusCard(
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
internal fun ClipboardHistoryEntityCard(
    item: ClipboardHistoryEntity,
    timeText: String,
    onCardClick: () -> Unit,
    onSyncActionClick: () -> Unit,
    onSaveMediaClick: () -> Unit = {},
    onShareMediaClick: () -> Unit = {},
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
    val localMediaFile = remember(item.localFilePath) {
        item.localFilePath?.let(::File)?.takeIf { it.exists() }
    }
    val sizeLabel = if (item.type == "Text") {
        "${item.size} 字符"
    } else {
        formatByteSize(item.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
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
                                text = when {
                                    isMedia && item.size > 0L -> "仅云端 · ${item.type} · $sizeLabel"
                                    isMedia -> "仅云端 · ${item.type}"
                                    else -> "仅云端 · 点击下载"
                                },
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
                        val rawMediaName = item.fileName.ifBlank { item.previewText }
                        val displayBody = when {
                            isMedia -> rawMediaName.ifBlank {
                                if (state == ClipboardSyncState.DOWNLOADING) {
                                    "正在同步文件名…"
                                } else {
                                    "[${item.type}] 待同步文件名"
                                }
                            }
                            item.previewText.isNotBlank() -> item.previewText
                            item.fullText != null -> ClipboardHistoryMerger.makePreview(item.fullText)
                            else -> "sha256: ${(item.contentHash.ifBlank { item.signalHash }).take(12)}…"
                        }

                        if (isMedia) {
                            val isImage = item.type.equals("Image", ignoreCase = true)
                            val mediaVisual = remember(rawMediaName, item.type) {
                                resolveMediaVisualMeta(rawMediaName, item.type)
                            }
                            val thumbCacheKey = remember(localMediaFile?.absolutePath, localMediaFile?.lastModified(), isImage) {
                                if (isImage && localMediaFile != null) {
                                    "${localMediaFile.absolutePath}:${localMediaFile.lastModified()}"
                                } else {
                                    null
                                }
                            }
                            var thumbnail by remember(thumbCacheKey) {
                                mutableStateOf(thumbCacheKey?.let { ClipboardThumbnailCache.get(it) })
                            }
                            LaunchedEffect(thumbCacheKey) {
                                if (thumbCacheKey == null || localMediaFile == null) {
                                    thumbnail = null
                                } else if (thumbnail == null) {
                                    val decoded = withContext(Dispatchers.IO) {
                                        decodeSampledImageBitmap(localMediaFile, maxDimPx = 480)
                                    }
                                    if (decoded != null) {
                                        ClipboardThumbnailCache.put(thumbCacheKey, decoded)
                                    }
                                    thumbnail = decoded
                                }
                            }

                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AppColors.SurfaceLow)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                val previewBmp = thumbnail
                                if (previewBmp != null) {
                                    Image(
                                        bitmap = previewBmp,
                                        contentDescription = displayBody,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(140.dp)
                                            .clip(RoundedCornerShape(8.dp)),
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(mediaVisual.containerColor),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = mediaVisual.icon,
                                            contentDescription = null,
                                            tint = mediaVisual.iconColor,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = displayBody,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = AppColors.InkPrimary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val metaParts = buildList {
                                            mediaVisual.extLabel?.let { add(it) }
                                            if (item.size > 0L) add(sizeLabel)
                                            val shortId = item.contentHash.take(6)
                                            if (shortId.isNotEmpty()) add("#$shortId")
                                        }
                                        if (metaParts.isNotEmpty()) {
                                            Text(
                                                text = metaParts.joinToString(" · "),
                                                style = AppMonoText.Caption,
                                                color = AppColors.InkMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (localMediaFile != null) {
                                        Text(
                                            text = "保存",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = AppColors.Primary,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(onClick = onSaveMediaClick)
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                        Text(
                                            text = "分享",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = AppColors.Primary,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(onClick = onShareMediaClick)
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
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
                                ClipboardSyncState.SYNCED -> when {
                                    !isMedia -> "点击复制 · #$hashShort"
                                    item.type.equals("Image", ignoreCase = true) -> "点击复制图片到剪贴板 · #$hashShort"
                                    else -> "点击打开/分享文件 · #$hashShort"
                                }
                                ClipboardSyncState.LOCAL_ONLY -> "点击使用，右侧上传至云端 · #$hashShort"
                                ClipboardSyncState.SERVER_ONLY -> if (isMedia) "点击下载并保存 · #$hashShort" else "点击按需下载并复制 · #$hashShort"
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

private data class MediaVisualMeta(
    val icon: ImageVector,
    val iconColor: Color,
    val containerColor: Color,
    val extLabel: String?,
)

private fun resolveMediaVisualMeta(fileName: String, type: String): MediaVisualMeta {
    val ext = fileName.substringAfterLast('.', "")
        .takeIf { fileName.contains('.') && it.length in 1..6 && it.all { ch -> ch.isLetterOrDigit() } }
        ?.uppercase(Locale.US)
    val isImage = type.equals("Image", ignoreCase = true) ||
        ext in setOf("PNG", "JPG", "JPEG", "WEBP", "GIF", "BMP", "HEIC", "SVG")
    return when {
        isImage -> MediaVisualMeta(
            icon = Icons.Rounded.Image,
            iconColor = AppColors.Primary,
            containerColor = AppColors.PrimaryTint,
            extLabel = ext ?: "IMAGE",
        )
        ext == "PDF" -> MediaVisualMeta(
            icon = Icons.Rounded.PictureAsPdf,
            iconColor = AppColors.OnErrorContainer,
            containerColor = AppColors.ErrorContainer,
            extLabel = "PDF",
        )
        ext in setOf("ZIP", "RAR", "7Z", "TAR", "GZ", "BZ2", "XZ", "APK") || type.equals("Group", ignoreCase = true) -> MediaVisualMeta(
            icon = Icons.Rounded.FolderZip,
            iconColor = AppColors.OnTertiaryContainer,
            containerColor = AppColors.TertiaryContainer,
            extLabel = ext ?: "ZIP",
        )
        ext in setOf("HTML", "HTM", "JSON", "XML", "YAML", "YML", "JS", "TS", "KT", "JAVA", "PY", "RS", "SH", "CSS", "MD", "SQL") -> MediaVisualMeta(
            icon = Icons.Rounded.Code,
            iconColor = AppColors.Primary,
            containerColor = AppColors.PrimaryTint,
            extLabel = ext,
        )
        ext in setOf("MP4", "MKV", "MOV", "AVI", "WEBM") -> MediaVisualMeta(
            icon = Icons.Rounded.VideoFile,
            iconColor = AppColors.OnErrorContainer,
            containerColor = AppColors.ErrorContainer,
            extLabel = ext,
        )
        ext in setOf("MP3", "WAV", "FLAC", "M4A", "AAC", "OGG") -> MediaVisualMeta(
            icon = Icons.Rounded.AudioFile,
            iconColor = AppColors.OnSecondaryContainer,
            containerColor = AppColors.SecondaryContainer,
            extLabel = ext,
        )
        ext in setOf("DOC", "DOCX", "XLS", "XLSX", "CSV", "PPT", "PPTX", "TXT", "LOG") -> MediaVisualMeta(
            icon = Icons.Rounded.Description,
            iconColor = AppColors.OnSecondaryContainer,
            containerColor = AppColors.SecondaryContainer,
            extLabel = ext,
        )
        else -> MediaVisualMeta(
            icon = Icons.Rounded.InsertDriveFile,
            iconColor = AppColors.InkSecondary,
            containerColor = AppColors.SurfaceLowest,
            extLabel = ext ?: type.uppercase(Locale.US),
        )
    }
}

private object ClipboardThumbnailCache {
    private val cache = LruCache<String, ImageBitmap>(48)

    fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }
}

private fun decodeSampledImageBitmap(file: File, maxDimPx: Int): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

    var sampleSize = 1
    while (bounds.outWidth / sampleSize > maxDimPx || bounds.outHeight / sampleSize > maxDimPx) {
        sampleSize *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
}.getOrNull()
