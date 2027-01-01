package com.fancloud.androidserver.plugins.clipboard

import org.json.JSONObject
import java.security.MessageDigest

data class RemoteClipboardProfile(
    val type: String,
    val clipboard: String,
    val file: String,
    // For external text, the bridge hashes the snapshot preview, not the downloaded file.
    val signalHash: String = ClipboardLoopGuard.computeHash(type, clipboard, file),
)

internal object SyncClipboardProfile {
    fun encodeText(text: String): String = JSONObject().apply {
        put("Type", "Text")
        put("Text", text)
        put("HasData", false)
        put("Size", text.length)
        // Older clients and WebDAV snapshots still use Clipboard/File.
        put("Clipboard", text)
        put("File", "")
    }.toString()

    private fun JSONObject.stringField(vararg keys: String): String? {
        for (key in keys) {
            if (!isNull(key)) return opt(key) as? String ?: error("剪贴板字段格式错误: $key")
        }
        return null
    }

    fun decode(json: String, download: (String) -> ByteArray): RemoteClipboardProfile {
        val obj = JSONObject(json)
        val type = obj.stringField("type", "Type") ?: "Text"
        val file = obj.stringField("dataName", "DataName", "file", "File").orEmpty()
        val text = obj.stringField("text", "Text", "clipboard", "Clipboard")
        if (type != "Text") return RemoteClipboardProfile(type, text.orEmpty(), file)
        val external = obj.optBoolean("hasData", obj.optBoolean("HasData", false))
        if (!external) return RemoteClipboardProfile(type, text ?: error("响应缺少文本字段"), file)

        require(file.isNotBlank() && file != "." && file != ".." && '/' !in file && '\\' !in file) {
            "远端长文本文件名无效"
        }
        val expected = obj.stringField("transferDataHash", "TransferDataHash")
            ?: obj.stringField("hash", "Hash")
        val bytes = download(file)
        if (!expected.isNullOrBlank()) {
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            require(actual.equals(expected, ignoreCase = true)) { "长文本校验失败，请重新拉取" }
        }
        val fullText = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        require(fullText.startsWith(text.orEmpty())) { "远端文本已更新，请重新拉取" }
        return RemoteClipboardProfile(
            type, fullText, file,
            ClipboardLoopGuard.computeHash(type, text.orEmpty(), file),
        )
    }
}
