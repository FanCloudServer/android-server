package com.fancloud.androidserver.plugins.clipboard

import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

data class RemoteClipboardProfile(
    val type: String,
    val clipboard: String,
    val file: String,
    // For external text, the bridge hashes the snapshot preview, not the downloaded file.
    val signalHash: String = ClipboardLoopGuard.computeHash(type, clipboard, file),
    val remoteHash: String? = null,
    val syncedAt: String? = null,
) {
    fun resolvedContentHash(): String =
        remoteHash?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)
            ?: if (type == "Text") {
                SyncClipboardProfile.computeContentHash(clipboard)
            } else {
                signalHash.uppercase(Locale.US)
            }
}

data class RemoteClipboardSnapshot(
    val type: String,
    val text: String,
    val dataName: String,
    val hasData: Boolean,
    val hash: String?,
    val size: Long?,
    val syncedAt: String?,
    val syncedAtMs: Long?,
) {
    fun resolvedContentHash(): String? {
        val explicit = hash?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)
        if (explicit != null) return explicit
        if (type == "Text" && !hasData && text.isNotEmpty()) {
            return SyncClipboardProfile.computeContentHash(text)
        }
        return null
    }
}

internal object SyncClipboardProfile {
    /**
     * Official SyncClipboard v3.x content hash for TextProfile:
     * 64-char UPPERCASE SHA-256 of UTF-8 bytes (matches Utility.CalculateSHA256 in Jeric-X/SyncClipboard).
     */
    fun computeContentHash(text: String): String =
        computeBytesSha256Upper(text.toByteArray(Charsets.UTF_8))

    fun computeBytesSha256Upper(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02X".format(it) }

    /**
     * Legacy SyncClipboard (early 2025) text hash using UTF-16LE, retained solely for compatibility matching.
     */
    fun computeLegacyUtf16LeHash(text: String): String =
        computeBytesSha256Upper(text.toByteArray(Charsets.UTF_16LE))

    fun profileId(type: String, hash: String): String =
        "${normalizeProfileType(type)}-${hash.trim().uppercase(Locale.US)}"

    fun normalizeProfileType(raw: Any?): String = when (raw) {
        is Int -> when (raw) {
            0 -> "Text"
            1 -> "File"
            2 -> "Image"
            3 -> "Group"
            else -> "Text"
        }
        is String -> when (raw.trim().lowercase(Locale.US)) {
            "text", "0" -> "Text"
            "file", "1" -> "File"
            "image", "2" -> "Image"
            "group", "3" -> "Group"
            "" -> "Text"
            else -> raw.trim()
        }
        else -> "Text"
    }

    fun parseIsoTimestampMs(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
            .recoverCatching { Instant.parse(text).toEpochMilli() }
            .getOrNull()
    }

    fun encodeText(text: String): String = JSONObject().apply {
        put("Type", "Text")
        put("Hash", computeContentHash(text))
        put("Text", text)
        put("HasData", false)
        put("Size", text.length)
        // Older clients and WebDAV snapshots still use Clipboard/File.
        put("Clipboard", text)
        put("File", "")
    }.toString()

    fun encodeHistoryResume(type: String, hash: String, text: String, hasData: Boolean, size: Long): String =
        JSONObject().apply {
            put("Type", normalizeProfileType(type))
            put("Hash", hash.trim().uppercase(Locale.US))
            put("Text", text)
            put("HasData", hasData)
            put("Size", size)
        }.toString()

    private fun JSONObject.stringField(vararg keys: String): String? {
        for (key in keys) {
            if (!isNull(key)) return opt(key) as? String ?: error("剪贴板字段格式错误: $key")
        }
        return null
    }

    fun decodeSnapshot(json: String): RemoteClipboardSnapshot {
        val obj = JSONObject(json)
        val rawType = if (!obj.isNull("type")) obj.opt("type") else obj.opt("Type")
        val type = normalizeProfileType(rawType)
        val file = obj.stringField("dataName", "DataName", "file", "File").orEmpty()
        val text = obj.stringField("text", "Text", "clipboard", "Clipboard").orEmpty()
        val hasData = obj.optBoolean("hasData", obj.optBoolean("HasData", false))
        val hash = obj.stringField("hash", "Hash")?.takeIf { it.isNotBlank() }?.uppercase(Locale.US)
        val size = when {
            !obj.isNull("size") -> obj.optLong("size", -1L).takeIf { it >= 0 }
            !obj.isNull("Size") -> obj.optLong("Size", -1L).takeIf { it >= 0 }
            else -> null
        }
        val syncedAt = obj.stringField("syncedAt", "SyncedAt")?.takeIf { it.isNotBlank() }
        return RemoteClipboardSnapshot(
            type = type,
            text = text,
            dataName = file,
            hasData = hasData,
            hash = hash,
            size = size,
            syncedAt = syncedAt,
            syncedAtMs = parseIsoTimestampMs(syncedAt),
        )
    }

    fun decode(json: String, download: (String) -> ByteArray): RemoteClipboardProfile {
        val obj = JSONObject(json)
        val type = obj.stringField("type", "Type") ?: "Text"
        val file = obj.stringField("dataName", "DataName", "file", "File").orEmpty()
        val text = obj.stringField("text", "Text", "clipboard", "Clipboard")
        val remoteHash = obj.stringField("hash", "Hash")?.takeIf { it.isNotBlank() }?.uppercase(Locale.US)
        val syncedAt = obj.stringField("syncedAt", "SyncedAt")?.takeIf { it.isNotBlank() }
        if (type != "Text") {
            return RemoteClipboardProfile(
                type = type,
                clipboard = text.orEmpty(),
                file = file,
                remoteHash = remoteHash,
                syncedAt = syncedAt,
            )
        }
        val external = obj.optBoolean("hasData", obj.optBoolean("HasData", false))
        if (!external) {
            return RemoteClipboardProfile(
                type = type,
                clipboard = text ?: error("响应缺少文本字段"),
                file = file,
                remoteHash = remoteHash,
                syncedAt = syncedAt,
            )
        }

        require(file.isNotBlank() && file != "." && file != ".." && '/' !in file && '\\' !in file) {
            "远端长文本文件名无效"
        }
        val expected = obj.stringField("transferDataHash", "TransferDataHash")
            ?: obj.stringField("hash", "Hash")
        val bytes = download(file)
        if (!expected.isNullOrBlank()) {
            val actual = computeBytesSha256Upper(bytes)
            require(actual.equals(expected, ignoreCase = true)) { "长文本校验失败，请重新拉取" }
        }
        val fullText = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        require(fullText.startsWith(text.orEmpty())) { "远端文本已更新，请重新拉取" }
        return RemoteClipboardProfile(
            type = type,
            clipboard = fullText,
            file = file,
            signalHash = ClipboardLoopGuard.computeHash(type, text.orEmpty(), file),
            remoteHash = remoteHash ?: computeBytesSha256Upper(bytes),
            syncedAt = syncedAt,
        )
    }
}
