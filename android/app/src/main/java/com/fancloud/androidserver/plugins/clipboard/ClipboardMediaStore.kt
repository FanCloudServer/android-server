package com.fancloud.androidserver.plugins.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class StagedLocalMedia(
    val type: String,
    val fileName: String,
    val mimeType: String,
    val file: File,
    val sizeBytes: Long,
    val transferDataHash: String,
    val profileHash: String,
)

/**
 * Manages cached clipboard images/files under cacheDir/clipboard_media,
 * FileProvider URIs, Android image clipboard writes, and public MediaStore exports.
 */
object ClipboardMediaStore {
    private const val CACHE_DIR_NAME = "clipboard_media"
    private const val MAX_CACHE_BYTES = 300L * 1024 * 1024
    private const val MAX_CACHE_FILES = 60

    fun mediaRootDir(context: Context): File =
        File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

    fun destinationFile(context: Context, key: String, fileName: String): File {
        val safeKey = key.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "item" }
        val safeName = SyncClipboardProfile.sanitizeFileName(
            rawName = fileName,
            type = "File",
            contentHashUpper = safeKey.uppercase(Locale.US),
        )
        val dir = File(mediaRootDir(context), safeKey).apply { mkdirs() }
        return File(dir, safeName)
    }

    fun uriForFile(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    fun guessMimeType(fileName: String, type: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return when (SyncClipboardProfile.normalizeProfileType(type)) {
            "Image" -> "image/png"
            "Group" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    /**
     * Copies a content:// or file:// URI into local cache while streaming its SHA-256
     * and enforcing SyncClipboardClient.MAX_MEDIA_TRANSFER_BYTES (100 MiB).
     */
    fun stageFromUri(
        context: Context,
        uri: Uri,
        forcedType: String? = null,
    ): Result<StagedLocalMedia> = runCatching {
        val resolver = context.contentResolver
        val rawMime = resolver.getType(uri)?.trim().orEmpty()
        var displayName: String? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        displayName = cursor.getString(idx)
                    }
                }
            }
        }
        if (displayName.isNullOrBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/')
        }

        val resolvedType = when {
            forcedType != null -> SyncClipboardProfile.normalizeProfileType(forcedType)
            rawMime.startsWith("image/", ignoreCase = true) -> "Image"
            isImageFileName(displayName) -> "Image"
            else -> "File"
        }

        val fallbackExt = when {
            rawMime.isNotBlank() -> MimeTypeMap.getSingleton().getExtensionFromMimeType(rawMime)
            resolvedType == "Image" -> "png"
            else -> null
        }

        val root = mediaRootDir(context)
        val tmpFile = File(root, ".stage-${System.nanoTime()}.tmp")
        try {
            val input = resolver.openInputStream(uri) ?: error("无法读取所选文件")
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L

            input.use { src ->
                tmpFile.outputStream().buffered().use { dst ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > SyncClipboardClient.MAX_MEDIA_TRANSFER_BYTES) {
                            error("文件超过 100 MiB 上传限制")
                        }
                        digest.update(buffer, 0, read)
                        dst.write(buffer, 0, read)
                    }
                }
            }

            require(totalBytes > 0L) { "所选文件内容为空" }
            val transferHash = digest.digest().joinToString("") { "%02X".format(it) }
            val safeFileName = SyncClipboardProfile.sanitizeFileName(
                rawName = displayName,
                type = resolvedType,
                contentHashUpper = transferHash,
                fallbackExtension = fallbackExt,
            )
            val profileHash = SyncClipboardProfile.computeFileProfileHash(safeFileName, transferHash)
            val profileId = SyncClipboardProfile.profileId(resolvedType, profileHash)
            val finalFile = destinationFile(context, profileId, safeFileName)
            if (finalFile.exists()) {
                finalFile.delete()
            }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            trimCacheIfNeeded(context)

            val finalMime = rawMime.ifBlank { guessMimeType(safeFileName, resolvedType) }
            StagedLocalMedia(
                type = resolvedType,
                fileName = safeFileName,
                mimeType = finalMime,
                file = finalFile,
                sizeBytes = totalBytes,
                transferDataHash = transferHash,
                profileHash = profileHash,
            )
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    /**
     * Writes an image file to the Android system clipboard as a content:// URI via FileProvider
     * with an explicit image/* MIME type so IMEs (WeChat Keyboard, Gboard, Sogou, etc.) surface
     * it immediately as a one-tap image suggestion.
     */
    fun copyImageToSystemClipboard(
        context: Context,
        file: File,
        mimeType: String? = null,
    ): Boolean {
        if (!file.exists()) return false
        return try {
            val uri = uriForFile(context, file)
            val resolvedMime = mimeType
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: context.contentResolver.getType(uri)?.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: guessMimeType(file.name, "Image")
            val clip = ClipData(
                ClipDescription("SyncClipboard", arrayOf(resolvedMime)),
                ClipData.Item(uri),
            )
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    /**
     * Saves a downloaded image into Pictures/SyncClipboard or a file into Download/SyncClipboard
     * using MediaStore (API 29+) or public external directory fallback.
     */
    fun saveToPublicStorage(
        context: Context,
        sourceFile: File,
        fileName: String,
        type: String,
        mimeType: String? = null,
    ): Result<String> = runCatching {
        require(sourceFile.exists()) { "本地缓存文件不存在，请重新下载" }
        val normalizedType = SyncClipboardProfile.normalizeProfileType(type)
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: guessMimeType(fileName, normalizedType)
        val isImage = normalizedType == "Image"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isImage) {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            }
            val relPath = if (isImage) {
                "${Environment.DIRECTORY_PICTURES}/SyncClipboard"
            } else {
                "${Environment.DIRECTORY_DOWNLOADS}/SyncClipboard"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: error("无法写入系统媒体库")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().buffered().use { input -> input.copyTo(out) }
                } ?: error("无法打开目标写入流")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
            "$relPath/$fileName"
        } else {
            val baseDir = context.getExternalFilesDir(
                if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS,
            ) ?: error("无法访问存储目录")
            val targetDir = File(baseDir, "SyncClipboard").apply { mkdirs() }
            val targetFile = File(targetDir, fileName)
            sourceFile.copyTo(targetFile, overwrite = true)
            targetFile.absolutePath
        }
    }

    /**
     * Launches a system chooser to open or share a downloaded file/image via FileProvider.
     */
    fun shareMedia(context: Context, file: File, type: String): Boolean {
        if (!file.exists()) return false
        return try {
            val uri = uriForFile(context, file)
            val mime = guessMimeType(file.name, type)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                this.type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, file.name).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    fun clearCache(context: Context) {
        runCatching { mediaRootDir(context).deleteRecursively() }
    }

    fun trimCacheIfNeeded(context: Context) {
        runCatching {
            val root = mediaRootDir(context)
            val files = root.walkTopDown().filter { it.isFile && !it.name.startsWith(".tmp-") }.toList()
                .sortedByDescending { it.lastModified() }
            var totalBytes = 0L
            for ((idx, f) in files.withIndex()) {
                totalBytes += f.length()
                if (idx >= MAX_CACHE_FILES || totalBytes > MAX_CACHE_BYTES) {
                    f.delete()
                    f.parentFile?.takeIf { it != root && it.listFiles().isNullOrEmpty() }?.delete()
                }
            }
        }
    }

    private fun isImageFileName(name: String?): Boolean {
        val ext = name?.substringAfterLast('.', "")?.lowercase(Locale.US) ?: return false
        return ext in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")
    }
}
